#!/usr/bin/env python3
"""A Nokia 9210 bundle for the android-9210 app (android-9210/README.md): everything the phone
needs, made on the PC from the phone's own firmware files (never committed).

  python3 android-9210/tools/make_bundle.py FIRMWARE_DIR [--main RAE33004.130] [--flash-from C.flash]
  -> build/android-9210/bundles/nokia9210/
       rom/ROM.bin     the EKA1 core ROM, extracted from the .130 flash file (eka1/tools/rae3_extract.py)
       qemu-args.txt   one QEMU argument per line; @BUNDLE@ = this directory on the phone, @DATA@ =
                       the app's writable directory for the phone (the DataFlash file, the logs, the
                       QMP socket). The same machine options the desktop session uses
                       (eka1/tools/ngage_sess.py): -M nokia9210,ppm=DIR,flash=FILE, display none,
                       three file serials, QMP on a unix socket for the screendump.
       bundle.json     id, name, screen size, the DataFlash size
       flash.img       (optional, --flash-from) a kept C: to seed the phone's DataFlash with

Push it: android-9210/tools/push_bundle.sh
"""
import argparse
import json
import os
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, 'eka1', 'tools'))
import rae3_extract  # noqa: E402

FLASH_SIZE = 8192 * 528     # the AT45DB321-class DataFlash: 8192 pages of 528 bytes (nokia9210_dataflash.h);
                            # the board creates the flash file blank when it is missing or another size


def qemu_args():
    """The QEMU command line (tokens, one per qemu-args.txt line) for -M nokia9210 on Android."""
    return [
        '-M', 'nokia9210,ppm=@BUNDLE@/rom,flash=@DATA@/9210.flash',
        '-display', 'none',
        '-audiodev', 'aaudio,id=snd0',
        '-monitor', 'none',
        '-serial', 'file:@DATA@/serial.log',
        '-serial', 'file:@DATA@/serial2.log',
        '-serial', 'file:@DATA@/serial3.log',
        '-qmp', 'unix:@DATA@/qmp.sock,server,nowait',
        '-rtc', 'base=localtime',
        '-accel', 'tcg,tb-size=256',
    ]


def find_main(firmware_dir, main=None):
    if main:
        p = os.path.join(firmware_dir, main)
        if not os.path.exists(p):
            raise SystemExit('no such firmware file: %s' % p)
        return p
    found = sorted(f for f in os.listdir(firmware_dir) if f.lower().endswith('.130'))
    if not found:
        raise SystemExit('no .130 flash file in %s (the RAE33004.130 main file)' % firmware_dir)
    if len(found) > 1:
        raise SystemExit('several .130 files in %s (%s); name one with --main' % (firmware_dir, ', '.join(found)))
    return os.path.join(firmware_dir, found[0])


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('firmware_dir', help='directory holding the 9210 flash files (RAE33004.130)')
    ap.add_argument('--main', help='the main .130 file, when the directory holds several')
    ap.add_argument('--flash-from', help='a kept desktop flash file (C:) to seed the DataFlash with')
    ap.add_argument('--out')
    a = ap.parse_args()

    rom_src = find_main(a.firmware_dir, a.main)
    rom = rae3_extract.core_rom(open(rom_src, 'rb').read())     # validates the EKA1 ROM header inside

    out = os.path.abspath(a.out or os.path.join(ROOT, 'build', 'android-9210', 'bundles', 'nokia9210'))
    rom_dir = os.path.join(out, 'rom')
    os.makedirs(rom_dir, exist_ok=True)
    with open(os.path.join(rom_dir, 'ROM.bin'), 'wb') as f:
        f.write(rom)
    open(os.path.join(out, 'qemu-args.txt'), 'w').write('\n'.join(qemu_args()) + '\n')

    info = {'id': 'nokia9210', 'name': 'Nokia 9210 Communicator', 'width': 640, 'height': 200,
            'flash_size': FLASH_SIZE}
    if a.flash_from:
        size = os.path.getsize(a.flash_from)
        if size != FLASH_SIZE:
            raise SystemExit('%s is %d bytes, not a 9210 DataFlash (%d); the board would start it blank'
                             % (a.flash_from, size, FLASH_SIZE))
        shutil.copy2(a.flash_from, os.path.join(out, 'flash.img'))
        info['flash_seed'] = 'flash.img'
    json.dump(info, open(os.path.join(out, 'bundle.json'), 'w'), indent=1)

    total = 0
    for dirpath, _, files in os.walk(out):
        for f in files:
            total += os.path.getsize(os.path.join(dirpath, f))
    print('nokia9210: %s -> ROM.bin (%d bytes) in %s (%.0f MB total)'
          % (os.path.basename(rom_src), len(rom), out, total / 1e6))


if __name__ == '__main__':
    main()
