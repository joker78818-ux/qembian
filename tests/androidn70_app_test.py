#!/usr/bin/env python3
"""android-n70: the Nokia N70 app (QEMU inside an Android app, org.qembian.phonen70).

Structure and wiring, the bundle tool against synthetic firmware files (the FIASCO/xzip/NAND
pipeline itself is the desktop bring-up's tooling, exercised end to end by the
android-n70-firmware workflow; here the finders, the header check and the bundle layout are
pinned), the native build's board overlay kept in sync with the desktop qemu-ngage build, and
every key the app can send checked against the board's own table (RM84_KEYS in
src/qemu-ngage/hw/arm/nokia6630_keys.h). The Kotlin unit tests (KeyMapTest, PpmTest) run under
Gradle in CI; the APK audit (native library present and the app's own) is the android-n70
workflow's Check step.
  python3 tests/androidn70_app_test.py
"""
import importlib.util
import json
import os
import re
import shutil
import struct
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP = os.path.join(ROOT, 'android-n70')
NS = '{http://schemas.android.com/apk/res/android}'

# the exact bundle command line (tokens): the desktop session's machine options
EXPECTED_ARGS = [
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
]


def read(*parts):
    return open(os.path.join(APP, *parts)).read()


def load_make_bundle():
    spec = importlib.util.spec_from_file_location('androidn70_make_bundle',
                                                  os.path.join(APP, 'tools', 'make_bundle.py'))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


class Structure(unittest.TestCase):
    def test_manifest(self):
        man = ET.parse(os.path.join(APP, 'app/src/main/AndroidManifest.xml')).getroot()
        app = man.find('application')
        self.assertEqual(app.get(NS + 'extractNativeLibs'), 'true')
        self.assertEqual(app.get(NS + 'largeHeap'), 'true')
        act = app.find('activity')
        self.assertEqual(act.get(NS + 'screenOrientation'), 'portrait')   # the N70 is a portrait phone
        self.assertEqual(act.get(NS + 'exported'), 'true')

    def test_gradle(self):
        g = read('app/build.gradle.kts')
        for want in ('namespace = "org.qembian.phonen70"', 'applicationId = "org.qembian.phonen70"',
                     'minSdk = 30', 'abiFilters += "arm64-v8a"', 'build/android-n70/jniLibs',
                     'useLegacyPackaging = true'):
            self.assertIn(want, g)

    def test_native_library_name_agrees_everywhere(self):
        self.assertIn('System.loadLibrary("qemu-ngage")',
                      read('app/src/main/java/org/qembian/phonen70/Native.kt'))
        self.assertIn('-Wl,-soname,libqemu-ngage.so', read('native/build.sh'))
        jni = read('native/ngage_android.c')
        for fn in ('start', 'key', 'quit'):
            self.assertIn('Java_org_qembian_phonen70_Native_' + fn, jni)
        # this tree's key handlers take Linux key codes (nokia9500.c's rm1 key handler converts
        # back to QKeyCode), so keys go in as linux codes, like the syborg PoC's glue does
        self.assertIn('qemu_input_event_send_key_linux', jni)

    def test_no_firmware_in_the_tree(self):
        bad = {'.bin', '.img', '.130', '.qsp', '.elf', '.rom', '.c0', '.v05', '.uda'}
        for dirpath, dirnames, files in os.walk(APP):
            dirnames[:] = [d for d in dirnames if d not in ('build', '.gradle')]
            for f in files:
                self.assertNotIn(os.path.splitext(f)[1].lower(), bad, f)


class Bundle(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mb = load_make_bundle()

    def test_args_are_the_desktop_session_s(self):
        self.assertEqual(self.mb.qemu_args(), EXPECTED_ARGS)
        self.assertEqual(self.mb.FLASH_SIZE, 4096 * 32 * 528)

    def test_find_core_and_variant(self):
        d = tempfile.mkdtemp()
        try:
            with self.assertRaises(SystemExit):
                self.mb.find_core(d)
            for name in ('RM84_51003301.C0', 'RM84_51003301.V05', 'RM84_51003301.V02'):
                open(os.path.join(d, name), 'w').close()
            self.assertTrue(self.mb.find_core(d).endswith('RM84_51003301.C0'))
            # the core stem's .V05 wins over the other variant in the directory
            self.assertTrue(self.mb.find_variant(d, os.path.join(d, 'RM84_51003301.C0'))
                            .endswith('.V05'))
            self.assertTrue(self.mb.find_variant(d, os.path.join(d, 'RM84_51003301.C0'),
                                                 'RM84_51003301.V02').endswith('.V02'))
            with self.assertRaises(SystemExit):
                self.mb.find_core(d, 'NOPE.C0')
        finally:
            shutil.rmtree(d)

    def test_find_variant_ambiguous(self):
        d = tempfile.mkdtemp()
        try:
            open(os.path.join(d, 'RM84_51003301.C0'), 'w').close()
            for name in ('RM84_51003301.V01', 'RM84_51003301.V02'):
                open(os.path.join(d, name), 'w').close()
            with self.assertRaises(SystemExit):
                self.mb.find_variant(d, os.path.join(d, 'RM84_51003301.C0'))
        finally:
            shutil.rmtree(d)

    @staticmethod
    def tiny_rom(base=0x50000000):
        """A minimal ROM head whose TRomHeader at +0x8C carries the given base."""
        data = bytearray(0x1000)
        struct.pack_into('<I', data, 0x8C, base)
        return bytes(data)

    def test_check_rom_header(self):
        self.mb.check_rom_header(self.tiny_rom())
        with self.assertRaises(SystemExit):
            self.mb.check_rom_header(self.tiny_rom(0x40000000))
        with self.assertRaises(SystemExit):
            self.mb.check_rom_header(b'\x00' * 0x40)

    def test_find_sos_core_and_rofx(self):
        d = tempfile.mkdtemp()
        try:
            for name in ('SOS*CORE@00070000.hdr', 'SOS*CORE@00070400.bin'):
                open(os.path.join(d, name), 'wb').close()
            hdr, bin_path = self.mb.find_sos_core(d)
            self.assertTrue(hdr.endswith('.hdr'))
            self.assertTrue(bin_path.endswith('@00070400.bin'))
            open(os.path.join(d, '_pre@01ae0000.bin'), 'wb').close()
            open(os.path.join(d, '_pre@00000000.bin'), 'wb').close()
            self.assertTrue(self.mb.find_rofx(d).endswith('_pre@01ae0000.bin'))
        finally:
            shutil.rmtree(d)

    def test_write_bundle_end_to_end(self):
        work, out = tempfile.mkdtemp(), tempfile.mkdtemp()
        try:
            rom = os.path.join(work, 'ROM.bin')
            nand = os.path.join(work, 'nand.img')
            open(rom, 'wb').write(self.tiny_rom())
            open(nand, 'wb').write(b'\xff' * 4096)
            self.mb.write_bundle(rom, nand, out)
            self.assertEqual(open(os.path.join(out, 'rom', 'ROM.bin'), 'rb').read(),
                             self.tiny_rom())
            self.assertEqual(os.path.getsize(os.path.join(out, 'rom', 'nand.img')), 4096)
            self.assertTrue(os.path.isfile(os.path.join(out, 'isi-replies-rm84.txt')))
            self.assertEqual(open(os.path.join(out, 'qemu-args.txt')).read().split(),
                             EXPECTED_ARGS)
            info = json.load(open(os.path.join(out, 'bundle.json')))
            self.assertEqual(info['id'], 'nokian70')
            self.assertEqual((info['width'], info['height']), (176, 208))
            self.assertEqual(info['flash_size'], 69206016)
            self.assertNotIn('flash_seed', info)
        finally:
            shutil.rmtree(work)
            shutil.rmtree(out)

    def test_flash_from_size_is_checked(self):
        work, out = tempfile.mkdtemp(), tempfile.mkdtemp()
        try:
            rom = os.path.join(work, 'ROM.bin')
            nand = os.path.join(work, 'nand.img')
            open(rom, 'wb').write(self.tiny_rom())
            open(nand, 'wb').write(b'\xff' * 4096)
            bad = os.path.join(work, 'phone.flash')
            open(bad, 'wb').write(b'\xff' * 100)
            with self.assertRaises(SystemExit):
                self.mb.write_bundle(rom, nand, out, bad)
        finally:
            shutil.rmtree(work)
            shutil.rmtree(out)


class NativeBuildSync(unittest.TestCase):
    """android-n70/native/build.sh must copy the same board overlay as the desktop build
    (scripts/build-qemu-ngage.sh): the library then runs the same boards as the PC's
    qemu-system-arm, and a new board file lands in both or neither."""

    @staticmethod
    def overlay_copies(path):
        for line in open(path):
            if line.strip().startswith('cp src/qemu-ngage/hw/arm/'):
                return {t for t in line.split() if t.startswith('src/qemu-ngage/hw/arm/')}
        raise AssertionError('no overlay cp line in %s' % path)

    def test_same_overlay_as_desktop(self):
        desktop = self.overlay_copies(os.path.join(ROOT, 'scripts/build-qemu-ngage.sh'))
        android = self.overlay_copies(os.path.join(APP, 'native/build.sh'))
        self.assertEqual(desktop, android)
        self.assertTrue(any('nokia9500' in t for t in desktop))   # the nokian70 machine lives there


class Keys(unittest.TestCase):
    def test_every_key_name_exists_in_the_board_table(self):
        header = open(os.path.join(ROOT, 'src/qemu-ngage/hw/arm/nokia6630_keys.h')).read()
        start = header.index('#define RM84_KEYS')
        block = header[start:header.index('#define', start + 10)]
        table = {n.lower() for n in re.findall(r'Q\(([A-Z0-9_]+)\)', block)}
        kotlin = read('app/src/main/java/org/qembian/phonen70/Keys.kt')
        # the qcode literals: SoftKey(qcode = "...") assignments and KeyMap's -> "..." values
        literals = set(re.findall(r'qcode = "([a-z0-9_]+)"', kotlin))
        literals |= set(re.findall(r'-> "([a-z0-9_]+)"', kotlin))
        self.assertTrue(literals, 'no qcode literals found in Keys.kt')
        self.assertLessEqual(literals, table, literals - table)
        for need in ('f1', 'f2', 'f3', 'f4', 'f5', 'f6', 'f8', 'f9', 'f10', 'f11',
                     'kp_multiply', 'kp_enter', 'ret', 'backspace', 'esc',
                     'left', 'up', 'down', 'right'):
            self.assertIn(need, literals)
        for d in '0123456789':
            self.assertIn(d, literals)


class MainActivityWiring(unittest.TestCase):
    """The refuse-to-launch checks: a bundle the board would abort on (missing ROM, missing
    or wrong-size NAND) must be refused in Kotlin words, not as a native exit."""

    def test_bundle_checks(self):
        kt = read('app/src/main/java/org/qembian/phonen70/MainActivity.kt')
        self.assertIn('"rom/ROM.bin"', kt)
        self.assertIn('"rom/nand.img"', kt)
        self.assertIn('69206016', kt)
        self.assertIn('devices/nokian70', kt)
        self.assertIn('"n70.flash"', kt)


class FirmwareWorkflow(unittest.TestCase):
    """The no-PC firmware path (.github/workflows/android-n70-firmware.yml): downloads the
    V5.1003.3 EURO data-package exe from service-gsm.net (the Drive mirror was replaced
    2026-12-21 after its anonymous-download quota flaked across seven test dispatches),
    extracts the .C0/.V05 pair, runs make_bundle.py and publishes the bundle artifact.
    Text-level checks (no yaml dependency in the host gate): the pins, the tool call and
    the artifact name are what must not silently rot."""

    def test_firmware_workflow_wiring(self):
        text = open(os.path.join(ROOT, '.github/workflows/android-n70-firmware.yml')).read()
        self.assertIn('workflow_dispatch', text)
        self.assertIn('service-gsm.net', text)   # the static mirror host (replaced Drive)
        self.assertIn('RM-84_dp_v14.0_SW_5.1003.3.0.1_EURO.exe', text)   # the data-package exe
        self.assertIn('06b8054384fedf99529c1b2a5ff8437d3ae82410d796a6e0eb741652b44fd6c0', text)   # the exe's SHA-256 (ngfxe catalog)
        self.assertIn('b74582bd8052906ae9d7b22a53b6b01a86b574fb11493da70a3099bc4776af4f', text)   # the .C0's SHA-256
        self.assertIn('e6893e9f19fd1a93e0b36136fa89d61c174233bb29328fe1f6cd15051337e190', text)   # the .V05's SHA-256
        self.assertIn('android-n70/tools/make_bundle.py', text)
        self.assertIn('numpy', text)   # rm1_nand.py imports it; the bare runner lacks it
        self.assertIn('name: nokian70-bundle', text)
        # The fetch-zip job owns the download so its success alone saves the cache
        # (actions/cache saves only on job success; a late bundle failure must not
        # throw away a verified download — run 51376110411 did exactly that).
        self.assertIn('fetch-zip:', text)
        self.assertIn('needs: fetch-zip', text)
        # The .exe is a self-extracting archive (ZIP- or RAR-based by vintage);
        # 7z opens both. The fetch job retries a few times for transient errors.
        self.assertIn('p7zip-full', text)
        self.assertIn('for attempt in 1 2 3 4', text)
        self.assertIn('sleep 60', text)
        self.assertNotIn('drive.google.com', text)   # the quota-flaky source stays replaced
        self.assertIn('nokian70-bundle.zip', text)


if __name__ == '__main__':
    unittest.main()
