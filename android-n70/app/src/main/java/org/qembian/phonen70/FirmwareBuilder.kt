package org.qembian.phonen70

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Builds the nokian70 bundle on the phone from the RM-84 V5.1003.3 firmware zip — the
 *  android-n70/tools/make_bundle.py pipeline (Fiasco split → Xzip inflate → Rm1Nand), so
 *  the bundle can be made without a PC and without CI ever fetching proprietary firmware.
 *  The zip is the owner's archive (Firmware/RM-84/RM84_51003301.C0 + .V05 inside, among
 *  other variants); exactly those two files are taken, and their SHA-256 pins below (the
 *  desktop bring-up's inventory) must match — this app builds only that firmware set, the
 *  board's ROM patches are tuned for it. The bundle is written beside qemu-args.txt:
 *  rom/ROM.bin, rom/nand.img (pristine; the board seeds the kept flash from it),
 *  isi-replies-rm84.txt (the modem reply table, shipped as an app asset), qemu-args.txt,
 *  bundle.json. Pure java.io/Kotlin: the stages are unit-tested on the JVM (FiascoTest,
 *  XzipTest, Rm1NandTest, FirmwareBuilderTest). */
object FirmwareBuilder {
    const val CORE_NAME = "RM84_51003301.C0"
    const val VARIANT_NAME = "RM84_51003301.V05"
    const val CORE_SHA256 = "b74582bd8052906ae9d7b22a53b6b01a86b574fb11493da70a3099bc4776af4f"
    const val VARIANT_SHA256 = "e6893e9f19fd1a93e0b36136fa89d61c174233bb29328fe1f6cd15051337e190"
    const val ROM_BASE = 0x50000000
    const val USER_START = 0x2600000
    const val FLASH_SIZE = 69206016
    private const val ROFX_NAME = "_pre@01ae0000.bin"

    /** The QEMU arguments, one per qemu-args.txt line (make_bundle.py qemu_args()). */
    fun qemuArgs(): List<String> = listOf(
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
    )

    /** bundle.json, byte for byte as make_bundle.py writes it (json.dump indent=1). */
    fun bundleJson(): String =
        "{\n" +
            " \"id\": \"nokian70\",\n" +
            " \"name\": \"Nokia N70\",\n" +
            " \"width\": 176,\n" +
            " \"height\": 208,\n" +
            " \"flash_size\": $FLASH_SIZE\n" +
            "}"

    /** Builds the bundle from [firmwareZip] into [targetBundleDir] (replacing it on success;
     *  a failure leaves any existing bundle untouched). [isiText] is the modem reply table
     *  (the app's asset copy of src/qemu-ngage/isi-replies-rm84.txt). [workDir] is scratch
     *  space, emptied before and after. [onProgress] hears each stage (UI thread rules are
     *  the caller's). Throws IllegalArgumentException with a readable message on any refusal. */
    fun build(
        firmwareZip: File,
        workDir: File,
        targetBundleDir: File,
        isiText: String,
        onProgress: (String) -> Unit,
    ) {
        workDir.deleteRecursively()
        val fwDir = File(workDir, "fw")
        fwDir.mkdirs()
        try {
            onProgress("Reading the firmware zip…")
            val (core, variant) = extractFirmware(firmwareZip, fwDir)

            onProgress("Splitting the core firmware…")
            val (hdr, bin) = findSosCore(Fiasco.split(core.readBytes()))

            onProgress("Inflating the ROM…")
            val x = Xzip.unpack(hdr, bin)
            if (x.header.romBase != ROM_BASE) {
                throw IllegalArgumentException(
                    "no EKA1 ROM header (base 0x${x.header.romBase.toString(16)} at +0x8C, expected " +
                        "0x${ROM_BASE.toString(16)}): wrong core file or a failed inflate")
            }
            val rofs = x.rofs
                ?: throw IllegalArgumentException("no ROFS image found after the inflated core stream")

            onProgress("Splitting the variant firmware…")
            val rofx = findRofx(Fiasco.split(variant.readBytes()))

            onProgress("Building the NAND image…")
            val (nand, _) = Rm1Nand.build(rofs, rofx, USER_START)
            require(nand.size == FLASH_SIZE) { "built NAND is ${nand.size} bytes, not $FLASH_SIZE" }

            onProgress("Writing the bundle…")
            // staging beside the target (same folder, so the final rename is same-filesystem
            // by construction), then swapped in and verified where it landed
            val parent = targetBundleDir.parentFile
                ?: throw IllegalArgumentException("the bundle folder ${targetBundleDir.path} has no parent folder")
            parent.mkdirs()
            val staging = File(parent, targetBundleDir.name + ".building")
            staging.deleteRecursively()
            try {
                writeBundle(x.rom, nand, isiText, staging)
                installBundle(staging, targetBundleDir)
            } catch (t: Throwable) {
                staging.deleteRecursively()
                if (t is IllegalArgumentException) throw t
                throw IllegalArgumentException(
                    "writing the built bundle failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            onProgress("Done")
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** The .C0/.V05 pair out of the firmware zip (any folder depth, by file name), their
     *  SHA-256 streaming-verified against the pins as they are copied. The expected hashes
     *  are parameters only so the JVM test can use synthetic files; build() passes the pins. */
    fun extractFirmware(
        zip: File,
        outDir: File,
        expectedCoreSha256: String = CORE_SHA256,
        expectedVariantSha256: String = VARIANT_SHA256,
    ): Pair<File, File> {
        outDir.mkdirs()
        var core: File? = null
        var variant: File? = null
        try {
            ZipFile(zip).use { zf ->
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    if (e.isDirectory) continue
                    val base = e.name.replace('\\', '/').substringAfterLast('/')
                    val isCore = base.equals(CORE_NAME, ignoreCase = true)
                    val isVariant = base.equals(VARIANT_NAME, ignoreCase = true)
                    if (!isCore && !isVariant) continue
                    val dest = File(outDir, if (isCore) CORE_NAME else VARIANT_NAME)
                    if (dest.exists()) {
                        throw IllegalArgumentException("the zip holds several $base files — pick the plain firmware zip")
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    dest.outputStream().use { fos ->
                        zf.getInputStream(e).use { ins ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                digest.update(buf, 0, n)
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    val hex = digest.digest().joinToString("") { "%02x".format(it) }
                    val expected = if (isCore) expectedCoreSha256 else expectedVariantSha256
                    if (hex != expected) {
                        throw IllegalArgumentException(
                            "$base SHA-256 is $hex, expected $expected — this app builds only the " +
                                "Nokia N70 (RM-84) V5.1003.3 firmware (RM84_51003301.C0 + .V05)")
                    }
                    if (isCore) core = dest else variant = dest
                }
            }
        } catch (e: ZipException) {
            throw IllegalArgumentException(
                "that file is not a zip archive — pick the Nokia N70 firmware zip " +
                    "(the one holding RM84_51003301.C0 and .V05)")
        }
        val c = core ?: throw IllegalArgumentException(
            "no $CORE_NAME in that zip — pick the Nokia N70 (RM-84) V5.1003.3 firmware zip")
        val v = variant ?: throw IllegalArgumentException(
            "no $VARIANT_NAME in that zip — pick the Nokia N70 (RM-84) V5.1003.3 firmware zip")
        return c to v
    }

    /** The (hdr, bin) pair Xzip inflates: the one SOS*CORE record and its chunk span. */
    private fun findSosCore(parts: List<Fiasco.Part>): Pair<ByteArray, ByteArray> {
        val found = parts.filter { it.name.startsWith("SOS") && it.name.contains("CORE") && it.hdrName != null }
        if (found.size != 1) {
            throw IllegalArgumentException(
                "expected one SOS*CORE partition in the core file, found ${found.size}")
        }
        val part = found[0]
        return part.payload!! to part.bin
    }

    /** The variant's ROFx partition (_pre@01ae0000.bin for 5.1003.3; else the only _pre). */
    private fun findRofx(parts: List<Fiasco.Part>): ByteArray {
        parts.firstOrNull { it.binName == ROFX_NAME }?.let { return it.bin }
        val found = parts.filter { it.name == "_pre" && it.bin.isNotEmpty() }
        if (found.size == 1) return found[0].bin
        throw IllegalArgumentException(
            "expected the variant ROFx ($ROFX_NAME), found ${found.size} _pre partitions " +
                "(${found.joinToString(", ") { it.binName }})")
    }

    /** The bundle directory: images under rom/, the args, the modem table, the info. */
    fun writeBundle(rom: ByteArray, nand: ByteArray, isiText: String, out: File) {
        val romDir = File(out, "rom")
        romDir.mkdirs()
        File(romDir, "ROM.bin").writeBytes(rom)
        File(romDir, "nand.img").writeBytes(nand)
        File(out, "isi-replies-rm84.txt").writeText(isiText)
        File(out, "qemu-args.txt").writeText(qemuArgs().joinToString("\n") + "\n")
        File(out, "bundle.json").writeText(bundleJson())
    }

    /** Moves the staged bundle [staging] into [target] (replacing it), then verifies the
     *  files the app needs actually landed there. The rename is same-folder (staging sits
     *  beside the target), with a copy as fallback — File.renameTo refuses across mounts. */
    fun installBundle(staging: File, target: File) {
        if (target.exists()) target.deleteRecursively()
        if (!staging.renameTo(target)) {
            staging.copyRecursively(target, overwrite = true)
            staging.deleteRecursively()
        }
        val ok = File(target, "qemu-args.txt").isFile &&
            File(target, "rom/ROM.bin").let { it.isFile && it.length() > 0 } &&
            File(target, "rom/nand.img").let { it.isFile && it.length() == FLASH_SIZE.toLong() }
        if (!ok) {
            throw IllegalArgumentException(
                "the built bundle did not land intact at ${target.path} (contents: " +
                    "${target.list()?.joinToString(", ")})")
        }
    }
}
