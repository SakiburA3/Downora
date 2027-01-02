package app.trisave

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.*
import android.webkit.*
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.net.URL

private const val HOME = "https://appassets.androidplatform.net/assets/index.html"

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var picker: ValueCallback<Array<Uri>>? = null
    private val jobs = Engine.jobs
    private val pool = Engine.pool

    // YouTube's oEmbed answers much faster than a full yt-dlp lookup.
    private fun quickInfo(url: String): JSONObject? {
        val h = Uri.parse(url).host?.lowercase() ?: return null
        if (!h.endsWith("youtube.com") && h != "youtu.be") return null
        return runCatching {
            val c = URL("https://www.youtube.com/oembed?format=json&url=" + Uri.encode(url)).openConnection()
            c.connectTimeout = 4000
            c.readTimeout = 4000
            val d = JSONObject(c.getInputStream().bufferedReader().use { it.readText() })
            JSONObject().put("title", d.getString("title")).put("thumbnail", d.optString("thumbnail_url"))
        }.getOrNull()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (jobs.values.none { it.status == "running" }) File(cacheDir, "dl").deleteRecursively()
        // Remove the extra copies made by the previous version.
        File(filesDir, "library").deleteRecursively()
        Engine.ready(this)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
        window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                val path = r.url.path ?: ""
                if (r.url.host == "appassets.androidplatform.net" && path.startsWith("/dl/")) {
                    val f = jobs[path.removePrefix("/dl/")]?.file ?: return null
                    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension) ?: "application/octet-stream"
                    return WebResourceResponse(type, null, 200, "OK", mapOf("X-Filename" to Uri.encode(f.name)), f.inputStream())
                }
                if (r.url.host == "appassets.androidplatform.net" && path.startsWith("/media/")) {
                    val uri = r.url.lastPathSegment?.takeIf { it.startsWith("content://media/") } ?: return null
                    val stream = runCatching { contentResolver.openInputStream(Uri.parse(uri)) }.getOrNull() ?: return null
                    return WebResourceResponse(contentResolver.getType(Uri.parse(uri)) ?: "video/mp4", null, stream)
                }
                return loader.shouldInterceptRequest(r.url)
            }
            // Only the bundled page may run here, because it can call the native bridge.
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (r.url.host == "appassets.androidplatform.net") return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                picker?.onReceiveValue(null)
                picker = cb
                startActivityForResult(p.createIntent(), 1)
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl(HOME)
    }

    // Picks up downloads made from the share popup while the app was in the background.
    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.__sync&&__sync();window.__files&&__files()", null)
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        picker?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data))
        picker = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else moveTaskToBack(true) }

    inner class Bridge {
        @JavascriptInterface
        fun sharedFiles(): String = Library.pending(applicationContext)

        @JavascriptInterface
        fun sharedDone(uri: String) = Library.done(applicationContext, uri)

        @JavascriptInterface
        fun mediaFor(name: String, size: String): String = Library.find(applicationContext, name, size.toLongOrNull() ?: -1)

        @JavascriptInterface
        fun deleteMedia(uri: String) { runCatching { contentResolver.delete(Uri.parse(uri), null, null) } }

        @JavascriptInterface
        fun setLang(lang: String) {
            getSharedPreferences("app", 0).edit().putString("lang", lang).apply()
        }

        @JavascriptInterface
        fun takeHistory(): String = SharedHistory.take(applicationContext)

        @JavascriptInterface
        fun info(callback: Int, url: String) {
            pool.execute {
                val out = try {
                    require(Engine.valid(url)) { "Unsupported link" }
                    quickInfo(url) ?: Engine.lookup(applicationContext, url).let { i ->
                        JSONObject().put("title", i.optString("title")).put("thumbnail", i.optString("thumbnail")).put("duration", i.optDouble("duration", 0.0))
                    }
                } catch (e: Exception) { JSONObject().put("error", e.message?.take(250)) }
                runOnUiThread { web.evaluateJavascript("window.__info($callback,$out)", null) }
            }
        }

        @JavascriptInterface
        fun start(url: String, quality: String, format: String): String {
            if (!Engine.valid(url) || jobs.values.any { it.status == "running" }) return ""
            return Engine.start(applicationContext, url, quality, format, "Downora", true)
        }

        @JavascriptInterface
        fun status(id: String): String {
            val j = jobs[id] ?: return "{\"status\":\"error\",\"error\":\"Not found\"}"
            return JSONObject().put("status", j.status).put("progress", j.progress).put("error", j.error).toString()
        }

        @JavascriptInterface
        fun cancel(id: String) {
            Engine.cancel(id)
        }
    }
}
