#!/usr/bin/env bash
# Puts the Nokia 9210 bundle (android-9210/tools/make_bundle.py) into the app's own storage on the
# phone over USB.
#   android-9210/tools/push_bundle.sh       (the app must be installed; adb from the SDK)
# adb pushes to /data/local/tmp, then run-as copies it into the app's files/bundles/nokia9210/
# (files the app owns; a push straight into Android/data is not readable by the app on One UI).
# The phone's DataFlash lives in files/devices/nokia9210/ and is left alone: it survives bundle
# updates (a --flash-from seed is copied on the first start only, see MainActivity).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PKG=org.qembian.phone9210
ADB="${ADB:-$(command -v adb || echo "$HOME/Android/Sdk/platform-tools/adb")}"
SRC="$ROOT/build/android-9210/bundles/nokia9210"
[ -f "$SRC/qemu-args.txt" ] || { echo "no bundle: python3 android-9210/tools/make_bundle.py <firmware dir>"; exit 1; }
"$ADB" shell am force-stop "$PKG"
"$ADB" shell "rm -rf /data/local/tmp/qembian9210-bundle && mkdir -p /data/local/tmp/qembian9210-bundle"
"$ADB" push "$SRC" /data/local/tmp/qembian9210-bundle/
"$ADB" shell "run-as $PKG sh -c 'mkdir -p files/bundles && rm -rf files/bundles/nokia9210 && cp -r /data/local/tmp/qembian9210-bundle/nokia9210 files/bundles/nokia9210'"
"$ADB" shell rm -rf /data/local/tmp/qembian9210-bundle
"$ADB" shell rm -rf "/sdcard/Android/data/$PKG/files/bundles/nokia9210"
echo "bundle nokia9210 is on the phone"
