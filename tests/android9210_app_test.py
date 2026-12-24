#!/usr/bin/env python3
"""android-9210: the Nokia 9210 app (QEMU inside an Android app, org.qembian.phone9210).

Structure and wiring, the bundle tool against a synthetic .130 container, the native build's
board overlay kept in sync with the desktop qemu-ngage build, and every key the app can send
checked against the board's own table (src/qemu-ngage/hw/arm/nokia9210_keys.h). The Kotlin unit
tests (KeyMapTest, PpmTest) run under Gradle in CI; the APK audit (native library present and
the app's own) is the android-9210 workflow's Check step.
  python3 tests/android9210_app_test.py
"""
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP = os.path.join(ROOT, 'android-9210')
NS = '{http://schemas.android.com/apk/res/android}'


def read(*parts):
    return open(os.path.join(APP, *parts)).read()


def load_make_bundle():
    spec = importlib.util.spec_from_file_location('android9210_make_bundle',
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
        self.assertEqual(act.get(NS + 'screenOrientation'), 'landscape')
        self.assertEqual(act.get(NS + 'exported'), 'true')

    def test_gradle(self):
        g = read('app/build.gradle.kts')
        for want in ('namespace = "org.qembian.phone9210"', 'applicationId = "org.qembian.phone9210"',
                     'minSdk = 30', 'abiFilters += "arm64-v8a"', 'build/android-9210/jniLibs',
                     'useLegacyPackaging = true'):
            self.assertIn(want, g)

    def test_native_library_name_agrees_everywhere(self):
        self.assertIn('System.loadLibrary("qemu-ngage")',
                      read('app/src/main/java/org/qembian/phone9210/Native.kt'))
        self.assertIn('-Wl,-soname,libqemu-ngage.so', read('native/build.sh'))
        jni = read('native/ngage_android.c')
        for fn in ('start', 'key', 'quit', 'awaitFrame', 'frameSize', 'copyFrame'):
            self.assertIn('Java_org_qembian_phone9210_Native_' + fn, jni)
        # the screen is pushed by a display listener, not polled via screendump
        self.assertIn('qemu_console_register_listener', jni)
        # this tree's key handlers take Linux key codes (nokia9210.c's rae3_key_event converts
        # back), so keys go in as linux codes, like the syborg PoC's glue does
        self.assertIn('qemu_input_event_send_key_linux', jni)

    def test_no_firmware_in_the_tree(self):
        bad = {'.bin', '.img', '.130', '.qsp', '.elf', '.rom'}
        for dirpath, dirnames, files in os.walk(APP):
            dirnames[:] = [d for d in dirnames if d not in ('build', '.gradle')]
            for f in files:
                self.assertNotIn(os.path.splitext(f)[1].lower(), bad, f)


class Bundle(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mb = load_make_bundle()

    def test_args_are_the_desktop_session_s(self):
        args = self.mb.qemu_args()
        pairs = list(zip(args, args[1:]))
        self.assertIn(('-M', 'nokia9210,ppm=@BUNDLE@/rom,flash=@DATA@/9210.flash'), pairs)
        self.assertIn(('-display', 'none'), pairs)
        self.assertIn(('-monitor', 'none'), pairs)
        self.assertTrue(any(a.startswith('-qmp') and 'unix:@DATA@/qmp.sock' in b
                            for (a, b) in [(args[i], args[i + 1]) for i in range(len(args) - 1)]))
        self.assertEqual(self.mb.FLASH_SIZE, 8192 * 528)

    def test_find_main(self):
        d = tempfile.mkdtemp()
        try:
            with self.assertRaises(SystemExit):
                self.mb.find_main(d)
            open(os.path.join(d, 'RAE33004.130'), 'w').close()
            self.assertTrue(self.mb.find_main(d).endswith('RAE33004.130'))
            open(os.path.join(d, 'OTHER.130'), 'w').close()
            with self.assertRaises(SystemExit):
                self.mb.find_main(d)
            self.assertTrue(self.mb.find_main(d, 'RAE33004.130').endswith('RAE33004.130'))
        finally:
            shutil.rmtree(d)

    @staticmethod
    def tiny_container():
        """A minimal RAE-3 container (eka1/tools/rae3_extract.py's format) whose core ROM header
        passes core_rom()'s checks: one device-1 record planting the base/size at ROM +0x8C."""
        payload = bytearray(16)                       # 8 bytes to chip A (even), 8 to chip B (odd)
        payload[0::2] = (0x50000000).to_bytes(4, 'little') + (0x900000).to_bytes(4, 'little')
        rec = bytearray(14)
        rec[0] = 0x19
        rec[4:6] = (1).to_bytes(2, 'big')             # device 1
        rec[6:9] = (0x8c).to_bytes(3, 'big')          # word address (chip offset)
        rec[10:13] = len(payload).to_bytes(3, 'big')
        body = bytes(rec) + bytes(payload)
        # records() starts past the 0xA2 header block (its u32 length); an empty header is fine here
        return b'\xa2' + (0).to_bytes(4, 'big') + body

    def test_make_bundle_end_to_end(self):
        fw, out = tempfile.mkdtemp(), tempfile.mkdtemp()
        try:
            open(os.path.join(fw, 'RAE33004.130'), 'wb').write(self.tiny_container())
            subprocess.check_call([sys.executable, os.path.join(APP, 'tools', 'make_bundle.py'),
                                   fw, '--out', out], stdout=subprocess.DEVNULL)
            rom = open(os.path.join(out, 'rom', 'ROM.bin'), 'rb').read()
            self.assertEqual(len(rom), 0x900000)
            self.assertEqual(rom[0x8c:0x90], (0x50000000).to_bytes(4, 'little'))
            args = open(os.path.join(out, 'qemu-args.txt')).read().split()
            self.assertEqual(args[1], 'nokia9210,ppm=@BUNDLE@/rom,flash=@DATA@/9210.flash')
            info = json.load(open(os.path.join(out, 'bundle.json')))
            self.assertEqual(info['id'], 'nokia9210')
            self.assertEqual((info['width'], info['height']), (640, 200))
        finally:
            shutil.rmtree(fw)
            shutil.rmtree(out)


class NativeBuildSync(unittest.TestCase):
    """android-9210/native/build.sh must copy the same board overlay as the desktop build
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
        self.assertTrue(any('nokia9210' in t for t in desktop))


class Keys(unittest.TestCase):
    def test_every_key_name_exists_in_the_board_table(self):
        header = open(os.path.join(ROOT, 'src/qemu-ngage/hw/arm/nokia9210_keys.h')).read()
        table = {n.lower() for n in re.findall(r'KEY_\(([A-Z0-9_]+)\)', header)}
        kotlin = read('app/src/main/java/org/qembian/phone9210/Keys.kt')
        # the qcode literals: SoftKey(qcode = "...") assignments and KeyMap's -> "..." values
        # (the letter/digit row source strings are built by mapping, and covered by KeyMapTest)
        literals = set(re.findall(r'qcode = "([a-z0-9_]+)"', kotlin))
        literals |= set(re.findall(r'-> "([a-z0-9_]+)"', kotlin))
        self.assertTrue(literals, 'no qcode literals found in Keys.kt')
        self.assertLessEqual(literals, table, literals - table)
        for need in ('f1', 'f5', 'f9', 'f10', 'f12', 'esc', 'ret', 'spc', 'backspace', 'tab',
                     'shift', 'ctrl', 'alt', 'caps_lock', 'comma', 'dot', 'slash',
                     'left', 'up', 'down', 'right', 'insert', 'delete', 'menu', 'kp_enter'):
            self.assertIn(need, literals)


class FirmwareWorkflow(unittest.TestCase):
    """The no-PC firmware path (.github/workflows/android-9210-firmware.yml): downloads the
    verified RAE-3 zip, unpacks the .130, runs the same make_bundle.py and publishes the bundle
    artifact. Text-level checks (no yaml dependency in the host gate): the pin, the tool call
    and the artifact name are what must not silently rot."""

    def test_firmware_workflow_wiring(self):
        text = open(os.path.join(ROOT, '.github/workflows/android-9210-firmware.yml')).read()
        self.assertIn('workflow_dispatch', text)
        self.assertIn('archive.org/download/Nokia_firmware_other/9210%20RAE-3.zip', text)
        self.assertIn('bcbec8fbf875d0755d28d420a9fa91854b6e7bc6', text)   # the zip's SHA-1 pin
        self.assertIn('android-9210/tools/make_bundle.py', text)
        self.assertIn('name: nokia9210-bundle', text)
        self.assertIn('nokia9210-bundle.zip', text)


if __name__ == '__main__':
    unittest.main()
