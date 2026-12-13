package com.taiying.riji

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.activity.result.IntentSenderRequest
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * window.AndroidBridge — the native side of the diary UI.
 *
 * Async methods take a requestId and answer through
 * window.__bridgeCallback(requestId, jsonString) (see MainActivity).
 * @JavascriptInterface methods run on a binder thread, so anything that
 * touches UI / launchers is posted to the main thread, and anything slow
 * runs on the IO executor.
 */
class AndroidBridge(private val activity: MainActivity) {

    private val context: Context get() = activity

    private fun callback(requestId: String, result: JSONObject) =
        activity.bridgeCallback(requestId, result)

    private fun fail(requestId: String, error: String) =
        callback(requestId, JSONObject().put("ok", false).put("error", error))

    // ---------------------------------------------------------------- misc

    @JavascriptInterface
    fun haptic(type: String) {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(VibratorManager::class.java)
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            val effect = when (type) {
                "medium" -> VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE)
                "success" -> VibrationEffect.createWaveform(longArrayOf(0, 15, 60, 25), -1)
                else -> VibrationEffect.createOneShot(10, VibrationEffect.DEFAULT_AMPLITUDE) // light
            }
            vibrator.vibrate(effect)
        } catch (e: Exception) {
            // haptics are best-effort
        }
    }

    @JavascriptInterface
    fun appVersion(): String {
        var versionName = "1.0.0"
        var versionCode = 1L
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            versionName = info.versionName ?: versionName
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: Exception) {
            // keep defaults
        }
        return JSONObject()
            .put("versionName", versionName)
            .put("versionCode", versionCode)
            .toString()
    }

    private fun currentVersionCode(): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: Exception) {
            1L
        }
    }

    @JavascriptInterface
    fun copyText(text: String) {
        activity.runOnUiThread {
            try {
                val clipboard =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("日记", text))
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    @JavascriptInterface
    fun shareText(text: String) {
        activity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_SEND)
                intent.type = "text/plain"
                intent.putExtra(Intent.EXTRA_TEXT, text)
                activity.startActivity(Intent.createChooser(intent, "分享"))
            } catch (e: Exception) {
                activity.toast("无法分享")
            }
        }
    }

    // ---------------------------------------------------------------- picking

    @JavascriptInterface
    fun pickMedia(requestId: String, kind: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        when (kind) {
            "image" -> intent.type = "image/*"
            "video" -> intent.type = "video/*"
            else -> {
                intent.type = "*/*"
                intent.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            }
        }
        activity.runOnUiThread {
            activity.pickRequestId = requestId
            try {
                activity.pickMediaLauncher.launch(intent)
            } catch (e: Exception) {
                activity.pickRequestId = null
                fail(requestId, "no_picker")
            }
        }
    }

    /** Called by MainActivity with the picked Uris; metadata is read on IO. */
    fun onMediaPicked(requestId: String, uris: List<Uri>) {
        activity.ioExecutor.execute {
            val items = JSONArray()
            for (uri in uris) {
                val meta = MediaHelper.metadataForUri(context, uri)
                val item = JSONObject()
                item.put("uri", uri.toString())
                item.put("name", meta.name)
                item.put("mime", meta.mime ?: JSONObject.NULL)
                item.put("type", MediaHelper.typeForMime(meta.mime))
                item.put("width", meta.width)
                item.put("height", meta.height)
                item.put("duration", meta.durationMs)
                if (meta.takenAt != null) item.put("takenAt", meta.takenAt)
                else item.put("takenAt", JSONObject.NULL)
                items.put(item)
            }
            callback(requestId, JSONObject().put("ok", true).put("items", items))
        }
    }

    // ---------------------------------------------------------------- storing

    @JavascriptInterface
    fun storeMedia(requestId: String, json: String) {
        val payload = try {
            JSONObject(json)
        } catch (e: Exception) {
            fail(requestId, "bad_json")
            return
        }
        activity.ioExecutor.execute {
            try {
                doStoreMedia(requestId, payload)
            } catch (e: Exception) {
                fail(requestId, e.message ?: "store_failed")
            }
        }
    }

    private fun doStoreMedia(requestId: String, payload: JSONObject) {
        val itemsIn = payload.optJSONArray("items") ?: JSONArray()
        val notebookName = MediaHelper.sanitizeSegment(payload.optString("notebookName", ""), "default")
        val storageMode = payload.optString("storageMode", "smart")
        val processMode = payload.optString("processMode", "copy")
        val galleryVisible = payload.optBoolean("galleryVisible", false)

        val itemsOut = JSONArray()
        val notes = mutableListOf<String>()
        var failures = 0
        val originalsToDelete = mutableListOf<Uri>()

        val destDir = File(MediaHelper.externalRoot(context), "RiJi/$notebookName")

        for (i in 0 until itemsIn.length()) {
            val item = itemsIn.optJSONObject(i) ?: continue
            val uriString = item.optString("uri", "")
            if (uriString.isEmpty()) {
                failures++
                continue
            }
            val uri = Uri.parse(uriString)
            var mime = item.optString("mime", "").ifEmpty { null }
            if (mime == null) {
                try { mime = context.contentResolver.getType(uri) } catch (e: Exception) { }
            }
            val type = item.optString("type", "").ifEmpty { MediaHelper.typeForMime(mime) }
            var name = item.optString("name", "")
            if (name.isEmpty()) {
                name = MediaHelper.queryDisplayName(context, uri) ?: "media"
            }
            var width = item.optInt("width", 0)
            var height = item.optInt("height", 0)
            var duration = item.optLong("duration", 0L)

            if (storageMode == "asis") {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    // Grant may already be taken, or not offered by provider.
                }
                val src = "uri:$uriString"
                if (width == 0 && height == 0) {
                    val dims = MediaHelper.dimensionsForSrc(context, src, mime)
                    width = dims.first; height = dims.second; duration = dims.third
                }
                itemsOut.put(
                    JSONObject()
                        .put("src", src)
                        .put("type", type)
                        .put("name", name)
                        .put("width", width)
                        .put("height", height)
                        .put("duration", duration)
                )
                continue
            }

            // smart: copy the original into RiJi/<notebook>/ (streamed).
            try {
                if (!destDir.exists()) destDir.mkdirs()
                val noMedia = File(destDir, ".nomedia")
                if (!noMedia.exists()) {
                    try { noMedia.createNewFile() } catch (e: Exception) { }
                }
                val finalName = MediaHelper.ensureExtension(name, mime)
                val destFile = MediaHelper.uniqueFile(destDir, finalName)
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("cannot open $uriString")
                input.use { stream ->
                    FileOutputStream(destFile).use { out ->
                        MediaHelper.copyStream(stream, out)
                    }
                }
                val src = "file:RiJi/$notebookName/${destFile.name}"
                if (width == 0 && height == 0) {
                    val dims = MediaHelper.dimensionsForSrc(context, src, mime)
                    width = dims.first; height = dims.second; duration = dims.third
                }
                if (galleryVisible) {
                    val registered = MediaHelper.registerInGallery(
                        context, notebookName, destFile.name, mime
                    ) { FileInputStream(destFile) }
                    if (!registered) notes.add("「${destFile.name}」未能登记到相册")
                }
                itemsOut.put(
                    JSONObject()
                        .put("src", src)
                        .put("type", type)
                        .put("name", destFile.name)
                        .put("width", width)
                        .put("height", height)
                        .put("duration", duration)
                )
                if (processMode == "move") {
                    originalsToDelete.add(uri)
                }
            } catch (e: Exception) {
                failures++
                notes.add("「$name」保存失败")
            }
        }

        val result = JSONObject()
            .put("ok", failures == 0)
            .put("items", itemsOut)

        if (originalsToDelete.isEmpty()) {
            if (notes.isNotEmpty()) result.put("note", notes.joinToString("；"))
            callback(requestId, result)
            return
        }

        // move: try to delete originals now that copies are safe.
        val needConfirmation = mutableListOf<Uri>()
        var deleted = 0
        for (uri in originalsToDelete) {
            val done = try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (e: Exception) {
                false
            }
            if (done) deleted++ else needConfirmation.add(uri)
        }
        if (needConfirmation.isEmpty()) {
            if (deleted > 0) notes.add("原文件已删除")
            if (notes.isNotEmpty()) result.put("note", notes.joinToString("；"))
            callback(requestId, result)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mediaUris = needConfirmation.mapNotNull { toMediaStoreUri(it) }
            if (mediaUris.isNotEmpty()) {
                try {
                    val pendingIntent =
                        MediaStore.createDeleteRequest(context.contentResolver, mediaUris)
                    if (notes.isNotEmpty()) result.put("note", notes.joinToString("；"))
                    activity.runOnUiThread {
                        activity.pendingStoreRequestId = requestId
                        activity.pendingStoreResult = result
                        try {
                            activity.deleteRequestLauncher.launch(
                                IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                            )
                        } catch (e: Exception) {
                            activity.pendingStoreRequestId = null
                            activity.pendingStoreResult = null
                            val existing = result.optString("note", "")
                            val note = "原文件未能删除，已保留"
                            result.put("note", if (existing.isEmpty()) note else "$existing；$note")
                            callback(requestId, result)
                        }
                    }
                    return
                } catch (e: Exception) {
                    // fall through to the retained note
                }
            }
        }
        notes.add("原文件未能删除，已保留")
        result.put("note", notes.joinToString("；"))
        callback(requestId, result)
    }

    /** Convert a media-documents Uri (image:123) to a MediaStore Uri, if possible. */
    private fun toMediaStoreUri(uri: Uri): Uri? {
        if (uri.authority == MediaStore.AUTHORITY) return uri
        return try {
            if (!DocumentsContract.isDocumentUri(context, uri)) return null
            val docId = DocumentsContract.getDocumentId(uri) ?: return null
            val parts = docId.split(":", limit = 2)
            if (parts.size != 2) return null
            val id = parts[1].toLongOrNull() ?: return null
            val collection = when (parts[0]) {
                "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else -> return null
            }
            Uri.withAppendedPath(collection, id.toString())
        } catch (e: Exception) {
            null
        }
    }

    @JavascriptInterface
    fun deleteMediaFiles(json: String) {
        val payload = try {
            JSONObject(json)
        } catch (e: Exception) {
            return
        }
        val srcs = payload.optJSONArray("srcs") ?: return
        val list = mutableListOf<String>()
        for (i in 0 until srcs.length()) {
            srcs.optString(i, "").takeIf { it.isNotEmpty() }?.let { list.add(it) }
        }
        activity.ioExecutor.execute {
            for (src in list) {
                try {
                    val file = MediaHelper.fileForSrc(context, src)
                    if (file != null) {
                        if (file.isFile) file.delete()
                    } else {
                        // uri: never touch the original; just drop our grant.
                        val uri = MediaHelper.uriForSrc(src)
                        if (uri != null) {
                            try {
                                context.contentResolver.releasePersistableUriPermission(
                                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                                )
                            } catch (e: Exception) {
                                // no grant held; fine
                            }
                        }
                    }
                } catch (e: Exception) {
                    // best effort
                }
            }
        }
    }

    @JavascriptInterface
    fun setGalleryVisible(requestId: String, json: String) {
        val payload = try {
            JSONObject(json)
        } catch (e: Exception) {
            fail(requestId, "bad_json")
            return
        }
        activity.ioExecutor.execute {
            var allOk = true
            try {
                val notebookName =
                    MediaHelper.sanitizeSegment(payload.optString("notebookName", ""), "default")
                val visible = payload.optBoolean("visible", false)
                val srcs = payload.optJSONArray("srcs") ?: JSONArray()
                for (i in 0 until srcs.length()) {
                    val src = srcs.optString(i, "")
                    if (src.isEmpty()) continue
                    val file = MediaHelper.fileForSrc(context, src)
                    val uri = MediaHelper.uriForSrc(src)
                    val displayName = when {
                        file != null -> file.name
                        uri != null -> MediaHelper.queryDisplayName(context, uri)
                            ?: src.substringAfterLast('/')
                        else -> src.substringAfterLast('/')
                    }
                    if (visible) {
                        val mime = MediaHelper.mimeForSrc(context, src)
                        val ok = MediaHelper.registerInGallery(
                            context, notebookName, displayName, mime
                        ) { MediaHelper.openSrcStream(context, src) }
                        if (!ok) allOk = false
                    } else {
                        MediaHelper.unregisterFromGallery(context, notebookName, displayName)
                    }
                }
            } catch (e: Exception) {
                allOk = false
            }
            callback(requestId, JSONObject().put("ok", allOk))
        }
    }

    // ---------------------------------------------------------------- location

    @JavascriptInterface
    fun getLocation(requestId: String) {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) {
            startLocation(requestId)
        } else {
            activity.runOnUiThread {
                activity.locationRequestId = requestId
                try {
                    activity.locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } catch (e: Exception) {
                    activity.locationRequestId = null
                    fail(requestId, "permission_denied")
                }
            }
        }
    }

    /** Permission already granted. Last-known first, then a single update. */
    fun startLocation(requestId: String) {
        activity.runOnUiThread {
            val manager =
                context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager == null) {
                fail(requestId, "no_location_service")
                return@runOnUiThread
            }
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            var best: Location? = null
            for (provider in providers) {
                try {
                    @Suppress("MissingPermission")
                    val loc = manager.getLastKnownLocation(provider)
                    if (loc != null && (best == null || loc.time > best!!.time)) {
                        best = loc
                    }
                } catch (e: Exception) {
                    // provider unavailable / no permission for it
                }
            }
            val freshEnough = best != null &&
                System.currentTimeMillis() - best!!.time < 5 * 60 * 1000L
            if (freshEnough) {
                callback(
                    requestId,
                    JSONObject().put("ok", true)
                        .put("lat", best!!.latitude)
                        .put("lng", best!!.longitude)
                )
                return@runOnUiThread
            }

            val answered = AtomicBoolean(false)
            fun answer(loc: Location?) {
                if (!answered.compareAndSet(false, true)) return
                if (loc != null) {
                    callback(
                        requestId,
                        JSONObject().put("ok", true)
                            .put("lat", loc.latitude)
                            .put("lng", loc.longitude)
                    )
                } else if (best != null) {
                    callback(
                        requestId,
                        JSONObject().put("ok", true)
                            .put("lat", best!!.latitude)
                            .put("lng", best!!.longitude)
                    )
                } else {
                    fail(requestId, "timeout")
                }
            }

            val provider = providers.firstOrNull { p ->
                try { manager.isProviderEnabled(p) } catch (e: Exception) { false }
            }
            if (provider == null) {
                answer(null)
                return@runOnUiThread
            }

            Handler(Looper.getMainLooper()).postDelayed({ answer(null) }, 10_000L)

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    @Suppress("MissingPermission")
                    manager.getCurrentLocation(
                        provider,
                        CancellationSignal(),
                        ContextCompat.getMainExecutor(context),
                        object : Consumer<Location> {
                            override fun accept(loc: Location?) {
                                answer(loc)
                            }
                        }
                    )
                } else {
                    @Suppress("DEPRECATION", "MissingPermission")
                    manager.requestSingleUpdate(
                        provider,
                        object : LocationListener {
                            override fun onLocationChanged(loc: Location) {
                                answer(loc)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onStatusChanged(
                                provider: String?,
                                status: Int,
                                extras: Bundle?
                            ) {
                            }

                            override fun onProviderEnabled(provider: String) {}
                            override fun onProviderDisabled(provider: String) {}
                        },
                        Looper.getMainLooper()
                    )
                }
            } catch (e: Exception) {
                answer(null)
            }
        }
    }

    @JavascriptInterface
    fun geocode(requestId: String, lat: Double, lng: Double) {
        activity.ioExecutor.execute {
            var name = ""
            try {
                @Suppress("DEPRECATION")
                val results = Geocoder(context, Locale.CHINA).getFromLocation(lat, lng, 1)
                val address = results?.firstOrNull()
                if (address != null) name = formatAddress(address)
            } catch (e: Exception) {
                name = ""
            }
            callback(
                requestId,
                JSONObject().put("ok", name.isNotEmpty()).put("name", name)
            )
        }
    }

    @JavascriptInterface
    fun searchPlace(requestId: String, query: String) {
        activity.ioExecutor.execute {
            val places = JSONArray()
            try {
                @Suppress("DEPRECATION")
                val results =
                    Geocoder(context, Locale.CHINA).getFromLocationName(query, 10)
                if (results != null) {
                    for (address in results) {
                        val name = listOfNotNull(
                            address.featureName?.takeIf { it.isNotEmpty() },
                            address.locality?.takeIf { it.isNotEmpty() }
                        ).firstOrNull() ?: formatAddress(address)
                        places.put(
                            JSONObject()
                                .put("name", name)
                                .put("address", formatAddress(address))
                                .put("lat", address.latitude)
                                .put("lng", address.longitude)
                        )
                    }
                }
            } catch (e: Exception) {
                // empty array below
            }
            callback(
                requestId,
                JSONObject().put("ok", places.length() > 0).put("places", places)
            )
        }
    }

    private fun formatAddress(address: Address): String {
        val parts = mutableListOf<String>()
        fun add(value: String?) {
            val v = value?.trim().orEmpty()
            if (v.isNotEmpty() && !parts.contains(v)) parts.add(v)
        }
        add(address.adminArea)       // 省
        add(address.locality)        // 市
        add(address.subLocality)     // 区/县
        add(address.thoroughfare)    // 街道
        add(address.subThoroughfare) // 门牌
        if (parts.isEmpty()) {
            add(address.getAddressLine(0))
        }
        return parts.joinToString("")
    }

    // ---------------------------------------------------------------- zip export / import

    @JavascriptInterface
    fun exportZip(requestId: String, json: String) {
        val payload = try {
            JSONObject(json)
        } catch (e: Exception) {
            fail(requestId, "bad_json")
            return
        }
        var suggested = payload.optString("suggestedName", "日记备份.zip")
        if (!suggested.lowercase().endsWith(".zip")) suggested += ".zip"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "application/zip"
        intent.putExtra(Intent.EXTRA_TITLE, suggested)
        activity.runOnUiThread {
            activity.exportRequestId = requestId
            activity.exportPayload = payload
            try {
                activity.exportZipLauncher.launch(intent)
            } catch (e: Exception) {
                activity.exportRequestId = null
                activity.exportPayload = null
                fail(requestId, "no_picker")
            }
        }
    }

    fun onExportTargetChosen(requestId: String, payload: JSONObject, target: Uri) {
        activity.ioExecutor.execute {
            try {
                val out = context.contentResolver.openOutputStream(target, "wt")
                    ?: throw IllegalStateException("cannot open target")
                ZipOutputStream(out.buffered()).use { zip ->
                    val files = payload.optJSONArray("files") ?: JSONArray()
                    for (i in 0 until files.length()) {
                        val entry = files.optJSONObject(i) ?: continue
                        val path = safeRelativePath(entry.optString("path", ""))
                        if (path.isEmpty()) continue
                        zip.putNextEntry(ZipEntry(path))
                        zip.write(entry.optString("content", "").toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    }
                    val media = payload.optJSONArray("media") ?: JSONArray()
                    for (i in 0 until media.length()) {
                        val entry = media.optJSONObject(i) ?: continue
                        val src = entry.optString("src", "")
                        val archivePath = safeRelativePath(entry.optString("archivePath", ""))
                        if (src.isEmpty() || archivePath.isEmpty()) continue
                        val input = MediaHelper.openSrcStream(context, src) ?: continue
                        zip.putNextEntry(ZipEntry(archivePath))
                        input.use { MediaHelper.copyStream(it, zip) }
                        zip.closeEntry()
                    }
                }
                val name = MediaHelper.queryDisplayName(context, target)
                    ?: payload.optString("suggestedName", "日记备份.zip")
                callback(requestId, JSONObject().put("ok", true).put("name", name))
            } catch (e: Exception) {
                fail(requestId, e.message ?: "export_failed")
            }
        }
    }

    @JavascriptInterface
    fun importZip(requestId: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "application/zip"
        intent.putExtra(
            Intent.EXTRA_MIME_TYPES,
            arrayOf("application/zip", "application/x-zip-compressed")
        )
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.runOnUiThread {
            activity.importRequestId = requestId
            try {
                activity.importZipLauncher.launch(intent)
            } catch (e: Exception) {
                activity.importRequestId = null
                fail(requestId, "no_picker")
            }
        }
    }

    fun onImportSourceChosen(requestId: String, source: Uri) {
        activity.ioExecutor.execute {
            try {
                val tmpDir = File(context.cacheDir, "import_tmp")
                deleteRecursively(tmpDir)
                tmpDir.mkdirs()
                val tmpRoot = tmpDir.canonicalPath

                val input = context.contentResolver.openInputStream(source)
                    ?: throw IllegalStateException("cannot open zip")
                ZipInputStream(input.buffered()).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val rel = safeRelativePath(entry.name)
                        if (!entry.isDirectory && rel.isNotEmpty()) {
                            val dest = File(tmpDir, rel)
                            // Zip-slip guard: dest must stay inside import_tmp.
                            if (dest.canonicalPath.startsWith(tmpRoot + File.separator)) {
                                dest.parentFile?.mkdirs()
                                FileOutputStream(dest).use { out ->
                                    MediaHelper.copyStream(zip, out)
                                }
                            }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }

                val manifestFile = File(tmpDir, "manifest.json")
                if (!manifestFile.isFile) {
                    fail(requestId, "no_manifest")
                    return@execute
                }
                val manifestText = manifestFile.readText(Charsets.UTF_8)
                val manifest = JSONObject(manifestText)

                // Every archivePath / coverArchivePath mentioned anywhere in
                // the manifest (moments[].media[], notebooks[].cover...).
                val archivePaths = linkedSetOf<String>()
                collectArchivePaths(manifest, archivePaths)

                val importedRoot = File(MediaHelper.externalRoot(context), "RiJi/imported")
                val mediaMap = JSONObject()
                for (archivePath in archivePaths) {
                    val rel = safeRelativePath(archivePath)
                    if (rel.isEmpty()) continue
                    val extracted = File(tmpDir, rel)
                    if (!extracted.isFile) continue
                    if (!extracted.canonicalPath.startsWith(tmpRoot + File.separator)) continue
                    val dest = File(importedRoot, rel)
                    dest.parentFile?.mkdirs()
                    FileInputStream(extracted).use { stream ->
                        FileOutputStream(dest).use { out ->
                            MediaHelper.copyStream(stream, out)
                        }
                    }
                    mediaMap.put(archivePath, "file:RiJi/imported/$rel")
                }

                deleteRecursively(tmpDir)
                callback(
                    requestId,
                    JSONObject()
                        .put("ok", true)
                        .put("manifest", manifest)
                        .put("mediaMap", mediaMap)
                )
            } catch (e: Exception) {
                fail(requestId, e.message ?: "import_failed")
            }
        }
    }

    private fun collectArchivePaths(node: Any?, out: MutableSet<String>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = node.opt(key)
                    if ((key == "archivePath" || key == "coverArchivePath") &&
                        value is String && value.isNotEmpty()
                    ) {
                        out.add(value)
                    } else {
                        collectArchivePaths(value, out)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectArchivePaths(node.opt(i), out)
                }
            }
        }
    }

    /** Strip leading slashes and any "." / ".." segments from a zip path. */
    private fun safeRelativePath(raw: String): String {
        val parts = raw.replace('\\', '/').split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
        return parts.joinToString("/")
    }

    private fun deleteRecursively(file: File) {
        try {
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursively(it) }
            }
            file.delete()
        } catch (e: Exception) {
            // best effort
        }
    }

    // ---------------------------------------------------------------- share image

    @JavascriptInterface
    fun shareImage(requestId: String, base64Png: String) {
        activity.ioExecutor.execute {
            try {
                val data = base64Png.substringAfter("base64,", base64Png)
                val bytes = Base64.decode(data, Base64.DEFAULT)
                val dir = File(context.cacheDir, "share")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "card.png")
                FileOutputStream(file).use { it.write(bytes) }
                val uri = FileProvider.getUriForFile(
                    context, "com.taiying.riji.fileprovider", file
                )
                activity.runOnUiThread {
                    try {
                        val intent = Intent(Intent.ACTION_SEND)
                        intent.type = "image/png"
                        intent.putExtra(Intent.EXTRA_STREAM, uri)
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        activity.startActivity(Intent.createChooser(intent, "分享"))
                        callback(requestId, JSONObject().put("ok", true))
                    } catch (e: Exception) {
                        fail(requestId, "share_failed")
                    }
                }
            } catch (e: Exception) {
                fail(requestId, e.message ?: "share_failed")
            }
        }
    }

    // ---------------------------------------------------------------- update

    @JavascriptInterface
    fun checkUpdate(requestId: String) {
        activity.ioExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(
                    "https://raw.githubusercontent.com/erling060512-sudo/RiJi/main/version.json"
                )
                connection = url.openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/json")
                val code = connection.responseCode
                if (code !in 200..299) {
                    fail(requestId, "http_$code")
                    return@execute
                }
                val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
                val remote = JSONObject(text)
                val remoteCode = remote.optLong("versionCode", 0L)
                callback(
                    requestId,
                    JSONObject()
                        .put("ok", true)
                        .put("hasUpdate", remoteCode > currentVersionCode())
                        .put("versionName", remote.optString("versionName", ""))
                        .put("versionCode", remoteCode)
                        .put("notes", remote.optString("notes", ""))
                        .put("url", remote.optString("url", ""))
                )
            } catch (e: Exception) {
                fail(requestId, e.message ?: "network_error")
            } finally {
                try { connection?.disconnect() } catch (e: Exception) { }
            }
        }
    }

    @JavascriptInterface
    fun downloadAndInstall(url: String) {
        if (url.isEmpty()) {
            activity.toast("下载地址为空")
            return
        }
        // Android 8+ (our minSdk is 26): installing needs a per-app grant.
        if (!context.packageManager.canRequestPackageInstalls()) {
            activity.runOnUiThread {
                activity.toast("请先允许「日记」安装应用，然后再点一次更新")
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + context.packageName)
                    )
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    // settings page unavailable
                }
            }
            return
        }
        activity.toast("开始下载更新…")
        activity.ioExecutor.execute {
            var connection: HttpURLConnection? = null
            try {
                val dir = File(context.cacheDir, "update")
                if (!dir.exists()) dir.mkdirs()
                val apk = File(dir, "RiJi.apk")
                connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 60_000
                connection.instanceFollowRedirects = true
                val code = connection.responseCode
                if (code !in 200..299) {
                    activity.toast("下载失败（$code）")
                    return@execute
                }
                connection.inputStream.use { input ->
                    FileOutputStream(apk).use { out ->
                        MediaHelper.copyStream(input, out)
                    }
                }
                activity.toast("下载完成，正在打开安装…")
                val uri = FileProvider.getUriForFile(
                    context, "com.taiying.riji.fileprovider", apk
                )
                activity.runOnUiThread {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW)
                        intent.setDataAndType(
                            uri, "application/vnd.android.package-archive"
                        )
                        intent.addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_ACTIVITY_NEW_TASK
                        )
                        activity.startActivity(intent)
                    } catch (e: Exception) {
                        activity.toast("无法打开安装界面")
                    }
                }
            } catch (e: Exception) {
                activity.toast("下载失败：${e.message ?: "网络错误"}")
            } finally {
                try { connection?.disconnect() } catch (e: Exception) { }
            }
        }
    }

    // ---------------------------------------------------------------- storage

    @JavascriptInterface
    fun storageUsage(requestId: String) {
        activity.ioExecutor.execute {
            try {
                val mediaDir = File(MediaHelper.externalRoot(context), "RiJi")
                val (mediaBytes, mediaCount) = MediaHelper.dirSize(mediaDir)
                val internalBytes = MediaHelper.dirSize(context.filesDir).first +
                    MediaHelper.dirSize(context.cacheDir).first
                val externalBytes = MediaHelper.dirSize(
                    MediaHelper.externalRoot(context)
                ).first
                callback(
                    requestId,
                    JSONObject()
                        .put("ok", true)
                        .put("appBytes", internalBytes + externalBytes)
                        .put("mediaBytes", mediaBytes)
                        .put("mediaCount", mediaCount)
                )
            } catch (e: Exception) {
                fail(requestId, e.message ?: "storage_failed")
            }
        }
    }
}
