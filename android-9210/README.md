# qembian 9210 on Android

The Nokia 9210 Communicator (RAE-3, Series 80 1st edition, Symbian 6.0, EKA1) full screen on an
Android phone, landscape like the real thing when open: QEMU 11.1.3 with our EKA1 boards
(`src/qemu-ngage`, the `nokia9210` board) runs inside the app (`libqemu-ngage.so`), the phone's
640x200 screen comes over QMP screendump, and the 9210's own keyboard — the inner QWERTY, the
command buttons beside the screen and the application keys — is drawn under it; a USB/Bluetooth
keyboard works too, through the same key table (`nokia9210_keys.h`) the desktop window uses.

This is the EKA1 counterpart of the two EKA2 apps: `android-hosted/` runs the 808 natively (no
QEMU), and the abandoned `android/` proof of concept embedded the syborg QEMU board. The 9210 has
no hosted build and is not a syborg phone, so this app embeds the qemu-ngage tree instead, built
the same way the syborg one was (static glib/pixman, relinked as a shared library, JNI start on a
thread). The board, its DataFlash C: and the ROM extraction are the desktop ones:
[the 9210 bring-up](../docs/devices/nokia-9210-rae3/bring-up.md),
[the EKA1 phones](../docs/eka1-ngage.md),
[`eka1/tools/ngage_phone.py`](../eka1/tools/ngage_phone.py) is the desktop window this mirrors.

## Build and install (PC, phone on USB with USB debugging)

```
android-9210/native/build.sh                  # QEMU + nokia9210 board for arm64-v8a (NDK r28c)
(cd android-9210 && ./gradlew assembleDebug)  # the app
adb install -r android-9210/app/build/outputs/apk/debug/app-debug.apk
python3 android-9210/tools/make_bundle.py <firmware dir>   # the 9210's ROM (RAE33004.130) + args
android-9210/tools/push_bundle.sh                          # into the app's own storage
```

The native build needs the NDK (`ANDROID_NDK`, default the SDK Manager's r28.2 in
`~/Android/Sdk/ndk/28.2.13676358`), `meson` >= 1.5 (glib's requirement rules out older system
mesons), ninja and curl; it downloads the pinned glib/pixman (android-9210/native/sources.lock)
and the QEMU tarball the desktop build uses (the root sources.lock), then builds
`build/android-9210/jniLibs/arm64-v8a/libqemu-ngage.so`, which Gradle picks up.

Then start "qembian 9210" on the phone, unlocked and in front, in landscape. The first start
formats the DataFlash and runs the first-boot wizard (Home city, Time and date, My contact card;
F1/OK advances) — on the desktop that scan takes about a minute and a half, budget the same
again here. After that the C: is kept in `files/devices/nokia9210/9210.flash` and boots straight
to the Desk. For a factory-fresh phone:
`adb shell run-as org.qembian.phone9210 rm -rf files/devices/nokia9210` (the next start recreates
it). `adb logcat -s qembian9210` shows QEMU's output; the phone's serial log is
`adb shell run-as org.qembian.phone9210 cat files/devices/nokia9210/serial.log`.

Keys: the drawn button strip is the command buttons (OK = F1, Menu = F9, Help = F10, Esc, Enter)
and the application keys (Desk, Telephone, Messaging, Internet, Contacts, Calendar, Office,
Extras). Under it the QWERTY: Shift, Ctrl and Alt latch until the next key (tap again to let go
early), Caps Lock is a tap-to-toggle pulse. A hardware keyboard's letters, digits, arrows and
F1–F12 go to the same matrix cells. Exit is the floating button at the top right (Android's back
does nothing: Esc is a drawn key).

## Layout

| Path | What |
|---|---|
| `native/build.sh` | glib, pixman (static), QEMU 11.1.3 + the ngage boards, relinked as `libqemu-ngage.so` |
| `native/ngage_android.c` | JNI: start QEMU on a thread, stderr to logcat, keys as main-loop bottom halves |
| `native/patches/`, `native/sources.lock`, `native/include/` | what the Android build adds on the desktop tree (the meson librt patch, the glib/pixman pins, the bionic compat header) |
| `app/` | Kotlin, one Activity (`MainActivity`), the drawn keyboards (`KeyboardView`, `Keys.kt`), the QMP screendump client (`Qmp.kt`, `Ppm.kt`), the JNI bindings (`Native`) |
| `tools/make_bundle.py` | the 9210 bundle (extracted `ROM.bin`, `qemu-args.txt`, optional `--flash-from` C: seed) |
| `tools/push_bundle.sh` | the bundle into the app's storage |

## State

- Boot to the Series 80 Desk tested on the desktop board; on Android the path is the same QEMU
  (same overlay, same patches) with the screen read back by QMP screendump polling every 150 ms
  instead of a direct blit — [the desktop window](../eka1/tools/ngage_phone.py) does the same, and
  the Desk is mostly still. A native framebuffer handover can replace the polling later.
- The board's IrDA (the SIR UART) and the `-M nokia9210i` (RAE-5) machine exist on the desktop and
  are built into the library, but the app wires neither yet (the bundle is the 9210's ROM).
- arm64-v8a only (the library is built once, for arm64); minSdk 30.
- CI: [`.github/workflows/android-9210.yml`](../.github/workflows/android-9210.yml) (separate from
  `android.yml`, which stays android-hosted-only) builds the native library and the release APK
  and runs the unit tests; `tests/android9210_app_test.py` checks the app's wiring (manifest,
  bundle arguments, the board overlay in the native build, every drawn/hardware key against
  `nokia9210_keys.h`).
