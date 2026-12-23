# qembian N70 on Android

The Nokia N70 (RM-84, Series 60 2nd Edition FP3, Symbian 8.1a, EKA1) full screen on an
Android phone, portrait like the real thing: QEMU 11.1.3 with our EKA1 boards
(`src/qemu-ngage`, the `nokian70` machine — the 6630's OMAP1710 board with the N70's phone
description) runs inside the app (`libqemu-ngage.so`), the phone's 176x208 screen comes over
QMP screendump, and the N70's own keypad — softkeys, Call/End, Menu, the joystick, C and Edit,
the digit rows and the Camera key — is drawn under it; a USB/Bluetooth keyboard works too,
through the same key table (`nokia6630_keys.h` RM84_KEYS) the desktop window uses.

This is the EKA1 counterpart of the two EKA2 apps: `android-hosted/` runs the 808 natively (no
QEMU), and the abandoned `android/` proof of concept embedded the syborg QEMU board. The
android-9210 app embeds the same `src/qemu-ngage` tree the same way (static glib/pixman,
relinked as a shared library, JNI start on a thread); only the Kotlin UI, the bundle and the
keypad differ. The board, its NAND flash and the ROM extraction are the desktop ones:
[the N70 bring-up](../docs/devices/nokia-n70-rm84/bring-up.md),
[the EKA1 phones](../docs/eka1-ngage.md),
[`eka1/tools/ngage_phone.py`](../eka1/tools/ngage_phone.py) is the desktop window this mirrors.

The phone's firmware is not in this repository (it is Nokia's copyright, and the APK must stay
clean): the tutorial below is the whole path from a firmware download to a booted home screen
on the phone — get the firmware, make a bundle, import it, first start.

## Tutorial: firmware → bundle → phone

### 1. What you need

- The app installed on the phone (section "Build and install" below). Use the **debug** build
  (`assembleDebug`): the import step uses `adb run-as`, which only works on debuggable apps.
- A PC with this repository checked out, `python3`, and `adb` (the SDK's platform-tools; or set
  `ADB=/path/to/adb`). The phone on USB with USB debugging enabled.
- The Nokia N70 (RM-84) firmware **V 5.1003.3**: the core file `RM84_51003301.C0` and a
  variant file, `RM84_51003301.V05` (the one the desktop bring-up verified; other variants
  should work the same way [I]). The `.UDA` user-data file is not used. Verify any copy you
  get against these SHA-256 (from the desktop bring-up's inventory):
  - `RM84_51003301.C0`: `b74582bd8052906ae9d7b22a53b6b01a86b574fb11493da70a3099bc4776af4f`
  - `RM84_51003301.V05`: `e6893e9f19fd1a93e0b36136fa89d61c174233bb29328fe1f6cd15051337e190`

  (check with `sha256sum RM84_51003301.C0 RM84_51003301.V05`).

### 2. Get the firmware

The V 5.1003.3 set survives in community firmware archives — the owner's copy was
`Nokia_N70-1_RM-84_V14.0_SW_5.1003.3.0.1.zip` (SHA-256
`b56ef6c82bacc748d651638900c36087870da3225a3f8db425e9790ab06c1576`), holding the files under
`Firmware/RM-84/`. Take the two files from any source you trust, verify the SHA-256 above,
and never commit firmware files to git — they stay on your PC and your phone only.

**Shortcut — let GitHub Actions make the bundle (no PC).** The workflow
[`.github/workflows/android-n70-firmware.yml`](../.github/workflows/android-n70-firmware.yml)
does steps 2–3 on a runner: it downloads the v14.0 EURO data-package exe
(`RM-84_dp_v14.0_SW_5.1003.3.0.1_EURO.exe`, the same package content as the zip above)
from service-gsm.net's static Nokia/N70 (RM-84) directory (URL pinned in the workflow),
verifies the exe's SHA-256 (pinned there from the ngfxe product catalog) and both files'
SHA-256 against the pins above, extracts the `.C0`/`.V05` pair, runs `make_bundle.py`,
and uploads the result as the **`nokian70-bundle`** artifact — a zip holding the
`nokian70/` bundle folder. It runs weekly (Mondays, so a fresh bundle is always there;
artifacts are kept 30 days) and on demand: on GitHub, *Actions → Android N70 firmware
bundle → Run workflow* (tick the re-download box to bypass the cached package). To import
without a PC: download the artifact zip on the phone (GitHub sign-in needed), keep it as
the downloaded zip, and in the app tap **Import bundle zip…** on the no-bundle screen and
pick that zip — the app unwraps the zip-in-zip itself (the artifact download contains
`nokian70-bundle.zip`) and puts the bundle in its own storage, so no file-manager move
into `Android/data/` is needed. (Why this source: the workflow first used a Google Drive
mirror of the zip above, but Drive's anonymous-download quota ("Too many users have
viewed or downloaded this file recently") rejected most test runs for weeks; the static
GSM server has no such quota. No hash-pinnable copy of the V5.1003.3 set was found on the
Internet Archive — the `Nokia_BB5_firmwares` item locks its files, and the `N0000` shard
carries only the older 5.0737.3.0.1 core, whose ROM the board's patches are not tuned
for. The SHA-256 pins make a substituted mirror fail loudly.) Steps 3–5 below remain the
manual path and explain what the workflow does for you; once one run succeeds, the
verified package is cached and later runs don't re-download it.

### 3. Make the bundle

Point the bundle tool at the directory holding the `.C0` and `.V05` files:

```
python3 android-n70/tools/make_bundle.py <firmware dir>
# several .C0/.V* files in the dir? name them:
python3 android-n70/tools/make_bundle.py <firmware dir> --core RM84_51003301.C0 --variant RM84_51003301.V05
```

It runs the same extraction pipeline as the desktop prepare (bring-up.md "Prepare the images"):
`tools/fiasco.py` splits both files, `eka1/tools/xzip_core.py` inflates the compressed core
SOS*CORE into `ROM.bin` (and the plain ROFS behind it), and `eka1/tools/rm1_nand.py` builds the
pristine NAND image (ROFS + variant ROFx + SOS-USER at 0x2600000). It writes
`build/android-n70/bundles/nokian70/`:

| File | What |
|---|---|
| `rom/ROM.bin` | the inflated EKA1 core ROM (the board loads it from the `ppm=` directory), a few MB |
| `rom/nand.img` | the pristine 69,206,016-byte NAND image (mostly erased pages: the bundle zip compresses well) |
| `isi-replies-rm84.txt` | the modem reply table, passed as `isi=` |
| `qemu-args.txt` | the QEMU command line: `-M nokian70,ppm=@BUNDLE@/rom,isi=@BUNDLE@/isi-replies-rm84.txt,flash=@DATA@/n70.flash`, `-bios` ROM.bin, display none, QMP socket for the screendump, serial logs; `@BUNDLE@`/`@DATA@` are substituted by the app |
| `bundle.json` | id, name, 176x208 screen, NAND size |

The extraction validates the ROM header (EKA1 base `0x50000000` at +0x8C), so a wrong file
fails loudly here instead of on the phone: `no EKA1 ROM header` means a wrong or corrupt core
file (re-check the SHA-256). `no .C0 core file` / `several .C0 files` (and the `.V*` twins)
say what to fix (`--core` / `--variant`).

Optional: seed the phone's NAND from a desktop phone that already booted and has your
settings. The desktop window keeps it in `build/ngage/phones/<NAME>.flash` (after
`python3 eka1/tools/ngage_phone.py --model nokian70 --phone NAME`); add
`--flash-from build/ngage/phones/NAME.flash` to the command above. The size must be exactly
69,206,016 bytes or the tool stops you. The seed becomes the bundle's `flash.img` and is copied
to the phone's flash (`n70.flash`) once, on its first start; without a seed the board seeds
`n70.flash` from the pristine `rom/nand.img` itself and the phone formats C: on first boot.

### 4. Import the bundle into the app

With the debug APK installed and the phone on USB:

```
android-n70/tools/push_bundle.sh
```

It force-stops the app, `adb push`es the bundle to `/data/local/tmp`, and copies it with
`run-as` into the app's own `files/bundles/nokian70/` (a push straight into
`/sdcard/Android/data/…` is not reliably readable by the app, hence the detour; the app also
looks in the external files `bundles/` directory if you put it there yourself).

No-PC route: zip the `nokian70/` folder on the PC (or wherever you made it), get the zip onto
the phone any way you like, and in the app tap **Import bundle zip…** on the no-bundle screen
and pick that zip — the app extracts it into its own storage, so no file-manager move into
`Android/data/` is needed. Manual placement also works: put the `nokian70/` folder into
`Android/data/org.qembian.phonen70/files/bundles/` so that
`.../bundles/nokian70/qemu-args.txt` exists with `rom/` beside it (the app searches a few
nesting levels and both `files/` roots, lists where it looked on the no-bundle screen, and
Retry re-checks without a restart).

### 5. First start

Start "qembian N70", in portrait. If the app only shows the "No Nokia N70 bundle" text, the
bundle is not where it looked (`files/bundles/nokian70/qemu-args.txt` missing) — redo step 4
and check the phone is unlocked and `adb` sees it.

Otherwise QEMU starts with the bundle's arguments. The first boot is slow by design: the
phone shows the NOKIA logo for ~3.5 minutes on the desktop while C: is formatted (the Android
TCG boot may take longer; `adb logcat -s qembiann70` shows QEMU alive, and
`adb shell run-as org.qembian.phonen70 cat files/devices/nokian70/serial.log` is the phone's
serial log). Then the first-boot queries: "Select current city", Time and Date — the joystick
(center = Select) answers them, like on the real keypad. After that the Active Standby home
screen is up (clock, shortcut bar, Messag./Music softkeys), and the **Menu** key opens the
Menu grid. Later starts go straight there, from the kept `n70.flash` (the NAND). Factory-fresh
again: `adb shell run-as org.qembian.phonen70 rm -rf files/devices/nokian70` (next start
recreates it from the pristine NAND; re-push a bundle with a seed first if you want the seeded
NAND back).

Keys, briefly (the full story is `nokia6630_keys.h` RM84_KEYS): the drawn keypad is the phone's
own — Left/Right softkeys, **Menu** (top middle), Call/End, the joystick (▲▼◀▶ + Select),
**C** (clear/backspace) and **Edit** (pencil), digits with `*` and `#`, and the bottom row
**Camera** (F10: opens the viewfinder; F10 again takes the picture [V desktop run]) plus the
two unidentified side keys (Key BA / Key AA [I which physical keys]). A hardware keyboard's
digits, F1–F11, arrows/Enter and Esc go to the same matrix keys. Exit is the floating button,
top right; Android's back does nothing (End is a drawn key).

### 6. Updating

New firmware or a fresh bundle: redo steps 3–4. The bundle is replaced wholesale; the NAND is
kept (a new `--flash-from` seed only applies when `n70.flash` does not exist yet — delete it
with the factory-fresh command above to reseed). The APK itself updates independently
(`adb install -r` over the old one keeps the app's files).

### Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `no EKA1 ROM header` from make_bundle.py | wrong or corrupt core file, or a failed inflate — re-check the SHA-256 pins in step 1 |
| `no .C0 core file` / `several .C0 files …` (and the `.V*` twins) | name the files with `--core` / `--variant` |
| `is N bytes, not an N70 NAND` | the `--flash-from` file is not a kept N70 flash (must be 69,206,016 bytes); boot the desktop phone first so it creates a real one |
| app shows "No Nokia N70 bundle" | bundle not imported yet — use the screen's **Import bundle zip…** with the downloaded `nokian70-bundle` artifact zip (the reliable no-PC route), or imported by a release (non-debuggable) build where `run-as` fails — install `assembleDebug` and redo step 4; manual placement: `.../files/bundles/nokian70/qemu-args.txt` with `rom/` beside it (the screen lists the paths it searched, logcat `qembiann70` shows the found path) |
| app crashes right after importing / starting the phone | install the newest APK: the native library is 16 KB-page aligned for recent phones, and every import/start failure is reported on the no-bundle screen's "Last problem" text instead of crashing (a crash during QEMU start leaves a marker the next launch explains — bundle path, ROM path/size, NAND size, args); with a PC, `adb logcat -s qembiann70` has the stack traces |
| long NOKIA-logo screen on first start | normal: the first boot formats C: (minutes, longer under TCG); watch logcat, don't kill the app |
| city/time query doesn't advance | the joystick centre (**Select**) answers it; arrows move the selection |

## Build and install (PC, phone on USB with USB debugging)

```
android-n70/native/build.sh                  # QEMU + nokian70 board for arm64-v8a (NDK r28c)
(cd android-n70 && ./gradlew assembleDebug)  # the app
adb install -r android-n70/app/build/outputs/apk/debug/app-debug.apk
python3 android-n70/tools/make_bundle.py <firmware dir>   # tutorial step 3
android-n70/tools/push_bundle.sh                          # tutorial step 4
```

The native build needs the NDK (`ANDROID_NDK`, default the SDK Manager's r28.2 in
`~/Android/Sdk/ndk/28.2.13676358`), `meson` >= 1.5 (glib's requirement rules out older system
mesons), ninja and curl; it downloads the pinned glib/pixman (android-n70/native/sources.lock)
and the QEMU tarball the desktop build uses (the root sources.lock), then builds
`build/android-n70/jniLibs/arm64-v8a/libqemu-ngage.so`, which Gradle picks up.

## Layout

| Path | What |
|---|---|
| `native/build.sh` | glib, pixman (static), QEMU 11.1.3 + the ngage boards, relinked as `libqemu-ngage.so` (the same build as android-9210's, different output directory) |
| `native/ngage_android.c` | JNI: start QEMU on a thread, stderr to logcat, keys as main-loop bottom halves |
| `native/patches/`, `native/sources.lock`, `native/include/` | what the Android build adds on the desktop tree (the meson librt patch, the glib/pixman pins, the bionic compat header) |
| `app/` | Kotlin, one Activity (`MainActivity`), the drawn keypad (`KeyboardView`, `Keys.kt`), the QMP screendump client (`Qmp.kt`, `Ppm.kt`), the JNI bindings (`Native`) |
| `tools/make_bundle.py` | the N70 bundle (extracted `ROM.bin`, built `nand.img`, ISI replies, `qemu-args.txt`, optional `--flash-from` NAND seed) |
| `tools/push_bundle.sh` | the bundle into the app's storage |

## State

- Boot to the S60 home screen and the Menu grid is verified on the desktop board (see
  [the N70 bring-up](../docs/devices/nokia-n70-rm84/bring-up.md)); on Android the path is the
  same QEMU (same overlay, same patches) with the screen read back by QMP screendump polling
  every 150 ms instead of a direct blit — [the desktop window](../eka1/tools/ngage_phone.py)
  does the same, and the standby screen is mostly still. A native framebuffer handover can
  replace the polling later.
- The board's camera (test pattern [V desktop run]) is in the library and the app draws its
  key, but the viewfinder on Android is [I] unverified; a second boot from a kept NAND is also
  not yet checked on the desktop (the 6630's open stall), so kept-NAND boots on the phone may
  still hit it.
- No sound, network, SIM, DRM, secure environment or memory card — the desktop board's limits.
- arm64-v8a only (the library is built once, for arm64); minSdk 30.
- CI: [`.github/workflows/android-n70.yml`](../.github/workflows/android-n70.yml) (separate
  from `android.yml`, which stays android-hosted-only, and `android-9210.yml`) builds the
  native library and the release APK and runs the unit tests;
  `tests/androidn70_app_test.py` checks the app's wiring (manifest, bundle arguments, the
  board overlay in the native build, every drawn/hardware key against `nokia6630_keys.h`
  RM84_KEYS). [`.github/workflows/android-n70-firmware.yml`](../.github/workflows/android-n70-firmware.yml)
  prepares the firmware bundle artifact from the pinned service-gsm.net mirror (step 2 above).
