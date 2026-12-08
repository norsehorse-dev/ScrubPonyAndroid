package com.norsehorse.scrubpony

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.util.UUID

enum class FileOutcome { SCRUBBED, ALREADY_CLEAN, UNSUPPORTED, FAILED }

data class ScrubItemResult(
    val displayName: String,
    val outcome: FileOutcome,
    val message: String,
    val outputFile: File?,
    val bytesRemoved: Long,
    val hasGps: Boolean,
    val orientationKept: Boolean,
    val metadata: List<MetaField> = emptyList(),
)

data class BatchSummary(val results: List<ScrubItemResult>) {
    val scrubbed get() = results.count { it.outcome == FileOutcome.SCRUBBED }
    val alreadyClean get() = results.count { it.outcome == FileOutcome.ALREADY_CLEAN }
    val unsupported get() = results.count { it.outcome == FileOutcome.UNSUPPORTED }
    val failed get() = results.count { it.outcome == FileOutcome.FAILED }
    val bytesRemoved get() = results.sumOf { it.bytesRemoved }
    val withGps get() = results.count { it.hasGps }
    val orientationPreserved get() = results.count { it.orientationKept }
}

/**
 * Stages content:// input into real files, calls the native scrubber, and
 * tallies results the same way the desktop CLI's summary line does (see
 * summarise() in ScrubPonyDesktop/src/main.c).
 *
 * The C core writes through a temp-file-then-rename, exactly like the
 * desktop tool — that guarantee is preserved here because it runs against
 * this app's private, real POSIX filesystem (cacheDir), not a content://
 * URI. Nothing is ever written back over the caller's original.
 */
class ScrubEngine(private val context: Context) {

    private val inputDir = File(context.cacheDir, "inputs").apply { mkdirs() }
    private val outputDir = File(context.cacheDir, "outputs").apply { mkdirs() }

    /** Clears staged input and previously produced output files. Call this
     *  when starting a new batch so old scrubbed copies don't accumulate in
     *  the cache indefinitely. */
    fun clearWorkingFiles() {
        inputDir.listFiles()?.forEach { it.deleteRecursively() }
        outputDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    fun scrubOne(uri: Uri, strict: Boolean, keepOrientation: Boolean): ScrubItemResult {
        val resolver = context.contentResolver
        val originalName = queryDisplayName(resolver, uri)?.takeIf { it.isNotBlank() }
        val displayName = originalName ?: OutputNaming.neutralName("jpg")
        val stagedInput = File(inputDir, UUID.randomUUID().toString())

        val staged = try {
            resolver.openInputStream(uri)?.use { input ->
                stagedInput.outputStream().use { output -> input.copyTo(output) }
            }
            true
        } catch (e: Exception) {
            stagedInput.delete()
            return ScrubItemResult(displayName, FileOutcome.FAILED, e.message ?: "read failed", null, 0, false, false)
        }

        if (!staged) {
            return ScrubItemResult(displayName, FileOutcome.FAILED, "could not open input", null, 0, false, false)
        }

        // Read the original's metadata before the core strips it, so the result
        // can show what was removed. Read-only and best-effort.
        val read = MetadataReader.readAll(stagedInput)

        // Every item writes into its own folder under outputs/, so two inputs
        // with the same name never collide and the copy can carry a plain name
        // with no suffix. The final name is only chosen once the native side
        // has looked at the bytes and reported the real format, rather than
        // trusting the input's claimed extension the way the desktop CLI's
        // probe deliberately never does either.
        val itemDir = File(outputDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val outputFile = File(itemDir, "output")

        val raw = NativeScrubber.scrubFile(
            stagedInput.absolutePath,
            outputFile.absolutePath,
            strict,
            /* noOrientation = */ !keepOrientation,
        )
        val stats = decodeScrubStats(raw)
        stagedInput.delete()

        if (stats.status != NativeScrubber.SP_OK) {
            itemDir.deleteRecursively()
            val unrecognisedFormat = stats.status == NativeScrubber.SP_ERR_NOT_JPEG ||
                stats.status == NativeScrubber.SP_ERR_NOT_PNG ||
                stats.status == NativeScrubber.SP_ERR_NOT_WEBP ||
                stats.status == NativeScrubber.SP_ERR_NOT_HEIF
            // SP_ERR_UNSUPPORTED is different: the format WAS recognised (a
            // valid HEIC), but its layout is one the rewriter will not touch,
            // so the original is left exactly as it was.
            val unsupportedLayout = stats.status == NativeScrubber.SP_ERR_UNSUPPORTED
            val skipped = unrecognisedFormat || unsupportedLayout
            val outcome = if (skipped) FileOutcome.UNSUPPORTED else FileOutcome.FAILED
            val message = when {
                unrecognisedFormat -> "not a JPEG, PNG, WebP, or HEIC, skipped"
                unsupportedLayout -> "unsupported HEIC layout, left unchanged"
                else -> NativeScrubber.statusMessage(stats.status)
            }
            return ScrubItemResult(displayName, outcome, message, null, 0, false, false)
        }

        // Now that the native side knows what it actually wrote, give the
        // copy its name (see OutputNaming): the original name, or a neutral
        // camera-style one when the original carries a date or is missing.
        // The extension follows the real format, so a PNG that arrived named
        // .jpg leaves as .png.
        val ext = when (stats.format) {
            ImageFormat.PNG -> "png"
            ImageFormat.WEBP -> "webp"
            ImageFormat.HEIC -> "heic"
            ImageFormat.JPEG -> "jpg"
        }
        val named = File(itemDir, OutputNaming.outputName(originalName, ext))
        val finalFile = if (outputFile.renameTo(named)) named else outputFile
        val unit = when (stats.format) {
            ImageFormat.JPEG -> "segment"
            ImageFormat.HEIC -> "item"
            else -> "chunk"
        }

        val removed = (stats.inSize - stats.outSize).coerceAtLeast(0)
        val outcome = if (stats.dropped == 0L) FileOutcome.ALREADY_CLEAN else FileOutcome.SCRUBBED
        val message = if (outcome == FileOutcome.ALREADY_CLEAN) {
            "already clean"
        } else {
            "removed ${stats.dropped} $unit${if (stats.dropped == 1L) "" else "s"}, $removed bytes"
        }

        // Narrow what the reader found to what this scrub removed. A file the
        // core dropped nothing from has nothing to list.
        val meta = if (outcome == FileOutcome.ALREADY_CLEAN) {
            emptyList()
        } else {
            MetaScan.removedOnly(
                fields = read.fields,
                strict = strict,
                format = stats.format,
                orientationDropped = stats.orientationMatters && !stats.orientationKept,
                coreSawGps = stats.hasGps,
                scan = read.scan,
            )
        }

        return ScrubItemResult(displayName, outcome, message, finalFile, removed, stats.hasGps, stats.orientationKept, metadata = meta)
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? {
        if (uri.scheme == "file") return uri.path?.let { File(it).name }
        return resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }
}
