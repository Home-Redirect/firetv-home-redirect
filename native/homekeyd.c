/*
 * homekeyd: Home Redirect's fast Home helper. Runs as the shell user (uid 2000), started by the app through
 * the TV's own ADB (src/.../adb/AdbVpnService).
 *
 * Based on remapd from Stickman by Mohamed Nofal (https://github.com/MohamedNofal/stickman), MIT licence:
 * see LICENSE-stickman.txt in this folder. Cut down to the Home button; remote_pick.h is Stickman's, unchanged.
 *
 * Shell can read input devices (group input) and make virtual ones (/dev/uinput, group net_bt_admin), so:
 *  1. Take the remote for ourselves (EVIOCGRAB): Fire OS no longer sees its presses directly.
 *  2. Make a virtual copy of it (same name and ids, so the same key layout applies) and pass every press
 *     on to the copy unchanged, except Home.
 *  3. Home let go within HOLD_MS: tell the app ("HOME" over TCP 127.0.0.1:PORT), which opens the launcher.
 *     Fire OS never sees that press, so its home screen never starts. If the app isn't connected, says
 *     "NO", or doesn't answer within ANSWER_MS, the press goes on to Fire OS after all, and the app's
 *     normal redirect deals with it.
 *     Home still held at HOLD_MS: the press goes on to Fire OS, which sees a hold (the quick menu).
 *  4. Back held for PANIC_MS: let go of the remote and exit (emergency release), leaving RELEASED_PATH so
 *     the app doesn't start the helper again, even after a restart; the app switches its redirect off
 *     until the user switches it on again.
 * If this process ends for any reason, the kernel gives the remote straight back to Fire OS.
 *
 * Lines to the app:   "HELLO <version>", "REMOTE <state>", "HOME", "RELEASED"
 * Lines from the app: "OK" (launcher opened), "NO" (pass Home on), "PING" (-> "PONG"), "STOP" (exit)
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include "remote_pick.h"

#define VERSION "1"
#define TAG "HomeRedirect"
#define DIR_PATH "/data/local/tmp/homeredirect/"
#define PID_PATH DIR_PATH "homekeyd.pid"
#define RELEASED_PATH DIR_PATH "released"
#define PORT 47811
#define REMOTE_NAME "Amazon Fire TV Remote"
#define VIRT_PHYS "homeredirect/virtual"     /* our own virtual devices: never taken for the remote */
#define OTHER_VIRT_PHYS "remapd/virtual"     /* Stickman's */
#define HOLD_MS 600                          /* Stickman's hold time: shorter is a tap, longer reaches Fire OS */
#define ANSWER_MS 400
#define PANIC_MS 10000
#define MAXCLIENT 4
#define NBITS (KEY_MAX + 1)

static int rfd = -1, ufd = -1, wfd = -1, ino = -1, lfd = -1, logfd = -1;
static int grabbed, grab_busy, held_score = -1, made;
static char held_path[64], remote_name[128], made_for_name[128];
static struct input_id held_id, made_for;
static int rescan_now = 1;
static long long next_rescan;
static volatile sig_atomic_t quit;

static int cfd[MAXCLIENT] = { -1, -1, -1, -1 };
static char cbuf[MAXCLIENT][64];
static int clen[MAXCLIENT];

enum { H_IDLE, H_WAIT, H_PASS };
static int hstate, hcode;                   /* hcode: KEY_HOMEPAGE or KEY_HOME, whichever this remote sends */
static long long hdown_at;
static long long answer_by;                 /* waiting for the app to answer HOME; 0 = not waiting */
static int answer_code;
static long long back_down_at;
static char state[160];

static long long now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* ---- log straight to logd (/dev/socket/logdw), like Stickman's remapd; tag HomeRedirect ---- */
static void alog(const char *fmt, ...) {
    char msg[300]; int ml;
    va_list ap; va_start(ap, fmt);
    ml = snprintf(msg, sizeof msg, "helper: ");
    vsnprintf(msg + ml, sizeof msg - ml, fmt, ap);
    va_end(ap);
    if (logfd < 0) {
        struct sockaddr_un a; memset(&a, 0, sizeof a);
        a.sun_family = AF_UNIX;
        strcpy(a.sun_path, "/dev/socket/logdw");
        logfd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (logfd >= 0 && connect(logfd, (struct sockaddr *)&a, sizeof a) < 0) { close(logfd); logfd = -1; }
    }
    if (logfd < 0) return;
    struct timespec rt; clock_gettime(CLOCK_REALTIME, &rt);
    unsigned char pkt[400]; int n = 0;
    pkt[n++] = 0;                                   /* LOG_ID_MAIN */
    unsigned short tid = (unsigned short)getpid(); memcpy(pkt + n, &tid, 2); n += 2;
    unsigned int s = (unsigned int)rt.tv_sec, ns = (unsigned int)rt.tv_nsec;
    memcpy(pkt + n, &s, 4); n += 4; memcpy(pkt + n, &ns, 4); n += 4;
    pkt[n++] = 4;                                   /* ANDROID_LOG_INFO */
    memcpy(pkt + n, TAG, sizeof TAG); n += sizeof TAG;
    ml = (int)strlen(msg);
    memcpy(pkt + n, msg, ml); n += ml; pkt[n++] = 0;
    send(logfd, pkt, n, MSG_DONTWAIT);
}

static double uptime_s(void) {
    double up = 0;
    FILE *f = fopen("/proc/uptime", "r");
    if (f) { if (fscanf(f, "%lf", &up) != 1) up = 0; fclose(f); }
    return up;
}

/* ---- the app's connections ---- */
static int send_all(const char *line) {
    int sent = 0;
    for (int i = 0; i < MAXCLIENT; i++) {
        if (cfd[i] < 0) continue;
        if (send(cfd[i], line, strlen(line), MSG_DONTWAIT | MSG_NOSIGNAL) > 0) sent++;
        else { close(cfd[i]); cfd[i] = -1; }
    }
    return sent;
}

static void set_state(const char *fmt, ...) {
    char cur[160]; va_list ap; va_start(ap, fmt); vsnprintf(cur, sizeof cur, fmt, ap); va_end(ap);
    if (!strcmp(cur, state)) return;
    snprintf(state, sizeof state, "%s", cur);
    alog("remote %s", state);
    char line[180]; snprintf(line, sizeof line, "REMOTE %s\n", state);
    send_all(line);
}

static int listen_app(void) {
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    int one = 1; setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons(PORT); a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) < 0 || listen(fd, 4) < 0) { close(fd); return -1; }
    return fd;
}

static void accept_app(void) {
    int fd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (fd < 0) return;
    int slot = -1;
    for (int i = 0; i < MAXCLIENT; i++) if (cfd[i] < 0) { slot = i; break; }
    if (slot < 0) { close(fd); return; }
    cfd[slot] = fd; clen[slot] = 0;
    char hello[220];
    int n = snprintf(hello, sizeof hello, "HELLO " VERSION "\nREMOTE %s\n", state[0] ? state : "starting");
    send(fd, hello, n, MSG_DONTWAIT | MSG_NOSIGNAL);
}

/* ---- the virtual devices ---- */
static void emit(int type, int code, int value) {
    if (ufd < 0) return;
    struct input_event ev; memset(&ev, 0, sizeof ev);
    ev.type = type; ev.code = code; ev.value = value;
    if (write(ufd, &ev, sizeof ev) < 0) {}
}
static void key_out(int code, int value) { emit(EV_KEY, code, value); emit(EV_SYN, SYN_REPORT, 0); }
static void tap(int code) { key_out(code, 1); key_out(code, 0); }

/* A press we keep from Fire OS wakes nothing, so wake the TV (or end the screensaver) ourselves, from a
 * one-key device of our own: KEY_WAKEUP does nothing when it's already awake. (Stickman's idea.) */
static int make_wake(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return -1;
    ioctl(fd, UI_SET_EVBIT, EV_KEY); ioctl(fd, UI_SET_EVBIT, EV_SYN);
    ioctl(fd, UI_SET_KEYBIT, KEY_WAKEUP);
    ioctl(fd, UI_SET_PHYS, VIRT_PHYS);
    struct uinput_user_dev u; memset(&u, 0, sizeof u);
    snprintf(u.name, sizeof u.name, "Home Redirect Wake");
    u.id.bustype = BUS_VIRTUAL; u.id.vendor = 0x1209; u.id.product = 0x4852; u.id.version = 1;
    if (write(fd, &u, sizeof u) != sizeof u || ioctl(fd, UI_DEV_CREATE) < 0) {
        alog("wake device not made: %s", strerror(errno)); close(fd); return -1;
    }
    return fd;
}

static void wake_tv(void) {
    if (wfd < 0) return;
    struct input_event ev[4]; memset(ev, 0, sizeof ev);
    ev[0].type = EV_KEY; ev[0].code = KEY_WAKEUP; ev[0].value = 1; ev[1].type = EV_SYN;
    ev[2].type = EV_KEY; ev[2].code = KEY_WAKEUP; ev[2].value = 0; ev[3].type = EV_SYN;
    if (write(wfd, ev, sizeof ev) < 0) {}
}

/* The copy of the remote: same name, bus, vendor and product, so Fire OS applies the same key layout. */
static int make_copy(int src) {
    int fd = open("/dev/uinput", O_WRONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) { alog("uinput: %s", strerror(errno)); return -1; }
    static unsigned char bits[NBITS / 8 + 1];
    memset(bits, 0, sizeof bits);
    ioctl(src, EVIOCGBIT(EV_KEY, sizeof bits), bits);
    ioctl(fd, UI_SET_EVBIT, EV_KEY); ioctl(fd, UI_SET_EVBIT, EV_SYN);
    ioctl(fd, UI_SET_EVBIT, EV_MSC); ioctl(fd, UI_SET_MSCBIT, MSC_SCAN);
    for (int k = 1; k < NBITS; k++) if (bits[k / 8] & (1 << (k % 8))) ioctl(fd, UI_SET_KEYBIT, k);
    ioctl(fd, UI_SET_KEYBIT, KEY_HOMEPAGE);
    ioctl(fd, UI_SET_PHYS, VIRT_PHYS);
    struct input_id id; memset(&id, 0, sizeof id); ioctl(src, EVIOCGID, &id);
    struct uinput_user_dev u; memset(&u, 0, sizeof u);
    snprintf(u.name, sizeof u.name, "%s", remote_name[0] ? remote_name : REMOTE_NAME);
    u.id = id;
    if (write(fd, &u, sizeof u) != sizeof u || ioctl(fd, UI_DEV_CREATE) < 0) {
        alog("virtual remote not made: %s", strerror(errno)); close(fd); return -1;
    }
    alog("virtual remote made");
    return fd;
}

/* ---- finding the remote (scoring: Stickman's remote_pick.h) ---- */
static int is_virtual(int fd) {
    char phys[64]; memset(phys, 0, sizeof phys);
    ioctl(fd, EVIOCGPHYS(sizeof phys - 1), phys);
    return !strcmp(phys, VIRT_PHYS) || !strcmp(phys, OTHER_VIRT_PHYS);
}

static int score(int fd, const char *name, struct input_id *id) {
    memset(id, 0, sizeof *id); ioctl(fd, EVIOCGID, id);
    struct rp_dev d; memset(&d, 0, sizeof d);
    d.name = name; d.bus = id->bustype; d.vendor = id->vendor; d.product = id->product;
    d.exact = !strcmp(name, REMOTE_NAME);
    static unsigned char b[NBITS / 8 + 1];
    memset(b, 0, sizeof b);
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof b), b) >= 0) {
#define HAS(k) (b[(k) / 8] & (1 << ((k) % 8)))
        d.dpad = HAS(KEY_UP) && HAS(KEY_DOWN) && HAS(KEY_LEFT) && HAS(KEY_RIGHT);
        d.back_home = HAS(KEY_BACK) || HAS(KEY_HOMEPAGE) || HAS(KEY_HOME);
#undef HAS
    }
    return rp_score(&d);
}

static int any_key_down(int fd) {
    static unsigned char b[NBITS / 8 + 1];
    memset(b, 0, sizeof b);
    if (ioctl(fd, EVIOCGKEY(sizeof b), b) < 0) return 0;
    for (size_t i = 0; i < sizeof b; i++) if (b[i]) return 1;
    return 0;
}

static void lose_remote(const char *why) {
    if (hstate == H_PASS) key_out(hcode, 0);        /* never leave Fire OS holding Home */
    hstate = H_IDLE; back_down_at = 0;
    if (rfd >= 0) { if (grabbed) ioctl(rfd, EVIOCGRAB, 0); close(rfd); }
    rfd = -1; grabbed = 0; held_score = -1; held_path[0] = 0;
    rescan_now = 1;
    alog("%s", why);
}

/* Looks at every input device and takes the best remote-like one, if it beats the one held. */
static void scan(void) {
    char seen[300] = ""; size_t sl = 0;
    int best_fd = -1, best = -1;
    char best_path[64] = "", best_name[128] = "";
    struct input_id best_id; memset(&best_id, 0, sizeof best_id);
    DIR *d = opendir("/dev/input");
    if (!d) return;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (strncmp(e->d_name, "event", 5)) continue;
        char path[64]; snprintf(path, sizeof path, "/dev/input/%s", e->d_name);
        if (rfd >= 0 && !strcmp(path, held_path)) continue;
        int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) continue;
        char name[128]; memset(name, 0, sizeof name);
        ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
        if (is_virtual(fd)) { close(fd); continue; }
        if (sl < sizeof seen - 2) sl += snprintf(seen + sl, sizeof seen - sl, "%s%s", sl ? "|" : "", name[0] ? name : "?");
        if (sl >= sizeof seen) sl = sizeof seen - 1;
        struct input_id id;
        int s = score(fd, name, &id);
        if (s > best) {
            if (best_fd >= 0) close(best_fd);
            best_fd = fd; best = s; best_id = id;
            snprintf(best_path, sizeof best_path, "%s", path);
            snprintf(best_name, sizeof best_name, "%s", name);
        } else {
            close(fd);
        }
    }
    closedir(d);
    if (best_fd < 0 || !rp_take_idle(held_score, best)) {
        if (best_fd >= 0) close(best_fd);
        if (rfd < 0) set_state("notfound %s", seen[0] ? seen : "-");
        return;
    }
    if (rfd >= 0) lose_remote("a better remote turned up");
    rfd = best_fd; grabbed = 0; held_score = best; held_id = best_id;
    snprintf(held_path, sizeof held_path, "%s", best_path);
    snprintf(remote_name, sizeof remote_name, "%s", best_name);
    alog("remote at %s \"%s\" (match %d)", held_path, remote_name, held_score);
    /* the same remote coming back (it disconnects in standby) keeps its virtual copy */
    if (made && (made_for.bustype != held_id.bustype || made_for.vendor != held_id.vendor
                 || made_for.product != held_id.product || strcmp(made_for_name, remote_name))) {
        if (ufd >= 0) { close(ufd); ufd = -1; }
    }
    if (ufd < 0) ufd = make_copy(rfd);
    made = ufd >= 0; made_for = held_id; snprintf(made_for_name, sizeof made_for_name, "%s", remote_name);
    if (ufd < 0) set_state("nocopy %s", remote_name);
}

/* Taken only while no button is down: Fire OS saw that press start and must see it end. */
static void try_grab(void) {
    if (rfd < 0 || ufd < 0 || grabbed) return;
    if (any_key_down(rfd)) return;
    if (ioctl(rfd, EVIOCGRAB, 1) != 0) {
        grab_busy = errno == EBUSY;
        set_state("busy %s: %s", remote_name, strerror(errno));   /* EBUSY: another app holds it (Stickman?) */
        return;
    }
    if (any_key_down(rfd)) { ioctl(rfd, EVIOCGRAB, 0); return; }
    grabbed = 1; grab_busy = 0;
    set_state("ok %s", remote_name);
}

/* ---- Home ---- */
static void home_tapped(int code) {
    wake_tv();
    if (send_all("HOME\n") > 0) {
        answer_by = now_ms() + ANSWER_MS; answer_code = code;
    } else {
        tap(code);
        alog("Home -> Fire OS (app not connected)");
    }
}

static void app_answered(const char *line) {
    if (!answer_by) return;
    long long took = now_ms() - (answer_by - ANSWER_MS);
    answer_by = 0;
    if (!strcmp(line, "OK")) { alog("Home -> launcher (app answered in %lld ms)", took); return; }
    tap(answer_code);
    alog("Home -> Fire OS (app said no)");
}

static void handle(struct input_event *ev) {
    if (ev->type != EV_KEY) { if (grabbed) emit(ev->type, ev->code, ev->value); return; }
    int c = ev->code, v = ev->value;
    if (c == KEY_BACK) back_down_at = v == 1 ? now_ms() : v == 2 ? back_down_at : 0;
    if (!grabbed) return;                           /* Fire OS sees it directly */
    if (c == KEY_HOMEPAGE || c == KEY_HOME) {
        if (hstate == H_IDLE && v == 1) { hstate = H_WAIT; hcode = c; hdown_at = now_ms(); return; }
        if (hstate == H_WAIT && c == hcode) {
            if (v == 0) { hstate = H_IDLE; home_tapped(c); }
            return;                                 /* repeats while we wait: swallowed */
        }
        if (hstate == H_PASS && c == hcode) {
            emit(EV_KEY, c, v);
            if (v == 0) hstate = H_IDLE;
            return;
        }
    }
    emit(EV_KEY, c, v);
}

static void home_tick(void) {
    long long t = now_ms();
    if (hstate == H_WAIT && t - hdown_at >= HOLD_MS) {
        hstate = H_PASS;
        key_out(hcode, 1);                          /* a hold: Fire OS takes it from here */
        alog("Home held -> Fire OS");
    }
    if (answer_by && t >= answer_by) {
        answer_by = 0;
        tap(answer_code);
        alog("Home -> Fire OS (app didn't answer)");
    }
}

static void on_term(int sig) { (void)sig; quit = 1; }

static void finish(void) {
    if (hstate == H_PASS) key_out(hcode, 0);
    if (rfd >= 0 && grabbed) ioctl(rfd, EVIOCGRAB, 0);
    unlink(PID_PATH);
}

int main(void) {
    signal(SIGPIPE, SIG_IGN); signal(SIGHUP, SIG_IGN);
    signal(SIGTERM, on_term); signal(SIGINT, on_term);
    double up = uptime_s();
    lfd = listen_app();                             /* the port is also the lock: one helper at a time */
    if (lfd < 0) { alog("already running (port %d in use)", PORT); return 0; }
    unlink(RELEASED_PATH);
    FILE *pf = fopen(PID_PATH, "w");
    if (pf) { fprintf(pf, "%d\n", getpid()); fclose(pf); }
    alog("starting, pid %d, %.1f s after boot", getpid(), up);
    wfd = make_wake();
    ino = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (ino >= 0 && inotify_add_watch(ino, "/dev/input", IN_CREATE | IN_ATTRIB) < 0) { close(ino); ino = -1; }

    while (!quit) {
        long long t = now_ms();
        if (rescan_now || (held_score < RP_KNOWN && t >= next_rescan)) {
            int had = rfd >= 0;
            rescan_now = 0;
            scan();
            next_rescan = now_ms() + (rfd < 0 ? 1000 : 10000);
            if (!had && rfd >= 0) alog("remote found %.1f s after boot", uptime_s());
        }
        try_grab();

        int timeout = 1000;
        t = now_ms();
#define SOONER(at) do { long long left_ = (at) - t; if (left_ < timeout) timeout = left_ < 0 ? 0 : (int)left_; } while (0)
        if (rfd >= 0 && !grabbed && !grab_busy) SOONER(t + 100);   /* a button is down: grab once it is let go */
        if (hstate == H_WAIT) SOONER(hdown_at + HOLD_MS);
        if (answer_by) SOONER(answer_by);
        if (back_down_at) SOONER(back_down_at + PANIC_MS);

        struct pollfd p[3 + MAXCLIENT]; memset(p, 0, sizeof p);
        p[0].fd = rfd; p[1].fd = ino; p[2].fd = lfd;
        for (int i = 0; i < MAXCLIENT; i++) p[3 + i].fd = cfd[i];
        for (int i = 0; i < 3 + MAXCLIENT; i++) p[i].events = POLLIN;
        int r = poll(p, 3 + MAXCLIENT, timeout);
        if (r < 0 && errno != EINTR) break;

        if (r > 0 && (p[1].revents & POLLIN)) {
            char drain[1024]; while (read(ino, drain, sizeof drain) > 0) {}
            usleep(20000);                          /* a new node isn't readable the instant it appears */
            rescan_now = 1;
        }
        if (r > 0 && (p[2].revents & POLLIN)) accept_app();
        for (int i = 0; r > 0 && i < MAXCLIENT; i++) {
            if (cfd[i] < 0 || !p[3 + i].revents) continue;
            char buf[64];
            ssize_t n = read(cfd[i], buf, sizeof buf);
            if (n <= 0) { close(cfd[i]); cfd[i] = -1; continue; }
            for (ssize_t k = 0; k < n; k++) {
                if (buf[k] != '\n') { if (clen[i] < (int)sizeof cbuf[i] - 1) cbuf[i][clen[i]++] = buf[k]; continue; }
                cbuf[i][clen[i]] = 0; clen[i] = 0;
                char *line = cbuf[i];
                if (line[0] && line[strlen(line) - 1] == '\r') line[strlen(line) - 1] = 0;
                if (!strcmp(line, "OK") || !strcmp(line, "NO")) app_answered(line);
                else if (!strcmp(line, "PING")) send(cfd[i], "PONG\n", 5, MSG_DONTWAIT | MSG_NOSIGNAL);
                else if (!strcmp(line, "STOP")) { alog("switched off by the app"); quit = 1; }
            }
        }
        if (r > 0 && rfd >= 0 && p[0].revents) {
            if (p[0].revents & (POLLERR | POLLHUP | POLLNVAL)) { lose_remote("remote gone"); continue; }
            struct input_event evs[64];
            ssize_t n = read(rfd, evs, sizeof evs);
            if (n < 0 && errno != EAGAIN) { lose_remote("remote gone (read error)"); continue; }
            for (int i = 0; i < n / (ssize_t)sizeof evs[0]; i++) handle(&evs[i]);
        }
        home_tick();
        if (back_down_at && now_ms() - back_down_at >= PANIC_MS) {
            alog("Back held for 10 s: letting go of the remote and stopping");
            int f = open(RELEASED_PATH, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
            if (f >= 0) close(f);
            send_all("RELEASED\n");
            break;
        }
    }
    finish();
    alog("stopped");
    return 0;
}
