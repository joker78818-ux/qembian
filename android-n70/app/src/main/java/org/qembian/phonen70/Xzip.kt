package org.qembian.phonen70

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Inflates a BB5 phone's compressed core into the plain EKA1 XIP ROM image (and the plain
 *  ROFS behind it) — a port of eka1/tools/xzip_core.py with the same checks and outputs.
 *
 *  Format (from SOS_XZIP's code, tools/xzip_core.py): the partition is hdr (0x400 bytes,
 *  record magic A3 95 97 80) + bin; the first 0x3D0 bytes are used unchanged by the boot
 *  loader, then a single raw DEFLATE stream (no zlib/gzip wrapper, 32 KB window) inflates
 *  from partition offset 0x3D0 — `Inflater(true)` here. Its first 0x30 output bytes are
 *  zero, then the ROM (branch reset vector, TRomHeader at +0x8C). After the stream: 0xFF
 *  fill, then a plain ROFS image ('ROFS' magic, size at +0x24) on a 64 KB boundary. The
 *  ROM is zero-padded to rom_size. Pure Kotlin (+ java.util.zip): unit-tested on the JVM
 *  (XzipTest) with synthetic partitions built the same way as eka1/test_xzip_core.py. */
object Xzip {
    const val HDR_SIZE = 0x400
    const val STREAM_START = 0x3D0
    const val ROM_SKIP = 0x30

    private val HDR_MAGIC = byteArrayOf(0xA3.toByte(), 0x95.toByte(), 0x97.toByte(), 0x80.toByte())

    class XzipError(message: String) : Exception(message)

    data class Header(
        val romBase: Int, val romSize: Int, val root: Int, val kernData: Int,
        val kernLimit: Int, val primary: Int, val secondary: Int, val checksum: Int,
    )

    class Result(val rom: ByteArray, val header: Header, val streamEnd: Int, val rofs: ByteArray?)

    /** EKA1 TRomHeader at 0x8C, or null (same validity rules as the tool). */
    fun eka1Header(d: ByteArray): Header? {
        if (d.size < 0x100) return null
        val base = u32le(d, 0x8C)
        val size = u32le(d, 0x90)
        val root = u32le(d, 0x94)
        val kernData = u32le(d, 0x98)
        val kernLimit = u32le(d, 0x9C)
        val primary = u32le(d, 0xA0)
        val secondary = u32le(d, 0xA4)
        val checksum = u32le(d, 0xA8)
        if ((base and 0xFFF) != 0) return null
        val sizeU = size.toUInt()
        if (sizeU < 0x1000u || sizeU > 0x8000000u) return null
        val lo = base.toUInt()
        val hi = lo + sizeU
        if (root.toUInt() < lo || root.toUInt() >= hi) return null
        if (primary.toUInt() < lo || primary.toUInt() >= hi) return null
        return Header(base, size, root, kernData, kernLimit, primary, secondary, checksum)
    }

    fun unpack(hdr: ByteArray, body: ByteArray): Result {
        if (hdr.size != HDR_SIZE || !hdr.copyOfRange(0, 4).contentEquals(HDR_MAGIC)) {
            throw XzipError("not a 0x400-byte FIASCO partition record (magic A3 95 97 80)")
        }
        val part = hdr + body
        val inflater = Inflater(true)
        val out = ByteArrayOutputStream()
        var finished = false
        var remaining = 0
        try {
            inflater.setInput(part, STREAM_START, part.size - STREAM_START)
            val buf = ByteArray(65536)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (inflater.needsDictionary()) {
                    throw XzipError("deflate stream needs a preset dictionary")
                } else {
                    break
                }
            }
            finished = inflater.finished()
            remaining = inflater.remaining
        } catch (e: DataFormatException) {
            throw XzipError("no raw deflate stream at partition offset 0x3D0: ${e.message}")
        } finally {
            inflater.end()
        }
        if (!finished) {
            throw XzipError("deflate stream does not end (truncated input?)")
        }
        val end = part.size - remaining
        val inflated = out.toByteArray()
        if (inflated.size < ROM_SKIP + 0x100 || (0 until ROM_SKIP).any { inflated[it] != 0.toByte() }) {
            throw XzipError("inflated data does not start with 0x30 zero bytes")
        }
        val rom0 = inflated.copyOfRange(ROM_SKIP, inflated.size)
        val h = eka1Header(rom0) ?: throw XzipError("no EKA1 TRomHeader at ROM+0x8C")
        if ((u32le(rom0, 0) ushr 24) != 0xEA) {
            throw XzipError("ROM does not start with a branch (reset vector)")
        }
        if (rom0.size.toUInt() > h.romSize.toUInt()) {
            throw XzipError("inflated ROM 0x${rom0.size.toString(16).uppercase()} is larger than " +
                "rom_size 0x${h.romSize.toString(16).uppercase()}")
        }
        val rom = rom0.copyOf(h.romSize) // zero-padded to rom_size, as the tool does
        var rofs: ByteArray? = null
        var off = (end + 0xFFFF) and 0xFFFF.inv()
        while (off + 0x30 <= part.size) {
            if (part[off] == 0x52.toByte() && part[off + 1] == 0x4F.toByte() &&
                part[off + 2] == 0x46.toByte() && part[off + 3] == 0x53.toByte()) {
                val size = u32le(part, off + 0x24)
                if (size >= 0 && off.toLong() + size.toLong() <= part.size) {
                    rofs = part.copyOfRange(off, off + size)
                }
                break
            }
            var notFF = false
            val blkEnd = minOf(off + 0x10000, part.size)
            var i = off
            while (i < blkEnd) {
                if (part[i] != 0xFF.toByte()) {
                    notFF = true
                    break
                }
                i++
            }
            if (notFF) break // something else, not a ROFS on this boundary
            off += 0x10000
        }
        return Result(rom, h, end, rofs)
    }

    private fun u32le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
}
