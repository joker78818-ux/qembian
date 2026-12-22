/*
 * qembian 9210 on Android (android-9210/README.md): the JNI side of libqemu-ngage.so, compiled into
 * QEMU only by android-9210/native/build.sh (the pattern is android/native/syborg_android.c's).
 * QEMU runs on its own thread in the app's process; the Kotlin activity
 * (android-9210/app, class org.qembian.phone9210.Native) starts it with the bundle's arguments and
 * forwards keys. The screen comes from QMP screendump (the Kotlin side polls it, like the desktop
 * window), so there is no window to hand over here. Everything that touches QEMU state runs on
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
#include "qom/object.h"
#include "qapi/util.h"
#include "qapi/qapi-types-ui.h"
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <sys/resource.h>
#include <signal.h>
#include <unistd.h>

#define TAG "qembian9210"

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

static FILE *qemu_logf;   /* the tee'd QEMU log, for the signal marker below */

/* last words before a native death: appended straight to the log fd (write() is
   async-signal-safe), so the tail distinguishes "QEMU printed a fatal error and exited"
   from a silent signal death — and from a SIGKILL (OOM), which leaves no marker at all */
static void log_signal_handler(int sig)
{
    if (qemu_logf) {
        char msg[64];
        const char *prefix = "\n=== qemu died from signal ";
        size_t i = 0;
        while (prefix[i]) {
            msg[i] = prefix[i];
            i++;
        }
        if (sig >= 10) {
            msg[i++] = '0' + sig / 10;
        }
        msg[i++] = '0' + sig % 10;
        msg[i++] = ' ';
        msg[i++] = '=';
        msg[i++] = '=';
        msg[i++] = '=';
        msg[i++] = '\n';
        (void)!write(fileno(qemu_logf), msg, i);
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
    /* Also tee to devices/nokia9210/qemu.log under $HOME (the Java side sets HOME=filesDir and
       shows this file's tail on its error screen): logcat alone cannot be read without a PC,
       and QEMU's dying words — the fatal message before an abort — are exactly what we need
       when the emulator dies during start (2026-12-22 "again crashes"). */
    FILE *logf = NULL;
    const char *home = getenv("HOME");
    if (home) {
        char path[512];
        if (snprintf(path, sizeof(path), "%s/devices/nokia9210/qemu.log", home) < (int)sizeof(path)) {
            logf = fopen(path, "w");
            qemu_logf = logf;
        }
    }
    for (;;) {
        ssize_t n = read(fd, buf + len, sizeof(buf) - 1 - len);
        if (n <= 0) {
            break;
        }
        len += n;
        char *start = buf, *nl;
        while ((nl = memchr(start, '\n', buf + len - start))) {
            *nl = 0;
            __android_log_write(ANDROID_LOG_INFO, TAG, start);
            if (logf) {
                fputs(start, logf);
                fputc('\n', logf);
                fflush(logf);
            }
            start = nl + 1;
        }
        len -= start - buf;
        memmove(buf, start, len);
        if (len == sizeof(buf) - 1) {
            buf[len] = 0;
            __android_log_write(ANDROID_LOG_INFO, TAG, buf);
            if (logf) {
                fputs(buf, logf);
                fflush(logf);
            }
            len = 0;
        }
    }
    if (logf) {
        fclose(logf);
    }
    return NULL;
}

static void log_redirect(void)
{
    signal(SIGSEGV, log_signal_handler);
    signal(SIGABRT, log_signal_handler);
    signal(SIGBUS, log_signal_handler);
    signal(SIGILL, log_signal_handler);
    int p[2];
    pthread_t t;
    if (pipe(p) == 0) {
        dup2(p[1], 1);
        dup2(p[1], 2);
        close(p[1]);
        setvbuf(stdout, NULL, _IOLBF, 0);
        setvbuf(stderr, NULL, _IONBF, 0);
        pthread_create(&t, NULL, log_pump, (void *)(intptr_t)p[0]);
        pthread_detach(t);
    }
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

JNIEXPORT void JNICALL Java_org_qembian_phone9210_Native_start(JNIEnv *env, jclass cls, jobjectArray args)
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
                                           9210's rae3_key_event converts back to a QKeyCode) */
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

/* qcode: a QKeyCode name ("f5", "q", ...; the names nokia9210_keys.h uses) */
JNIEXPORT void JNICALL Java_org_qembian_phone9210_Native_key(JNIEnv *env, jclass cls, jstring qcode, jboolean down)
{
    const char *c = (*env)->GetStringUTFChars(env, qcode, NULL);
    int q = qapi_enum_parse(&QKeyCode_lookup, c, -1, NULL);
    (*env)->ReleaseStringUTFChars(env, qcode, c);
    if (q >= 0) {
        in_post(EV_KEY, q, down);
    }
}

JNIEXPORT void JNICALL Java_org_qembian_phone9210_Native_quit(JNIEnv *env, jclass cls)
{
    in_post(EV_QUIT, 0, 0);
}
