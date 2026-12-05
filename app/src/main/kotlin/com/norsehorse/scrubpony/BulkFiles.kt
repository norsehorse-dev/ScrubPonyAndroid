package com.norsehorse.scrubpony

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * One image found under a picked folder tree. The parent folder's URI is kept so
 * an in-place replace can create its temporary file in the same directory before
 * swapping; size and modified time are captured for the scan cache key so a
 * re-scan can skip files that have not changed.
 */
data class TreeImage(
    val parentUri: Uri,
    val uri: Uri,
    val documentId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val modified: Long,
)

/** What a folder walk found. [limitHit] is true when the tree holds more images
 *  than the walk is allowed to return, so the caller can say so. */
data class TreeListing(val images: List<TreeImage>, val limitHit: Boolean)

/**
 * Folder-tree scanning and writing for the bulk clean, all through the Storage
 * Access Framework grant the user hands over via OpenDocumentTree. No broad
 * storage permission is involved: the app only ever touches the one folder the
 * user pointed it at, and only for the length of this operation.
 */
object BulkFiles {

    const val CLEANED_DIR = "ScrubPony cleaned"

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    private fun looksLikeImage(name: String?, type: String?): Boolean {
        if (type != null && type.startsWith("image/")) return true
        val ext = name?.substringAfterLast('.', "")?.lowercase()
        return ext != null && ext in IMAGE_EXTS
    }

    private fun mimeFor(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            else -> "image/jpeg"
        }

    /** The most images one bulk clean takes on. The scan keeps a clean copy of
     *  every file that carries metadata in the app cache until the user picks
     *  what to do, so the count has to stay bounded. */
    const val SCAN_LIMIT = 4000

    private val CHILD_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )

    /**
     * Walks the tree depth-first and returns every image under it, up to [cap].
     * Each folder costs one provider query that returns id, name, type, size and
     * modified time for all of its children together. Skips the app's own
     * "ScrubPony cleaned" output folder so a re-scan does not pick up copies it
     * just wrote. [onProgress] gets the running count of images found.
     */
    fun listImages(
        context: Context,
        treeUri: Uri,
        cap: Int = SCAN_LIMIT,
        onProgress: (Int) -> Unit = {},
    ): TreeListing {
        val resolver = context.contentResolver
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return TreeListing(emptyList(), false)
        val out = ArrayList<TreeImage>()
        var limitHit = false
        val stack = ArrayDeque<String>()
        stack.addLast(rootId)
        while (stack.isNotEmpty() && !limitHit) {
            val dirId = stack.removeLast()
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirId)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
            val cursor = runCatching {
                resolver.query(childrenUri, CHILD_PROJECTION, null, null, null)
            }.getOrNull() ?: continue
            try {
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val typeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (idCol < 0 || nameCol < 0) continue
                while (cursor.moveToNext()) {
                    val id = cursor.getString(idCol) ?: continue
                    val name = cursor.getString(nameCol) ?: continue
                    val type = if (typeCol >= 0) cursor.getString(typeCol) else null
                    if (type == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (name != CLEANED_DIR) stack.addLast(id)
                        continue
                    }
                    if (!looksLikeImage(name, type)) continue
                    if (out.size >= cap) {
                        limitHit = true
                        break
                    }
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    val modified = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                    out.add(
                        TreeImage(
                            parentUri = dirUri,
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                            documentId = id,
                            name = name,
                            mime = mimeFor(name),
                            size = size,
                            modified = modified,
                        ),
                    )
                    if (out.size % 100 == 0) onProgress(out.size)
                }
            } finally {
                cursor.close()
            }
            onProgress(out.size)
        }
        return TreeListing(out, limitHit)
    }

    /** Stable-ish key for the scan cache: the document id plus size and modified
     *  time, so an unchanged file matches on a later scan without being read. */
    fun cacheKey(img: TreeImage): String = "${img.documentId}|${img.size}|${img.modified}"

    /**
     * Replaces [img] with the cleaned bytes in [src], safely. It writes a temp
     * document in the same folder first, deletes the original only once the temp
     * is fully written, then renames the temp to the original name. A failure or
     * crash mid-way leaves either the untouched original or a fully-written clean
     * copy under a temp name, never a truncated file.
     */
    fun replaceInPlace(context: Context, img: TreeImage, src: File): Boolean {
        val resolver = context.contentResolver
        val tmpName = ".scrubpony-" + System.nanoTime() + "-" + img.name
        val tmpUri = runCatching {
            DocumentsContract.createDocument(resolver, img.parentUri, img.mime, tmpName)
        }.getOrNull() ?: return false
        val dropTmp = { runCatching { DocumentsContract.deleteDocument(resolver, tmpUri) } }
        val wrote = runCatching {
            resolver.openOutputStream(tmpUri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            } != null
        }.getOrDefault(false)
        if (!wrote) {
            dropTmp()
            return false
        }
        val deleted = runCatching { DocumentsContract.deleteDocument(resolver, img.uri) }.getOrDefault(false)
        if (!deleted) {
            dropTmp()
            return false
        }
        val renamed = runCatching {
            DocumentsContract.renameDocument(resolver, tmpUri, img.name)
        }.getOrNull()
        return renamed != null
    }

    /** Finds or creates a "ScrubPony cleaned" folder directly under the tree. */
    fun cleanedFolder(context: Context, treeUri: Uri): DocumentFile? {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return null
        return root.findFile(CLEANED_DIR) ?: root.createDirectory(CLEANED_DIR)
    }

    /** Writes [src] into [folder] under [name], leaving the original untouched. */
    fun copyInto(context: Context, folder: DocumentFile, name: String, mime: String, src: File): Boolean {
        val doc = folder.createFile(mime, name) ?: return false
        val wrote = runCatching {
            context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            } != null
        }.getOrDefault(false)
        if (!wrote) runCatching { doc.delete() }
        return wrote
    }
}
