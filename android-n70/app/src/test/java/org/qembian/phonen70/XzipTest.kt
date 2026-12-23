package org.qembian.phonen70

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/** eka1/tools/xzip_core.py on synthetic partitions, built the same way as
 *  eka1/test_xzip_core.py (a fake ROM deflated raw, the stream starting at partition
 *  offset 0x3D0), plus the ROFS-behind-the-stream case. */
class XzipTest {
    private fun putU32le(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun fakeRom(size: Int = 0x10000): ByteArray {
        val r = ByteArray(size)
        putU32le(r, 0, 0xEA000086.toInt()) // reset vector branch
        val fields = intArrayOf(
            0x50000000, size, 0x50000100, 0x80000000.toInt(), 0x80400000.toInt(),
            0x50000200, 0x50000300, 0)
        for ((i, f) in fields.withIndex()) putU32le(r, 0x8C + 4 * i, f)
        return r
    }

    private fun deflateRaw(data: ByteArray): ByteArray {
        val deflater = Deflater(9, true)
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(chunk)
            if (n > 0) out.write(chunk, 0, n) else break
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun partition(img: ByteArray, tail: ByteArray = ByteArray(0)): Pair<ByteArray, ByteArray> {
        val stream = deflateRaw(ByteArray(Xzip.ROM_SKIP) + img)
        val magic = byteArrayOf(0xA3.toByte(), 0x95.toByte(), 0x97.toByte(), 0x80.toByte())
        val part = magic + ByteArray(Xzip.STREAM_START - 4) + stream + tail
        return part.copyOfRange(0, Xzip.HDR_SIZE) to part.copyOfRange(Xzip.HDR_SIZE, part.size)
    }

    @Test
    fun unpacksRom() {
        val img = fakeRom()
        val (hdr, body) = partition(img)
        val res = Xzip.unpack(hdr, body)
        assertArrayEquals(img, res.rom.copyOf(img.size))
        assertEquals(0x50000000, res.header.romBase)
        assertNull(res.rofs)
    }

    @Test
    fun padsToRomSize() {
        val img = fakeRom(0x20000).copyOf(0x18000) // the stream holds less than rom_size
        val (hdr, body) = partition(img)
        val res = Xzip.unpack(hdr, body)
        assertEquals(0x20000, res.rom.size)
        assertArrayEquals(img, res.rom.copyOf(img.size))
    }

    @Test
    fun findsRofsAfterTheStream() {
        val img = fakeRom()
        val stream = deflateRaw(ByteArray(Xzip.ROM_SKIP) + img)
        val magic = byteArrayOf(0xA3.toByte(), 0x95.toByte(), 0x97.toByte(), 0x80.toByte())
        val head = magic + ByteArray(Xzip.STREAM_START - 4) + stream
        val rofsChunk = ByteArray(0x30 + 8)
        "ROFS".toByteArray(Charsets.US_ASCII).copyInto(rofsChunk)
        putU32le(rofsChunk, 0x24, rofsChunk.size)
        "ROFSBODY".toByteArray(Charsets.US_ASCII).copyInto(rofsChunk, 0x30)
        val padLen = ((head.size + 0xFFFF) and 0xFFFF.inv()) - head.size
        val tail = ByteArray(padLen) { 0xFF.toByte() } + rofsChunk
        val part = head + tail
        val res = Xzip.unpack(
            part.copyOfRange(0, Xzip.HDR_SIZE), part.copyOfRange(Xzip.HDR_SIZE, part.size))
        assertArrayEquals(rofsChunk, res.rofs)
    }

    @Test
    fun rejectsBadRecord() {
        val (hdr, body) = partition(fakeRom())
        val badMagic = hdr.copyOf()
        badMagic[0] = 0
        assertThrows(Xzip.XzipError::class.java) { Xzip.unpack(badMagic, body) }
        assertThrows(Xzip.XzipError::class.java) { Xzip.unpack(hdr.copyOf(hdr.size - 1), body) }
    }

    @Test
    fun rejectsNonRom() {
        val (hdr, body) = partition(ByteArray(0x10000))
        assertThrows(Xzip.XzipError::class.java) { Xzip.unpack(hdr, body) }
    }
}
