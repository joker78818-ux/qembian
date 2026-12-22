#!/usr/bin/env bash
# The Android native part (android-9210/README.md): QEMU 11.1.3 with our EKA1 boards
# (src/qemu-ngage, the nokia9210 board among them) as libqemu-ngage.so for arm64-v8a, with static
# glib and pixman and no FFmpeg (audio off on Android). Adapted from android/native/build.sh
# (the syborg proof of concept); the board overlay and patches are exactly the desktop build's
# (scripts/build-qemu-ngage.sh), so the library runs the same boards as the PC's qemu-system-arm.
#   android-9210/native/build.sh [deps|qemu|all]          (default all; each step skips what is done)
# Output: build/android-9210/jniLibs/arm64-v8a/libqemu-ngage.so (the Gradle project picks it up).
# Inputs: android-9210/native/sources.lock (downloads/android-9210/), the QEMU tarball pinned in
# the root sources.lock (downloads/, shared with the desktop build), the NDK (ANDROID_NDK,
# default the SDK Manager's r28c in ~/Android/Sdk).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"; cd "$ROOT"
STEP="${1:-all}"
NDK="${ANDROID_NDK:-$HOME/Android/Sdk/ndk/28.2.13676358}"
ABI=arm64-v8a; API=30
TRIPLE=aarch64-linux-android
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
[ -x "$TC/bin/$TRIPLE$API-clang" ] || { echo "no NDK at $NDK (set ANDROID_NDK) or no $TRIPLE$API"; exit 1; }
B="$ROOT/build/android-9210"; PREFIX="$B/prefix"; DL="$ROOT/downloads/android-9210"
MESON="${MESON:-$(command -v meson || true)}"
[ -n "$MESON" ] || { echo "no meson on PATH (pip install 'meson>=1.5,<1.9' or set MESON)"; exit 1; }
mkdir -p "$B" "$PREFIX" "$DL" "$B/logs"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig" PKG_CONFIG_PATH=""

fetch() {   # name: download and check against android-9210/native/sources.lock
    local line url sum
    line=$(grep "^$1 " android-9210/native/sources.lock); url=$(echo "$line" | awk '{print $2}'); sum=$(echo "$line" | awk '{print $3}')
    [ -f "$DL/$1" ] || curl -sfL -o "$DL/$1" "$url"
    echo "$sum  $DL/$1" | sha256sum -c --quiet - || { echo "checksum mismatch: $1"; exit 1; }
}

fetch_qemu() {   # the QEMU tarball the desktop build uses (root sources.lock), into downloads/
    local VER=11.1.3 line url sum
    mkdir -p "$ROOT/downloads"
    [ -f "$ROOT/downloads/qemu-$VER.tar.xz" ] && return 0
    line=$(grep "^file qemu-$VER.tar.xz " sources.lock); url=$(echo "$line" | awk '{print $3}'); sum=$(echo "$line" | awk '{print $4}')
    curl -sfL -o "$ROOT/downloads/qemu-$VER.tar.xz" "$url"
    echo "$sum  $ROOT/downloads/qemu-$VER.tar.xz" | sha256sum -c --quiet - || { echo "checksum mismatch: qemu-$VER.tar.xz"; exit 1; }
}

cross_file() {
    cat > "$B/cross-aarch64.ini" <<CROSS
[binaries]
c = '$TC/bin/$TRIPLE$API-clang'
cpp = '$TC/bin/$TRIPLE$API-clang++'
ar = '$TC/bin/llvm-ar'
strip = '$TC/bin/llvm-strip'
ranlib = '$TC/bin/llvm-ranlib'
nm = '$TC/bin/llvm-nm'
objcopy = '$TC/bin/llvm-objcopy'
pkg-config = 'pkg-config'
[built-in options]
c_args = ['-fPIC']
cpp_args = ['-fPIC']
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
CROSS
}

deps() {
    cross_file
    if [ ! -f "$PREFIX/lib/pkgconfig/glib-2.0.pc" ]; then
        fetch glib-2.86.5.tar.xz
        rm -rf "$B/glib-2.86.5"; tar -C "$B" -xJf "$DL/glib-2.86.5.tar.xz"
        "$MESON" setup "$B/glib-build" "$B/glib-2.86.5" --cross-file "$B/cross-aarch64.ini" --prefix "$PREFIX" \
            --libdir lib -Ddefault_library=static -Dtests=false -Dintrospection=disabled -Dnls=disabled \
            -Dlibmount=disabled -Dselinux=disabled -Dxattr=false -Dman-pages=disabled -Ddocumentation=false \
            -Dsysprof=disabled -Dlibelf=disabled --wrap-mode=default --force-fallback-for=libffi,pcre2 \
            > "$B/logs/glib-setup.log" 2>&1 || { tail -30 "$B/logs/glib-setup.log"; exit 1; }
        ninja -C "$B/glib-build" install > "$B/logs/glib-build.log" 2>&1 || { tail -30 "$B/logs/glib-build.log"; exit 1; }
    fi
    if [ ! -f "$PREFIX/lib/pkgconfig/pixman-1.pc" ]; then
        fetch pixman-0.46.4.tar.gz
        rm -rf "$B/pixman-0.46.4"; tar -C "$B" -xzf "$DL/pixman-0.46.4.tar.gz"
        "$MESON" setup "$B/pixman-build" "$B/pixman-0.46.4" --cross-file "$B/cross-aarch64.ini" --prefix "$PREFIX" \
            --libdir lib -Ddefault_library=static -Dtests=disabled -Ddemos=disabled -Dgtk=disabled -Dlibpng=disabled \
            > "$B/logs/pixman-setup.log" 2>&1 || { tail -30 "$B/logs/pixman-setup.log"; exit 1; }
        ninja -C "$B/pixman-build" install > "$B/logs/pixman-build.log" 2>&1 || { tail -30 "$B/logs/pixman-build.log"; exit 1; }
    fi
    echo "deps: glib, pixman in $PREFIX"
}

# a toolchain directory with the names QEMU's configure derives from --cross-prefix
toolchain() {
    local d="$B/tc"; mkdir -p "$d"
    # wrappers, not links: the NDK's clang scripts find clang next to themselves
    # (QEMU is built -march=armv8-a below: LSE atomics and FP16 are OPTIONAL v8.1/v8.2
    # extensions, absent on every Cortex-A53/A72-class phone — QEMU's atomics take a SIGILL
    # there on the first instruction, 2026-12-22; baseline LL/SC atomics work everywhere and
    # runtime probing (glibc ifuncs, TCG's HWCAP checks) still finds the fast paths)
    printf '#!/bin/sh\nexec "%s" --target=aarch64-linux-android%s "$@"\n' "$TC/bin/clang" "$API" > "$d/aarch64-linux-android-cc"
    printf '#!/bin/sh\nexec "%s" --target=aarch64-linux-android%s "$@"\n' "$TC/bin/clang++" "$API" > "$d/aarch64-linux-android-c++"
    chmod +x "$d/aarch64-linux-android-cc" "$d/aarch64-linux-android-c++"
    for t in ar nm ranlib strip objcopy readelf; do ln -sf "$TC/bin/llvm-$t" "$d/aarch64-linux-android-$t"; done
    printf '#!/bin/sh\nexec env PKG_CONFIG_LIBDIR="%s" PKG_CONFIG_PATH= pkg-config "$@"\n' "$PREFIX/lib/pkgconfig" > "$d/aarch64-linux-android-pkg-config"
    chmod +x "$d/aarch64-linux-android-pkg-config"
}

qemu() {
    local VER=11.1.3 SRC="$B/qemu-11.1.3" BLD="$B/qemu-build"
    toolchain
    fetch_qemu
    [ -d "$SRC" ] || tar -C "$B" -xJf "$ROOT/downloads/qemu-$VER.tar.xz"
    # every ngage patch once, also ones added after the tree was unpacked (as
    # scripts/build-qemu-ngage.sh); the applied list is the tree's record of what it is built from
    for p in patches/qemu-ngage/*.patch android-9210/native/patches/*.patch; do
        [ -e "$p" ] || continue
        grep -qxF "$(basename "$p")" "$SRC/.ngage-patches" 2>/dev/null && continue
        echo ">> patch $(basename "$p")"; patch -s -d "$SRC" -p1 --forward < "$p" || { echo "patch $p failed"; exit 1; }
        basename "$p" >> "$SRC/.ngage-patches"
    done
    # the same board overlay as the desktop build (scripts/build-qemu-ngage.sh), plus our JNI glue
    cp src/qemu-ngage/hw/arm/ngage*.[ch] src/qemu-ngage/hw/arm/semc_simcard.[ch] src/qemu-ngage/hw/arm/nokia9500*.[ch] src/qemu-ngage/hw/arm/nokia7710*.[ch] src/qemu-ngage/hw/arm/nokia6630*.[ch] src/qemu-ngage/hw/arm/p910i*.[ch] src/qemu-ngage/hw/arm/p800*.[ch] src/qemu-ngage/hw/arm/nokia9210*.[ch] src/qemu-ngage/hw/arm/nokiac6*.[ch] "$SRC/hw/arm/"
    cp android-9210/native/ngage_android.c "$SRC/hw/arm/"
    cp android-9210/native/aaudioaudio.c "$SRC/audio/"
    grep -q 'config NGAGE' "$SRC/hw/arm/Kconfig" || cat >> "$SRC/hw/arm/Kconfig" <<'K'

config NGAGE
    bool
    default y
    depends on TCG && ARM
    select PFLASH_CFI01
    select OMAP
K
    sed -i "/CONFIG_NGAGE/d" "$SRC/hw/arm/meson.build"
    local FILES; FILES=$( (cd src/qemu-ngage/hw/arm && ls ngage*.c semc_simcard.c nokia9500*.c nokia7710*.c nokia6630*.c p910i*.c p800*.c nokia9210*.c nokiac6*.c; echo ngage_android.c) | sed "s/.*/'&'/" | paste -sd, -)
    # no FFmpeg and no GL on Android: the boards' console is read back over QMP screendump
    sed -i "1a arm_common_ss.add(when: 'CONFIG_NGAGE', if_true: [files($FILES), declare_dependency(link_args: ['-landroid', '-llog', '-lc++_static', '-lc++abi'])])" "$SRC/hw/arm/meson.build"
    sed -i "s/'wavaudio.c',/'wavaudio.c', 'aaudioaudio.c',/" "$SRC/audio/meson.build"
    mkdir -p "$BLD"
    if [ ! -f "$BLD/build.ninja" ]; then
        (cd "$BLD" && PATH="$B/tc:$PATH" "$SRC/configure" --cross-prefix=aarch64-linux-android- \
            --cc=aarch64-linux-android-cc --cxx=aarch64-linux-android-c++ --host-cc=cc \
            "--extra-cflags=-fPIC -march=armv8-a -include $ROOT/android-9210/native/include/android_compat.h" \
            "--extra-cxxflags=-fPIC -march=armv8-a" --disable-pie --enable-lto --extra-ldflags=-laaudio \
            --target-list=arm-softmmu --disable-docs --disable-tools --disable-guest-agent --disable-werror \
            --disable-sdl --disable-gtk --disable-vnc --disable-spice --disable-curses --disable-opengl \
            --disable-kvm --disable-xen --disable-linux-aio --disable-linux-io-uring --disable-libusb \
            --disable-usb-redir --disable-curl --disable-libssh --disable-gnutls --disable-nettle --disable-gcrypt \
            --disable-libudev --disable-seccomp --disable-slirp --disable-vhost-user --disable-vhost-net \
            --disable-cap-ng --disable-attr --disable-numa --disable-pipewire --disable-alsa --disable-pa \
            --disable-oss --disable-jack --disable-sndio --disable-plugins --disable-selinux --disable-libdw \
            --disable-png --disable-zstd --disable-bzip2 --disable-lzo --disable-snappy --disable-fuse \
            --disable-libpmem --disable-rbd --disable-libiscsi --disable-libnfs --disable-vde \
            --disable-netmap --disable-l2tpv3 --disable-tpm --disable-u2f --disable-smartcard --disable-virtfs \
            --disable-qcow1 --disable-vdi --disable-vvfat --disable-dmg --disable-parallels --disable-bochs \
            --disable-cloop --disable-qed --disable-vpc --disable-vhdx --enable-fdt=internal \
            > "$B/logs/qemu-configure.log" 2>&1) || { tail -30 "$B/logs/qemu-configure.log"; exit 1; }
    fi
    (cd "$BLD" && PATH="$B/tc:$PATH" ninja qemu-system-arm > "$B/logs/qemu-build.log" 2>&1) ||
        { grep -E 'error|FAILED' "$B/logs/qemu-build.log" | head -20; exit 1; }
    # the same link as the executable, as a shared library without system/main.c (ngage_android.c
    # starts it), so the app can load it
    # -z max-page-size=16384: recent phones run 16 KB pages and dlopen rejects a 4 KB-aligned
    # LOAD on them — the app then dies at the first Native.start, right after a bundle import
    # (2026-12-22 "after import crashes")
    # (ninja keeps the response file of the link with -d keeprsp)
    rm -f "$BLD/qemu-system-arm"
    (cd "$BLD" && PATH="$B/tc:$PATH" ninja -d keeprsp qemu-system-arm > /dev/null)
    local CMD; CMD=$(cd "$BLD" && ninja -t commands qemu-system-arm | tail -1)
    sed -e 's#qemu-system-arm.p/system_main.c.o##g' -e 's#\(^\| \)-pie\( \|\$\)# #g' \
        -e 's#-o qemu-system-arm\( \|\$\)#-shared -Wl,-soname,libqemu-ngage.so -Wl,-z,max-page-size=16384 -o libqemu-ngage.so #' \
        "$BLD/qemu-system-arm.rsp" > "$BLD/libqemu-ngage.rsp"
    CMD=$(echo "$CMD" | sed -e 's#@qemu-system-arm.rsp#@libqemu-ngage.rsp#')
    (cd "$BLD" && PATH="$B/tc:$PATH" eval "$CMD") > "$B/logs/qemu-link.log" 2>&1 || { tail -20 "$B/logs/qemu-link.log"; exit 1; }
    mkdir -p "$B/jniLibs/arm64-v8a"
    "$TC/bin/llvm-strip" -o "$B/jniLibs/arm64-v8a/libqemu-ngage.so" "$BLD/libqemu-ngage.so"
    ls -l "$B/jniLibs/arm64-v8a/libqemu-ngage.so"
}

case "$STEP" in
deps) deps ;;
qemu) qemu ;;
all) deps; qemu ;;
*) echo "usage: $0 [deps|qemu|all]"; exit 1 ;;
esac
