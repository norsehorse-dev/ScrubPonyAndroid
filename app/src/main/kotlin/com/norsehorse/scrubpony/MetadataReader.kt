package com.norsehorse.scrubpony

import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.zip.Inflater

/** A row of the "what was removed" list. The order here is the order rows are
 *  shown in, group by group (see [group]). OTHER carries its own label (see
 *  MetaField.rawLabel), used for PNG text keywords that do not map onto a fixed
 *  row. The ABSENT_ keys are not rows: each is a line saying the photo had no
 *  such data, so a short list does not read as a gap. */
enum class MetaKey {
    LOCATION, ALTITUDE, GPS_TIME,
    CAMERA, LENS, BODY_SERIAL, LENS_SERIAL,
    DATE, EXPOSURE, APERTURE, ISO, FOCAL_LENGTH, FLASH, ORIENTATION,
    THUMBNAIL, XMP, IPTC, MAKER_NOTE, COLOR_PROFILE,
    SOFTWARE, ARTIST, COPYRIGHT, DESCRIPTION, COMMENT, OTHER,
    ABSENT_LOCATION, ABSENT_THUMBNAIL, ABSENT_XMP_IPTC,
}

/** The headings the rows sit under. ABSENT holds the "no such data" lines. */
enum class MetaGroup { LOCATION, CAMERA, CAPTURE, EMBEDDED, OTHER, ABSENT }

fun MetaKey.group(): MetaGroup = when (this) {
    MetaKey.LOCATION, MetaKey.ALTITUDE, MetaKey.GPS_TIME -> MetaGroup.LOCATION
    MetaKey.CAMERA, MetaKey.LENS, MetaKey.BODY_SERIAL, MetaKey.LENS_SERIAL -> MetaGroup.CAMERA
    MetaKey.DATE, MetaKey.EXPOSURE, MetaKey.APERTURE, MetaKey.ISO, MetaKey.FOCAL_LENGTH,
    MetaKey.FLASH, MetaKey.ORIENTATION -> MetaGroup.CAPTURE
    MetaKey.THUMBNAIL, MetaKey.XMP, MetaKey.IPTC, MetaKey.MAKER_NOTE, MetaKey.COLOR_PROFILE -> MetaGroup.EMBEDDED
    MetaKey.SOFTWARE, MetaKey.ARTIST, MetaKey.COPYRIGHT, MetaKey.DESCRIPTION, MetaKey.COMMENT,
    MetaKey.OTHER -> MetaGroup.OTHER
    MetaKey.ABSENT_LOCATION, MetaKey.ABSENT_THUMBNAIL, MetaKey.ABSENT_XMP_IPTC -> MetaGroup.ABSENT
}

/** A value the UI has to word itself, because it is language dependent. */
enum class MetaFlag { REMOVED, FLASH_FIRED, FLASH_OFF }

/** One human-readable metadata value that was present in the original file.
 *  [rawLabel] overrides the row label when set (PNG keyword names). [flag],
 *  when set, replaces [value] with a localized word: a block that was present
 *  and removed has nothing more useful to show than that. */
data class MetaField(
    val key: MetaKey,
    val value: String,
    val rawLabel: String? = null,
    val flag: MetaFlag? = null,
)

/** What one read of the original found: the rows, and the container walk the
 *  absent lines depend on. */
data class MetaRead(val fields: List<MetaField>, val scan: ContainerScan)

/**
 * Reads the human-relevant metadata out of the original file so the app can show
 * what a scrub removed. Read-only and separate from the C core, which does the
 * actual byte-level stripping. Which of these rows may be shown for a given
 * scrub is decided afterwards by MetaScan.removedOnly. Covers EXIF (JPEG, WebP, HEIC, and PNG's eXIf
 * chunk) via ExifInterface, plus PNG text chunks (tEXt / zTXt / iTXt), which is
 * where PNGs usually keep their metadata and which ExifInterface does not read.
 * Best-effort: an unsupported container or a malformed tag simply yields fewer
 * fields, never a crash.
 */
object MetadataReader {

    fun read(file: File): List<MetaField> = readAll(file).fields

    /** Everything found in the original. Not yet narrowed to what the scrub
     *  removed: that is MetaScan.removedOnly, once the core has reported back. */
    fun readAll(file: File): MetaRead {
        val scan = MetaScan.scan(file)
        val out = ArrayList<MetaField>()
        out.addAll(readExif(file, scan))
        out.addAll(readPngText(file)) // self-guards: returns empty for non-PNG
        // Drop exact duplicates (same label and value) that both readers found.
        return MetaRead(out.distinctBy { (it.rawLabel ?: it.key.name) + "=" + it.value + "=" + it.flag }, scan)
    }

    private fun readExif(file: File, scan: ContainerScan): List<MetaField> = runCatching {
        val exif = ExifInterface(file.absolutePath)
        val out = ArrayList<MetaField>()

        // Location
        exif.getLatLong()?.let { ll ->
            out.add(MetaField(MetaKey.LOCATION, String.format(Locale.US, "%.5f, %.5f", ll[0], ll[1])))
        }
        val altitude = exif.getAltitude(Double.NaN)
        if (!altitude.isNaN()) out.add(MetaField(MetaKey.ALTITUDE, MetaScan.trim1(altitude) + " m"))
        val gpsDate = exif.getAttribute(ExifInterface.TAG_GPS_DATESTAMP).clean()
        val gpsTime = exif.getAttribute(ExifInterface.TAG_GPS_TIMESTAMP).clean()
        val gpsStamp = listOfNotNull(gpsDate, gpsTime).joinToString(" ")
        if (gpsStamp.isNotEmpty()) out.add(MetaField(MetaKey.GPS_TIME, "$gpsStamp UTC"))

        // Camera
        val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim().orEmpty()
        val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
        joinMakeModel(make, model)?.let { out.add(MetaField(MetaKey.CAMERA, it)) }
        val lensMake = exif.getAttribute(ExifInterface.TAG_LENS_MAKE)?.trim().orEmpty()
        val lensModel = exif.getAttribute(ExifInterface.TAG_LENS_MODEL)?.trim().orEmpty()
        joinMakeModel(lensMake, lensModel)?.let { out.add(MetaField(MetaKey.LENS, it)) }
        exif.getAttribute(ExifInterface.TAG_BODY_SERIAL_NUMBER).clean()?.let { out.add(MetaField(MetaKey.BODY_SERIAL, it)) }
        exif.getAttribute(ExifInterface.TAG_LENS_SERIAL_NUMBER).clean()?.let { out.add(MetaField(MetaKey.LENS_SERIAL, it)) }

        // Capture settings
        val date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
        date.clean()?.let { out.add(MetaField(MetaKey.DATE, it)) }
        MetaScan.exposure(exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0))
            ?.let { out.add(MetaField(MetaKey.EXPOSURE, it)) }
        MetaScan.aperture(exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0))
            ?.let { out.add(MetaField(MetaKey.APERTURE, it)) }
        // The ISO tag was renamed in EXIF 2.3; ask under both names by value so
        // this reads the same whichever one the library's table uses.
        (exif.getAttribute("PhotographicSensitivity") ?: exif.getAttribute("ISOSpeedRatings"))
            .clean()?.takeIf { it != "0" }?.let { out.add(MetaField(MetaKey.ISO, it)) }
        MetaScan.focalLength(
            exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0),
            exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0),
        )?.let { out.add(MetaField(MetaKey.FOCAL_LENGTH, it)) }
        if (exif.hasAttribute(ExifInterface.TAG_FLASH)) {
            val fired = (exif.getAttributeInt(ExifInterface.TAG_FLASH, 0) and 1) == 1
            out.add(MetaField(MetaKey.FLASH, "", flag = if (fired) MetaFlag.FLASH_FIRED else MetaFlag.FLASH_OFF))
        }
        val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        if (orientation in 2..8) {
            val degrees = MetaScan.orientationDegrees(orientation)
            out.add(
                if (degrees != null) MetaField(MetaKey.ORIENTATION, degrees)
                else MetaField(MetaKey.ORIENTATION, "", flag = MetaFlag.REMOVED),
            )
        }

        // Embedded data: present or not, nothing read out of it.
        if (exif.hasThumbnail() || scan.jfxxThumbnail) out.add(presence(MetaKey.THUMBNAIL))
        if (scan.xmp || exif.hasAttribute(ExifInterface.TAG_XMP)) out.add(presence(MetaKey.XMP))
        if (scan.iptc) out.add(presence(MetaKey.IPTC))
        if (exif.hasAttribute(ExifInterface.TAG_MAKER_NOTE)) out.add(presence(MetaKey.MAKER_NOTE))
        if (scan.icc) out.add(presence(MetaKey.COLOR_PROFILE))

        // Other
        exif.getAttribute(ExifInterface.TAG_SOFTWARE).clean()?.let { out.add(MetaField(MetaKey.SOFTWARE, it)) }
        exif.getAttribute(ExifInterface.TAG_ARTIST).clean()?.let { out.add(MetaField(MetaKey.ARTIST, it)) }
        exif.getAttribute(ExifInterface.TAG_COPYRIGHT).clean()?.let { out.add(MetaField(MetaKey.COPYRIGHT, it)) }
        exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION).clean()?.let { out.add(MetaField(MetaKey.DESCRIPTION, it)) }
        exif.getAttribute(ExifInterface.TAG_USER_COMMENT).clean()?.let { out.add(MetaField(MetaKey.COMMENT, it)) }
        out
    }.getOrElse {
        // EXIF could not be read at all. The container walk still stands.
        val out = ArrayList<MetaField>()
        if (scan.jfxxThumbnail) out.add(presence(MetaKey.THUMBNAIL))
        if (scan.xmp) out.add(presence(MetaKey.XMP))
        if (scan.iptc) out.add(presence(MetaKey.IPTC))
        if (scan.icc) out.add(presence(MetaKey.COLOR_PROFILE))
        out
    }

    private fun presence(key: MetaKey) = MetaField(key, "", flag = MetaFlag.REMOVED)

    /** "Canon" + "Canon EOS R5" reads as "Canon EOS R5", not with the make twice. */
    private fun joinMakeModel(make: String, model: String): String? = when {
        make.isEmpty() && model.isEmpty() -> null
        make.isEmpty() -> model
        model.isEmpty() -> make
        model.startsWith(make, ignoreCase = true) -> model
        else -> "$make $model"
    }

    // --- PNG text chunks -----------------------------------------------------

    private val PNG_SIG = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)

    private fun readPngText(file: File): List<MetaField> = runCatching {
        if (file.length() > 30_000_000L) return emptyList()
        val b = file.readBytes()
        if (b.size < 8 || !b.copyOfRange(0, 8).contentEquals(PNG_SIG)) return emptyList()
        val out = ArrayList<MetaField>()
        var pos = 8
        while (pos + 8 <= b.size) {
            val len = int32(b, pos); pos += 4
            if (len < 0 || pos + len + 4 > b.size) break
            val type = String(b, pos, 4, Charsets.US_ASCII); pos += 4
            if (type == "IEND") break
            if (type == "tEXt" || type == "zTXt" || type == "iTXt") {
                parseTextChunk(type, b.copyOfRange(pos, pos + len))?.let { out.add(it) }
            }
            pos += len + 4 // chunk data + CRC
        }
        out
    }.getOrDefault(emptyList())

    private fun parseTextChunk(type: String, data: ByteArray): MetaField? {
        val sep = data.indexOf(0)
        if (sep <= 0) return null
        val keyword = String(data, 0, sep, Charsets.ISO_8859_1)
        val text: String = when (type) {
            "tEXt" -> String(data, sep + 1, data.size - sep - 1, Charsets.ISO_8859_1)
            "zTXt" -> {
                if (sep + 2 > data.size) return null
                inflate(data.copyOfRange(sep + 2, data.size)).let { String(it, Charsets.ISO_8859_1) }
            }
            "iTXt" -> {
                if (sep + 3 > data.size) return null
                val compFlag = data[sep + 1].toInt()
                // skip: compFlag(1) compMethod(1) langTag \0 transKeyword \0
                var p = sep + 3
                p = data.indexOf(0, p) + 1; if (p <= 0) return null
                p = data.indexOf(0, p) + 1; if (p <= 0 || p > data.size) return null
                val body = data.copyOfRange(p, data.size)
                if (compFlag == 1) inflate(body).let { String(it, Charsets.UTF_8) }
                else String(body, Charsets.UTF_8)
            }
            else -> return null
        }
        return mapKeyword(keyword, text)
    }

    private fun mapKeyword(keyword: String, rawValue: String): MetaField? {
        val value = rawValue.replace('\n', ' ').replace('\r', ' ').trim().take(140)
        if (value.isEmpty()) return null
        if (keyword.startsWith("XML", ignoreCase = true)) return null // XMP blob, not useful as text
        // ImageMagick-style hex dumps of whole profiles. Reported as presence rows
        // by the container walk, never shown as text.
        if (keyword.startsWith("Raw profile type", ignoreCase = true)) return null
        return when (keyword.lowercase(Locale.US)) {
            "software" -> MetaField(MetaKey.SOFTWARE, value)
            "author", "artist" -> MetaField(MetaKey.ARTIST, value)
            "copyright" -> MetaField(MetaKey.COPYRIGHT, value)
            "description" -> MetaField(MetaKey.DESCRIPTION, value)
            "comment" -> MetaField(MetaKey.COMMENT, value)
            else -> MetaField(MetaKey.OTHER, value, rawLabel = keyword)
        }
    }

    private fun inflate(data: ByteArray): ByteArray {
        val inf = Inflater()
        inf.setInput(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
        }
        inf.end()
        return out.toByteArray()
    }

    private fun ByteArray.indexOf(b: Int, from: Int = 0): Int {
        var i = from
        while (i < size) { if (this[i].toInt() == b) return i; i++ }
        return -1
    }

    private fun int32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
}

fun metaLabelRes(key: MetaKey): Int = when (key) {
    MetaKey.LOCATION -> R.string.meta_coordinates
    MetaKey.ALTITUDE -> R.string.meta_altitude
    MetaKey.GPS_TIME -> R.string.meta_gps_time
    MetaKey.CAMERA -> R.string.meta_model
    MetaKey.LENS -> R.string.meta_lens
    MetaKey.BODY_SERIAL -> R.string.meta_body_serial
    MetaKey.LENS_SERIAL -> R.string.meta_lens_serial
    MetaKey.DATE -> R.string.meta_date
    MetaKey.EXPOSURE -> R.string.meta_exposure
    MetaKey.APERTURE -> R.string.meta_aperture
    MetaKey.ISO -> R.string.meta_iso
    MetaKey.FOCAL_LENGTH -> R.string.meta_focal_length
    MetaKey.FLASH -> R.string.meta_flash
    MetaKey.ORIENTATION -> R.string.meta_orientation
    MetaKey.THUMBNAIL -> R.string.meta_thumbnail
    MetaKey.XMP -> R.string.meta_xmp
    MetaKey.IPTC -> R.string.meta_iptc
    MetaKey.MAKER_NOTE -> R.string.meta_maker_note
    MetaKey.COLOR_PROFILE -> R.string.meta_color_profile
    MetaKey.SOFTWARE -> R.string.meta_software
    MetaKey.ARTIST -> R.string.meta_artist
    MetaKey.COPYRIGHT -> R.string.meta_copyright
    MetaKey.DESCRIPTION -> R.string.meta_description
    MetaKey.COMMENT -> R.string.meta_comment
    MetaKey.OTHER -> R.string.meta_other
    MetaKey.ABSENT_LOCATION -> R.string.meta_no_location
    MetaKey.ABSENT_THUMBNAIL -> R.string.meta_no_thumbnail
    MetaKey.ABSENT_XMP_IPTC -> R.string.meta_no_xmp_iptc
}

fun metaGroupLabelRes(group: MetaGroup): Int = when (group) {
    MetaGroup.LOCATION -> R.string.meta_location
    MetaGroup.CAMERA -> R.string.meta_camera
    MetaGroup.CAPTURE -> R.string.meta_group_capture
    MetaGroup.EMBEDDED -> R.string.meta_group_embedded
    MetaGroup.OTHER -> R.string.meta_other
    MetaGroup.ABSENT -> R.string.meta_other
}

fun metaFlagRes(flag: MetaFlag): Int = when (flag) {
    MetaFlag.REMOVED -> R.string.meta_removed
    MetaFlag.FLASH_FIRED -> R.string.meta_flash_fired
    MetaFlag.FLASH_OFF -> R.string.meta_flash_off
}
