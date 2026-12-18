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
 *     Where shell may not use /dev/uinput (the Fire TV Cube (3rd gen) gives it to group bluetooth only:
 *     GitHub issue #1), the copy is made through /dev/uhid instead (group uhid), the way Bluetooth remotes
 *     themselves appear: a HID device with the remote's name and ids, whose presses go as HID reports
 *     (keyboard and consumer usages that the kernel turns back into the same key codes: see usage_for).
 *     A file named use-uhid in DIR_PATH forces this, for testing on TVs where uinput works.
 *     "homekeyd selftest" checks that every usage comes back as its key code (on a device of its own,
 *     held so that nothing reaches Fire OS).
 *  3. Home let go within HOLD_MS: tell the app ("HOME" over TCP 127.0.0.1:PORT), which opens the launcher.
 *     The same for the remote's four preset app buttons and Live TV (app_button; 1 to 4, whatever is printed on them), as
 *     "KEY <code>": the app opens what the user chose for it, or says "NO" to leave it to Fire OS.
 *     Fire OS never sees that press, so its home screen never starts. If the app isn't connected, says
 *     "NO", or doesn't answer within ANSWER_MS, the press goes on to Fire OS after all, and the app's
 *     normal redirect deals with it.
 *     Home still held at HOLD_MS: the press goes on to Fire OS, which sees a hold (the quick menu).
 *  4. Back held for PANIC_MS: let go of the remote and exit (emergency release), leaving RELEASED_PATH so
 *     the app doesn't start the helper again, even after a restart; the app switches its redirect off
 *     until the user switches it on again.
 * If this process ends for any reason, the kernel gives the remote straight back to Fire OS.
 *
 * Started as "homekeyd <app uid> <app's APK>". Only the app may talk to it: every connection's uid is looked
 * up (peer_uid) and any other app is turned away, since UPDATE runs a script as shell. It exits when the app
 * has been uninstalled (watch_app). (GitHub issue #7)
 *
 * Lines to the app:   "HELLO <version>", "REMOTE <state>", "HOME", "KEY <code>", "RELEASED"
 * Lines from the app: "OK" (launcher or chosen app opened), "NO" (pass the press on), "PING" (-> "PONG"), "STOP" (exit),
 *                     "UPDATE" (swap in the app's helper if it changed: update_self),
 *                     "SELF <package/activity>" or "SELF -" (self mode on or off: launch_self)
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uhid.h>
#include <linux/uinput.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <sys/wait.h>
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

#define VERSION "7"
#define TAG "HomeRedirect"
#define DIR_PATH "/data/local/tmp/homeredirect/"
#define PID_PATH DIR_PATH "homekeyd.pid"
#define RELEASED_PATH DIR_PATH "released"
#define FORCE_UHID_PATH DIR_PATH "use-uhid"
#define FORCE_NOCOPY_PATH DIR_PATH "no-copy"   /* for testing: act as if no copy can be made at all */
#define UID_PATH DIR_PATH "uid"              /* the app uid this helper answers to, for the start script */
#define APP_PKG "app.homeredirect.tv"
#define LAUNCHER_PATH DIR_PATH "launcher"    /* self mode: the launcher to open ourselves (see launch_self) */
#define STATE_PATH DIR_PATH "state"          /* the remote's state: ok, notfound, nocopy, busy (see try_grab) */
#define PORT 47811
#define REMOTE_NAME "Amazon Fire TV Remote"
/* The remote's four preset app buttons, 1 to 4 (Amazon's own key codes: the same on every remote seen so
 * far, though what's printed on them differs: 4K Max: Prime Video, Netflix, APPS, Amazon Music; Cube
 * remotes: Prime Video, Netflix, YouTube, Disney+; numbered left to right, top to bottom). Each opens
 * what the user chose for it, or its normal thing. */
#define KEY_AMZ_NETFLIX 0x2e8
#define KEY_AMZ_PRIME 0x2e9
#define KEY_AMZ_APPS 0x2ea
#define KEY_AMZ_MUSIC 0x2eb
#define KEY_LIVE_TV KEY_PROGRAM                     /* the TV symbol above them; Fire OS: LIVE_TV */
#define VIRT_PHYS "homeredirect/virtual"     /* our own virtual devices: never taken for the remote */
#define OTHER_VIRT_PHYS "remapd/virtual"     /* Stickman's */
#define HOLD_MS 600                          /* Stickman's hold time: shorter is a tap, longer reaches Fire OS */
#define ANSWER_MS 400
#define PANIC_MS 10000
#define MAXCLIENT 4
#define MAXREM 6                             /* remote devices held at once */
#define MAXOTHER 2                           /* of those, other remotes' Home devices (see other_home) */
#define MAXCOPY 8                            /* virtual copies kept (a sleeping remote keeps its copy) */
#define NBITS (KEY_MAX + 1)

static int wfd = -1, ino = -1, lfd = -1, logfd = -1;

/* A remote device held, and the virtual copy its presses go on to. */
struct rem {
    int fd, copy, grabbed, busy, score;
    int other;                               /* another remote's Home device, held alongside (other_home) */
    char path[64], name[128];
    struct input_id id;
};
static struct rem rem[MAXREM];
static int nrem;                             /* rem[0..nrem-1] are in use */

/* Virtual copies, kept while their remote sleeps so it gets the same one back when it returns. */
struct copy {
    int fd, used, uhid;                      /* uhid: made through /dev/uhid; presses go as HID reports */
    unsigned short kb[6], cc[4];             /* uhid: keyboard and consumer usages held down */
    char uniq[32];                           /* uhid: tells its input device from the other copies' */
    int mapped;                              /* uhid: extra[0..mapped-1] set on its input device */
    long long map_until;                     /* uhid: keep trying to set them until then (0 = stop) */
    char name[128]; struct input_id id;
};
static struct copy copies[MAXCOPY];
static int ncopy;

static int rescan_now = 1;
static long long next_rescan;
static volatile sig_atomic_t quit;

static int app_uid = -1;                     /* only this uid may talk to us */
static int can_check;                        /* this TV lets us see who is connecting */
static char app_apk[512];                    /* the app's APK; gone = updated or uninstalled. "" = not watched */

static int cfd[MAXCLIENT] = { -1, -1, -1, -1 };
static char cbuf[MAXCLIENT][256];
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
    /* also in STATE_PATH, for the start script: "running" only counts once the remote is held */
    int f = open(STATE_PATH ".new", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (f >= 0) {
        if (write(f, line + 7, strlen(line + 7)) < 0) {}
        close(f);
        rename(STATE_PATH ".new", STATE_PATH);
    }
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

/* The uid at the other end of a connection to PORT, from the kernel's own tables (SO_PEERCRED only works
 * for Unix sockets, which Android doesn't let an app open to a shell process). Java's sockets are IPv6 ones
 * holding an IPv4 address, so they are in tcp6. The whole address has to match, not just the port. -1 = not
 * found (including a connection already closed at the other end). */
static int peer_uid(const struct sockaddr_in *peer) {
    static const char *const tables[2] = { "/proc/net/tcp6", "/proc/net/tcp" };
    int uid = -1;
    for (int t = 0; t < 2 && uid < 0; t++) {
        FILE *f = fopen(tables[t], "re");
        if (!f) continue;
        char line[400];
        while (uid < 0 && fgets(line, sizeof line, f)) {
            char la[40], ra[40]; unsigned lp, rp, st, u;
            if (sscanf(line, " %*d: %39[0-9A-Fa-f]:%x %39[0-9A-Fa-f]:%x %x %*s %*s %*s %u",
                    la, &lp, ra, &rp, &st, &u) != 6) continue;
            if (st != 1 || lp != ntohs(peer->sin_port) || rp != PORT) continue;      /* 1: established */
            size_t ll = strlen(la), rl = strlen(ra);
            if (ll < 8 || rl < 8) continue;
            if (strtoul(la + ll - 8, NULL, 16) != peer->sin_addr.s_addr) continue;
            if (strtoul(ra + rl - 8, NULL, 16) != htonl(INADDR_LOOPBACK)) continue;
            uid = (int)u;
        }
        fclose(f);
    }
    return uid;
}

/* Does peer_uid work on this TV? Connect to ourselves and see. */
static int check_works(void) {
    int c = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0), ok = 0;
    if (c < 0) return 0;
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons(PORT); a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(c, (struct sockaddr *)&a, sizeof a) == 0) {
        struct sockaddr_in me; socklen_t n = sizeof me;
        if (getsockname(c, (struct sockaddr *)&me, &n) == 0) ok = peer_uid(&me) == (int)getuid();
    }
    close(c);                                       /* accept_app turns it away */
    return ok;
}

static void accept_app(void) {
    struct sockaddr_in peer; memset(&peer, 0, sizeof peer);
    socklen_t plen = sizeof peer;
    int fd = accept4(lfd, (struct sockaddr *)&peer, &plen, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (fd < 0) return;
    if (can_check) {
        int uid = peer_uid(&peer);
        if (uid != app_uid) {
            close(fd);
            static long long said;                  /* at most one line a minute, whoever keeps trying */
            if (uid >= 0 && uid != (int)getuid() && (!said || now_ms() - said > 60000)) {
                said = now_ms();
                alog("turned away a connection from uid %d (not Home Redirect)", uid);
            }
            return;
        }
    }
    int slot = -1;
    for (int i = 0; i < MAXCLIENT; i++) if (cfd[i] < 0) { slot = i; break; }
    if (slot < 0) { close(fd); return; }
    cfd[slot] = fd; clen[slot] = 0;
    char hello[220];
    int n = snprintf(hello, sizeof hello, "HELLO " VERSION "\nREMOTE %s\n", state[0] ? state : "starting");
    send(fd, hello, n, MSG_DONTWAIT | MSG_NOSIGNAL);
}

/* ---- copies made through /dev/uhid ---- */

/* The kernel's own table (hid-input.c, hid_keyboard[]): keyboard usage -> key code, 0x00 to 0x67. */
static const unsigned char hid_kb[0x68] = {
      0,  0,  0,  0, 30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38,
     50, 49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44,  2,  3,
      4,  5,  6,  7,  8,  9, 10, 11, 28,  1, 14, 15, 57, 12, 13, 26,
     27, 43, 43, 39, 40, 41, 51, 52, 53, 58, 59, 60, 61, 62, 63, 64,
     65, 66, 67, 68, 87, 88, 99, 70,119,110,102,104,111,107,109,106,
    105,108,103, 69, 98, 55, 74, 78, 96, 79, 80, 81, 75, 76, 77, 71,
     72, 73, 82, 83, 86,127,116,117,
};
/* Modifiers, usages 0xe0 to 0xe7. */
static const unsigned char hid_mod[8] = { 29, 42, 56, 125, 97, 54, 100, 126 };

/* Consumer usages the kernel turns into these key codes (hid-input.c, HID_UP_CONSUMER). Checked first. */
static const struct { unsigned short usage, code; } hid_cc[] = {
    { 0x030, KEY_POWER }, { 0x040, KEY_MENU }, { 0x041, KEY_SELECT },
    { 0x061, KEY_SUBTITLE }, { 0x069, KEY_RED }, { 0x06a, KEY_GREEN }, { 0x06b, KEY_BLUE }, { 0x06c, KEY_YELLOW },
    { 0x089, KEY_TV }, { 0x08d, KEY_PROGRAM }, { 0x09c, KEY_CHANNELUP }, { 0x09d, KEY_CHANNELDOWN },
    { 0x0b0, KEY_PLAY }, { 0x0b1, KEY_PAUSE }, { 0x0b3, KEY_FASTFORWARD }, { 0x0b4, KEY_REWIND },
    { 0x0b5, KEY_NEXTSONG }, { 0x0b6, KEY_PREVIOUSSONG }, { 0x0b7, KEY_STOPCD }, { 0x0b8, KEY_EJECTCD },
    { 0x0cd, KEY_PLAYPAUSE }, { 0x0cf, KEY_VOICECOMMAND }, { 0x0e2, KEY_MUTE },
    { 0x0e9, KEY_VOLUMEUP }, { 0x0ea, KEY_VOLUMEDOWN },
    { 0x221, KEY_SEARCH }, { 0x223, KEY_HOMEPAGE }, { 0x224, KEY_BACK }, { 0x225, KEY_FORWARD },
};
#define N_HID_CC ((int)(sizeof hid_cc / sizeof hid_cc[0]))

/* Keys with no usage of their own (Amazon's app, Settings, Recent apps, Star... buttons: GitHub issue #1).
 * Each gets a spare consumer usage from EXTRA_BASE up, and the copy's input device is told which key code
 * that usage stands for (EVIOCSKEYCODE_V2, which hid-input allows for any usage). */
#define EXTRA_BASE 0x300
#define MAXEXTRA 0x100
static struct { unsigned short code, usage; } extra[MAXEXTRA];
static int nextra;

/* The usage that comes back as this key code: page 7 (keyboard) or 0x0c (consumer); 0 = none. */
static int std_usage(int code, int *page) {
    for (int i = 0; i < N_HID_CC; i++) if (hid_cc[i].code == code) { *page = 0x0c; return hid_cc[i].usage; }
    for (int u = 4; u < 0x68; u++) if (hid_kb[u] == code) { *page = 7; return u; }
    for (int u = 0; u < 8; u++) if (hid_mod[u] == code) { *page = 7; return 0xe0 + u; }
    return 0;
}
static int extra_index(int code) {
    for (int i = 0; i < nextra; i++) if (extra[i].code == code) return i;
    return -1;
}
static int usage_for(int code, int *page) {
    int u = std_usage(code, page);
    if (u) return u;
    int i = extra_index(code);
    if (i >= 0) { *page = 0x0c; return extra[i].usage; }
    return 0;
}

/* Gives every key this device has, and no usage covers, a spare usage. */
static void add_extras(int src) {
    static unsigned char b[NBITS / 8 + 1];
    memset(b, 0, sizeof b);
    if (ioctl(src, EVIOCGBIT(EV_KEY, sizeof b), b) < 0) return;
    int page, added = 0;
    for (int k = 1; k < NBITS; k++) {
        if (!(b[k / 8] & (1 << (k % 8))) || std_usage(k, &page) || extra_index(k) >= 0) continue;
        if (nextra >= MAXEXTRA) { alog("too many keys: %d and up not passed on", k); break; }
        extra[nextra].code = (unsigned short)k; extra[nextra].usage = (unsigned short)(EXTRA_BASE + nextra);
        nextra++; added++;
    }
    if (added) alog("%d keys with no HID usage of their own get spare ones", added);
}

/* Report 1: up to 6 keyboard usages. Report 2: up to 4 consumer usages (16 bits each).
 * Report 3: system control (System Wake Up, for waking the TV).
 * All in one application collection: with one per page, the kernel makes three input devices, named
 * "<name> Keyboard", "<name> Consumer Control" and "<name> System Control", instead of one with the
 * remote's own name. */
static const unsigned char hid_desc[] = {
    0x05, 0x01, 0x09, 0x06, 0xa1, 0x01,
    0x85, 0x01, 0x05, 0x07, 0x19, 0x00, 0x29, 0xe7, 0x15, 0x00, 0x26, 0xe7, 0x00,
    0x75, 0x08, 0x95, 0x06, 0x81, 0x00,
    0x85, 0x02, 0x05, 0x0c, 0x19, 0x00, 0x2a, 0xff, 0x03, 0x15, 0x00, 0x26, 0xff, 0x03,
    0x75, 0x10, 0x95, 0x04, 0x81, 0x00,
    0x85, 0x03, 0x05, 0x01, 0x19, 0x81, 0x29, 0x83, 0x15, 0x01, 0x25, 0x03,
    0x75, 0x08, 0x95, 0x01, 0x81, 0x00,
    0xc0,
};

static int make_uhid(const char *name, const struct input_id *id, const char *uniq) {
    int fd = open("/dev/uhid", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) { alog("uhid: %s", strerror(errno)); return -1; }
    static struct uhid_event ev;
    memset(&ev, 0, sizeof ev);
    ev.type = UHID_CREATE2;
    snprintf((char *)ev.u.create2.name, sizeof ev.u.create2.name, "%s", name);
    snprintf((char *)ev.u.create2.phys, sizeof ev.u.create2.phys, "%s", VIRT_PHYS);
    snprintf((char *)ev.u.create2.uniq, sizeof ev.u.create2.uniq, "%s", uniq);
    ev.u.create2.rd_size = sizeof hid_desc;
    memcpy(ev.u.create2.rd_data, hid_desc, sizeof hid_desc);
    ev.u.create2.bus = id->bustype; ev.u.create2.vendor = id->vendor;
    ev.u.create2.product = id->product; ev.u.create2.version = id->version;
    if (write(fd, &ev, sizeof ev) < 0) { alog("uhid device not made: %s", strerror(errno)); close(fd); return -1; }
    return fd;
}

static void uhid_report(int fd, const unsigned char *data, int n) {
    static struct uhid_event ev;
    memset(&ev, 0, sizeof ev.type + sizeof ev.u.input2);
    ev.type = UHID_INPUT2;
    ev.u.input2.size = n;
    memcpy(ev.u.input2.data, data, n);
    if (write(fd, &ev, sizeof ev) < 0) {}
}

static void uhid_send(struct copy *c, int page) {
    unsigned char r[9]; memset(r, 0, sizeof r);
    if (page == 7) {
        r[0] = 1;
        for (int i = 0; i < 6; i++) r[1 + i] = (unsigned char)c->kb[i];
        uhid_report(c->fd, r, 7);
    } else {
        r[0] = 2;
        for (int i = 0; i < 4; i++) { r[1 + 2 * i] = c->cc[i] & 0xff; r[2 + 2 * i] = c->cc[i] >> 8; }
        uhid_report(c->fd, r, 9);
    }
}

/* The input device the kernel made for a uhid device (found by its uniq), opened for reading; -1 = not yet. */
static int uhid_node(const char *uniq) {
    DIR *d = opendir("/dev/input");
    if (!d) return -1;
    struct dirent *e; int found = -1;
    while (found < 0 && (e = readdir(d))) {
        if (strncmp(e->d_name, "event", 5)) continue;
        char path[64]; snprintf(path, sizeof path, "/dev/input/%s", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) continue;
        char u[64]; memset(u, 0, sizeof u);
        ioctl(fd, EVIOCGUNIQ(sizeof u - 1), u);
        if (!strcmp(u, uniq)) found = fd; else close(fd);
    }
    closedir(d);
    return found;
}

/* Tells a uhid copy's input device the key codes of the spare usages. 1 = all set. */
static int uhid_map(struct copy *c) {
    if (c->mapped >= nextra) { c->map_until = 0; return 1; }
    int fd = uhid_node(c->uniq);
    if (fd < 0) return 0;
    int from = c->mapped, failed = 0;
    for (; c->mapped < nextra; c->mapped++) {
        struct input_keymap_entry ke; memset(&ke, 0, sizeof ke);
        unsigned int sc = (0x0cu << 16) | extra[c->mapped].usage;   /* hid-input's scancode: page << 16 | usage */
        ke.len = sizeof sc; memcpy(ke.scancode, &sc, sizeof sc);
        ke.keycode = extra[c->mapped].code;
        if (ioctl(fd, EVIOCSKEYCODE_V2, &ke) < 0 && !failed++)
            alog("key %d not set up: %s", extra[c->mapped].code, strerror(errno));
    }
    close(fd);
    alog("%d spare usages set up (%d failed)", c->mapped - from, failed);
    c->map_until = 0;
    return 1;
}

/* A key going down (1) or up (0) on a uhid copy; repeats (2) are the kernel's job. */
static void uhid_key(struct copy *c, int code, int value) {
    if (value == 2) return;
    int xi = extra_index(code);
    if (xi >= c->mapped) uhid_map(c);              /* its input device may not have been ready before */
    int page = 0, u = usage_for(code, &page);
    if (!u) {
        static unsigned char told[NBITS / 8 + 1];
        if (value == 1 && code < NBITS && !(told[code / 8] & (1 << (code % 8)))) {
            told[code / 8] |= 1 << (code % 8);
            alog("key %d not passed on (no HID usage for it)", code);
        }
        return;
    }
    unsigned short *held = page == 7 ? c->kb : c->cc;
    int n = page == 7 ? 6 : 4, at = -1;
    for (int i = 0; i < n; i++) if (held[i] == u) at = i;
    if (value && at < 0) { for (int i = 0; i < n; i++) if (!held[i]) { held[i] = (unsigned short)u; break; } }
    else if (!value && at >= 0) held[at] = 0;
    else return;
    uhid_send(c, page);
}

static void uhid_wake(int fd) {
    unsigned char r[2] = { 3, 3 };                  /* System Wake Up down... */
    uhid_report(fd, r, 2);
    r[1] = 0;                                       /* ...and up */
    uhid_report(fd, r, 2);
}

/* Reads (and ignores) what the kernel sends a uhid device: START, OPEN, CLOSE and so on. */
static void uhid_drain(int fd) {
    static struct uhid_event ev;
    while (read(fd, &ev, sizeof ev) > 0) {}
}

/* ---- the virtual devices ---- */
static void emit(int cp, int type, int code, int value) {
    if (cp < 0 || cp >= ncopy || copies[cp].fd < 0) return;
    if (copies[cp].uhid) { if (type == EV_KEY) uhid_key(&copies[cp], code, value); return; }
    struct input_event ev; memset(&ev, 0, sizeof ev);
    ev.type = type; ev.code = code; ev.value = value;
    if (write(copies[cp].fd, &ev, sizeof ev) < 0) {}
}
static void key_out(int cp, int code, int value) { emit(cp, EV_KEY, code, value); emit(cp, EV_SYN, SYN_REPORT, 0); }
static void tap(int cp, int code) { key_out(cp, code, 1); key_out(cp, code, 0); }

/* A press we keep from Fire OS wakes nothing, so wake the TV (or end the screensaver) ourselves, from a
 * one-key device of our own: KEY_WAKEUP does nothing when it's already awake. (Stickman's idea.) */
static int wuhid;                                   /* the wake device is a uhid one */
static int make_wake(void) {
    int forced = access(FORCE_UHID_PATH, F_OK) == 0;
    int fd = forced ? -1 : open("/dev/uinput", O_WRONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        /* No uinput (Fire TV Cube 3rd gen): a uhid device of its own. Not the remote's copy: that gets
         * the remote's key layout, which has no WAKEUP, so it only wakes the TV where any key from a
         * remote does (not on the Cube). This one has its own vendor and product, so it gets
         * Generic.kl (key 143 WAKEUP), a wake key whatever the remote's settings. */
        struct input_id id; memset(&id, 0, sizeof id);
        id.bustype = BUS_VIRTUAL; id.vendor = 0x1209; id.product = 0x4852; id.version = 1;
        fd = make_uhid("Home Redirect Wake", &id, "homeredirect-wake");
        if (fd < 0) { alog("wake device not made"); return -1; }
        wuhid = 1;
        alog("wake device made (uhid)");
        return fd;
    }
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

static void wake_tv(int cp) {
    if (wfd < 0) {                                  /* no wake device: try the remote's uhid copy */
        if (cp >= 0 && cp < ncopy && copies[cp].uhid && copies[cp].fd >= 0) uhid_wake(copies[cp].fd);
        return;
    }
    if (wuhid) { uhid_drain(wfd); uhid_wake(wfd); return; }
    struct input_event ev[4]; memset(ev, 0, sizeof ev);
    ev[0].type = EV_KEY; ev[0].code = KEY_WAKEUP; ev[0].value = 1; ev[1].type = EV_SYN;
    ev[2].type = EV_KEY; ev[2].code = KEY_WAKEUP; ev[2].value = 0; ev[3].type = EV_SYN;
    if (write(wfd, ev, sizeof ev) < 0) {}
}

/* The copy of the remote: same name, bus, vendor and product, so Fire OS applies the same key layout. */
static int make_copy(int src, const char *name, int *uhid, char *uniq, size_t uniq_size) {
    *uhid = 0; uniq[0] = 0;
    if (access(FORCE_NOCOPY_PATH, F_OK) == 0) { alog("no copy made (no-copy)"); return -1; }
    int forced = access(FORCE_UHID_PATH, F_OK) == 0;
    int fd = forced ? -1 : open("/dev/uinput", O_WRONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        if (forced) alog("uinput not used (use-uhid)"); else alog("uinput: %s", strerror(errno));
        struct input_id id; memset(&id, 0, sizeof id); ioctl(src, EVIOCGID, &id);
        static int made;
        snprintf(uniq, uniq_size, "homeredirect-%d-%d", (int)getpid(), ++made);
        add_extras(src);
        fd = make_uhid(name[0] ? name : REMOTE_NAME, &id, uniq);
        if (fd < 0) return -1;
        *uhid = 1;
        alog("virtual remote made (uhid)");
        return fd;
    }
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

/* Another remote's Home button, held alongside the Fire TV remote so its Home is instant too. A universal
 * remote shows up as several devices, and Home may be on one with no arrows, which never counts as a remote
 * (SofaBaton X2 through its hub: "ble-Sofabaton 1659 Consumer Control", Home = KEY_HOMEPAGE). Only
 * Bluetooth or USB hardware with KEY_HOMEPAGE and nothing a copy can't pass on: no letters (keyboards),
 * no axes (game pads, mice), no software devices (vendor and product 0) and not HDMI-CEC. Amazon's own
 * Bluetooth devices are left to the remote rules (remote_pick.h). */
static int other_home(int fd, const char *name, const struct input_id *id) {
    if (id->bustype != BUS_BLUETOOTH && id->bustype != BUS_USB) return 0;
    if (id->vendor == 0 && id->product == 0) return 0;
    if (rp_has_word(name, "cec")) return 0;
    unsigned long ev = 0;
    if (ioctl(fd, EVIOCGBIT(0, sizeof ev), &ev) < 0) return 0;
    if (ev & ~((1UL << EV_SYN) | (1UL << EV_KEY) | (1UL << EV_MSC) | (1UL << EV_REP)
               | (1UL << EV_REL) | (1UL << EV_ABS))) return 0;
    /* A Consumer Control device's own axes are allowed (the real SofaBaton has them: ABS_VOLUME and the
     * sideways wheel REL_HWHEEL / REL_HWHEEL_HI_RES from its HID report); the copy drops them. Pointer or
     * stick axes still mean a mouse or game pad. */
    if (ev & (1UL << EV_REL)) {
        unsigned long rel = 0;
        if (ioctl(fd, EVIOCGBIT(EV_REL, sizeof rel), &rel) < 0) return 0;
        if (rel & ~((1UL << REL_HWHEEL) | (1UL << REL_WHEEL) | (1UL << REL_DIAL)
                    | (1UL << REL_WHEEL_HI_RES) | (1UL << REL_HWHEEL_HI_RES))) return 0;
    }
    if (ev & (1UL << EV_ABS)) {
        unsigned long long abs = 0;
        if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof abs), &abs) < 0) return 0;
        if (abs & ~(1ULL << ABS_VOLUME)) return 0;
    }
    static unsigned char b[NBITS / 8 + 1];
    memset(b, 0, sizeof b);
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof b), b) < 0) return 0;
#define HAS(k) (b[(k) / 8] & (1 << ((k) % 8)))
    int ok = HAS(KEY_HOMEPAGE) && !HAS(KEY_A) && !HAS(KEY_Q) && !HAS(KEY_Z);
#undef HAS
    return ok;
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
                && c->id.vendor == id->vendor && c->id.product == id->product) {
            c->used = 1;
            if (c->uhid) { add_extras(src); if (c->mapped < nextra) c->map_until = now_ms() + 5000; }
            return i;
        }
        if (spare < 0) spare = i;
    }
    int uhid; char uniq[32];
    int fd = make_copy(src, name, &uhid, uniq, sizeof uniq);
    if (fd < 0) return -1;
    int i;
    if (ncopy < MAXCOPY) i = ncopy++;
    else { i = spare; close(copies[i].fd); }       /* one no remote came back for (MAXCOPY > MAXREM) */
    memset(&copies[i], 0, sizeof copies[i]);
    copies[i].fd = fd; copies[i].used = 1; copies[i].uhid = uhid; copies[i].id = *id;
    snprintf(copies[i].name, sizeof copies[i].name, "%s", name);
    snprintf(copies[i].uniq, sizeof copies[i].uniq, "%s", uniq);
    if (uhid && nextra) copies[i].map_until = now_ms() + 5000;   /* once its input device turns up */
    return i;
}

static int held_score(void) {
    int s = -1;
    for (int i = 0; i < nrem; i++) if (!rem[i].other && rem[i].score > s) s = rem[i].score;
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

static void hold(int fd, int s, const char *path, const char *name, const struct input_id *id, int other) {
    struct rem *r = &rem[nrem];
    memset(r, 0, sizeof *r);
    r->fd = fd; r->score = s; r->id = *id; r->other = other;
    snprintf(r->path, sizeof r->path, "%s", path);
    snprintf(r->name, sizeof r->name, "%s", name);
    if (other) alog("other remote's Home at %s \"%s\"", path, name);
    else alog("remote at %s \"%s\" (match %d)", path, name, s);
    r->copy = copy_for(fd, name, id);
    nrem++;
}

static int others_held(void) {
    int n = 0;
    for (int i = 0; i < nrem; i++) n += rem[i].other;
    return n;
}

static int is_held(const char *path) {
    for (int i = 0; i < nrem; i++) if (!strcmp(rem[i].path, path)) return 1;
    return 0;
}

/* Looks at every input device. Takes every one with the remote's own name; failing that, the best
 * remote-like one, if it beats the one held. Other remotes' Home devices are taken as well. */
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
                if (!rem[i].other && rem[i].score < RP_KNOWN) lose_remote(i, "the remote itself turned up");
            hold(fd, s, path, name, &id, 0);
            continue;
        }
        if (s < RP_AMAZON_BT && other_home(fd, name, &id)) {
            if (others_held() < MAXOTHER && nrem < MAXREM) hold(fd, s, path, name, &id, 1);
            else close(fd);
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
    if (best_fd < 0 || held >= RP_KNOWN || !rp_take_idle(held, best) || nrem >= MAXREM) {
        if (best_fd >= 0) close(best_fd);
        if (!nrem) set_state("notfound %s", seen[0] ? seen : "-");
        return;
    }
    for (int i = nrem - 1; i >= 0; i--) if (!rem[i].other) lose_remote(i, "a better remote turned up");
    hold(best_fd, best, best_path, best_name, &best_id, 0);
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
    /* The state is the Fire TV remote's (the app and the start script go by it); other remotes' Home
     * devices are only mentioned once it's held. */
    int n = 0, ok = 0;
    const struct rem *r = NULL, *other = NULL;
    for (int i = 0; i < nrem; i++) {
        if (rem[i].other) { if (rem[i].grabbed && !other) other = &rem[i]; continue; }
        n++; ok += rem[i].grabbed;
        if (!r || (r->grabbed && !rem[i].grabbed)) r = &rem[i];
    }
    if (!n) { if (other) set_state("ok %s", other->name); return; }
    char also[140] = "";
    if (other) snprintf(also, sizeof also, ", also %s", other->name);
    if (ok == n && n > 1) set_state("ok %s (%d)%s", r->name, n, also);
    else if (ok == n) set_state("ok %s%s", r->name, also);
    else if (r->copy < 0) set_state("nocopy %s", r->name);
    else if (r->busy) set_state("busy %s: %s", r->name, strerror(EBUSY));
}

/* ---- Updates ----
 * Home Redirect was updated but can't start the new helper itself (an always-on VPN keeps it from
 * reaching ADB): it says "UPDATE", and the helper, which runs as shell, runs the same start command a
 * computer would. That copies the app's helper over this one if it changed, stops this one and starts
 * the new one; if nothing changed it does nothing. The command runs in its own session with none of
 * our files open, so it outlives this process and doesn't keep the remote held after we're gone. */
static void update_self(void) {
    pid_t pid = fork();
    if (pid < 0) return;
    if (pid > 0) { waitpid(pid, NULL, 0); return; }        /* the middle child exits at once */
    if (fork() != 0) _exit(0);                              /* the grandchild is adopted by init */
    setsid();
    for (int fd = 0; fd < 1024; fd++) close(fd);
    open("/dev/null", O_RDWR); dup(0); dup(0);
    execl("/system/bin/sh", "sh", "-c", "content read --uri content://app.homeredirect.tv/instant | sh", (char *)NULL);
    _exit(1);
}

/* ---- Is the app still installed? ----
 * Its APK moves with every update, so when it's no longer where it was, ask the package manager (in a child:
 * the remote can't wait). Same uid: updated, so watch the new APK. Gone, or installed afresh with another
 * uid: this helper has no app any more, so exit. Asked twice, in case the answer came mid-update. */
static pid_t ask_pid;
static int ask_fd = -1, ask_len, gone_seen;
static char ask_buf[1024];
static long long next_app_check;

static void app_answer(void) {
    ask_buf[ask_len] = 0;
    if (!strstr(ask_buf, "asked-ok")) return;       /* the question itself failed: ask again later */
    char *save = NULL;
    for (char *l = strtok_r(ask_buf, "\n", &save); l; l = strtok_r(NULL, "\n", &save)) {
        /* package:/data/app/.../base.apk=app.homeredirect.tv uid:10123 */
        char *eq = strstr(l, "=" APP_PKG " uid:");
        if (strncmp(l, "package:", 8) || !eq) continue;
        if (atoi(eq + strlen("=" APP_PKG " uid:")) != app_uid) break;
        *eq = 0;
        snprintf(app_apk, sizeof app_apk, "%s", l + 8);
        gone_seen = 0;
        alog("Home Redirect was updated");
        return;
    }
    if (++gone_seen < 2) return;
    alog("Home Redirect was uninstalled: stopping");
    quit = 1;
}

static void watch_app(void) {
    if (ask_fd >= 0) {
        ssize_t n = 0;
        while (ask_len < (int)sizeof ask_buf - 1
                && (n = read(ask_fd, ask_buf + ask_len, sizeof ask_buf - 1 - ask_len)) > 0) ask_len += n;
        if (n < 0 && (errno == EAGAIN || errno == EINTR) && now_ms() < next_app_check + 20000) return;
        close(ask_fd); ask_fd = -1;
        if (n < 0) kill(ask_pid, SIGKILL);
        waitpid(ask_pid, NULL, 0);
        next_app_check = now_ms() + 3000;
        if (n >= 0) app_answer();
        return;
    }
    if (!app_apk[0] || now_ms() < next_app_check) return;
    next_app_check = now_ms() + 3000;
    if (access(app_apk, F_OK) == 0) { gone_seen = 0; return; }
    int p[2];
    if (pipe2(p, O_CLOEXEC) < 0) return;
    ask_pid = fork();
    if (ask_pid < 0) { close(p[0]); close(p[1]); return; }
    if (ask_pid == 0) {                             /* none of our files: they would hold the remote */
        dup2(p[1], 1);
        for (int fd = 0; fd < 1024; fd++) if (fd != 1) close(fd);
        open("/dev/null", O_RDWR); dup2(0, 2);
        execl("/system/bin/sh", "sh", "-c", "pm list packages -U -f " APP_PKG " && echo asked-ok", (char *)NULL);
        _exit(1);
    }
    close(p[1]);
    ask_fd = p[0]; ask_len = 0;
    fcntl(ask_fd, F_SETFL, O_NONBLOCK);
}

/* ---- Self mode ----
 * Some TVs (Fire OS 14 TVs with Fire TV built in: a TCL and a Xiaomi so far) refuse the app's accessibility
 * service by device admin policy ("Skipping enabling service disallowed by device admin policy"). Without it
 * nothing keeps the app running, Android freezes it, and it can't answer HOME in time. So the app tells us its
 * launcher ("SELF <component>") and we open it ourselves: shell may start any activity, and Fire OS's am is a
 * script around the native "cmd activity", so it takes about 50 ms. Kept in LAUNCHER_PATH across restarts of
 * the helper and the TV; "SELF -" switches it off. Only from the app itself (can_check), like UPDATE. */
static char self_launch[200];                   /* "" = self mode off */

static int valid_component(const char *s) {
    if (!*s || strlen(s) >= sizeof self_launch || !strchr(s, '/')) return 0;
    for (const char *p = s; *p; p++)
        if (!((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') || (*p >= '0' && *p <= '9')
                || *p == '.' || *p == '_' || *p == '/' || *p == '$')) return 0;
    return 1;
}

static void load_self(void) {
    self_launch[0] = 0;
    FILE *f = fopen(LAUNCHER_PATH, "re");
    if (!f) return;
    char line[sizeof self_launch + 2];
    if (fgets(line, sizeof line, f)) {
        line[strcspn(line, "\r\n")] = 0;
        if (valid_component(line)) snprintf(self_launch, sizeof self_launch, "%s", line);
    }
    fclose(f);
}

static void set_self(const char *comp) {
    if (!strcmp(comp, "-")) {
        if (self_launch[0]) alog("self mode off: the app opens the launcher again");
        self_launch[0] = 0;
        unlink(LAUNCHER_PATH);
        return;
    }
    if (!valid_component(comp)) { alog("self mode: not a launcher name, ignored"); return; }
    if (strcmp(comp, self_launch)) alog("self mode on: Home opens %s here", comp);
    snprintf(self_launch, sizeof self_launch, "%s", comp);
    int f = open(LAUNCHER_PATH ".new", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (f >= 0) {
        if (write(f, self_launch, strlen(self_launch)) < 0 || write(f, "\n", 1) < 0) {}
        close(f);
        rename(LAUNCHER_PATH ".new", LAUNCHER_PATH);
    }
}

/* Opens the launcher as shell, in a grandchild (adopted by init), so the remote never waits for it. */
static void launch_self(void) {
    pid_t pid = fork();
    if (pid < 0) return;
    if (pid > 0) { waitpid(pid, NULL, 0); return; }
    if (fork() != 0) _exit(0);
    setsid();
    for (int fd = 0; fd < 1024; fd++) close(fd);
    open("/dev/null", O_RDWR); dup(0); dup(0);
    /* the app's own flags (Launchers.openIntent): new task, single top, clear top, no animation. No HOME
     * category: Android 14 checks explicit intents against the filters of apps that target it. */
    execl("/system/bin/cmd", "cmd", "activity", "start-activity", "-a", "android.intent.action.MAIN",
            "-f", "0x34010000", "-n", self_launch, (char *)NULL);
    _exit(1);
}

/* ---- Home ---- */
static int app_button(int code) {
    return code == KEY_AMZ_NETFLIX || code == KEY_AMZ_PRIME || code == KEY_AMZ_APPS || code == KEY_AMZ_MUSIC
            || code == KEY_LIVE_TV;
}
static const char *key_name(int code) {
    return code == KEY_AMZ_PRIME ? "App button 1" : code == KEY_AMZ_NETFLIX ? "App button 2"
            : code == KEY_AMZ_APPS ? "App button 3" : code == KEY_AMZ_MUSIC ? "App button 4"
            : code == KEY_LIVE_TV ? "Live TV" : "Home";
}

static void home_tapped(int cp, int code) {
    wake_tv(cp);
    if (self_launch[0]) {                           /* the app can't answer here (see Self mode) */
        if (app_button(code)) {
            tap(cp, code);
            alog("%s -> Fire OS (self mode)", key_name(code));
        } else {
            long long t0 = now_ms();
            launch_self();
            alog("Home -> launcher (opened by the helper in %lld ms)", now_ms() - t0);
        }
        return;
    }
    char line[24];
    if (app_button(code)) snprintf(line, sizeof line, "KEY %d\n", code);
    else snprintf(line, sizeof line, "HOME\n");
    if (send_all(line) > 0) {
        answer_by = now_ms() + ANSWER_MS; answer_code = code; answer_copy = cp;
    } else {
        tap(cp, code);
        alog("%s -> Fire OS (app not connected)", key_name(code));
    }
}

static void app_answered(const char *line) {
    if (!answer_by) return;
    long long took = now_ms() - (answer_by - ANSWER_MS);
    answer_by = 0;
    if (!strcmp(line, "OK")) {
        alog("%s -> %s (app answered in %lld ms)", key_name(answer_code),
                app_button(answer_code) ? "the app chosen for it" : "launcher", took);
        return;
    }
    tap(answer_copy, answer_code);
    alog("%s -> Fire OS (app said no)", key_name(answer_code));
}

static void handle(const struct rem *r, struct input_event *ev) {
    int cp = r->copy;
    if (ev->type != EV_KEY) { if (r->grabbed) emit(cp, ev->type, ev->code, ev->value); return; }
    int c = ev->code, v = ev->value;
    if (c == KEY_BACK) back_down_at = v == 1 ? now_ms() : v == 2 ? back_down_at : 0;
    if (!r->grabbed) return;                        /* Fire OS sees it directly */
    if (c == KEY_HOMEPAGE || c == KEY_HOME || app_button(c)) {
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
        alog("%s held -> Fire OS", key_name(hcode));
    }
    if (answer_by && t >= answer_by) {
        answer_by = 0;
        tap(answer_copy, answer_code);
        alog("%s -> Fire OS (app didn't answer)", key_name(answer_code));
    }
}

static void on_term(int sig) { (void)sig; quit = 1; }

/* "homekeyd selftest": makes a uhid device of its own, holds it (EVIOCGRAB, so Fire OS sees nothing),
 * presses every key the table knows, and checks each comes back as the same key code. */
static int find_node(const char *want) {
    DIR *d = opendir("/dev/input");
    if (!d) return -1;
    struct dirent *e; int found = -1;
    while (found < 0 && (e = readdir(d))) {
        if (strncmp(e->d_name, "event", 5)) continue;
        char path[64]; snprintf(path, sizeof path, "/dev/input/%s", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) continue;
        char name[128]; memset(name, 0, sizeof name);
        ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
        if (!strcmp(name, want)) found = fd; else close(fd);
    }
    closedir(d);
    return found;
}

static int selftest(void) {
    const char *name = "Home Redirect Selftest";
    struct input_id id; memset(&id, 0, sizeof id);
    id.bustype = BUS_VIRTUAL; id.vendor = 0x1209; id.product = 0x4853; id.version = 1;
    struct copy c; memset(&c, 0, sizeof c);
    snprintf(c.uniq, sizeof c.uniq, "homeredirect-selftest");
    /* spare usages for keys seen on a Fire TV Cube's remotes (GitHub issue #1) and a few more */
    static const unsigned short spare[] = {
        249, 0x248, 0x27e, 0x27f, 0x280, 0x281, 0x282, 0x283, 0x284, 0x285, 0x286, 0x287,
        0x2a0, 0x2a1, 0x2ad, 0x2b2, 0x2e8, 0x2e9, 0x2ea, 0x2eb, 0x2ec, KEY_CALC, KEY_CONFIG, KEY_INFO,
    };
    for (size_t i = 0; i < sizeof spare / sizeof spare[0]; i++) {
        int page;
        if (std_usage(spare[i], &page) || extra_index(spare[i]) >= 0) continue;
        extra[nextra].code = spare[i]; extra[nextra].usage = (unsigned short)(EXTRA_BASE + nextra); nextra++;
    }
    c.uhid = 1; c.fd = make_uhid(name, &id, c.uniq);
    if (c.fd < 0) { printf("selftest: no uhid device (%s)\n", strerror(errno)); return 1; }
    int ev = -1;
    for (int i = 0; i < 60 && ev < 0; i++) { uhid_drain(c.fd); usleep(50000); ev = find_node(name); }
    if (ev < 0) { printf("selftest: the device never appeared\n"); return 1; }
    if (ioctl(ev, EVIOCGRAB, 1) != 0) { printf("selftest: couldn't hold it (%s)\n", strerror(errno)); return 1; }
    if (!uhid_map(&c)) printf("selftest: spare usages not set up\n");
    int codes[240], n = 0;
    for (int i = 0; i < nextra; i++) codes[n++] = extra[i].code;
    for (int i = 0; i < N_HID_CC; i++) codes[n++] = hid_cc[i].code;
    for (int u = 4; u < 0x68; u++) {
        int dup = 0;
        for (int k = 0; k < n; k++) if (codes[k] == hid_kb[u]) dup = 1;
        if (!dup) codes[n++] = hid_kb[u];
    }
    for (int u = 0; u < 8; u++) codes[n++] = hid_mod[u];
    int ok = 0, bad = 0;
    for (int k = 0; k <= n; k++) {
        int want = k < n ? codes[k] : KEY_WAKEUP;
        if (k < n) { uhid_key(&c, want, 1); uhid_key(&c, want, 0); } else uhid_wake(c.fd);
        usleep(30000);
        int got = -1; struct input_event e;
        while (read(ev, &e, sizeof e) == sizeof e) if (e.type == EV_KEY && e.value == 1 && got < 0) got = e.code;
        uhid_drain(c.fd);
        if (got == want) ok++;
        else { bad++; printf("selftest: key %d came back as %d\n", want, got); }
    }
    printf("selftest: %d keys right, %d wrong\n", ok, bad);
    /* the remotes' own keys this copy can't pass on */
    DIR *d = opendir("/dev/input");
    struct dirent *de;
    while (d && (de = readdir(d))) {
        if (strncmp(de->d_name, "event", 5)) continue;
        char path[64]; snprintf(path, sizeof path, "/dev/input/%s", de->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
        if (fd < 0) continue;
        char nm[128]; memset(nm, 0, sizeof nm);
        ioctl(fd, EVIOCGNAME(sizeof nm - 1), nm);
        if (strcmp(nm, REMOTE_NAME) || is_virtual(fd)) { close(fd); continue; }
        static unsigned char b[NBITS / 8 + 1];
        memset(b, 0, sizeof b);
        ioctl(fd, EVIOCGBIT(EV_KEY, sizeof b), b);
        printf("selftest: %s keys with no HID usage:", path);
        for (int k = 1; k < NBITS; k++) {
            int page;
            if ((b[k / 8] & (1 << (k % 8))) && !usage_for(k, &page)) printf(" %d", k);
        }
        printf("\n");
        close(fd);
    }
    if (d) closedir(d);
    ioctl(ev, EVIOCGRAB, 0); close(ev); close(c.fd);
    return bad ? 1 : 0;
}

static void finish(void) {
    if (hstate == H_PASS) key_out(hcopy, hcode, 0);
    for (int i = 0; i < nrem; i++) if (rem[i].grabbed) ioctl(rem[i].fd, EVIOCGRAB, 0);
    unlink(PID_PATH);
    unlink(STATE_PATH);
    unlink(UID_PATH);
}

int main(int argc, char **argv) {
    if (argc > 1 && !strcmp(argv[1], "selftest")) return selftest();
    signal(SIGPIPE, SIG_IGN); signal(SIGHUP, SIG_IGN);
    signal(SIGTERM, on_term); signal(SIGINT, on_term);
    double up = uptime_s();
    if (argc > 1) app_uid = atoi(argv[1]);
    if (app_uid < 10000) { alog("not started: no app uid given"); return 1; }
    if (argc > 2 && access(argv[2], F_OK) == 0) snprintf(app_apk, sizeof app_apk, "%s", argv[2]);
    lfd = listen_app();                             /* the port is also the lock: one helper at a time */
    if (lfd < 0) { alog("already running (port %d in use)", PORT); return 0; }
    unlink(RELEASED_PATH);
    FILE *pf = fopen(PID_PATH, "w");
    if (pf) { fprintf(pf, "%d\n", getpid()); fclose(pf); }
    pf = fopen(UID_PATH, "w");
    if (pf) { fprintf(pf, "%d\n", app_uid); fclose(pf); }
    alog("starting, pid %d, %.1f s after boot", getpid(), up);
    load_self();
    if (self_launch[0]) alog("self mode: Home opens %s here", self_launch);
    can_check = check_works();
    if (!can_check) alog("this TV doesn't say who is connecting: updates through the app are off");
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
        for (int i = 0; i < ncopy; i++) if (copies[i].map_until) SOONER(t + 100);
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
                else if (!strcmp(line, "UPDATE") && can_check) update_self();   /* runs a script: only for the app itself */
                else if (!strncmp(line, "SELF ", 5) && can_check) set_self(line + 5);   /* opens activities as shell: likewise */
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
        watch_app();
        for (int i = 0; i < ncopy; i++) {
            struct copy *c = &copies[i];
            if (!c->uhid || c->fd < 0) continue;
            uhid_drain(c->fd);
            if (c->map_until && !uhid_map(c) && now_ms() >= c->map_until) {
                c->map_until = 0;
                alog("spare usages not set up: its input device didn't turn up");
            }
        }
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
