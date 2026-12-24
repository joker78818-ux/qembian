package org.qembian.phonen70

/** libqemu-ngage.so (android-n70/native/ngage_android.c): QEMU 11.1.3 with our EKA1 boards
 *  (src/qemu-ngage), running in this process. */
object Native {
    init {
        System.loadLibrary("qemu-ngage")
    }

    /** Starts QEMU on its own thread with these arguments (argv[1..]); once per process. */
    @JvmStatic external fun start(args: Array<String>)

    /** A key by its QEMU key code name ("f5", "kp_multiply", ...; the names nokia6630_keys.h (RM84_KEYS) uses), down or up. */
    @JvmStatic external fun key(qcode: String, down: Boolean)

    /** Switches the phone off: QEMU shuts down and the process ends. */
    @JvmStatic external fun quit()

    /** Waits until the phone's screen has a newer frame than [seenVersion] (or [timeoutMs]
     *  passes; 0 waits forever) and returns the current frame version. The native side pushes
     *  each frame the guest draws (ngage_android.c's DisplayChangeListener), so the boot
     *  animation plays at the guest's own pace instead of a poll's. */
    @JvmStatic external fun awaitFrame(seenVersion: Long, timeoutMs: Int): Long

    /** The current frame's size packed as (width shl 16) or height; 0 before the first frame. */
    @JvmStatic external fun frameSize(): Int

    /** Copies the current frame's pixels (ARGB ints, row-major) into [pixels]; returns how
     *  many were copied (0 before the first frame). */
    @JvmStatic external fun copyFrame(pixels: IntArray): Int
}
