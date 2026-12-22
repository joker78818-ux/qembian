package org.qembian.phone9210

/** A decoded screendump picture: w*h ARGB pixels, row-major. */
class PpmImage(val w: Int, val h: Int, val argb: IntArray)

/** The binary PPM (P6) QEMU's screendump writes, decoded. Kept free of android.* so the unit tests
 *  can run it on the JVM (the Activity wraps the pixels in a Bitmap). */
object Ppm {
    /** Decodes a P6 dump: the magic and the width/height/maxval tokens separated by whitespace
     *  (comments #... allowed between them), one whitespace byte, then w*h*3 RGB bytes. Null for
     *  anything else: a half-written dump (polled while QEMU writes it), a different maxval, junk. */
    fun decode(data: ByteArray): PpmImage? {
        var pos = 0

        fun isSpace(b: Int) = b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code

        fun token(): String? {
            while (pos < data.size) {
                val b = data[pos].toInt() and 0xff
                if (b == '#'.code) {
                    while (pos < data.size && (data[pos].toInt() and 0xff) != '\n'.code) pos++
                } else if (isSpace(b)) {
                    pos++
                } else {
                    break
                }
            }
            val start = pos
            while (pos < data.size) {
                val b = data[pos].toInt() and 0xff
                if (isSpace(b) || b == '#'.code) break
                pos++
            }
            return if (pos > start) String(data, start, pos - start, Charsets.US_ASCII) else null
        }

        if (token() != "P6") return null
        val w = token()?.toIntOrNull() ?: return null
        val h = token()?.toIntOrNull() ?: return null
        val maxv = token()?.toIntOrNull() ?: return null
        if (w <= 0 || h <= 0 || maxv != 255) return null
        // the single whitespace byte after maxval (a CRLF pair counts as one)
        if (pos >= data.size) return null
        pos++
        if (pos < data.size && (data[pos - 1].toInt() and 0xff) == '\r'.code &&
            (data[pos].toInt() and 0xff) == '\n'.code) {
            pos++
        }
        if (data.size - pos < w * h * 3) return null
        val argb = IntArray(w * h)
        var p = pos
        for (i in argb.indices) {
            val r = data[p].toInt() and 0xff
            val g = data[p + 1].toInt() and 0xff
            val b = data[p + 2].toInt() and 0xff
            argb[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            p += 3
        }
        return PpmImage(w, h, argb)
    }
}
