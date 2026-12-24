/*
 * qembian N70 on Android (android-n70/README.md): the JNI side of libqemu-ngage.so, compiled into
 * QEMU only by android-n70/native/build.sh (the pattern is android/native/syborg_android.c's).
 * QEMU runs on its own thread in the app's process; the Kotlin activity
 * (android-n70/app, class org.qembian.phonen70.Native) starts it with the bundle's arguments and
 * forwards keys. The screen is pushed: a DisplayChangeListener on console 0 (below) copies
 * each guest frame into a small framebuffer the Kotlin side waits on, so there is no window
 * to hand over here. Everything that touches QEMU state runs on
 * QEMU's main loop (a bottom half), never on the Java threads.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include "qemu/osdep.h"
#include "qemu/main-loop.h"
#include "qemu-main.h"
#include "qemu/aio.h"
#include "system/system.h"
#include "system/runstate.h"
#include "system/replay.h"
#include "ui/input.h"
#include "ui/console.h"
#include "qom/object.h"
#include "qemu/module.h"
#include "qapi/util.h"
#include "qapi/qapi-types-ui.h"
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <sys/resource.h>
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>

/* <execinfo.h>'s declarations don't reach this build (API-level guards); both
   functions are in bionic's libc since API 26, declared weak so an absent
   symbol degrades to no backtrace instead of a link error */
int backtrace(void **buffer, int size) __attribute__((weak));
void backtrace_symbols_fd(void *const *buffer, int size, int fd) __attribute__((weak));

/* Explicit audio-backend type registration (patches/0004 +
   aaudioaudio.c): the backends' DEFINE_TYPES constructors do not fire in
   this build's link, so the chain audio-backend -> audio-mixeng-backend
   -> audio-aaudio is registered at QOM init by the entry below. Timing
   matters: the entry must run inside qemu_init_subsystems'
   module_call_init(MODULE_INIT_QOM) — registering any earlier (e.g. from
   JNI start) aborts in target_info_qom_set_target, which walks the type
   table before then and would find the parent types missing. */
void qembian_audio_backend_register(void);
void qembian_audio_mixeng_backend_register(void);
void qembian_aaudio_register(void);

static void qembian_audio_qom_init(void)
{
    qembian_audio_backend_register();
    qembian_audio_mixeng_backend_register();
    qembian_aaudio_register();
}
module_init(qembian_audio_qom_init, MODULE_INIT_QOM);

#define TAG "qembiann70"

/* bionic has no POSIX shared memory; QEMU's memory backends that ask for it fail cleanly */
int shm_open(const char *name, int flags, mode_t mode)
{
    errno = ENOSYS;
    return -1;
}

int shm_unlink(const char *name)
{
    errno = ENOSYS;
    return -1;
}

static int qemu_log_fd = -1;   /* QEMU's stderr target, and the signal marker's */

/* last words before a native death: appended straight to the log fd (write() is
   async-signal-safe), so the tail distinguishes "QEMU printed a fatal error and exited"
   from a silent signal death — and from a SIGKILL (OOM), which leaves no marker at all */
static void log_signal_handler(int sig, siginfo_t *info, void *uctx)
{
    (void)uctx;
    if (qemu_log_fd >= 0) {
        char msg[128];
        const char *p1 = "\n=== qemu died from signal ";
        size_t i = 0;
        while (p1[i]) {
            msg[i] = p1[i];
            i++;
        }
        if (sig >= 10) {
            msg[i++] = '0' + sig / 10;
        }
        msg[i++] = '0' + sig % 10;
        const char *p2 = " at 0x";
        while (*p2) {
            msg[i++] = *p2++;
        }
        uintptr_t addr = info ? (uintptr_t)info->si_addr : 0;
        for (int sh = 60; sh >= 0; sh -= 4) {
            unsigned d = (addr >> sh) & 0xf;
            msg[i++] = d < 10 ? '0' + d : 'a' + d - 10;
        }
        const char *p3 = " insn ";
        while (*p3) {
            msg[i++] = *p3++;
        }
        uint32_t insn = 0;
        if (sig == SIGILL && addr) {   /* si_addr is the faulting instruction: safe to read */
            insn = *(volatile uint32_t *)(uintptr_t)addr;
        }
        for (int sh = 28; sh >= 0; sh -= 4) {
            unsigned d = (insn >> sh) & 0xf;
            msg[i++] = d < 10 ? '0' + d : 'a' + d - 10;
        }
        const char *p4 = " ===\n";
        while (*p4) {
            msg[i++] = *p4++;
        }
        (void)!write(qemu_log_fd, msg, i);
        /* the abort kind: bionic sends assert/fortify/stack-check messages to logcat
           only, never to stderr, so qemu.log would otherwise stay silent — a
           backtrace names the libc/glib frames (__fortify_fail, __assert2,
           __stack_chk_fail, ...) even though QEMU's own frames are offsets */
        if (backtrace && backtrace_symbols_fd) {
            void *frames[24];
            int nfr = backtrace(frames, 24);
            const char *bt = "\n=== backtrace ===\n";
            size_t btn = 0;
            while (bt[btn]) {
                btn++;
            }
            (void)!write(qemu_log_fd, bt, btn);
            if (nfr > 0) {
                backtrace_symbols_fd(frames, nfr, qemu_log_fd);
            }
        }
    }
    signal(sig, SIG_DFL);
    raise(sig);
    _exit(128 + sig);
}

/* ---- QEMU's stderr and stdout into logcat (one line per message) and a log file ---- */
static void *log_pump(void *arg)
{
    int fd = (int)(intptr_t)arg;
    char buf[1024];
    size_t len = 0;
    for (;;) {
        ssize_t n = read(fd, buf + len, sizeof(buf) - 1 - len);
        if (n <= 0) {
            return NULL;
        }
        len += n;
        char *start = buf, *nl;
        while ((nl = memchr(start, '\n', buf + len - start))) {
            *nl = 0;
            __android_log_write(ANDROID_LOG_INFO, TAG, start);
            start = nl + 1;
        }
        len -= start - buf;
        memmove(buf, start, len);
        if (len == sizeof(buf) - 1) {
            buf[len] = 0;
            __android_log_write(ANDROID_LOG_INFO, TAG, buf);
            len = 0;
        }
    }
}

static void log_redirect(void)
{
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = log_signal_handler;
    sa.sa_flags = SA_SIGINFO;
    sigaction(SIGILL, &sa, NULL);
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    /* stderr straight into the log file (synchronous kernel writes): a pump thread racing
       QEMU's exit(1) after a fast machine-init failure loses the contents — the fatal message
       sat in an undrained pipe when the process died (2026-12-22: log file missing/empty) */
    const char *path = getenv("QEMBIAN_QEMU_LOG");
    char fallback[512];
    if (!path) {
        const char *home = getenv("HOME");
        if (home && snprintf(fallback, sizeof(fallback), "%s/devices/nokian70/qemu.log", home) < (int)sizeof(fallback)) {
            path = fallback;
        }
    }
    if (path) {
        int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND, 0644);
        if (fd >= 0) {
            if (fd != 2) {
                dup2(fd, 2);
                close(fd);
            }
            qemu_log_fd = 2;
        }
    }
    int p[2];
    pthread_t t;
    if (pipe(p) == 0) {
        dup2(p[1], 1);
        close(p[1]);
        setvbuf(stdout, NULL, _IOLBF, 0);
        setvbuf(stderr, NULL, _IONBF, 0);
        pthread_create(&t, NULL, log_pump, (void *)(intptr_t)p[0]);
        pthread_detach(t);
    }
}

/* ---- the screen push: QEMU console 0 -> fb, waited on by the Kotlin screen thread ----
   A DisplayChangeListener registered after qemu_init (console 0 exists by then). Its
   dpy_refresh pumps the board's gfx_update every update_interval ms: under -display none
   QEMU runs no refresh timer of its own, so the panel used to repaint only when a QMP
   screendump forced it — the 150 ms poll cadence quantized the boot animation to ~7 fps
   and each dump stalled the main loop writing its PPM file (the freezes). Now every frame
   the guest draws is copied (dirty rect only, alpha forced opaque — the surface's is
   don't-care) and the screen thread is woken at once; an idle screen costs nothing. */
static pthread_mutex_t fb_lock = PTHREAD_MUTEX_INITIALIZER;
/* monotonic-clocked condvar (init once, thread-safe): awaitFrame's deadline is computed
   from CLOCK_MONOTONIC, so the two clocks must agree by construction */
static pthread_cond_t fb_cond;
static pthread_once_t fb_cond_once = PTHREAD_ONCE_INIT;

static void fb_cond_init(void)
{
    pthread_condattr_t attr;

    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&fb_cond, &attr);
    pthread_condattr_destroy(&attr);
}

static uint32_t *fb_pixels;
static int fb_w, fb_h;
static int64_t fb_version;

static void fb_ensure_size(int w, int h)    /* caller holds fb_lock */
{
    if (w <= 0 || h <= 0 || (fb_pixels && fb_w == w && fb_h == h)) {
        return;
    }
    free(fb_pixels);
    fb_pixels = g_new0(uint32_t, (size_t)w * h);
    fb_w = w;
    fb_h = h;
}

static void fb_copy_surface(DisplaySurface *surf, int x, int y, int w, int h)
{
    int sw = surface_width(surf), sh = surface_height(surf);
    int stride = surface_stride(surf);
    const uint8_t *src = surface_data(surf);
    int x1 = MIN(x + w, sw), y1 = MIN(y + h, sh);

    if (!src || x < 0 || y < 0 || x1 <= x || y1 <= y) {
        return;
    }
    pthread_once(&fb_cond_once, fb_cond_init);
    pthread_mutex_lock(&fb_lock);
    fb_ensure_size(sw, sh);
    for (int row = y; row < y1; row++) {
        const uint32_t *srow = (const uint32_t *)(src + (size_t)row * stride);
        uint32_t *drow = fb_pixels + (size_t)row * fb_w;
        for (int col = x; col < x1; col++) {
            drow[col] = srow[col] | 0xff000000u;
        }
    }
    fb_version++;
    pthread_cond_broadcast(&fb_cond);
    pthread_mutex_unlock(&fb_lock);
}

static void screen_dpy_refresh(DisplayChangeListener *dcl)
{
    qemu_console_hw_update(dcl->con);
}

static void screen_dpy_gfx_update(DisplayChangeListener *dcl,
                                  int x, int y, int w, int h)
{
    DisplaySurface *surf = qemu_console_surface(dcl->con);

    if (surf) {
        fb_copy_surface(surf, x, y, w, h);
    }
}

static void screen_dpy_gfx_switch(DisplayChangeListener *dcl,
                                  DisplaySurface *surf)
{
    (void)dcl;
    if (surf) {
        fb_copy_surface(surf, 0, 0, surface_width(surf), surface_height(surf));
    }
}

static const DisplayChangeListenerOps screen_ops = {
    .dpy_name = "qembian-android",
    .dpy_refresh = screen_dpy_refresh,
    .dpy_gfx_update = screen_dpy_gfx_update,
    .dpy_gfx_switch = screen_dpy_gfx_switch,
};

static DisplayChangeListener screen_dcl;

static void screen_register(void)
{
    QemuConsole *con = qemu_console_lookup_by_index(0);

    if (!con) {
        con = qemu_console_lookup_default();
    }
    if (!con) {
        fprintf(stderr, "qembian: no console for the screen push\n");
        return;
    }
    screen_dcl.update_interval = 16;    /* pump the panel's gfx_update at ~60 Hz */
    qemu_console_register_listener(con, &screen_dcl, &screen_ops);
    fprintf(stderr, "qembian: screen push on console %d (%dx%d)\n",
            qemu_console_get_index(con),
            qemu_console_get_width(con, 0), qemu_console_get_height(con, 0));
}

/* ---- the emulator thread: what QEMU's main() does (system/main.c, not linked into the library) */
__attribute__((weak)) int (*qemu_main)(void);   /* main.c's in the executable; ours in the library */
static int q_argc;
static char **q_argv;

static void *qemu_thread_main(void *unused)
{
    /* QEMU's threads (vCPU, main loop) inherit this: above Android's normal app threads, so the
       scheduler keeps the vCPU on a big core and does not preempt it for background work */
    setpriority(PRIO_PROCESS, 0, -10);
    qemu_init(q_argc, q_argv);
    screen_register();                  /* the machine (and console 0) exists now; BQL still held */
    bql_unlock();
    replay_mutex_unlock();
    replay_mutex_lock();                /* main.c's qemu_default_main */
    bql_lock();
    int status = qemu_main_loop();
    qemu_cleanup(status);
    bql_unlock();
    replay_mutex_unlock();
    exit(status);                       /* the app's process goes with it (Exit) */
    return NULL;
}

JNIEXPORT void JNICALL Java_org_qembian_phonen70_Native_start(JNIEnv *env, jclass cls, jobjectArray args)
{
    static bool started;
    if (started) {
        return;
    }
    started = true;
    log_redirect();
    q_argc = (*env)->GetArrayLength(env, args) + 1;
    q_argv = g_new0(char *, q_argc + 1);
    q_argv[0] = g_strdup("qemu-system-arm");
    for (int i = 1; i < q_argc; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, args, i - 1);
        const char *c = (*env)->GetStringUTFChars(env, s, NULL);
        q_argv[i] = g_strdup(c);
        (*env)->ReleaseStringUTFChars(env, s, c);
        (*env)->DeleteLocalRef(env, s);
    }
    pthread_attr_t a;
    pthread_t t;
    pthread_attr_init(&a);
    pthread_attr_setstacksize(&a, 8 << 20);    /* QEMU's main thread expects a desktop-sized stack */
    pthread_create(&t, &a, qemu_thread_main, NULL);
    pthread_detach(t);
}

/* ---- input: queued as bottom halves on QEMU's main loop */
typedef struct { int kind, a, b; } InEv;
enum { EV_KEY, EV_QUIT };

static void in_bh(void *opaque)
{
    InEv *e = opaque;
    switch (e->kind) {
    case EV_KEY:                        /* a = QKeyCode, b = down: as a Linux key code (this tree
                                           passes Linux key codes to the boards' key handlers, the
                                           N70's rm1 key handler converts back to a QKeyCode) */
        if ((guint)e->a < qemu_input_map_qcode_to_linux_len) {
            int code = qemu_input_map_qcode_to_linux[e->a];
            if (code > 0) {
                qemu_input_event_send_key_linux(NULL, code, e->b);
            }
        }
        break;
    case EV_QUIT:
        qemu_system_shutdown_request(SHUTDOWN_CAUSE_HOST_UI);
        break;
    }
    g_free(e);
}

static void in_post(int kind, int a, int b)
{
    InEv *e = g_new(InEv, 1);
    *e = (InEv){ kind, a, b };
    aio_bh_schedule_oneshot(qemu_get_aio_context(), in_bh, e);
}

/* qcode: a QKeyCode name ("f5", "kp_multiply", ...; the names nokia6630_keys.h (RM84_KEYS) uses) */
JNIEXPORT void JNICALL Java_org_qembian_phonen70_Native_key(JNIEnv *env, jclass cls, jstring qcode, jboolean down)
{
    const char *c = (*env)->GetStringUTFChars(env, qcode, NULL);
    int q = qapi_enum_parse(&QKeyCode_lookup, c, -1, NULL);
    (*env)->ReleaseStringUTFChars(env, qcode, c);
    if (q >= 0) {
        in_post(EV_KEY, q, down);
    }
}

JNIEXPORT void JNICALL Java_org_qembian_phonen70_Native_quit(JNIEnv *env, jclass cls)
{
    in_post(EV_QUIT, 0, 0);
}

/* ---- the screen feed (the Kotlin screen thread): wait for the next pushed frame,
   then copy its pixels (ARGB ints, row-major) into a reused array ---- */
JNIEXPORT jlong JNICALL Java_org_qembian_phonen70_Native_awaitFrame(JNIEnv *env, jclass cls,
                                                                    jlong seen, jint timeout_ms)
{
    int64_t version;

    pthread_once(&fb_cond_once, fb_cond_init);
    pthread_mutex_lock(&fb_lock);
    if (timeout_ms > 0) {
        struct timespec ts;

        clock_gettime(CLOCK_MONOTONIC, &ts);
        ts.tv_sec += timeout_ms / 1000;
        ts.tv_nsec += (timeout_ms % 1000) * 1000000L;
        if (ts.tv_nsec >= 1000000000L) {
            ts.tv_nsec -= 1000000000L;
            ts.tv_sec++;
        }
        while (fb_version == seen &&
               pthread_cond_timedwait(&fb_cond, &fb_lock, &ts) == 0) {
            /* spurious wakeup: still within the deadline, keep waiting */
        }
    } else {
        while (fb_version == seen) {
            pthread_cond_wait(&fb_cond, &fb_lock);
        }
    }
    version = fb_version;
    pthread_mutex_unlock(&fb_lock);
    return version;
}

JNIEXPORT jint JNICALL Java_org_qembian_phonen70_Native_frameSize(JNIEnv *env, jclass cls)
{
    jint size;

    pthread_mutex_lock(&fb_lock);
    size = fb_pixels ? (fb_w << 16) | fb_h : 0;
    pthread_mutex_unlock(&fb_lock);
    return size;
}

JNIEXPORT jint JNICALL Java_org_qembian_phonen70_Native_copyFrame(JNIEnv *env, jclass cls,
                                                                  jintArray pixels)
{
    jsize cap = (*env)->GetArrayLength(env, pixels);
    jint n = 0;

    pthread_mutex_lock(&fb_lock);
    if (fb_pixels && cap > 0) {
        n = MIN(cap, fb_w * fb_h);
        (*env)->SetIntArrayRegion(env, pixels, 0, n, (const jint *)fb_pixels);
    }
    pthread_mutex_unlock(&fb_lock);
    return n;
}
