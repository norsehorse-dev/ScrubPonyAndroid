package com.norsehorse.scrubpony

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class OutputNamingTest {

    private val neutral = Regex("""IMG_\d{4}\.[A-Za-z]+""")

    @Test
    fun keepsAnOrdinaryName() {
        assertEquals("IMG_1234.jpg", OutputNaming.outputName("IMG_1234.jpg", "jpg"))
        assertEquals("holiday beach.png", OutputNaming.outputName("holiday beach.png", "png"))
    }

    @Test
    fun keepsTheTypedExtensionWhenItMatchesTheFormat() {
        assertEquals("DSC_0042.JPG", OutputNaming.outputName("DSC_0042.JPG", "jpg"))
        assertEquals("scan.jpeg", OutputNaming.outputName("scan.jpeg", "jpg"))
        assertEquals("IMG_0007.HEIC", OutputNaming.outputName("IMG_0007.HEIC", "heic"))
    }

    @Test
    fun replacesAnExtensionThatDisagreesWithTheFormat() {
        assertEquals("picture.png", OutputNaming.outputName("picture.jpg", "png"))
        assertEquals("picture.jpg", OutputNaming.outputName("picture", "jpg"))
    }

    @Test
    fun neverLeavesTheOldMarker() {
        val name = OutputNaming.outputName("cat.jpg", "jpg")
        assertFalse(name.contains("scrubbed"))
        assertEquals("cat.jpg", name)
    }

    @Test
    fun renamesNamesThatCarryADate() {
        val dated = listOf(
            "IMG_20261107_231000.jpg",
            "PXL_20261107_231000123.jpg",
            "Screenshot_20261107-231000.png",
            "Screenshot_2026-11-07-23-10-00.png",
            "Screenshot 2026-11-07 at 23.10.00.png",
            "IMG-20261107-WA0003.jpg",
            "20261107_231000.jpg",
            "1730000000000.jpg",
            "FB_IMG_1730000000.jpg",
        )
        for (d in dated) {
            val ext = d.substringAfterLast('.')
            val out = OutputNaming.outputName(d, if (ext == "png") "png" else "jpg")
            assertTrue("$d -> $out", neutral.matches(out))
            assertTrue(out.endsWith(".$ext"))
        }
    }

    @Test
    fun leavesShortCameraCountersAlone() {
        for (n in listOf("IMG_1234", "DSC_0042", "P1010023", "GOPR0123", "photo 12", "2026")) {
            assertFalse(n, OutputNaming.carriesDate(n))
        }
    }

    @Test
    fun fallsBackWhenThereIsNoName() {
        assertTrue(neutral.matches(OutputNaming.outputName(null, "jpg")))
        assertTrue(neutral.matches(OutputNaming.outputName("  ", "webp")))
        assertTrue(neutral.matches(OutputNaming.outputName(".jpg", "jpg")))
        assertEquals(OutputNaming.neutralName("jpg", Random(1)), OutputNaming.neutralName("jpg", Random(1)))
    }

    @Test
    fun stripsPathSeparators() {
        assertEquals("a_b_c.jpg", OutputNaming.outputName("a/b\\c.jpg", "jpg"))
    }
}
