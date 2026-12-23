#!/usr/bin/env bash
# Puts the Nokia N70 bundle (android-n70/tools/make_bundle.py) into the app's own storage on the
# phone over USB.
#   android-n70/tools/push_bundle.sh       (the app must be installed; adb from the SDK)
# adb pushes to /data/local/tmp, then run-as copies it into the app's files/bundles/nokian70/
# (files the app owns; a push straight into Android/data is not readable by the app on One UI).
# The phone's NAND lives in files/devices/nokian70/ and is left alone: it survives bundle
# updates (a --flash-from seed is copied on the first start only, see MainActivity).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PKG=org.qembian.phonen70
ADB="${ADB:-$(command -v adb || echo "$HOME/Android/Sdk/platform-tools/adb")}"
SRC="$ROOT/build/android-n70/bundles/nokian70"
[ -f "$SRC/qemu-args.txt" ] || { echo "no bundle: python3 android-n70/tools/make_bundle.py <firmware dir>"; exit 1; }
"$ADB" shell am force-stop "$PKG"
"$ADB" shell "rm -rf /data/local/tmp/qembiann70-bundle && mkdir -p /data/local/tmp/qembiann70-bundle"
"$ADB" push "$SRC" /data/local/tmp/qembiann70-bundle/
"$ADB" shell "run-as $PKG sh -c 'mkdir -p files/bundles && rm -rf files/bundles/nokian70 && cp -r /data/local/tmp/qembiann70-bundle/nokian70 files/bundles/nokian70'"
"$ADB" shell rm -rf /data/local/tmp/qembiann70-bundle
"$ADB" shell rm -rf "/sdcard/Android/data/$PKG/files/bundles/nokian70"
echo "bundle nokian70 is on the phone"
