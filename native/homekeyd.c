/*
 * homekeyd: Home Redirect's fast Home helper. Runs as the shell user (uid 2000), started by the app through
 * the TV's own ADB (src/.../adb/AdbVpnService).
 *
 * Based on remapd from Stickman by Mohamed Nofal (https://github.com/MohamedNofal/stickman), MIT licence:
 * see LICENSE-stickman.txt in this folder. Cut down to the Home button; remote_pick.h is Stickman's, unchanged.
 *
 * Shell can read input devices (group input) and make virtual ones (/dev/uinput, group net_bt_admin), so:
 *  1. Take the remote for ourselves (EVIOCGRAB): Fire OS no longer sees its presses directly.
 *     Every device with the remote's own name is taken, not just one: a Fire TV Cube (3rd gen) was seen
 *     with two "Amazon Fire TV Remote" devices, and Home pressed on the one not taken went straight to
 *     Fire OS (GitHub issue #1). Without one, the best remote-like device is taken (remote_pick.h).
 *  2. Make a virtual copy of each (same name and ids, so the same key layout applies) and pass every press
 *     on to its copy unchanged, except Home.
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
#define MAXREM 4                             /* remote devices held at once */
#define MAXCOPY 6                            /* virtual copies kept (a sleeping remote keeps its copy) */
#define NBITS (KEY_MAX + 1)

static int wfd = -1, ino = -1, lfd = -1, logfd = -1;

/* A remote device held, and the virtual copy its presses go on to. */
struct rem {
    int fd, copy, grabbed, busy, score;
    char path[64], name[128];
    struct input_id id;
};
static struct rem rem[MAXREM];
static int nrem;                             /* rem[0..nrem-1] are in use */

/* Virtual copies, kept while their remote sleeps so it gets the same one back when it returns. */
struct copy { int fd, used; char name[128]; struct input_id id; };
static struct copy copies[MAXCOPY];
static int ncopy;

static int rescan_now = 1;
static long long next_rescan;
static volatile sig_atomic_t quit;

static int cfd[MAXCLIENT] = { -1, -1, -1, -1 };
static char cbuf[MAXCLIENT][64];
static int clen[MAXCLIENT];

enum { H_IDLE, H_WAIT, H_PASS };
static int hstate, hcode;                   /* hcode: KEY_HOMEPAGE or KEY_HOME, whichever this remote sends */
static int hcopy = -1;                      /* the copy of the remote Home was pressed on */
static long long hdown_at;
static long long answer_by;                 /* waiting for the app to answer HOME; 0 = not waiting */
static int answer_code, answer_copy = -1;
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
static void emit(int cp, int type, int code, int value) {
    if (cp < 0 || cp >= ncopy || copies[cp].fd < 0) return;
    struct input_event ev; memset(&ev, 0, sizeof ev);
    ev.type = type; ev.code = code; ev.value = value;
    if (write(copies[cp].fd, &ev, sizeof ev) < 0) {}
}
static void key_out(int cp, int code, int value) { emit(cp, EV_KEY, code, value); emit(cp, EV_SYN, SYN_REPORT, 0); }
static void tap(int cp, int code) { key_out(cp, code, 1); key_out(cp, code, 0); }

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
static int make_copy(int src, const char *name) {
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
    snprintf(u.name, sizeof u.name, "%s", name[0] ? name : REMOTE_NAME);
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

/* A copy for this remote: the one it had before it slept, if it's still there, or a new one. */
static int copy_for(int src, const char *name, const struct input_id *id) {
    int spare = -1;
    for (int i = 0; i < ncopy; i++) {
        struct copy *c = &copies[i];
        if (c->used) continue;
        if (!strcmp(c->name, name) && c->id.bustype == id->bustype
                && c->id.vendor == id->vendor && c->id.product == id->product) { c->used = 1; return i; }
        if (spare < 0) spare = i;
    }
    int fd = make_copy(src, name);
    if (fd < 0) return -1;
    int i;
    if (ncopy < MAXCOPY) i = ncopy++;
    else { i = spare; close(copies[i].fd); }       /* one no remote came back for (MAXCOPY > MAXREM) */
    copies[i].fd = fd; copies[i].used = 1; copies[i].id = *id;
    snprintf(copies[i].name, sizeof copies[i].name, "%s", name);
    return i;
}

static int held_score(void) {
    int s = -1;
    for (int i = 0; i < nrem; i++) if (rem[i].score > s) s = rem[i].score;
    return s;
}

static void lose_remote(int i, const char *why) {
    struct rem *r = &rem[i];
    if (hcopy == r->copy) {
        if (hstate == H_PASS) key_out(hcopy, hcode, 0);   /* never leave Fire OS holding Home */
        hstate = H_IDLE;
    }
    back_down_at = 0;
    if (r->fd >= 0) { if (r->grabbed) ioctl(r->fd, EVIOCGRAB, 0); close(r->fd); }
    if (r->copy >= 0) copies[r->copy].used = 0;      /* kept for when it comes back */
    alog("%s: %s", why, r->path);
    rem[i] = rem[--nrem];
    rescan_now = 1;
}

static void hold(int fd, int s, const char *path, const char *name, const struct input_id *id) {
    struct rem *r = &rem[nrem];
    memset(r, 0, sizeof *r);
    r->fd = fd; r->score = s; r->id = *id;
    snprintf(r->path, sizeof r->path, "%s", path);
    snprintf(r->name, sizeof r->name, "%s", name);
    alog("remote at %s \"%s\" (match %d)", path, name, s);
    r->copy = copy_for(fd, name, id);
    nrem++;
}

static int is_held(const char *path) {
    for (int i = 0; i < nrem; i++) if (!strcmp(rem[i].path, path)) return 1;
    return 0;
}

/* Looks at every input device. Takes every one with the remote's own name; failing that, the best
 * remote-like one, if it beats the one held. */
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
        if (is_held(path)) continue;
        int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) continue;
        char name[128]; memset(name, 0, sizeof name);
        ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
        if (is_virtual(fd)) { close(fd); continue; }
        if (sl < sizeof seen - 2) sl += snprintf(seen + sl, sizeof seen - sl, "%s%s", sl ? "|" : "", name[0] ? name : "?");
        if (sl >= sizeof seen) sl = sizeof seen - 1;
        struct input_id id;
        int s = score(fd, name, &id);
        if (s >= RP_KNOWN && nrem < MAXREM) {
            /* the remote itself: take it alongside any others of its name, giving up a mere guess */
            for (int i = nrem - 1; i >= 0; i--)
                if (rem[i].score < RP_KNOWN) lose_remote(i, "the remote itself turned up");
            hold(fd, s, path, name, &id);
            continue;
        }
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
    int held = held_score();
    if (best_fd < 0 || held >= RP_KNOWN || !rp_take_idle(held, best)) {
        if (best_fd >= 0) close(best_fd);
        if (!nrem) set_state("notfound %s", seen[0] ? seen : "-");
        return;
    }
    while (nrem) lose_remote(nrem - 1, "a better remote turned up");
    hold(best_fd, best, best_path, best_name, &best_id);
}

/* Taken only while no button is down: Fire OS saw that press start and must see it end. */
static void try_grab(void) {
    for (int i = 0; i < nrem; i++) {
        struct rem *r = &rem[i];
        if (r->grabbed || r->copy < 0) continue;
        if (any_key_down(r->fd)) continue;
        if (ioctl(r->fd, EVIOCGRAB, 1) != 0) {
            r->busy = errno == EBUSY;                 /* EBUSY: another app holds it (Stickman?) */
            continue;
        }
        if (any_key_down(r->fd)) { ioctl(r->fd, EVIOCGRAB, 0); continue; }
        r->grabbed = 1; r->busy = 0;
    }
    if (!nrem) return;
    int ok = 0;
    for (int i = 0; i < nrem; i++) ok += rem[i].grabbed;
    const struct rem *r = &rem[0];
    for (int i = 0; i < nrem; i++) if (!rem[i].grabbed) { r = &rem[i]; break; }
    if (ok == nrem) set_state(nrem > 1 ? "ok %s (%d)" : "ok %s", r->name, nrem);
    else if (r->copy < 0) set_state("nocopy %s", r->name);
    else if (r->busy) set_state("busy %s: %s", r->name, strerror(EBUSY));
}

/* ---- Home ---- */
static void home_tapped(int cp, int code) {
    wake_tv();
    if (send_all("HOME\n") > 0) {
        answer_by = now_ms() + ANSWER_MS; answer_code = code; answer_copy = cp;
    } else {
        tap(cp, code);
        alog("Home -> Fire OS (app not connected)");
    }
}

static void app_answered(const char *line) {
    if (!answer_by) return;
    long long took = now_ms() - (answer_by - ANSWER_MS);
    answer_by = 0;
    if (!strcmp(line, "OK")) { alog("Home -> launcher (app answered in %lld ms)", took); return; }
    tap(answer_copy, answer_code);
    alog("Home -> Fire OS (app said no)");
}

static void handle(const struct rem *r, struct input_event *ev) {
    int cp = r->copy;
    if (ev->type != EV_KEY) { if (r->grabbed) emit(cp, ev->type, ev->code, ev->value); return; }
    int c = ev->code, v = ev->value;
    if (c == KEY_BACK) back_down_at = v == 1 ? now_ms() : v == 2 ? back_down_at : 0;
    if (!r->grabbed) return;                        /* Fire OS sees it directly */
    if (c == KEY_HOMEPAGE || c == KEY_HOME) {
        if (hstate == H_IDLE && v == 1) { hstate = H_WAIT; hcode = c; hcopy = cp; hdown_at = now_ms(); return; }
        if (hstate == H_WAIT && c == hcode && cp == hcopy) {
            if (v == 0) { hstate = H_IDLE; home_tapped(cp, c); }
            return;                                 /* repeats while we wait: swallowed */
        }
        if (hstate == H_PASS && c == hcode && cp == hcopy) {
            emit(cp, EV_KEY, c, v);
            if (v == 0) hstate = H_IDLE;
            return;
        }
    }
    emit(cp, EV_KEY, c, v);
}

static void home_tick(void) {
    long long t = now_ms();
    if (hstate == H_WAIT && t - hdown_at >= HOLD_MS) {
        hstate = H_PASS;
        key_out(hcopy, hcode, 1);                   /* a hold: Fire OS takes it from here */
        alog("Home held -> Fire OS");
    }
    if (answer_by && t >= answer_by) {
        answer_by = 0;
        tap(answer_copy, answer_code);
        alog("Home -> Fire OS (app didn't answer)");
    }
}

static void on_term(int sig) { (void)sig; quit = 1; }

static void finish(void) {
    if (hstate == H_PASS) key_out(hcopy, hcode, 0);
    for (int i = 0; i < nrem; i++) if (rem[i].grabbed) ioctl(rem[i].fd, EVIOCGRAB, 0);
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
        if (rescan_now || (held_score() < RP_KNOWN && t >= next_rescan)) {
            int had = nrem > 0;
            rescan_now = 0;
            scan();
            next_rescan = now_ms() + (nrem ? 10000 : 1000);
            if (!had && nrem) alog("remote found %.1f s after boot", uptime_s());
        }
        try_grab();

        int timeout = 1000;
        t = now_ms();
#define SOONER(at) do { long long left_ = (at) - t; if (left_ < timeout) timeout = left_ < 0 ? 0 : (int)left_; } while (0)
        for (int i = 0; i < nrem; i++)              /* a button is down: grab once it is let go */
            if (!rem[i].grabbed && !rem[i].busy && rem[i].copy >= 0) SOONER(t + 100);
        if (hstate == H_WAIT) SOONER(hdown_at + HOLD_MS);
        if (answer_by) SOONER(answer_by);
        if (back_down_at) SOONER(back_down_at + PANIC_MS);

        /* p[0..1]: inotify, the app's port; then the app's connections; then the remotes */
        enum { NP = 2 + MAXCLIENT + MAXREM };
        struct pollfd p[NP]; memset(p, 0, sizeof p);
        p[0].fd = ino; p[1].fd = lfd;
        for (int i = 0; i < MAXCLIENT; i++) p[2 + i].fd = cfd[i];
        int held = nrem;
        for (int i = 0; i < MAXREM; i++) p[2 + MAXCLIENT + i].fd = i < held ? rem[i].fd : -1;
        for (int i = 0; i < NP; i++) p[i].events = POLLIN;
        int r = poll(p, NP, timeout);
        if (r < 0 && errno != EINTR) break;

        if (r > 0 && (p[0].revents & POLLIN)) {
            char drain[1024]; while (read(ino, drain, sizeof drain) > 0) {}
            usleep(20000);                          /* a new node isn't readable the instant it appears */
            rescan_now = 1;
        }
        if (r > 0 && (p[1].revents & POLLIN)) accept_app();
        for (int i = 0; r > 0 && i < MAXCLIENT; i++) {
            if (cfd[i] < 0 || !p[2 + i].revents) continue;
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
        /* backwards, as losing a remote moves the last one into its place */
        for (int k = held - 1; r > 0 && k >= 0; k--) {
            short re = p[2 + MAXCLIENT + k].revents;
            if (!re || k >= nrem || rem[k].fd != p[2 + MAXCLIENT + k].fd) continue;
            if (re & (POLLERR | POLLHUP | POLLNVAL)) { lose_remote(k, "remote gone"); continue; }
            struct input_event evs[64];
            ssize_t n = read(rem[k].fd, evs, sizeof evs);
            if (n < 0 && errno != EAGAIN) { lose_remote(k, "remote gone (read error)"); continue; }
            for (int i = 0; i < n / (ssize_t)sizeof evs[0]; i++) handle(&rem[k], &evs[i]);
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
