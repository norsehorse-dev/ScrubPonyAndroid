package com.norsehorse.scrubpony

import java.util.Locale
import kotlin.random.Random

/**
 * The name a clean copy is saved and shared under.
 *
 * A scrubbed file used to be called `<stem>-scrubbed-<8 hex>.<ext>`, which said
 * on its face that the file had been through a scrubbing tool. The rule now is:
 * keep the original name, unless the name itself carries a capture date or
 * timestamp (IMG_20261107_231000.jpg, PXL_20261107_..., Screenshot_2026-11-07,
 * 1730000000000.jpg), in which case the copy gets a camera-style IMG_#### name.
 * A dated name would put back the date the scrub just removed. The same
 * camera-style name is the fallback when the source gave no name at all.
 */
object OutputNaming {

    // yyyymmdd, optionally with a separator between the parts.
    private val DATE = Regex("""(?<!\d)(?:19|20)\d{2}[-_. ]?(?:0[1-9]|1[0-2])[-_. ]?(?:0[1-9]|[12]\d|3[01])""")

    // Unix time in seconds (10 digits) or milliseconds (13 digits).
    private val EPOCH = Regex("""(?<!\d)1\d{9}(?:\d{3})?(?!\d)""")

    private val UNSAFE = Regex("""[\\/:*?"<>|\u0000-\u001f]""")

    private const val MAX_STEM = 120

    private val ALIASES = mapOf(
        "jpg" to setOf("jpg", "jpeg", "jpe", "jfif"),
        "png" to setOf("png"),
        "webp" to setOf("webp"),
        "heic" to setOf("heic", "heif"),
    )

    /** True when [stem] carries something that reads as a capture date or time. */
    fun carriesDate(stem: String): Boolean =
        DATE.containsMatchIn(stem) || EPOCH.containsMatchIn(stem)

    /** A camera-style name with a random four-digit number. */
    fun neutralName(ext: String, random: Random = Random.Default): String =
        String.format(Locale.ROOT, "IMG_%04d.%s", random.nextInt(10000), ext)

    /**
     * The name for a clean copy of [original], whose bytes the core wrote as
     * [formatExt] ("jpg", "png", "webp" or "heic"). The original extension is
     * kept as typed (.JPG, .jpeg, .HEIC) when it agrees with the real format,
     * and replaced when it does not.
     */
    fun outputName(original: String?, formatExt: String, random: Random = Random.Default): String {
        val cleaned = original?.let { UNSAFE.replace(it, "_").trim() }.orEmpty()
        val dot = cleaned.lastIndexOf('.')
        val stem = (if (dot >= 0) cleaned.substring(0, dot) else cleaned).trim().trimEnd('.')
        val typedExt = if (dot >= 0) cleaned.substring(dot + 1) else ""
        val ext = if (typedExt.lowercase() in ALIASES[formatExt].orEmpty()) typedExt else formatExt
        if (stem.isBlank() || carriesDate(stem)) return neutralName(ext, random)
        return stem.take(MAX_STEM) + "." + ext
    }
}
