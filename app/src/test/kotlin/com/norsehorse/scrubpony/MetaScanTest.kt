package com.norsehorse.scrubpony

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Pure-JVM tests for the container walk, the value formatting and the rule
 *  that decides which rows may be shown. No device, no ExifInterface. */
class MetaScanTest {

    private fun temp(bytes: ByteArray): File =
        File.createTempFile("metascan", ".bin").apply { deleteOnExit(); writeBytes(bytes) }

    private fun jpegSegment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    private fun jpeg(vararg segments: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        segments.forEach { out.write(it) }
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 3, 0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun plainJpegHasNoBlocks() {
        val scan = MetaScan.scan(temp(jpeg(jpegSegment(0xE0, latin("JFIF\u0000") + ByteArray(9)))))
        assertEquals(Container.JPEG, scan.container)
        assertFalse(scan.xmp || scan.iptc || scan.icc || scan.jfxxThumbnail)
    }

    @Test
    fun findsEveryJpegBlock() {
        val scan = MetaScan.scan(
            temp(
                jpeg(
                    jpegSegment(0xE0, latin("JFIF\u0000") + ByteArray(9)),
                    jpegSegment(0xE0, latin("JFXX\u0000") + ByteArray(20)),
                    jpegSegment(0xE1, latin("Exif\u0000\u0000") + ByteArray(30)),
                    jpegSegment(0xE1, latin("http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta/>")),
                    jpegSegment(0xE2, latin("ICC_PROFILE\u0000") + ByteArray(64)),
                    jpegSegment(0xED, latin("Photoshop 3.0\u00008BIM") + byteArrayOf(4, 4, 0, 0, 0, 0, 0, 2, 1, 2)),
                ),
            ),
        )
        assertTrue(scan.jfxxThumbnail)
        assertTrue(scan.xmp)
        assertTrue(scan.icc)
        assertTrue(scan.iptc)
    }

    @Test
    fun photoshopSegmentWithoutIptcResourceIsNotIptc() {
        val scan = MetaScan.scan(
            temp(jpeg(jpegSegment(0xED, latin("Photoshop 3.0\u00008BIM") + byteArrayOf(4, 0x22, 0, 0, 0, 0, 0, 0)))),
        )
        assertFalse(scan.iptc)
    }

    @Test
    fun aBlockAfterTheScanStartsIsNotRead() {
        val bytes = jpeg() + jpegSegment(0xE1, latin("http://ns.adobe.com/xap/1.0/\u0000"))
        assertFalse(MetaScan.scan(temp(bytes)).xmp)
    }

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val n = data.size
        return byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) +
            latin(type) + data + ByteArray(4)
    }

    @Test
    fun findsPngBlocks() {
        val sig = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        val bytes = sig +
            pngChunk("IHDR", ByteArray(13)) +
            pngChunk("iCCP", latin("sRGB\u0000\u0000") + ByteArray(8)) +
            pngChunk("iTXt", latin("XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000<x/>")) +
            pngChunk("zTXt", latin("Raw profile type iptc\u0000\u0000") + ByteArray(6)) +
            pngChunk("IDAT", ByteArray(32)) +
            pngChunk("IEND", ByteArray(0))
        val scan = MetaScan.scan(temp(bytes))
        assertEquals(Container.PNG, scan.container)
        assertTrue(scan.icc)
        assertTrue(scan.xmp)
        assertTrue(scan.iptc)
    }

    @Test
    fun ordinaryPngTextIsNotXmp() {
        val sig = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        val bytes = sig + pngChunk("IHDR", ByteArray(13)) +
            pngChunk("iTXt", latin("XML:com.adobe.xmp-extra\u0000\u0000\u0000\u0000\u0000x")) +
            pngChunk("tEXt", latin("Comment\u0000hello")) + pngChunk("IEND", ByteArray(0))
        val scan = MetaScan.scan(temp(bytes))
        assertFalse(scan.xmp || scan.iptc || scan.icc)
    }

    private fun riffChunk(fourcc: String, data: ByteArray): ByteArray {
        val n = data.size
        val pad = if (n % 2 == 1) ByteArray(1) else ByteArray(0)
        return latin(fourcc) + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) + data + pad
    }

    @Test
    fun findsWebpBlocksAcrossAnOddSizedChunk() {
        val body = riffChunk("VP8X", ByteArray(10)) + riffChunk("ICCP", ByteArray(7)) +
            riffChunk("VP8 ", ByteArray(21)) + riffChunk("XMP ", latin("<x/>"))
        val bytes = latin("RIFF") + ByteArray(4) + latin("WEBP") + body
        val scan = MetaScan.scan(temp(bytes))
        assertEquals(Container.WEBP, scan.container)
        assertTrue(scan.icc)
        assertTrue(scan.xmp)
    }

    @Test
    fun unknownAndTruncatedFilesAreOther() {
        assertEquals(Container.OTHER, MetaScan.scan(temp(latin("not an image at all"))).container)
        assertEquals(Container.OTHER, MetaScan.scan(temp(ByteArray(0))).container)
    }

    @Test
    fun formatsCaptureValues() {
        assertEquals("1/250 s", MetaScan.exposure(0.004))
        assertEquals("1/60 s", MetaScan.exposure(1.0 / 60))
        assertEquals("2.5 s", MetaScan.exposure(2.5))
        assertEquals("30 s", MetaScan.exposure(30.0))
        assertNull(MetaScan.exposure(0.0))
        assertEquals("f/1.8", MetaScan.aperture(1.8))
        assertEquals("f/8", MetaScan.aperture(8.0))
        assertNull(MetaScan.aperture(0.0))
        assertEquals("5.9 mm (35 mm: 26 mm)", MetaScan.focalLength(5.9, 26))
        assertEquals("50 mm", MetaScan.focalLength(50.0, 0))
        assertNull(MetaScan.focalLength(0.0, 26))
        assertEquals("90°", MetaScan.orientationDegrees(6))
        assertNull(MetaScan.orientationDegrees(1))
        assertNull(MetaScan.orientationDegrees(5))
    }

    private val jpegScan = ContainerScan(Container.JPEG)
    private val present = MetaFlag.REMOVED

    private fun keysOf(fields: List<MetaField>) = fields.map { it.key }

    @Test
    fun orientationIsListedOnlyWhenItWasDropped() {
        val fields = listOf(MetaField(MetaKey.CAMERA, "Pixel 9"), MetaField(MetaKey.ORIENTATION, "90°"))
        val kept = MetaScan.removedOnly(fields, false, ImageFormat.JPEG, orientationDropped = false, coreSawGps = false, scan = jpegScan)
        val dropped = MetaScan.removedOnly(fields, false, ImageFormat.JPEG, orientationDropped = true, coreSawGps = false, scan = jpegScan)
        assertFalse(MetaKey.ORIENTATION in keysOf(kept))
        assertTrue(MetaKey.ORIENTATION in keysOf(dropped))
    }

    @Test
    fun colourProfileIsListedOnlyInStrictModeAndNeverForHeic() {
        val fields = listOf(MetaField(MetaKey.CAMERA, "Pixel 9"), MetaField(MetaKey.COLOR_PROFILE, "", flag = present))
        fun keys(strict: Boolean, format: ImageFormat) =
            keysOf(MetaScan.removedOnly(fields, strict, format, false, false, jpegScan))
        assertFalse(MetaKey.COLOR_PROFILE in keys(false, ImageFormat.JPEG))
        assertTrue(MetaKey.COLOR_PROFILE in keys(true, ImageFormat.JPEG))
        assertTrue(MetaKey.COLOR_PROFILE in keys(true, ImageFormat.PNG))
        assertTrue(MetaKey.COLOR_PROFILE in keys(true, ImageFormat.WEBP))
        assertFalse(MetaKey.COLOR_PROFILE in keys(true, ImageFormat.HEIC))
    }

    @Test
    fun absentLinesFollowWhatWasFound() {
        val bare = MetaScan.removedOnly(listOf(MetaField(MetaKey.DATE, "2026:11:07 23:10:00")), false, ImageFormat.JPEG, false, false, jpegScan)
        assertEquals(
            listOf(MetaKey.DATE, MetaKey.ABSENT_LOCATION, MetaKey.ABSENT_THUMBNAIL, MetaKey.ABSENT_XMP_IPTC),
            keysOf(bare),
        )
        val full = MetaScan.removedOnly(
            listOf(
                MetaField(MetaKey.LOCATION, "33.40000, -86.80000"),
                MetaField(MetaKey.THUMBNAIL, "", flag = present),
                MetaField(MetaKey.IPTC, "", flag = present),
            ),
            false, ImageFormat.JPEG, false, true, jpegScan,
        )
        assertEquals(listOf(MetaKey.LOCATION, MetaKey.THUMBNAIL, MetaKey.IPTC), keysOf(full))
    }

    @Test
    fun theCoresGpsFlagWinsOverTheReader() {
        val out = MetaScan.removedOnly(listOf(MetaField(MetaKey.CAMERA, "Pixel 9")), false, ImageFormat.JPEG, false, coreSawGps = true, scan = jpegScan)
        val location = out.first { it.key == MetaKey.LOCATION }
        assertEquals(MetaFlag.REMOVED, location.flag)
        assertFalse(MetaKey.ABSENT_LOCATION in keysOf(out))
    }

    @Test
    fun nothingIsClaimedAboutBlocksInAContainerThatWasNotWalked() {
        val out = MetaScan.removedOnly(listOf(MetaField(MetaKey.CAMERA, "Galaxy")), false, ImageFormat.HEIC, false, false, ContainerScan(Container.OTHER))
        assertEquals(listOf(MetaKey.CAMERA, MetaKey.ABSENT_LOCATION), keysOf(out))
    }

    @Test
    fun anEmptyListStaysEmpty() {
        assertTrue(MetaScan.removedOnly(emptyList(), false, ImageFormat.JPEG, false, false, jpegScan).isEmpty())
        val onlyKept = listOf(MetaField(MetaKey.ORIENTATION, "90°"), MetaField(MetaKey.COLOR_PROFILE, "", flag = present))
        assertTrue(MetaScan.removedOnly(onlyKept, false, ImageFormat.JPEG, false, false, jpegScan).isEmpty())
    }

    @Test
    fun rowsComeOutInGroupOrder() {
        val out = MetaScan.removedOnly(
            listOf(
                MetaField(MetaKey.SOFTWARE, "GIMP"),
                MetaField(MetaKey.ISO, "100"),
                MetaField(MetaKey.CAMERA, "Pixel 9"),
                MetaField(MetaKey.LOCATION, "1.00000, 2.00000"),
            ),
            false, ImageFormat.HEIC, false, true, ContainerScan(Container.OTHER),
        )
        assertEquals(listOf(MetaKey.LOCATION, MetaKey.CAMERA, MetaKey.ISO, MetaKey.SOFTWARE), keysOf(out))
        assertEquals(
            listOf(MetaGroup.LOCATION, MetaGroup.CAMERA, MetaGroup.CAPTURE, MetaGroup.OTHER),
            out.map { it.key.group() },
        )
    }
}
