package com.taiying.riji

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Shared helpers for the WebView media interceptor and the JS bridge.
 *
 * A media "src" is one of:
 *   file:RiJi/<notebook>/<name>   relative to getExternalFilesDir(null)
 *   uri:content://...             a document/media Uri we hold a grant for
 */
object MediaHelper {

    const val THUMB_MAX_EDGE = 600

    // ---------------------------------------------------------------- src io

    fun externalRoot(context: Context): File =
        context.getExternalFilesDir(null) ?: context.filesDir

    /** Resolve a file: src to a File, refusing anything outside the root. */
    fun fileForSrc(context: Context, src: String): File? {
        if (!src.startsWith("file:")) return null
        val rel = src.removePrefix("file:").trimStart('/')
        if (rel.isEmpty()) return null
        val root = externalRoot(context)
        val file = File(root, rel)
        return try {
            val rootPath = root.canonicalPath
            val filePath = file.canonicalPath
            if (filePath == rootPath || filePath.startsWith(rootPath + File.separator)) file else null
        } catch (e: Exception) {
            null
        }
    }

    fun uriForSrc(src: String): Uri? =
        if (src.startsWith("uri:")) Uri.parse(src.removePrefix("uri:")) else null

    fun openSrcStream(context: Context, src: String): InputStream? {
        return try {
            val file = fileForSrc(context, src)
            if (file != null) {
                if (file.isFile) FileInputStream(file) else null
            } else {
                val uri = uriForSrc(src) ?: return null
                context.contentResolver.openInputStream(uri)
            }
        } catch (e: Exception) {
            null
        }
    }

    fun mimeForSrc(context: Context, src: String): String {
        val uri = uriForSrc(src)
        if (uri != null) {
            try {
                context.contentResolver.getType(uri)?.let { return it }
            } catch (e: Exception) {
                // fall through to extension guess
            }
        }
        val name = src.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
    }

    fun isVideoMime(mime: String?): Boolean = mime != null && mime.startsWith("video/")

    fun typeForMime(mime: String?): String = if (isVideoMime(mime)) "video" else "image"

    // ---------------------------------------------------------------- names

    /** Make a notebook / file name safe to use as a single path segment. */
    fun sanitizeSegment(raw: String?, fallback: String): String {
        var s = (raw ?: "").trim()
        s = s.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
        s = s.trim('.', ' ')
        if (s.isEmpty() || s == "." || s == "..") s = fallback
        if (s.length > 80) s = s.substring(0, 80).trim()
        return if (s.isEmpty()) fallback else s
    }

    fun extensionForMime(mime: String?): String? {
        if (mime.isNullOrEmpty()) return null
        return MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
    }

    /** Ensure [name] has an extension, deriving one from [mime] if needed. */
    fun ensureExtension(name: String, mime: String?): String {
        val base = sanitizeSegment(name, "media")
        if (base.contains('.') && !base.endsWith(".")) return base
        val ext = extensionForMime(mime) ?: return base
        return base.trimEnd('.') + "." + ext
    }

    /** Pick a non-existing file in [dir], suffixing a timestamp on conflict. */
    fun uniqueFile(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, stem + "_" + System.currentTimeMillis() + ext)
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, stem + "_" + System.currentTimeMillis() + "_" + n + ext)
            n++
        }
        return candidate
    }

    fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
        }
        output.flush()
    }

    // ---------------------------------------------------------------- metadata

    data class Meta(
        val name: String,
        val mime: String?,
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val takenAt: Long?
    )

    fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
                } else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun queryLastModified(context: Context, uri: Uri): Long? {
        // Document providers expose last_modified; media providers may not.
        return try {
            context.contentResolver.query(uri, arrayOf("last_modified"), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    val v = c.getLong(0)
                    if (v > 0) v else null
                } else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Best-effort metadata for a picked Uri. Never throws. */
    fun metadataForUri(context: Context, uri: Uri): Meta {
        var mime: String? = null
        try {
            mime = context.contentResolver.getType(uri)
        } catch (e: Exception) {
            // ignore
        }
        val name = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "media"
        if (mime == null) {
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext.isNotEmpty()) {
                mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }
        }
        var width = 0
        var height = 0
        var duration = 0L
        if (isVideoMime(mime)) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if ((rotation == 90 || rotation == 270) && width > 0 && height > 0) {
                    val tmp = width; width = height; height = tmp
                }
            } catch (e: Exception) {
                // leave zeros
            } finally {
                try { retriever.release() } catch (e: Exception) { }
            }
        } else {
            try {
                val opts = BitmapFactory.Options()
                opts.inJustDecodeBounds = true
                context.contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, opts)
                }
                if (opts.outWidth > 0) width = opts.outWidth
                if (opts.outHeight > 0) height = opts.outHeight
            } catch (e: Exception) {
                // leave zeros
            }
        }
        return Meta(name, mime, width, height, duration, queryLastModified(context, uri))
    }

    /** Best-effort dimensions/duration for a stored src. Never throws. */
    fun dimensionsForSrc(context: Context, src: String, mime: String?): Triple<Int, Int, Long> {
        var width = 0
        var height = 0
        var duration = 0L
        try {
            if (isVideoMime(mime)) {
                val retriever = MediaMetadataRetriever()
                try {
                    val file = fileForSrc(context, src)
                    val uri = uriForSrc(src)
                    when {
                        file != null -> retriever.setDataSource(file.absolutePath)
                        uri != null -> retriever.setDataSource(context, uri)
                        else -> return Triple(0, 0, 0L)
                    }
                    width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if ((rotation == 90 || rotation == 270) && width > 0 && height > 0) {
                        val tmp = width; width = height; height = tmp
                    }
                } finally {
                    try { retriever.release() } catch (e: Exception) { }
                }
            } else {
                val opts = BitmapFactory.Options()
                opts.inJustDecodeBounds = true
                openSrcStream(context, src)?.use { input ->
                    BitmapFactory.decodeStream(input, null, opts)
                }
                if (opts.outWidth > 0) width = opts.outWidth
                if (opts.outHeight > 0) height = opts.outHeight
            }
        } catch (e: Exception) {
            // leave zeros
        }
        return Triple(width, height, duration)
    }

    // ---------------------------------------------------------------- thumbnails

    private fun thumbCacheFile(context: Context, src: String): File {
        val dir = File(context.cacheDir, "thumbs")
        if (!dir.exists()) dir.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256").digest(src.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(dir, "$hex.jpg")
    }

    /**
     * Return a JPEG thumbnail file (longest edge <= 600px) for [src],
     * generating and caching it on first use. Null if it cannot be made.
     */
    fun thumbnailFile(context: Context, src: String): File? {
        val cache = thumbCacheFile(context, src)
        if (cache.isFile && cache.length() > 0) return cache
        val mime = mimeForSrc(context, src)
        val bitmap: Bitmap? = try {
            if (isVideoMime(mime)) videoFrame(context, src) else decodeSampled(context, src)
        } catch (e: Exception) {
            null
        }
        if (bitmap == null) return null
        return try {
            val scaled = scaleToMaxEdge(bitmap, THUMB_MAX_EDGE)
            val tmp = File(cache.parentFile, cache.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
            if (tmp.renameTo(cache)) cache else {
                tmp.delete()
                if (cache.isFile) cache else null
            }
        } catch (e: Exception) {
            try { bitmap.recycle() } catch (ignored: Exception) { }
            null
        }
    }

    private fun scaleToMaxEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge || longest == 0) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val newW = maxOf(1, (w * ratio).toInt())
        val newH = maxOf(1, (h * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    private fun decodeSampled(context: Context, src: String): Bitmap? {
        val bounds = BitmapFactory.Options()
        bounds.inJustDecodeBounds = true
        openSrcStream(context, src)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= THUMB_MAX_EDGE ||
            bounds.outHeight / (sample * 2) >= THUMB_MAX_EDGE
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options()
        opts.inSampleSize = sample
        return openSrcStream(context, src)?.use { input ->
            BitmapFactory.decodeStream(input, null, opts)
        }
    }

    private fun videoFrame(context: Context, src: String): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            val file = fileForSrc(context, src)
            val uri = uriForSrc(src)
            when {
                file != null -> retriever.setDataSource(file.absolutePath)
                uri != null -> retriever.setDataSource(context, uri)
                else -> return null
            }
            // getFrameAtTime(timeUs, option) is API 27+; minSdk is 26.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.frameAtTime
            } else {
                retriever.frameAtTime
            }
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (e: Exception) { }
        }
    }

    // ---------------------------------------------------------------- MediaStore (gallery visibility)

    /**
     * Copy [source] stream into MediaStore under Pictures/RiJi/<notebook>
     * (or Movies/... for video) so it shows in the gallery.
     * Returns true on success.
     */
    fun registerInGallery(
        context: Context,
        notebookName: String,
        displayName: String,
        mime: String?,
        openSource: () -> InputStream?
    ): Boolean {
        val isVideo = isVideoMime(mime)
        val safeNotebook = sanitizeSegment(notebookName, "default")
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val relativePath = (if (isVideo) "Movies" else "Pictures") + "/RiJi/" + safeNotebook
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        if (!mime.isNullOrEmpty()) values.put(MediaStore.MediaColumns.MIME_TYPE, mime)
        var legacyFile: File? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            values.put(MediaStore.MediaColumns.IS_PENDING, 1)
        } else {
            @Suppress("DEPRECATION")
            val base = Environment.getExternalStoragePublicDirectory(
                if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
            )
            val dir = File(base, "RiJi/" + safeNotebook)
            if (!dir.exists()) dir.mkdirs()
            legacyFile = uniqueFile(dir, displayName)
            @Suppress("DEPRECATION")
            values.put(MediaStore.MediaColumns.DATA, legacyFile.absolutePath)
        }
        var itemUri: Uri? = null
        return try {
            itemUri = context.contentResolver.insert(collection, values) ?: return false
            val input = openSource() ?: run {
                try { context.contentResolver.delete(itemUri, null, null) } catch (e: Exception) { }
                return false
            }
            input.use { stream ->
                val out = context.contentResolver.openOutputStream(itemUri)
                    ?: return false
                out.use { copyStream(stream, it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues()
                done.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(itemUri, done, null, null)
            }
            true
        } catch (e: Exception) {
            if (itemUri != null) {
                try { context.contentResolver.delete(itemUri, null, null) } catch (ignored: Exception) { }
            }
            try { legacyFile?.delete() } catch (ignored: Exception) { }
            false
        }
    }

    /**
     * Delete the MediaStore copies previously registered for [displayName]
     * under RiJi/<notebook>. Best effort; failures are ignored.
     */
    fun unregisterFromGallery(context: Context, notebookName: String, displayName: String) {
        val safeNotebook = sanitizeSegment(notebookName, "default")
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures",
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies"
        )
        for ((collection, top) in collections) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val rel = "$top/RiJi/$safeNotebook"
                    // RELATIVE_PATH is stored with a trailing slash on most devices.
                    context.contentResolver.delete(
                        collection,
                        "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?) AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                        arrayOf(rel, "$rel/", displayName)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val column = MediaStore.MediaColumns.DATA
                    context.contentResolver.delete(
                        collection,
                        "$column LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                        arrayOf("%/RiJi/$safeNotebook/%", displayName)
                    )
                }
            } catch (e: Exception) {
                // ignore: not ours / already gone / no permission
            }
        }
    }

    // ---------------------------------------------------------------- sizes

    fun dirSize(file: File?): Pair<Long, Long> {
        if (file == null || !file.exists()) return 0L to 0L
        if (file.isFile) return file.length() to 1L
        var bytes = 0L
        var count = 0L
        val children = try { file.listFiles() } catch (e: Exception) { null }
        if (children != null) {
            for (child in children) {
                val (b, c) = dirSize(child)
                bytes += b
                count += c
            }
        }
        return bytes to count
    }
}
