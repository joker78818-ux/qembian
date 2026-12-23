package org.qembian.phonen70

/** Splits a Nokia BB5 firmware file (.C0/.V05, the "B2" FIASCO container) into partitions —
 *  a port of tools/fiasco.py with the same semantics (the desktop pipeline's first step).
 *
 *  Layout: `B2 <u32be hdrlen> ... header ...` then a chain of blocks
 *  `<marker 0x54|0x5D> <nsub=1> <tag> <len> <desc[len]> <ck8> <data[size]>`:
 *    tag 0x27 (marker 0x5D, len 45): partition record — desc = sha1[20] name[12] ck[5]
 *        size u32be @37, location u32be @41; the data after the record is its payload (the
 *        partition's header blob, written as the .hdr file by the tool).
 *    tag 0x28 (marker 0x5D, len 67): same first 45 bytes (key/cert records).
 *    tag 0x17 (marker 0x54, len 14): data chunk — desc[6:10] size, desc[10:14] flash location.
 *    tag 0x2E (len 25): data chunk — size u32be @17, location u32be @21.
 *    tag 0x30 (marker 0x54, len 21): chunk of its own block device — desc[8] device number,
 *        size @13, location @17; forms a `_devNN` pseudo-partition.
 *  Chunks following a record belong to that partition; chunks before any record belong to
 *  `_pre`. A partition's image is its chunks laid out at their flash locations over an
 *  0xFF-filled span [min loc, max end).
 *
 *  Size/location are UNSIGNED u32, exactly as the tool reads them. That matters on the
 *  real RM84 .C0: a trailing key/cert record (at file offset 0x488c3b) carries a "size"
 *  >= 0x80000000, where the tool simply advances past EOF and the block chain ends — a
 *  signed reading calls it a negative size and desyncs mid-file. Likewise a record
 *  payload is clamped at EOF, as the tool's m[q:q+sz] slice is.
 *
 *  Pure Kotlin over a byte array: unit-tested on the JVM (FiascoTest) with synthetic
 *  containers built byte by byte. */
object Fiasco {

    class Part(
        val name: String,
        val loc: Int,
        val size: Int,
        val payload: ByteArray?,
        val binLoc: Int,
        val bin: ByteArray,
    ) {
        private val stem: String get() = name.replace('+', '_').replace('/', '_')

        /** `SOS*CORE@00070400.bin` — binLoc is the span's first flash location. */
        val binName: String get() = "%s@%08x.bin".format(stem, binLoc)

        /** `SOS*CORE@00070000.hdr` when the record carried a payload, else null. */
        val hdrName: String?
            get() = if (payload != null && payload.isNotEmpty()) "%s@%08x.hdr".format(stem, loc) else null
    }

    private class Acc(val name: String, val loc: Int, val size: Int) {
        val chunks = mutableListOf<LongArray>() // [flash loc, file offset, size] (unsigned)
        var payload: LongArray? = null          // [file offset, size]
    }

    fun split(data: ByteArray): List<Part> {
        val accs = mutableListOf<Acc>()
        var cur: Acc? = null
        val start = (u32be(data, 1).toLong() and 0xFFFFFFFFL) + 5
        var p = if (start >= data.size) data.size else start.toInt()
        // header may be followed by padding up to the first marker (tools/fiasco.py)
        while (p < data.size && data[p] != 0x54.toByte() && data[p] != 0x5D.toByte()) p++
        while (p < data.size) {
            if (p + 4 > data.size) {
                throw IllegalArgumentException("desync at 0x${p.toString(16)}: truncated block header")
            }
            val marker = data[p].toInt() and 0xFF
            val nsub = data[p + 1].toInt() and 0xFF
            if ((marker != 0x54 && marker != 0x5D) || nsub != 1) {
                val hex = data.copyOfRange(p, minOf(p + 16, data.size))
                    .joinToString("") { "%02x".format(it) }
                throw IllegalArgumentException("desync at 0x${p.toString(16)}: $hex")
            }
            val tag = data[p + 2].toInt() and 0xFF
            val ln = data[p + 3].toInt() and 0xFF
            val desc = p + 4
            val q = desc + ln + 1
            if (q > data.size) {
                throw IllegalArgumentException("truncated FIASCO block at 0x${p.toString(16)}")
            }
            val size: Long
            val loc: Long
            val name: String?
            when {
                tag == 0x27 || tag == 0x28 -> {
                    requireDesc(ln >= 45, tag, p)
                    size = u32be(data, desc + 37).toLong() and 0xFFFFFFFFL
                    loc = u32be(data, desc + 41).toLong() and 0xFFFFFFFFL
                    name = cString(data, desc + 20, 12)
                }
                tag == 0x17 -> {
                    requireDesc(ln >= 14, tag, p)
                    size = u32be(data, desc + 6).toLong() and 0xFFFFFFFFL
                    loc = u32be(data, desc + 10).toLong() and 0xFFFFFFFFL
                    name = null
                }
                tag == 0x2E -> {
                    requireDesc(ln >= 25, tag, p)
                    size = u32be(data, desc + 17).toLong() and 0xFFFFFFFFL
                    loc = u32be(data, desc + 21).toLong() and 0xFFFFFFFFL
                    name = null
                }
                tag == 0x30 && ln >= 21 -> {
                    size = u32be(data, desc + 13).toLong() and 0xFFFFFFFFL
                    loc = u32be(data, desc + 17).toLong() and 0xFFFFFFFFL
                    name = "_dev%02x".format(data[desc + 8].toInt() and 0xFF)
                }
                else -> throw IllegalArgumentException(
                    "unknown tag 0x${tag.toString(16)} at 0x${p.toString(16)}")
            }
            if (tag == 0x27 || tag == 0x28) {
                val acc = Acc(name!!, loc.toInt(), size.toInt())
                acc.payload = longArrayOf(q.toLong(), size)
                accs.add(acc)
                cur = acc
            } else if (name != null) {
                val dev = accs.firstOrNull { it.name == name } ?: Acc(name, 0, 0).also { accs.add(it) }
                dev.chunks.add(longArrayOf(loc, q.toLong(), size))
            } else {
                if (cur == null) {
                    cur = Acc("_pre", 0, 0)
                    accs.add(cur)
                }
                cur!!.chunks.add(longArrayOf(loc, q.toLong(), size))
            }
            // the tool advances p = q + size and the chain ends when that passes EOF
            val next = q.toLong() + size
            p = if (next >= data.size) data.size else next.toInt()
        }
        return accs.map { acc ->
            val payload = acc.payload?.let { (off, sz) ->
                // clamped at EOF, as the tool's m[q:q+sz] slice is (a trailing record's payload)
                val end = minOf(off + sz, data.size.toLong())
                data.copyOfRange(off.toInt(), end.toInt())
            }
            if (acc.chunks.isEmpty()) {
                Part(acc.name, acc.loc, acc.size, payload, 0, ByteArray(0))
            } else {
                var lo = Long.MAX_VALUE
                var hi = 0L
                for ((cl, off, sz) in acc.chunks) {
                    if (cl < lo) lo = cl
                    if (cl + sz > hi) hi = cl + sz
                }
                val span = hi - lo
                if (span > Int.MAX_VALUE) {
                    throw IllegalArgumentException(
                        "partition ${acc.name} spans $span bytes — not a real FIASCO partition")
                }
                val bin = ByteArray(span.toInt()) { 0xFF.toByte() }
                for ((cl, off, sz) in acc.chunks) {
                    // clamped like the tool's slice (a chunk past EOF contributes what is there)
                    val avail = minOf(sz, data.size.toLong() - off)
                    if (avail > 0) {
                        System.arraycopy(data, off.toInt(), bin, (cl - lo).toInt(), avail.toInt())
                    }
                }
                Part(acc.name, acc.loc, acc.size, payload, lo.toInt(), bin)
            }
        }
    }

    private fun requireDesc(ok: Boolean, tag: Int, at: Int) {
        if (!ok) {
            throw IllegalArgumentException(
                "tag 0x${tag.toString(16)} at 0x${at.toString(16)}: descriptor too short")
        }
    }

    private fun u32be(b: ByteArray, off: Int): Int {
        if (off < 0 || off + 4 > b.size) {
            throw IllegalArgumentException("read past the end of the firmware file at 0x${off.toString(16)}")
        }
        return ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)
    }

    /** desc[20:32] with trailing NULs stripped, latin1 (tools/fiasco.py). */
    private fun cString(b: ByteArray, off: Int, len: Int): String {
        var end = off + len
        while (end > off && b[end - 1] == 0.toByte()) end--
        return String(b, off, end - off, Charsets.ISO_8859_1)
    }
}
