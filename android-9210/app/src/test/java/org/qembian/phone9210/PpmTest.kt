package org.qembian.phone9210

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PpmTest {
    private fun ppm(w: Int, h: Int, rgb: ByteArray, header: String = "P6\n$w $h\n255\n"): ByteArray =
        header.toByteArray(Charsets.US_ASCII) + rgb

    @Test
    fun decodesPixels() {
        val img = Ppm.decode(ppm(2, 1, byteArrayOf(0xFF.toByte(), 0, 0, 0, 0xFF.toByte(), 0)))
        assertNotNull(img)
        img!!
        assertEquals(2, img.w)
        assertEquals(1, img.h)
        assertEquals(0xFFFF0000.toInt(), img.argb[0])
        assertEquals(0xFF00FF00.toInt(), img.argb[1])
    }

    @Test
    fun skipsCommentsAndOddWhitespace() {
        val img = Ppm.decode(ppm(1, 1, byteArrayOf(1, 2, 3), header = "P6 # the 9210's screen\n 1\t1\n255\n"))
        assertNotNull(img)
        assertEquals(0xFF010203.toInt(), img!!.argb[0])
    }

    @Test
    fun rejectsBadMagicTruncatedAndWrongMaxval() {
        assertNull(Ppm.decode(ppm(1, 1, byteArrayOf(1, 2, 3), header = "P3\n1 1\n255\n")))
        assertNull(Ppm.decode(ppm(2, 2, byteArrayOf(1, 2, 3))))
        assertNull(Ppm.decode(ppm(1, 1, byteArrayOf(1, 2, 3), header = "P6\n1 1\n100\n")))
        assertNull(Ppm.decode(byteArrayOf()))
    }
}
