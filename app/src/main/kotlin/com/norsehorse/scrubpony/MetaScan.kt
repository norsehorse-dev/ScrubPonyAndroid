package com.norsehorse.scrubpony

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/** The containers [MetaScan] can walk on its own. HEIC is OTHER here: its item
 *  table is not walked, so nothing is claimed either way about its blocks. */
enum class Container { JPEG, PNG, WEBP, OTHER }

/** Which metadata blocks a file carries, found by walking the container's own
 *  segments or chunks. Presence only, nothing is parsed out of them. */
data class ContainerScan(
    val container: Container,
    val xmp: Boolean = false,
    val iptc: Boolean = false,
    val icc: Boolean = false,
    val jfxxThumbnail: Boolean = false,
)

/**
 * The parts of the "what was removed" list that need no Android classes, so
 * they run under plain `./gradlew test`: the container walk, the value
 * formatting, and the rule that decides which rows may be shown.
 *
 * That rule matters. The list is read from the original file, but every row is
 * a claim that the scrub removed that thing, so it has to follow the core's own
 * policy (app/src/main/cpp/core/policy.c and the png/webp/heif policy files):
 * EXIF, XMP and Photoshop/IPTC blocks are always dropped; the colour profile is
 * dropped only in strict mode and never in HEIC; orientation survives when the
 * user keeps it.
 */
object MetaScan {

    private const val MAX_STEPS = 20_000

    fun scan(file: File): ContainerScan = runCatching {
        RandomAccessFile(file, "r").use { f ->
            val head = ByteArray(12)
            val n = f.read(head)
            when {
                n >= 3 && u(head[0]) == 0xFF && u(head[1]) == 0xD8 -> scanJpeg(f)
                n >= 8 && head.copyOfRange(0, 8).contentEquals(PNG_SIG) -> scanPng(f)
                n >= 12 && ascii(head, 0, 4) == "RIFF" && ascii(head, 8, 4) == "WEBP" -> scanWebp(f)
                else -> ContainerScan(Container.OTHER)
            }
        }
    }.getOrDefault(ContainerScan(Container.OTHER))

    // --- JPEG ------------------------------------------------------------------

    private fun scanJpeg(f: RandomAccessFile): ContainerScan {
        var xmp = false
        var iptc = false
        var icc = false
        var jfxx = false
        var pos = 2L
        val len = f.length()
        var steps = 0
        while (pos + 4 <= len && steps++ < MAX_STEPS) {
            f.seek(pos)
            if (f.read() != 0xFF) break
            var marker = f.read()
            pos += 2
            while (marker == 0xFF && pos < len) { // fill bytes
                marker = f.read()
                pos++
            }
            if (marker == 0xD9 || marker == 0xDA || marker < 0) break // end, or start of scan
            if (marker in 0xD0..0xD7 || marker == 0x01) continue // no length field
            val segLen = (f.read() shl 8) or f.read()
            if (segLen < 2) break
            val payload = segLen - 2
            val prefix = ByteArray(minOf(payload, 40))
            f.readFully(prefix)
            when (marker) {
                0xE0 -> if (starts(prefix, "JFXX\u0000")) jfxx = true
                0xE1 -> if (starts(prefix, "http://ns.adobe.com/xap/1.0/\u0000") ||
                    starts(prefix, "http://ns.adobe.com/xmp/extension/\u0000")
                ) xmp = true
                0xE2 -> if (starts(prefix, "ICC_PROFILE\u0000")) icc = true
                0xED -> if (starts(prefix, "Photoshop 3.0\u0000")) {
                    // IPTC lives in Photoshop image resource 0x0404.
                    val body = ByteArray(payload)
                    f.seek(pos + 2)
                    f.readFully(body)
                    if (hasIptcResource(body)) iptc = true
                }
            }
            pos += segLen
        }
        return ContainerScan(Container.JPEG, xmp = xmp, iptc = iptc, icc = icc, jfxxThumbnail = jfxx)
    }

    private fun hasIptcResource(b: ByteArray): Boolean {
        var i = 0
        while (i + 6 <= b.size) {
            if (b[i] == '8'.code.toByte() && b[i + 1] == 'B'.code.toByte() &&
                b[i + 2] == 'I'.code.toByte() && b[i + 3] == 'M'.code.toByte() &&
                u(b[i + 4]) == 0x04 && u(b[i + 5]) == 0x04
            ) return true
            i++
        }
        return false
    }

    // --- PNG -------------------------------------------------------------------

    private val PNG_SIG = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)

    private fun scanPng(f: RandomAccessFile): ContainerScan {
        var xmp = false
        var iptc = false
        var icc = false
        var pos = 8L
        val len = f.length()
        var steps = 0
        val hdr = ByteArray(8)
        while (pos + 12 <= len && steps++ < MAX_STEPS) {
            f.seek(pos)
            f.readFully(hdr)
            val dataLen = ((u(hdr[0]).toLong() shl 24) or (u(hdr[1]).toLong() shl 16) or
                (u(hdr[2]).toLong() shl 8) or u(hdr[3]).toLong())
            val type = ascii(hdr, 4, 4)
            if (type == "IEND") break
            if (type == "iCCP") icc = true
            if (type == "iTXt" || type == "tEXt" || type == "zTXt") {
                val key = ByteArray(minOf(dataLen, 40L).toInt())
                f.readFully(key)
                val keyword = String(key, Charsets.ISO_8859_1).substringBefore('\u0000')
                if (type == "iTXt" && keyword == "XML:com.adobe.xmp") xmp = true
                val lower = keyword.lowercase(Locale.US)
                if (lower == "raw profile type iptc") iptc = true
                if (lower == "raw profile type xmp") xmp = true
            }
            pos += 12 + dataLen
        }
        return ContainerScan(Container.PNG, xmp = xmp, iptc = iptc, icc = icc)
    }

    // --- WebP ------------------------------------------------------------------

    private fun scanWebp(f: RandomAccessFile): ContainerScan {
        var xmp = false
        var icc = false
        var pos = 12L
        val len = f.length()
        var steps = 0
        val hdr = ByteArray(8)
        while (pos + 8 <= len && steps++ < MAX_STEPS) {
            f.seek(pos)
            f.readFully(hdr)
            val size = (u(hdr[4]).toLong() or (u(hdr[5]).toLong() shl 8) or
                (u(hdr[6]).toLong() shl 16) or (u(hdr[7]).toLong() shl 24))
            when (ascii(hdr, 0, 4)) {
                "XMP " -> xmp = true
                "ICCP" -> icc = true
            }
            pos += 8 + size + (size and 1L) // chunks are padded to an even length
        }
        return ContainerScan(Container.WEBP, xmp = xmp, icc = icc)
    }

    private fun u(b: Byte): Int = b.toInt() and 0xFF

    private fun ascii(b: ByteArray, off: Int, n: Int): String = String(b, off, n, Charsets.ISO_8859_1)

    private fun starts(b: ByteArray, s: String): Boolean {
        if (b.size < s.length) return false
        for (i in s.indices) if (u(b[i]) != s[i].code) return false
        return true
    }

    // --- Value formatting ------------------------------------------------------

    /** One decimal place, with a trailing ".0" dropped: 1.8, 26, 5.9. */
    fun trim1(d: Double): String = String.format(Locale.US, "%.1f", d).removeSuffix(".0")

    /** Exposure time in seconds as a photographer writes it: 1/250 s, 2.5 s. */
    fun exposure(seconds: Double): String? {
        if (seconds <= 0.0 || seconds.isNaN() || seconds.isInfinite()) return null
        if (seconds >= 1.0) return trim1(seconds) + " s"
        val denominator = Math.round(1.0 / seconds)
        return if (denominator <= 1L) "1 s" else "1/$denominator s"
    }

    fun aperture(fNumber: Double): String? =
        if (fNumber <= 0.0 || fNumber.isNaN() || fNumber.isInfinite()) null else "f/" + trim1(fNumber)

    /** Focal length, with the 35 mm equivalent in brackets when the file has one. */
    fun focalLength(mm: Double, equivalent35: Int): String? {
        if (mm <= 0.0 || mm.isNaN() || mm.isInfinite()) return null
        val base = trim1(mm) + " mm"
        return if (equivalent35 > 0) "$base (35 mm: $equivalent35 mm)" else base
    }

    /** The rotation an EXIF orientation value asks for, or null when it asks for
     *  none or for a mirrored view (shown without a number). */
    fun orientationDegrees(orientation: Int): String? = when (orientation) {
        3 -> "180°"
        6 -> "90°"
        8 -> "270°"
        else -> null
    }

    // --- Which rows may be shown -------------------------------------------------

    /**
     * Turns what the reader found in the original into what the scrub removed.
     *
     * [orientationDropped] is the core's own verdict for this file (the tag
     * mattered and was not kept). [coreSawGps] is the core's GPS flag, which is
     * trusted over the reader for both the "location removed" row and the "no
     * location" line. Lines saying a block was absent are added only where
     * [scan] walked the container itself, and only when there is at least one
     * real row to sit beside.
     */
    fun removedOnly(
        fields: List<MetaField>,
        strict: Boolean,
        format: ImageFormat,
        orientationDropped: Boolean,
        coreSawGps: Boolean,
        scan: ContainerScan,
    ): List<MetaField> {
        val out = ArrayList<MetaField>()
        for (field in fields) {
            when (field.key) {
                MetaKey.ORIENTATION -> if (orientationDropped) out.add(field)
                MetaKey.COLOR_PROFILE -> if (strict && format != ImageFormat.HEIC) out.add(field)
                MetaKey.ABSENT_LOCATION, MetaKey.ABSENT_THUMBNAIL, MetaKey.ABSENT_XMP_IPTC -> Unit
                else -> out.add(field)
            }
        }
        val keys = out.mapTo(HashSet()) { it.key }
        val hasLocationRow = MetaKey.LOCATION in keys || MetaKey.ALTITUDE in keys || MetaKey.GPS_TIME in keys
        if (coreSawGps && !hasLocationRow) {
            out.add(MetaField(MetaKey.LOCATION, "", flag = MetaFlag.REMOVED))
        }
        if (out.isNotEmpty()) {
            if (!coreSawGps && !hasLocationRow) out.add(MetaField(MetaKey.ABSENT_LOCATION, ""))
            if (scan.container != Container.OTHER) {
                if (MetaKey.THUMBNAIL !in keys) out.add(MetaField(MetaKey.ABSENT_THUMBNAIL, ""))
                if (MetaKey.XMP !in keys && MetaKey.IPTC !in keys) out.add(MetaField(MetaKey.ABSENT_XMP_IPTC, ""))
            }
        }
        return out.sortedBy { it.key.ordinal } // stable: PNG text rows keep their order
    }
}
