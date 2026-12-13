package com.taiying.riji

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONObject
import java.io.FileInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Single-Activity shell: a full-screen WebView running the diary UI from
 * assets, plus the native bridge (see [AndroidBridge]) and the
 * https://riji.local/m|t/<base64url(src)> media interceptor.
 */
class MainActivity : ComponentActivity() {

    lateinit var webView: WebView
        private set

    val ioExecutor: ExecutorService = Executors.newCachedThreadPool()

    private lateinit var bridge: AndroidBridge

    // ---- pending bridge requests (one at a time per kind) ----
    var pickRequestId: String? = null
    var exportRequestId: String? = null
    var exportPayload: JSONObject? = null
    var importRequestId: String? = null
    var locationRequestId: String? = null

    /** Store-media result waiting on a system delete confirmation. */
    var pendingStoreRequestId: String? = null
    var pendingStoreResult: JSONObject? = null

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    // ---- activity-result launchers (registered before onStart) ----

    val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val requestId = pickRequestId
        pickRequestId = null
        if (requestId == null) return@registerForActivityResult
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            bridgeCallback(requestId, JSONObject().put("ok", false).put("items", org.json.JSONArray()))
            return@registerForActivityResult
        }
        val uris = mutableListOf<Uri>()
        val data = result.data!!
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        // Take persistable grants now, while the picker grant is fresh, so
        // "asis" storage keeps working after a restart.
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: Exception) {
                // Some providers do not offer persistable grants; ignore.
            }
        }
        bridge.onMediaPicked(requestId, uris)
    }

    val exportZipLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val requestId = exportRequestId
        val payload = exportPayload
        exportRequestId = null
        exportPayload = null
        if (requestId == null || payload == null) return@registerForActivityResult
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri == null) {
            bridgeCallback(
                requestId,
                JSONObject().put("ok", false).put("error", "cancelled")
            )
            return@registerForActivityResult
        }
        bridge.onExportTargetChosen(requestId, payload, uri)
    }

    val importZipLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val requestId = importRequestId
        importRequestId = null
        if (requestId == null) return@registerForActivityResult
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri == null) {
            bridgeCallback(
                requestId,
                JSONObject().put("ok", false).put("error", "cancelled")
            )
            return@registerForActivityResult
        }
        bridge.onImportSourceChosen(requestId, uri)
    }

    val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val requestId = locationRequestId
        locationRequestId = null
        if (requestId == null) return@registerForActivityResult
        val granted = grants.values.any { it }
        if (granted) {
            bridge.startLocation(requestId)
        } else {
            bridgeCallback(
                requestId,
                JSONObject().put("ok", false).put("error", "permission_denied")
            )
        }
    }

    val deleteRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val requestId = pendingStoreRequestId
        val storeResult = pendingStoreResult
        pendingStoreRequestId = null
        pendingStoreResult = null
        if (requestId == null || storeResult == null) return@registerForActivityResult
        val note = if (result.resultCode == Activity.RESULT_OK) {
            "原文件已删除"
        } else {
            "已取消删除，原文件保留"
        }
        val existing = storeResult.optString("note", "")
        storeResult.put("note", if (existing.isEmpty()) note else "$existing；$note")
        bridgeCallback(requestId, storeResult)
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileChooserCallback
        fileChooserCallback = null
        if (callback == null) return@registerForActivityResult
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val uris = mutableListOf<Uri>()
        val data = result.data!!
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    // ---- lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        webView.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Match the page background so there is no white flash on load.
        webView.setBackgroundColor(Color.parseColor("#FAF7F2"))
        setContentView(webView)

        bridge = AndroidBridge(this)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        settings.databaseEnabled = true // IndexedDB works out of the box
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.textZoom = 100

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return null
                if (url.host != "riji.local") return null
                val segments = url.pathSegments
                if (segments.size < 2) return notFound()
                val kind = segments[0]
                val src = decodeBase64Url(segments[1]) ?: return notFound()
                return when (kind) {
                    "m" -> serveOriginal(src)
                    "t" -> serveThumbnail(src)
                    else -> notFound()
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                val scheme = url.scheme ?: return false
                if (scheme == "file" || url.host == "riji.local") return false
                if (scheme == "http" || scheme == "https") {
                    // External links leave the diary and open in the browser.
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                    } catch (e: Exception) {
                        // no browser; swallow
                    }
                    return true
                }
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                intent.addCategory(Intent.CATEGORY_OPENABLE)
                intent.type = "*/*"
                val accept = fileChooserParams?.acceptTypes?.filter { it.isNotEmpty() }
                if (!accept.isNullOrEmpty()) {
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, accept.toTypedArray())
                }
                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    filePathCallback?.onReceiveValue(null)
                    false
                }
            }
        }

        webView.addJavascriptInterface(bridge, "AndroidBridge")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Give the page first chance to consume back (close a sheet,
                // leave a detail view, ...). Only exit if it declines.
                webView.evaluateJavascript(
                    "(function(){try{return (window.__onBackPressed && window.__onBackPressed()) ? '1' : '0';}catch(e){return '0';}})()"
                ) { result ->
                    if (result == "\"1\"") {
                        // consumed by the page
                    } else {
                        finish()
                    }
                }
            }
        })

        val restored = if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            null
        }
        if (restored == null) {
            webView.loadUrl("file:///android_asset/index.html")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("AndroidBridge")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (e: Exception) {
            // ignore teardown races
        }
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // ---- helpers used by the bridge ----

    /** Deliver an async bridge result to window.__bridgeCallback. */
    fun bridgeCallback(requestId: String, result: JSONObject) {
        val json = result.toString()
        runOnUiThread {
            val script = "window.__bridgeCallback && window.__bridgeCallback(" +
                JSONObject.quote(requestId) + ", " + JSONObject.quote(json) + ")"
            webView.evaluateJavascript(script, null)
        }
    }

    fun toast(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- media interceptor ----

    private fun notFound(): WebResourceResponse =
        WebResourceResponse(
            "text/plain", "UTF-8", 404, "Not Found",
            mapOf("Cache-Control" to "no-store"),
            "not found".byteInputStream(Charsets.UTF_8)
        )

    private fun serveOriginal(src: String): WebResourceResponse {
        val stream = MediaHelper.openSrcStream(this, src) ?: return notFound()
        val mime = MediaHelper.mimeForSrc(this, src)
        return WebResourceResponse(
            mime, null, 200, "OK",
            mapOf("Cache-Control" to "private, max-age=86400"),
            stream
        )
    }

    private fun serveThumbnail(src: String): WebResourceResponse {
        val thumb = MediaHelper.thumbnailFile(this, src)
        if (thumb != null && thumb.isFile) {
            return try {
                WebResourceResponse(
                    "image/jpeg", null, 200, "OK",
                    mapOf("Cache-Control" to "private, max-age=86400"),
                    FileInputStream(thumb)
                )
            } catch (e: Exception) {
                serveOriginal(src)
            }
        }
        // No thumbnail (unsupported format etc.): fall back to the original.
        return serveOriginal(src)
    }

    private fun decodeBase64Url(encoded: String): String? {
        return try {
            var s = encoded.replace('-', '+').replace('_', '/')
            val rem = s.length % 4
            if (rem == 2) s += "==" else if (rem == 3) s += "="
            val bytes = android.util.Base64.decode(s, android.util.Base64.DEFAULT)
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
