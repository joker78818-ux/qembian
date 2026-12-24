# qembian 9210 on Android

The Nokia 9210 Communicator (RAE-3, Series 80 1st edition, Symbian 6.0, EKA1) full screen on an
Android phone, landscape like the real thing when open: QEMU 11.1.3 with our EKA1 boards
(`src/qemu-ngage`, the `nokia9210` board) runs inside the app (`libqemu-ngage.so`), the phone's
640x200 screen is pushed to it frame by frame by a display listener in the native wrapper,
and the 9210's own keyboard — the inner QWERTY, the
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

The phone's firmware is not in this repository (it is Nokia's copyright, and the APK must stay
clean): the tutorial below is the whole path from a firmware download to a booted Desk on the
phone — get the firmware, make a bundle, import it, first start.

## Tutorial: firmware → bundle → phone

### 1. What you need

- The app installed on the phone (section "Build and install" below). Use the **debug** build
  (`assembleDebug`): the import step uses `adb run-as`, which only works on debuggable apps.
- A PC with this repository checked out, `python3`, and `adb` (the SDK's platform-tools; or set
  `ADB=/path/to/adb`). The phone on USB with USB debugging enabled.
- The Nokia 9210 (RAE-3) firmware: the **main MCU file**, a `.130` Phoenix file
  (`RAE33004.130` in the V4.13 set). That one file is all the emulator needs — the language files
  (`RAE33004.13x`) are not used (the core ROM carries the English area, see
  [`eka1/tools/rae3_extract.py`](../eka1/tools/rae3_extract.py)). It is **not** the 9210i (RAE-5)
  set: those are `.000` files and a different container this app does not import.

### 2. Get the firmware

Nokia's own firmware servers (NaviFirm and friends) were shut down years ago; the sets survive
in community archives. A known-good copy is the Internet Archive item
[Nokia firmware - Other](https://archive.org/details/Nokia_firmware_other): download
**`9210 RAE-3.zip`** from it (257,766,780 bytes; SHA-1
`bcbec8fbf875d0755d28d420a9fa91854b6e7bc6` — check with `sha1sum "9210 RAE-3.zip"` before
unpacking). Inside the zip, in the `9210 RAE-3/` folder, is the V4.14 package
`RAE-3_9210_414.exe`. It is a self-extracting Phoenix package: unpack it without running it
(7-Zip opens these: `7z x RAE-3_9210_414.exe`) and take out the `.130` main file. If you already
have loose `.130` files (your own dump, another archive), skip straight to step 3. Avoid
"firmware download" sites that gate files behind accounts and timers when an archive copy
exists, and never commit firmware files to git — they stay on your PC and your phone only.

**Shortcut — let GitHub Actions make the bundle (no PC).** The workflow
[`.github/workflows/android-9210-firmware.yml`](../.github/workflows/android-9210-firmware.yml)
does steps 2–3 on a runner: it downloads the same `9210 RAE-3.zip` (SHA-1 verified against the
pin in the workflow), unpacks the `.130` main file, runs `make_bundle.py`, and uploads the
result as the **`nokia9210-bundle`** artifact — a zip holding the `nokia9210/` bundle folder.
It runs weekly (Mondays, so a fresh bundle is always there; artifacts are kept 30 days) and on
demand: on GitHub, *Actions → Android 9210 firmware bundle → Run workflow* (tick the
re-download box to bypass the cached zip). No firmware is committed to the repo; the workflow
fetches it at run time. To import without a PC: download the artifact zip on the phone (GitHub
sign-in needed), keep it as the downloaded zip, and in the app tap **Import bundle zip…** on
the no-bundle screen and pick that zip — the app unwraps the zip-in-zip itself (the artifact
download contains `nokia9210-bundle.zip`) and puts the bundle in its own storage, so no
file-manager move into `Android/data/` is needed. Manual placement also works: extract both
zips and put the `nokia9210/` folder into
`Android/data/org.qembian.phone9210/files/bundles/` so that
`.../bundles/nokia9210/qemu-args.txt` exists with `rom/ROM.bin` beside it
(the app searches a few nesting levels and both `files/` roots, lists where it looked on the
no-bundle screen, and Retry re-checks without a restart). Some file managers cannot write to
`Android/data/`; then take the step-4 route instead (download the artifact anywhere, unzip it
into `build/android-9210/bundles/`, and `push_bundle.sh` puts it on the phone). Steps 3–5 below
remain the manual path and explain what the workflow does for you.

### 3. Make the bundle

Point the bundle tool at the directory holding the `.130` file:

```
python3 android-9210/tools/make_bundle.py <firmware dir>
# several .130 files in the dir? name the main one:
python3 android-9210/tools/make_bundle.py <firmware dir> --main RAE33004.130
```

It extracts the core ROM the same way the desktop bring-up does
(`python3 -I eka1/tools/rae3_extract.py RAE33004.130 eka1/rae3/core/ROM.bin`), and writes
`build/android-9210/bundles/nokia9210/`:

| File | What |
|---|---|
| `rom/ROM.bin` | the extracted EKA1 core ROM (the board loads it from the `ppm=` directory), a few MB |
| `qemu-args.txt` | the QEMU command line: `-M nokia9210,ppm=@BUNDLE@/rom,flash=@DATA@/9210.flash`, display none, QMP socket, serial logs; `@BUNDLE@`/`@DATA@` are substituted by the app |
| `bundle.json` | id, name, 640x200 screen, DataFlash size |

The extraction validates the ROM header (EKA1 base `0x50000000` at +0x8C, size at +0x90), so a
wrong file fails loudly here instead of on the phone: `no EKA1 ROM header` means you picked a
language file, a 9210i (RAE-5) file, or a corrupt download (re-check the SHA-1 from step 2).
`no .130 flash file` / `several .130 files` say what to fix (`--main`).

Optional: seed the phone's C: from a desktop phone that already booted and has your settings.
The desktop window keeps it in `build/ngage/phones/<NAME>.flash` (after
`python3 eka1/tools/ngage_phone.py --model nokia9210 --phone NAME`); add
`--flash-from build/ngage/phones/NAME.flash` to the command above. The size must be exactly
4,325,376 bytes (8192 DataFlash pages × 528) or the tool stops you. The seed becomes the bundle's
`flash.img` and is copied to the phone's DataFlash once, on its first start; without a seed the
board creates the image blank and the phone formats it.

### 4. Import the bundle into the app

With the debug APK installed and the phone on USB:

```
android-9210/tools/push_bundle.sh
```

It force-stops the app, `adb push`es the bundle to `/data/local/tmp`, and copies it with
`run-as` into the app's own `files/bundles/nokia9210/` (a push straight into
`/sdcard/Android/data/…` is not reliably readable by the app, hence the detour; the app also
looks in the external files `bundles/` directory if you put it there yourself). The phone's
drives are untouched: they live in `files/devices/nokia9210/` and survive bundle updates.

### 5. First start

Start "qembian 9210", in landscape. If the app only shows the "No Nokia 9210 bundle" text, the
bundle is not where it looked (`files/bundles/nokia9210/qemu-args.txt` missing) — redo step 4
and check the phone is unlocked and `adb` sees it.

Otherwise QEMU starts with the bundle's arguments. The first boot is slow by design: the DataFlash
driver scans all 8192 pages and writes its reserve table, so allow a couple of minutes of black
screen (the desktop boot shows the same; `adb logcat -s qembian9210` shows QEMU alive, and
`adb shell run-as org.qembian.phone9210 cat files/devices/nokia9210/serial.log` is the phone's
serial log). Then the first-boot wizard: Home city, Time and date, My contact card — the drawn
**OK** button (F1) advances, like on the real keyboard. After that the Series 80 Desk is up:
each later start goes straight there, from the kept `9210.flash` (C:). Factory-fresh again:
`adb shell run-as org.qembian.phone9210 rm -rf files/devices/nokia9210` (next start recreates it;
re-push a bundle with a seed first if you want the seeded C: back).

Keys, briefly (the full story is `nokia9210_keys.h`): the strip under the screen is the command
buttons (OK = F1, Cmd 2–4, Menu, Esc, Help, Enter) and the application keys (Desk, Telephone,
Messaging, Internet, Contacts, Calendar, Office, Extras); below it the QWERTY, with Shift/Ctrl/Alt
latching until the next key and Caps Lock as a tap-to-toggle. A hardware keyboard's letters,
arrows and F1–F12 go to the same cells. Exit is the floating button, top right; Android's back
does nothing (Esc is a drawn key).

### 6. Updating

New firmware or a fresh bundle: redo steps 3–4. The bundle is replaced wholesale; the DataFlash
is kept (a new `--flash-from` seed only applies when `9210.flash` does not exist yet — delete it
with the factory-fresh command above to reseed). The APK itself updates independently
(`adb install -r` over the old one keeps the app's files).

### Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `no EKA1 ROM header` from make_bundle.py | wrong file: a language `.13x`, a 9210i RAE-5 `.000`, or a corrupt download — re-check the SHA-1 (step 2), pick the `.130` main file |
| `several .130 files …` | name the main file with `--main` (step 3) |
| `is N bytes, not a 9210 DataFlash` | the `--flash-from` file is not a kept 9210 C: (must be 4,325,376 bytes); boot the desktop phone first so it creates a real one |
| app shows "No Nokia 9210 bundle" | bundle not imported yet — use the screen's **Import bundle zip…** with the downloaded artifact zip (the reliable no-PC route), or imported by a release (non-debuggable) build where `run-as` fails — install `assembleDebug` and redo step 4; manual placement: `.../files/bundles/nokia9210/qemu-args.txt` with `rom/ROM.bin` beside it (the screen lists the paths it searched, logcat `qembian9210` shows the found path) |
| app crashes right after importing / starting the phone | install the newest APK: the native library is now 16 KB-page aligned for recent phones, and every import/start failure is reported on the no-bundle screen's "Last problem" text instead of crashing (a crash during QEMU start leaves a marker the next launch explains — bundle path, ROM path/size, args); with a PC, `adb logcat -s qembian9210` has the stack traces |
| long black screen on first start | normal: the DataFlash scan/format (minutes); watch logcat, don't kill the app |
| wizard doesn't advance | OK is the drawn **OK** button (F1, top-left of the strip); a hardware keyboard's F1 works too |

## Build and install (PC, phone on USB with USB debugging)

```
android-9210/native/build.sh                  # QEMU + nokia9210 board for arm64-v8a (NDK r28c)
(cd android-9210 && ./gradlew assembleDebug)  # the app
adb install -r android-9210/app/build/outputs/apk/debug/app-debug.apk
python3 android-9210/tools/make_bundle.py <firmware dir>   # tutorial step 3
android-9210/tools/push_bundle.sh                          # tutorial step 4
```

The native build needs the NDK (`ANDROID_NDK`, default the SDK Manager's r28.2 in
`~/Android/Sdk/ndk/28.2.13676358`), `meson` >= 1.5 (glib's requirement rules out older system
mesons), ninja and curl; it downloads the pinned glib/pixman (android-9210/native/sources.lock)
and the QEMU tarball the desktop build uses (the root sources.lock), then builds
`build/android-9210/jniLibs/arm64-v8a/libqemu-ngage.so`, which Gradle picks up.

## Layout

| Path | What |
|---|---|
| `native/build.sh` | glib, pixman (static), QEMU 11.1.3 + the ngage boards, relinked as `libqemu-ngage.so` |
| `native/ngage_android.c` | JNI: start QEMU on a thread, stderr to logcat, keys as main-loop bottom halves |
| `native/patches/`, `native/sources.lock`, `native/include/` | what the Android build adds on the desktop tree (the meson librt patch, the glib/pixman pins, the bionic compat header) |
| `app/` | Kotlin, one Activity (`MainActivity`), the drawn keyboards (`KeyboardView`, `Keys.kt`), the JNI bindings (`Native`, incl. the pushed-frame screen feed); `Qmp.kt`/`Ppm.kt` (the old screendump path) remain as utilities |
| `tools/make_bundle.py` | the 9210 bundle (extracted `ROM.bin`, `qemu-args.txt`, optional `--flash-from` C: seed) |
| `tools/push_bundle.sh` | the bundle into the app's storage |

## State

- Boot to the Series 80 Desk tested on the desktop board; on Android the path is the same QEMU
  (same overlay, same patches) with the screen pushed frame by frame from a QEMU display
  listener in the native wrapper (`ngage_android.c`), so animations play at the guest's own
  pace ([the desktop window](../eka1/tools/ngage_phone.py) still polls QMP screendumps).
- The board's IrDA (the SIR UART) and the `-M nokia9210i` (RAE-5) machine exist on the desktop and
  are built into the library, but the app wires neither yet (the bundle is the 9210's ROM).
- arm64-v8a only (the library is built once, for arm64); minSdk 30.
- CI: [`.github/workflows/android-9210.yml`](../.github/workflows/android-9210.yml) (separate from
  `android.yml`, which stays android-hosted-only) builds the native library and the release APK
  and runs the unit tests; `tests/android9210_app_test.py` checks the app's wiring (manifest,
  bundle arguments, the board overlay in the native build, every drawn/hardware key against
  `nokia9210_keys.h`).
