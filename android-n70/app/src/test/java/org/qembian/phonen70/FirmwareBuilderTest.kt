package org.qembian.phonen70

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** FirmwareBuilder's own surface: the QEMU args and bundle.json byte for byte as
 *  make_bundle.py writes them, the zip extraction (pin-checked, decoy variants ignored),
 *  and the bundle layout. The stages themselves are FiascoTest/XzipTest/Rm1NandTest. */
class FirmwareBuilderTest {
    private fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun tempDir(): File = Files.createTempDirectory("fwbuilder-test").toFile()

    private fun firmwareZip(dir: File, core: ByteArray?, variant: ByteArray?): File {
        val zip = File(dir, "firmware.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            fun put(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
            if (core != null) put("Firmware/RM-84/RM84_51003301.C0", core)
            put("Firmware/RM-84/RM84_51003301.V01", "decoy".toByteArray())
            if (variant != null) put("Firmware/RM-84/RM84_51003301.V05", variant)
            put("Firmware/RM-84/RM84_51003301.txt", "notes".toByteArray())
        }
        return zip
    }

    @Test
    fun qemuArgsMatchMakeBundle() {
        assertEquals(
            listOf(
                "-M", "nokian70,ppm=@BUNDLE@/rom,isi=@BUNDLE@/isi-replies-rm84.txt,flash=@DATA@/n70.flash",
                "-bios", "@BUNDLE@/rom/ROM.bin",
                "-display", "none",
                "-audiodev", "aaudio,id=snd0",
                "-monitor", "none",
                "-serial", "file:@DATA@/serial.log",
                "-serial", "file:@DATA@/serial2.log",
                "-serial", "file:@DATA@/serial3.log",
                "-qmp", "unix:@DATA@/qmp.sock,server,nowait",
                "-rtc", "base=localtime",
                "-accel", "tcg,tb-size=256",
                "-d", "guest_errors,unimp",
            ),
            FirmwareBuilder.qemuArgs())
    }

    @Test
    fun bundleJsonMatchesMakeBundle() {
        assertEquals(
            "{\n" +
                " \"id\": \"nokian70\",\n" +
                " \"name\": \"Nokia N70\",\n" +
                " \"width\": 176,\n" +
                " \"height\": 208,\n" +
                " \"flash_size\": 69206016\n" +
                "}",
            FirmwareBuilder.bundleJson())
    }

    @Test
    fun extractsPinnedPairAndIgnoresDecoyVariants() {
        val dir = tempDir()
        val core = "core-bytes".toByteArray()
        val variant = "variant-bytes".toByteArray()
        val zip = firmwareZip(dir, core, variant)
        val out = File(dir, "fw")
        val (c, v) = FirmwareBuilder.extractFirmware(zip, out, sha256(core), sha256(variant))
        assertEquals(FirmwareBuilder.CORE_NAME, c.name)
        assertEquals(FirmwareBuilder.VARIANT_NAME, v.name)
        assertArrayEquals(core, c.readBytes())
        assertArrayEquals(variant, v.readBytes())
        dir.deleteRecursively()
    }

    @Test
    fun rejectsWrongHashAndMissingFiles() {
        val dir = tempDir()
        val zip = firmwareZip(dir, "core".toByteArray(), "variant".toByteArray())
        val wrong = assertThrows(IllegalArgumentException::class.java) {
            FirmwareBuilder.extractFirmware(zip, File(dir, "o1"), "00", "00")
        }
        assertTrue(wrong.message!!.contains("SHA-256 is"))

        val zip2 = firmwareZip(dir, "core".toByteArray(), null)
        val missing = assertThrows(IllegalArgumentException::class.java) {
            FirmwareBuilder.extractFirmware(zip2, File(dir, "o2"), sha256("core".toByteArray()), "00")
        }
        assertTrue(missing.message!!.contains("no RM84_51003301.V05"))

        val notZip = File(dir, "notzip.bin")
        notZip.writeBytes("this is not a zip".toByteArray())
        val nz = assertThrows(IllegalArgumentException::class.java) {
            FirmwareBuilder.extractFirmware(notZip, File(dir, "o3"), "00", "00")
        }
        assertTrue(nz.message!!.contains("not a zip archive"))
        dir.deleteRecursively()
    }

    @Test
    fun writeBundleLayout() {
        val dir = tempDir()
        val out = File(dir, "nokian70")
        val rom = byteArrayOf(1, 2, 3)
        val nand = byteArrayOf(9, 8, 7, 6)
        FirmwareBuilder.writeBundle(rom, nand, "isi-text", out)
        assertArrayEquals(rom, File(out, "rom/ROM.bin").readBytes())
        assertArrayEquals(nand, File(out, "rom/nand.img").readBytes())
        assertEquals("isi-text", File(out, "isi-replies-rm84.txt").readText())
        assertEquals(
            FirmwareBuilder.qemuArgs().joinToString("\n") + "\n",
            File(out, "qemu-args.txt").readText())
        assertEquals(FirmwareBuilder.bundleJson(), File(out, "bundle.json").readText())
        dir.deleteRecursively()
    }

    @Test
    fun installBundleSwapsInAndVerifies() {
        val dir = tempDir()
        val parent = File(dir, "bundles").apply { mkdirs() }
        val staging = File(parent, "nokian70.building")
        val target = File(parent, "nokian70")
        val rom = byteArrayOf(1, 2, 3)
        val nand = ByteArray(FirmwareBuilder.FLASH_SIZE) { 0xFF.toByte() }

        // fresh install: staging moves in whole, nothing left behind
        FirmwareBuilder.writeBundle(rom, nand, "isi-text", staging)
        FirmwareBuilder.installBundle(staging, target)
        assertArrayEquals(rom, File(target, "rom/ROM.bin").readBytes())
        assertEquals(FirmwareBuilder.FLASH_SIZE.toLong(), File(target, "rom/nand.img").length())
        assertTrue(File(target, "qemu-args.txt").isFile)
        assertTrue("staging left behind", !staging.exists())

        // replacing an existing bundle: the old contents are gone
        File(target, "stale-file").writeText("old")
        FirmwareBuilder.writeBundle(byteArrayOf(9), nand, "isi2", staging)
        FirmwareBuilder.installBundle(staging, target)
        assertTrue("stale file survived the swap", !File(target, "stale-file").exists())
        assertEquals("isi2", File(target, "isi-replies-rm84.txt").readText())

        // a bundle that did not land intact is refused in words
        FirmwareBuilder.writeBundle(rom, byteArrayOf(1, 2, 3), "isi", staging)
        val bad = assertThrows(IllegalArgumentException::class.java) {
            FirmwareBuilder.installBundle(staging, target)
        }
        assertTrue(bad.message!!.contains("did not land intact"))
        dir.deleteRecursively()
    }
}
