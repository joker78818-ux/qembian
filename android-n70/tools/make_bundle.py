#!/usr/bin/env python3
"""A Nokia N70 bundle for the android-n70 app (android-n70/README.md): everything the phone
needs, made on the PC from the phone's own firmware files (never committed).

  python3 android-n70/tools/make_bundle.py FIRMWARE_DIR [--core RM84_51003301.C0]
      [--variant RM84_51003301.V05] [--flash-from phone.flash]
  -> build/android-n70/bundles/nokian70/
       rom/ROM.bin          the inflated EKA1 core ROM (tools/fiasco.py splits the .C0, then
                            eka1/tools/xzip_core.py inflates SOS*CORE; the same steps as the
                            desktop prepare in docs/devices/nokia-n70-rm84/bring-up.md)
       rom/nand.img         the pristine NAND (eka1/tools/rm1_nand.py: the core ROFS, the
                            variant ROFx at its iMaxImageSize, SOS-USER at 0x2600000); the
                            board seeds the kept flash file from it on first start
       isi-replies-rm84.txt the modem reply table (src/qemu-ngage/), passed as isi=
       qemu-args.txt        one QEMU argument per line; @BUNDLE@ = this directory on the
                            phone, @DATA@ = the app's writable directory for the phone (the
                            kept NAND file, the logs, the QMP socket). The same machine
                            options the desktop session uses (eka1/tools/ngage_sess.py):
                            -M nokian70,ppm=DIR,isi=FILE,flash=FILE, -bios ROM.bin, display
                            none, three file serials, QMP on a unix socket for the screendump
       bundle.json          id, name, screen size, the NAND size
       flash.img            (optional, --flash-from) a kept NAND to seed the phone's flash with

Push it: android-n70/tools/push_bundle.sh
"""
import argparse
import glob
import json
import os
import shutil
import struct
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

FLASH_SIZE = 4096 * 32 * 528   # the NAND: 4096 blocks x 32 pages x (512+16) (rm1_nand.py SIZE;
                               # the board creates the flash file from rom/nand.img when the
                               # kept file is missing or another size)
USER_START = 0x2600000       # SOS-USER (C:) offset in the N70 NAND [V bring-up]
ROFX_NAME = '_pre@01ae0000.bin'   # the V05 variant's ROFx partition name (5.1003.3) [V]
ROM_BASE = 0x50000000        # the EKA1 core ROM's load base (TRomHeader at +0x8C) [V]


def qemu_args():
    """The QEMU command line (tokens, one per qemu-args.txt line) for -M nokian70 on Android."""
    return [
        '-M', 'nokian70,ppm=@BUNDLE@/rom,isi=@BUNDLE@/isi-replies-rm84.txt,flash=@DATA@/n70.flash',
        '-bios', '@BUNDLE@/rom/ROM.bin',
        '-display', 'none',
        '-audiodev', 'aaudio,id=snd0',
        '-monitor', 'none',
        '-serial', 'file:@DATA@/serial.log',
        '-serial', 'file:@DATA@/serial2.log',
        '-serial', 'file:@DATA@/serial3.log',
        '-qmp', 'unix:@DATA@/qmp.sock,server,nowait',
        '-rtc', 'base=localtime',
        '-accel', 'tcg,tb-size=256',
        '-d', 'guest_errors,unimp',
    ]


def find_core(firmware_dir, core=None):
    """The core flash file: the named .C0, or the directory's only .C0 (RM84_51003301.C0)."""
    if core:
        p = os.path.join(firmware_dir, core)
        if not os.path.exists(p):
            raise SystemExit('no such firmware file: %s' % p)
        return p
    found = sorted(f for f in os.listdir(firmware_dir) if f.lower().endswith('.c0'))
    if not found:
        raise SystemExit('no .C0 core file in %s (RM84_51003301.C0)' % firmware_dir)
    if len(found) > 1:
        raise SystemExit('several .C0 files in %s (%s); name one with --core'
                         % (firmware_dir, ', '.join(found)))
    return os.path.join(firmware_dir, found[0])


def find_variant(firmware_dir, core_path, variant=None):
    """The variant (ROFx) file: the named .V05, else the core stem's .V05, else the only .V*."""
    if variant:
        p = os.path.join(firmware_dir, variant)
        if not os.path.exists(p):
            raise SystemExit('no such firmware file: %s' % p)
        return p
    preferred = os.path.splitext(os.path.basename(core_path))[0] + '.V05'
    if os.path.exists(os.path.join(firmware_dir, preferred)):
        return os.path.join(firmware_dir, preferred)
    found = sorted(f for f in os.listdir(firmware_dir)
                   if os.path.splitext(f)[1].lower().startswith('.v'))
    if not found:
        raise SystemExit('no .V* variant file in %s (RM84_51003301.V05)' % firmware_dir)
    if len(found) > 1:
        raise SystemExit('several variant files in %s (%s); name one with --variant'
                         % (firmware_dir, ', '.join(found)))
    return os.path.join(firmware_dir, found[0])


def check_rom_header(data):
    """The inflated ROM's TRomHeader at +0x8C must carry the EKA1 base 0x50000000."""
    if len(data) < 0x100:
        raise SystemExit('ROM.bin is %d bytes, too small for an EKA1 header' % len(data))
    base = struct.unpack_from('<I', data, 0x8C)[0]
    if base != ROM_BASE:
        raise SystemExit('no EKA1 ROM header (base 0x%08x at +0x8C, expected 0x%08x): '
                         'wrong core file or a failed inflate' % (base, ROM_BASE))


def find_sos_core(fiasco_dir):
    """The (hdr, bin) pair xzip_core.py inflates: SOS*CORE@<addr>.hdr + @<addr+0x400>.bin."""
    hdrs = sorted(glob.glob(os.path.join(fiasco_dir, 'SOS*CORE@*.hdr')))
    if len(hdrs) != 1:
        raise SystemExit('expected one SOS*CORE@*.hdr in %s, found %d (%s)'
                         % (fiasco_dir, len(hdrs), ', '.join(map(os.path.basename, hdrs))))
    hdr = hdrs[0]
    stem, addr = hdr[:-4].rsplit('@', 1)
    bin_path = '%s@%08x.bin' % (stem, int(addr, 16) + 0x400)
    if not os.path.exists(bin_path):
        raise SystemExit('%s: no matching SOS*CORE bin beside it (%s)'
                         % (hdr, os.path.basename(bin_path)))
    return hdr, bin_path


def find_rofx(variant_dir):
    """The variant's ROFx partition file (_pre@01ae0000.bin for 5.1003.3; else the only _pre)."""
    preferred = os.path.join(variant_dir, ROFX_NAME)
    if os.path.exists(preferred):
        return preferred
    found = sorted(glob.glob(os.path.join(variant_dir, '_pre@*.bin')))
    if len(found) == 1:
        return found[0]
    raise SystemExit('expected the variant ROFx (%s) in %s, found %d _pre@*.bin (%s)'
                     % (ROFX_NAME, variant_dir, len(found),
                        ', '.join(map(os.path.basename, found))))


def run_tool(*args):
    cmd = [sys.executable, '-I'] + list(args)
    print('+ ' + ' '.join(cmd))
    subprocess.check_call(cmd)


def extract_images(core, variant, work):
    """The desktop prepare steps (bring-up.md): fiasco-split both files, inflate the core
    ROM (+ ROFS), build the pristine NAND. Returns (ROM.bin, nand.img) paths in work/."""
    core_dir = os.path.join(work, 'fiasco-core')
    variant_dir = os.path.join(work, 'fiasco-variant')
    run_tool(os.path.join(ROOT, 'tools', 'fiasco.py'), core, '--out', core_dir)
    run_tool(os.path.join(ROOT, 'tools', 'fiasco.py'), variant, '--out', variant_dir)
    hdr, bin_path = find_sos_core(core_dir)
    rom = os.path.join(work, 'ROM.bin')
    rofs = os.path.join(work, 'rofs.img')
    run_tool(os.path.join(ROOT, 'eka1', 'tools', 'xzip_core.py'), hdr, bin_path, rom,
             '--rofs', rofs)
    nand = os.path.join(work, 'nand.img')
    run_tool(os.path.join(ROOT, 'eka1', 'tools', 'rm1_nand.py'), nand,
             '--rofs', rofs, '--rofx', find_rofx(variant_dir),
             '--user-start', hex(USER_START))
    with open(rom, 'rb') as f:
        check_rom_header(f.read(0x1000))
    return rom, nand


def write_bundle(rom, nand, out, flash_from=None):
    """The bundle directory: images under rom/ (the ppm dir), the args, the seed, the info."""
    rom_dir = os.path.join(out, 'rom')
    os.makedirs(rom_dir, exist_ok=True)
    shutil.copy2(rom, os.path.join(rom_dir, 'ROM.bin'))
    shutil.copy2(nand, os.path.join(rom_dir, 'nand.img'))
    shutil.copy2(os.path.join(ROOT, 'src', 'qemu-ngage', 'isi-replies-rm84.txt'),
                 os.path.join(out, 'isi-replies-rm84.txt'))
    open(os.path.join(out, 'qemu-args.txt'), 'w').write('\n'.join(qemu_args()) + '\n')

    info = {'id': 'nokian70', 'name': 'Nokia N70', 'width': 176, 'height': 208,
            'flash_size': FLASH_SIZE}
    if flash_from:
        size = os.path.getsize(flash_from)
        if size != FLASH_SIZE:
            raise SystemExit('%s is %d bytes, not an N70 NAND (%d); the board would start '
                             'from the pristine image instead'
                             % (flash_from, size, FLASH_SIZE))
        shutil.copy2(flash_from, os.path.join(out, 'flash.img'))
        info['flash_seed'] = 'flash.img'
    json.dump(info, open(os.path.join(out, 'bundle.json'), 'w'), indent=1)

    total = 0
    for dirpath, _, files in os.walk(out):
        for f in files:
            total += os.path.getsize(os.path.join(dirpath, f))
    return total


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('firmware_dir', help='directory holding the RM-84 flash files '
                                         '(RM84_51003301.C0 + .V05)')
    ap.add_argument('--core', help='the core .C0 file, when the directory holds several')
    ap.add_argument('--variant', help='the variant .V05 file, when the directory holds several')
    ap.add_argument('--flash-from', help='a kept desktop flash file (the phone\'s NAND) to '
                                         'seed the phone\'s flash with')
    ap.add_argument('--out')
    a = ap.parse_args()

    core = find_core(a.firmware_dir, a.core)
    variant = find_variant(a.firmware_dir, core, a.variant)

    work = os.path.join(ROOT, 'build', 'android-n70', 'work')
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(work)
    rom, nand = extract_images(core, variant, work)

    out = os.path.abspath(a.out or os.path.join(ROOT, 'build', 'android-n70', 'bundles',
                                                 'nokian70'))
    total = write_bundle(rom, nand, out, a.flash_from)
    print('nokian70: %s + %s -> ROM.bin (%d bytes) in %s (%.0f MB total)'
          % (os.path.basename(core), os.path.basename(variant),
             os.path.getsize(rom), out, total / 1e6))


if __name__ == '__main__':
    main()
