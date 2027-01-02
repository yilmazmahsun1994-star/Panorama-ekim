package app.panorama13mp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExifBlockTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `EXIF parçası önündeki parçalar atlanarak bulunur`() {
        val app0 = bytes(0xFF, 0xE0, 0, 4, 1, 2)
        val exif = bytes(0xFF, 0xE1, 0, 10) + "Exif".toByteArray() + bytes(0, 0, 7, 9)
        val rest = bytes(0xFF, 0xDA, 0, 2, 0, 0, 0, 0, 0, 0)
        assertArrayEquals(exif, ExifBlock.extract(bytes(0xFF, 0xD8) + app0 + exif + rest))
    }

    @Test
    fun `EXIF yoksa null`() {
        assertNull(ExifBlock.extract(bytes(0xFF, 0xD8, 0xFF, 0xDA, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0)))
    }

    @Test
    fun `çekim zamanı saat dilimi ve milisaniyeyle okunur`() {
        assertEquals(1_798_715_109_120L, ExifBlock.parseTime("2026:12:31 14:05:09", "12", "+03:00"))
        assertEquals(1_798_725_909_000L, ExifBlock.parseTime("2026:12:31 14:05:09", null, "Z"))
    }

    @Test
    fun `bozuk çekim zamanı null`() {
        assertNull(ExifBlock.parseTime(null, null, null))
        assertNull(ExifBlock.parseTime("    :  :     :  :  ", null, null))
        assertNull(ExifBlock.parseTime("0000:00:00 00:00:00", "0", null))
    }
}
