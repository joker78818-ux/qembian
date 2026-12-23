package org.qembian.phonen70

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** tools/fiasco.py on synthetic containers (the format is in Fiasco.kt's doc): a record with
 *  a payload, data chunks with a gap, and a chunk before any record (the _pre partition). */
class FiascoTest {
    private fun u32be(v: Int): ByteArray =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun block(marker: Int, tag: Int, desc: ByteArray, data: ByteArray): ByteArray =
        byteArrayOf(marker.toByte(), 1, tag.toByte(), desc.size.toByte()) + desc +
            byteArrayOf(0xAA.toByte()) + data

    private fun recordDesc(name: String, size: Int, loc: Int): ByteArray {
        val d = ByteArray(45)
        val nb = name.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(nb, 0, d, 20, nb.size)
        System.arraycopy(u32be(size), 0, d, 37, 4)
        System.arraycopy(u32be(loc), 0, d, 41, 4)
        return d
    }

    private fun chunkDesc(size: Int, loc: Int): ByteArray {
        val d = ByteArray(14)
        System.arraycopy(u32be(size), 0, d, 6, 4)
        System.arraycopy(u32be(loc), 0, d, 10, 4)
        return d
    }

    private fun container(vararg blocks: ByteArray): ByteArray {
        var out = byteArrayOf(0x42) + u32be(0)
        for (b in blocks) out += b
        return out
    }

    private fun latin(s: String): ByteArray = s.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun splitsRecordPayloadChunksGapsAndPre() {
        val data = container(
            block(0x54, 0x17, chunkDesc(4, 0x100), latin("pre!")),
            block(0x5D, 0x27, recordDesc("SOS*CORE", 4, 0x70000), latin("HDR!")),
            block(0x54, 0x17, chunkDesc(8, 0x70400), latin("12345678")),
            block(0x54, 0x17, chunkDesc(2, 0x70410), latin("AB")),
        )
        val parts = Fiasco.split(data)
        assertEquals(2, parts.size)

        val pre = parts[0]
        assertEquals("_pre", pre.name)
        assertNull(pre.payload)
        assertEquals(0x100, pre.binLoc)
        assertArrayEquals(latin("pre!"), pre.bin)

        val core = parts[1]
        assertEquals("SOS*CORE", core.name)
        assertEquals(0x70000, core.loc)
        assertEquals(4, core.size)
        assertArrayEquals(latin("HDR!"), core.payload)
        assertEquals(0x70400, core.binLoc)
        val expectBin = latin("12345678") + ByteArray(8) { 0xFF.toByte() } + latin("AB")
        assertArrayEquals(expectBin, core.bin)
        assertEquals("SOS*CORE@00070400.bin", core.binName)
        assertEquals("SOS*CORE@00070000.hdr", core.hdrName)
    }

    @Test
    fun skipsHeaderPaddingToFirstMarker() {
        val data = byteArrayOf(0x42) + u32be(3) + byteArrayOf(0, 0, 0) +
            block(0x54, 0x17, chunkDesc(2, 0x40), latin("xy"))
        val parts = Fiasco.split(data)
        assertEquals(1, parts.size)
        assertArrayEquals(latin("xy"), parts[0].bin)
    }

    @Test
    fun devChunksFormTheirOwnPartition() {
        val devDesc = ByteArray(21)
        System.arraycopy(u32be(3), 0, devDesc, 13, 4)
        System.arraycopy(u32be(0x2000), 0, devDesc, 17, 4)
        devDesc[8] = 8
        val data = container(block(0x54, 0x30, devDesc, latin("dev")))
        val parts = Fiasco.split(data)
        assertEquals(1, parts.size)
        assertEquals("_dev08", parts[0].name)
        assertEquals(0x2000, parts[0].binLoc)
        assertArrayEquals(latin("dev"), parts[0].bin)
    }

    @Test
    fun rejectsDesyncAndUnknownTag() {
        val badNsub = container(byteArrayOf(0x54, 2, 0x17, 14) + ByteArray(14) + byteArrayOf(0))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            Fiasco.split(badNsub)
        }.message!!.contains("desync"))

        val badTag = container(block(0x54, 0x99, ByteArray(4), ByteArray(0)))
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            Fiasco.split(badTag)
        }.message!!.contains("unknown tag"))
    }

    @Test
    fun trailingRecordWithHugeSizeEndsTheChain() {
        // tools/fiasco.py reads size/location UNSIGNED: a trailing key/cert record whose
        // "size" >= 0x80000000 simply ends the block chain past EOF. The real RM84 .C0
        // has one at file offset 0x488c3b — reading it signed desynced the on-phone
        // build mid-file ("negative size/location", reported on device 2026-12-23).
        val data = container(
            block(0x5D, 0x27, recordDesc("SOS*CORE", 4, 0x70000), latin("HDR!")),
            block(0x54, 0x17, chunkDesc(2, 0x70400), latin("AB")),
            block(0x5D, 0x28, recordDesc("CERT", 0x90000000.toInt(), 0), latin("xy")),
        )
        val parts = Fiasco.split(data)
        assertEquals(2, parts.size)
        assertEquals("SOS*CORE", parts[0].name)
        assertArrayEquals(latin("AB"), parts[0].bin)
        assertEquals("CERT", parts[1].name)
        // the payload is clamped at EOF, as the tool's slice is
        assertArrayEquals(latin("xy"), parts[1].payload)
    }
}
