package org.qembian.phone9210

/** libqemu-ngage.so (android-9210/native/ngage_android.c): QEMU 11.1.3 with our EKA1 boards
 *  (src/qemu-ngage), running in this process. */
object Native {
    init {
        System.loadLibrary("qemu-ngage")
    }

    /** Starts QEMU on its own thread with these arguments (argv[1..]); once per process. */
    @JvmStatic external fun start(args: Array<String>)

    /** A key by its QEMU key code name ("f5", "q", ...; the names nokia9210_keys.h uses), down or up. */
    @JvmStatic external fun key(qcode: String, down: Boolean)

    /** Switches the phone off: QEMU shuts down and the process ends. */
    @JvmStatic external fun quit()
}
