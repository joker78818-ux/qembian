"""Checks on the Nokia C6-01 board (-M nokiac6: src/qemu-ngage/hw/arm/nokiac6.c) that need no
emulator run. The board is a bring-up scaffold (docs/devices/nokia-c6-01-rm718/bring-up.md):
Cortex-A8 + SDRAM + core-image load + the UART3 console, everything else a logging stand-in
in the 9210 idiom, so the next modelled device comes from a firmware trace.

Run: python3 tests/nokiac6_board_test.py
"""
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
BOARD = REPO / 'src/qemu-ngage/hw/arm/nokiac6.c'


class Machine(unittest.TestCase):
    def test_registered(self):
        s = BOARD.read_text()
        self.assertIn('MACHINE_TYPE_NAME("nokiac6")', s)
        self.assertIn('ARM_CPU_TYPE_NAME("cortex-a8")', s)
        self.assertIn('256 * MiB', s)

    def test_memory_map(self):
        """OMAP3430 TRM bases: SDRC CS0, UART3, INTCPS"""
        s = BOARD.read_text()
        self.assertIn('#define C6_SDRAM_BASE   0x80000000u', s)
        self.assertIn('#define C6_UART3_BASE   0x4806a000u', s)
        self.assertIn('#define C6_INTCPS_BASE  0x48200000u', s)

    def test_console_and_image_load(self):
        s = BOARD.read_text()
        self.assertIn('serial_mm_init(sys, C6_UART3_BASE, 2,', s)
        self.assertIn('"rom"', s)
        self.assertIn('"entry"', s)
        self.assertIn('"pcsample"', s)   # opt-in PC sampler property (spin locator)
        self.assertIn('nokiac6.pcsample', s)

    def test_firmware_workflow(self):
        """the RM-718 firmware test workflow pins the archive.org core file and boots it on -M nokiac6"""
        wf = (REPO / '.github/workflows/nokia-c6-01-firmware.yml').read_text()
        self.assertIn('archive.org/download/C0_00/RM718/RM-718_111.040.1511_79u_prd.core.fpsx', wf)
        self.assertIn('3d6a82d4eb80f2c2a0731e20d2a334fbf9838736', wf)
        self.assertIn('scripts/build-qemu-ngage.sh', wf)
        self.assertIn('-M nokiac6,rom=', wf)
        self.assertIn('boot-summary.txt', wf)   # the raw trace is distilled+trimmed (896 MB on the first run)
        self.assertIn('RM-718 boot trace (full summary in the bundle artifact)', wf)
        self.assertIn('| head -n 32', wf)   # annotation lists the first distinct accesses, not just the first
        self.assertIn('pcsample=250', wf)   # PC sampler on: silent spins still show a top PC
        self.assertIn('arm-none-eabi-objdump', wf)

    def test_flash_alias(self):
        """the first trace read/wrote physical 0x00..0x28 (GPMC CS0 XIP): the image is a ROM
        region at physical 0 (writes dropped; a writable alias corrupted header words), with
        a writable RAM overlay at VA 0x1000..0x4000 for the context struct the walk derives
        at image+0x19e4 (a fully writable window let the entry stub's VA 0x00..0x28 writes
        persist into the executed copy and boot slid in Thumb)"""
        s = BOARD.read_text()
        self.assertIn('#define C6_FLASH_BASE   0x00000000u', s)
        self.assertIn('memory_region_init_rom(flash, NULL, "nokiac6.flash", len, &error_fatal)', s)
        self.assertNotIn('memory_region_init_ram(flash', s)
        self.assertIn('"nokiac6.context"', s)
        self.assertIn('"nokiac6.trace"', s)  # [fp+16] tail-jump word is traced
        self.assertIn('memory_region_add_subregion_overlap(sys, 0x1000, ctx, 1);', s)
        self.assertIn('"nokiac6.page2000"', s)  # split page: allocator L2 RAM vs dc4 table/code ROM span

    def test_xloader_list(self):
        """setup code walks a tagged list at VA 0xEB000778 with the MMU off (X-loader-built,
        never verbatim in core.bin): the board synthesizes the tag 4/22/13/10/2 chain there"""
        s = BOARD.read_text()
        self.assertIn('#define C6_XLOAD_BASE   0xEB000000u', s)
        self.assertIn('"nokiac6.xloader"', s)
        self.assertIn('0x30000000u', s)   # tag-4 [n+8]: writable SDRAM image copy base (sl = [n+12]+[n+8]-0x300000 lands in the mirror, not the XIP window)
        self.assertIn('0x000019e4u', s)   # tag-4 [n+12]: context-struct offset within that copy (sl=0x300019e4)
        self.assertIn('memcpy(&p[0x778 / 4], nodes, sizeof(nodes));', s)

    def test_built_by_both_scripts(self):
        for script in ('scripts/build-qemu-ngage.sh', 'android-9210/native/build.sh'):
            b = (REPO / script).read_text()
            self.assertIn('nokiac6*.[ch]', b, script)
            self.assertIn('nokiac6*.c', b, script)


if __name__ == '__main__':
    unittest.main()
