package org.qembian.phonen70

/** Builds the Nokia NAND image for -M nokian70 (Samsung 0xEC/0x76 as modelled by the board:
 *  4096 blocks x 32 pages x (512 main + 16 spare) bytes) — a port of eka1/tools/rm1_nand.py
 *  with the same layout and the same bytes out.
 *
 *  Layout: pages 0x100–0x101 hold the 32-record partition TOC (32-byte records: u32le start,
 *  u32le size, name[12] at +20 — mednand.pdd reads "SOS-ROFS"/"SOS-USER" from it);
 *  0x00100000 SOS-ROFS (the core ROFS; the variant ROFx sits at its iMaxImageSize, header
 *  +0x2C); SOS-USER (C:) blank at the caller's start (N70: 0x2600000). Pages with data carry
 *  the controller ECC in spare bytes 6..8 (main) and 9..10 (spare 0..2); erased pages stay
 *  all 0xFF. The ROFx rebase (H-rm36-rofx-rebase) is ported too: a ROFx built against a
 *  slightly different core has its core references moved to the matching core entries.
 *
 *  Kotlin only (no numpy): the ECC is linear, so a page's ECC is the XOR of per-byte
 *  contributions — base[b] (the single byte's ECC at index 0, low 3 bits) plus, for
 *  odd-popcount bytes, the index mask (bits 3..11 of the bit address from the position).
 *  That is exactly eka1/tools/rm1_nand.py's vectorised ecc_pages, and equals its bit-by-bit
 *  reference ecc() (checked in Rm1NandTest against the shared 6630 vector). */
object Rm1Nand {
    const val PAGE = 512
    const val OOB = 16
    const val PPB = 32
    const val BLOCKS = 4096
    const val RESERVED = 0x4C
    const val RAW = PAGE + OOB
    const val BLOCK = PAGE * PPB
    const val SIZE = BLOCKS * PPB * RAW
    const val TOC_PAGE = 0x100
    const val ROFS_START = 0x00100000
    const val USER_START = 0x01000000
    const val USER_END = (BLOCKS - RESERVED) * BLOCK
    const val REBASE_WINDOW = 0x1000

    data class Record(val name: String, val start: Int, val size: Int)

    class Entry(val offset: Int, val name: String, val size: Int, val addr: Int, val uids: ByteArray)

    /** The controller ECC register for these bytes, bit by bit (the reference form). */
    fun ecc(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        var lo = 0
        var hi = 0
        for (i in off until off + len) {
            val b = data[i].toInt() and 0xFF
            for (bit in 0 until 8) {
                if ((b shr bit) and 1 == 1) {
                    val a = (i - off) * 8 + bit
                    for (k in 0 until 12) {
                        if ((a shr k) and 1 == 1) lo = lo xor (1 shl k) else hi = hi xor (1 shl k)
                    }
                }
            }
        }
        return lo or (hi shl 16)
    }

    // ecc(bytes([b])) at index 0, keeping only the k<3 bits (the rest is index-dependent)
    private val eccBase = IntArray(256) { b -> ecc(byteArrayOf(b.toByte())) and 0x00070007 }
    private val eccOdd = IntArray(256) { b -> Integer.bitCount(b) and 1 }
    private val eccIdxMask = IntArray(PAGE) { i ->
        (i shl 3) or (((~i) and 0x1FF) shl 19)
    }

    /** ecc() of one 512-byte page (the vectorised form, ecc_pages in the tool). */
    fun eccPage(page: ByteArray, off: Int = 0): Int {
        var acc = 0
        for (i in 0 until PAGE) {
            val b = page[off + i].toInt() and 0xFF
            acc = acc xor eccBase[b]
            if (eccOdd[b] == 1) acc = acc xor eccIdxMask[i]
        }
        return acc
    }

    fun eccPack(r: Int): ByteArray = byteArrayOf(
        (r and 0xFF).toByte(),
        ((r ushr 16) and 0xFF).toByte(),
        (((r ushr 8) and 0x0F) or ((r ushr 20) and 0xF0)).toByte(),
    )

    fun spareForEcc(r: Int): ByteArray {
        val sp = ByteArray(OOB) { 0xFF.toByte() }
        eccPack(r).copyInto(sp, 6)
        // bytes 0..2 are still 0xFF here, exactly as in the tool
        eccPack(ecc(sp, 0, 3)).copyInto(sp, 9, 0, 2)
        return sp
    }

    /** Two pages: 32 records of 32 bytes, unused 0xFF. */
    fun toc(records: List<Record>): ByteArray {
        val t = ByteArray(2 * PAGE) { 0xFF.toByte() }
        for ((i, rec) in records.withIndex()) {
            val r = ByteArray(32)
            putU32le(r, 0, rec.start)
            putU32le(r, 4, rec.size)
            val name = rec.name.toByteArray(Charsets.US_ASCII)
            System.arraycopy(name, 0, r, 20, minOf(12, name.size))
            System.arraycopy(r, 0, t, i * 32, 32)
        }
        return t
    }

    /** The file entries of the ROFS/ROFx header at img[hdr:]: (entry offset, name, size,
     *  address, uids). Entry: u16 iStructSize, 16-byte checked uids, u8 iNameOffset,
     *  u8 iAtt, u32 iFileSize @+0x14, u32 iFileAddress @+0x18, u8 iAttExtra,
     *  u8 iNameLength @+0x1D, name UTF-16LE @+0x1E; entries 4-byte aligned, 0 = padding. */
    fun rofsEntries(img: ByteArray, hdr: Int): List<Entry> {
        if (hdr + 0x14 > img.size) return emptyList()
        val base = u32le(img, hdr + 0x08) - 0x30
        val feOff = u32le(img, hdr + 0x10)
        val feSize = u32le(img, hdr + 0x14)
        val p0 = hdr.toLong() + feOff.toLong() - base.toLong()
        val end = p0 + feSize.toLong()
        if (!(hdr + 0x30L <= p0 && p0 <= end && end <= img.size)) {
            return emptyList() // no directory inside the image: nothing to list
        }
        var p = p0.toInt()
        val endI = end.toInt()
        val out = mutableListOf<Entry>()
        while (p + 2 <= endI) {
            val sz = u16le(img, p)
            if (sz < 0x1E || p + sz > endI) {
                p = (p + 4) and 0xFFFFFFFC.inv()
                continue
            }
            val size = u32le(img, p + 0x14)
            val addr = u32le(img, p + 0x18)
            val nameLen = img[p + 0x1D].toInt() and 0xFF
            val nameEnd = minOf(p + 0x1E + 2 * nameLen, img.size)
            val name = String(img, p + 0x1E, (nameEnd - (p + 0x1E)).coerceAtLeast(0), Charsets.UTF_16LE)
            out.add(Entry(p, name, size, addr, img.copyOfRange(p + 2, p + 0x12)))
            p = (p + sz + 3) and -4
        }
        return out
    }

    /** (rofx with core references moved to the core's own entries, count moved). */
    fun rebaseRofx(rofs: ByteArray, rofx: ByteArray): Pair<ByteArray, Int> {
        if (!startsWith(rofs, "ROFS") || !startsWith(rofx, "ROFx")) return rofx to 0
        val maxSize = u32le(rofs, 0x2C)
        val core = mutableMapOf<Key, MutableList<Int>>()
        for (e in rofsEntries(rofs, 0)) {
            core.getOrPut(Key.of(e)) { mutableListOf() }.add(e.addr)
        }
        val out = rofx.copyOf()
        var moved = 0
        for (e in rofsEntries(rofx, 0)) {
            if (e.addr.toUInt() >= maxSize.toUInt() || e.size == 0) continue
            val cands = core[Key.of(e)] ?: emptyList()
            if (e.addr in cands) continue
            val near = cands.filter { c ->
                val d = c.toUInt() - e.addr.toUInt()
                d > 0u && d <= REBASE_WINDOW.toUInt()
            }
            if (near.isEmpty()) {
                throw IllegalArgumentException(
                    "ROFx entry '${e.name}' (0x${e.size.toString(16)} bytes at 0x${e.addr.toString(16)}): " +
                        "no core file matches it")
            }
            putU32le(out, e.offset + 0x18, near.min())
            moved++
        }
        return out to moved
    }

    /** [(byte offset, data)] to overlay, TOC records. Throws like the tool on a bad layout. */
    fun layout(rofs: ByteArray, rofx: ByteArray, userStart: Int = USER_START): Pair<List<Pair<Int, ByteArray>>, List<Record>> {
        val parts = mutableListOf(ROFS_START to rofs)
        var end = ROFS_START.toLong() + rofs.size
        if (rofx.isNotEmpty()) {
            val maxSize = if (rofs.size >= 0x30 && startsWith(rofs, "ROFS")) u32le(rofs, 0x2C) else 0
            if (maxSize.toUInt() < rofs.size.toUInt()) {
                throw IllegalArgumentException(
                    "the ROFS iMaxImageSize 0x${maxSize.toString(16)} is smaller than the image 0x${rofs.size.toString(16)}")
            }
            val at = ROFS_START.toLong() + maxSize.toLong()
            val (rebased, _) = rebaseRofx(rofs, rofx)
            parts.add(at.toInt() to rebased)
            end = at + rebased.size
        }
        if (userStart % BLOCK != 0 || !(ROFS_START < userStart && userStart < USER_END)) {
            throw IllegalArgumentException("SOS-USER at 0x${userStart.toString(16)}: not a block inside the chip")
        }
        if (end > userStart) {
            throw IllegalArgumentException(
                "ROFS + ROFx end at 0x${end.toString(16)}, past SOS-USER at 0x${userStart.toString(16)}")
        }
        if (end > Int.MAX_VALUE) {
            throw IllegalArgumentException("image too large")
        }
        val recs = listOf(
            Record("SOS-ROFS", ROFS_START, (end - ROFS_START).toInt()),
            Record("SOS-USER", userStart, USER_END - userStart),
        )
        parts.add(0, TOC_PAGE * PAGE to toc(recs))
        return parts to recs
    }

    /** The full chip image (SIZE bytes) and the TOC records: pages with data get their ECC
     *  spare, erased pages stay all 0xFF — the tool's build(). */
    fun build(rofs: ByteArray, rofx: ByteArray = ByteArray(0), userStart: Int = USER_START): Pair<ByteArray, List<Record>> {
        val (parts, recs) = layout(rofs, rofx, userStart)
        val out = ByteArray(SIZE) { 0xFF.toByte() }
        val page = ByteArray(PAGE)
        for (pg in 0 until BLOCKS * PPB) {
            java.util.Arrays.fill(page, 0xFF.toByte())
            val base = pg * PAGE
            for ((at, data) in parts) {
                val s = maxOf(at, base)
                val e = minOf(at + data.size, base + PAGE)
                if (s < e) System.arraycopy(data, s - at, page, s - base, e - s)
            }
            var used = false
            for (b in page) {
                if (b != 0xFF.toByte()) {
                    used = true
                    break
                }
            }
            if (used) {
                val dest = pg * RAW
                System.arraycopy(page, 0, out, dest, PAGE)
                System.arraycopy(spareForEcc(eccPage(page)), 0, out, dest + PAGE, OOB)
            }
        }
        return out to recs
    }

    private class Key(val name: String, val size: Int, val uids: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Key && name == other.name && size == other.size && uids.contentEquals(other.uids)

        override fun hashCode(): Int = 31 * (31 * name.hashCode() + size) + uids.contentHashCode()

        companion object {
            fun of(e: Entry) = Key(e.name, e.size, e.uids)
        }
    }

    private fun startsWith(b: ByteArray, magic: String): Boolean {
        if (b.size < magic.length) return false
        for (i in magic.indices) {
            if (b[i] != magic[i].code.toByte()) return false
        }
        return true
    }

    private fun u16le(b: ByteArray, off: Int): Int {
        if (off < 0 || off + 2 > b.size) throw IllegalArgumentException("read past the end at 0x${off.toString(16)}")
        return (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32le(b: ByteArray, off: Int): Int {
        if (off < 0 || off + 4 > b.size) throw IllegalArgumentException("read past the end at 0x${off.toString(16)}")
        return (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun putU32le(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}
