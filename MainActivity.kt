package app.trisave

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.webkit.*
import androidx.webkit.WebViewAssetLoader
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.Executors

private const val HOME = "https://appassets.androidplatform.net/assets/index.html"

object Jobs {
    val map = ConcurrentHashMap<String, Job>()
    val pool = Executors.newCachedThreadPool()
    var ready: Future<*>? = null
    var updated: Future<*>? = null
}

class Job { @Volatile var status = "running"; @Volatile var progress = 0; @Volatile var error = ""; var file: File? = null }

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var picker: ValueCallback<Array<Uri>>? = null
    private val jobs = Jobs.map
    private val pool = Jobs.pool
    // Saved lookup result, so that the download does not have to repeat it.
    private fun infoFile(url: String) = File(cacheDir, "info-${url.hashCode()}.json")

    private val ready: Future<*>
        get() = Jobs.ready ?: applicationContext.let { app ->
            pool.submit {
                YoutubeDL.getInstance().init(app)
                // Remove the large FFmpeg files left by older versions.
                File(app.noBackupFilesDir, "youtubedl-android/packages/ffmpeg").deleteRecursively()
            }.also { first ->
                Jobs.ready = first
                // Update in the background so that previews do not wait for it.
                Jobs.updated = pool.submit {
                    first.get()
                    // Check for a new yt-dlp at most every 12 hours, so downloads rarely wait.
                    val prefs = app.getSharedPreferences("app", 0)
                    if (System.currentTimeMillis() - prefs.getLong("updated", 0) > 12 * 60 * 60 * 1000) runCatching {
                        YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.NIGHTLY)
                        prefs.edit().putLong("updated", System.currentTimeMillis()).apply()
                    }
                }
            }
        }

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
        ready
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
        open(intent)
    }

    private fun open(i: Intent?) {
        val text = i?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT)
        web.loadUrl(if (text == null) HOME else "$HOME?text=${Uri.encode(text)}")
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        // Do not reload while a download is running.
        if (i.action == Intent.ACTION_SEND && jobs.values.none { it.status == "running" }) open(i)
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        picker?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data))
        picker = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else moveTaskToBack(true) }

    private fun valid(url: String): Boolean {
        val u = Uri.parse(url)
        val h = u.host?.lowercase() ?: return false
        return u.scheme in listOf("http", "https") &&
            listOf("facebook.com", "fb.watch", "youtube.com", "youtu.be", "instagram.com").any { h == it || h.endsWith(".$it") }
    }

    private fun export(f: File) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Downora")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Save failed")
        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
    }

    inner class Bridge {
        @JavascriptInterface
        fun info(callback: Int, url: String) {
            pool.execute {
                val out = try {
                    require(valid(url)) { "Unsupported link" }
                    quickInfo(url) ?: run {
                        ready.get()
                        val q = YoutubeDLRequest(url)
                        q.addOption("--no-playlist")
                        q.addOption("--dump-single-json")
                        val raw = YoutubeDL.getInstance().execute(q).out
                        val i = JSONObject(raw)
                        infoFile(url).writeText(raw)
                        JSONObject().put("title", i.optString("title")).put("thumbnail", i.optString("thumbnail")).put("duration", i.optDouble("duration", 0.0))
                    }
                } catch (e: Exception) { JSONObject().put("error", e.message?.take(250)) }
                runOnUiThread { web.evaluateJavascript("window.__info($callback,$out)", null) }
            }
        }

        @JavascriptInterface
        fun start(url: String, quality: String, format: String): String {
            if (!valid(url) || jobs.values.any { it.status == "running" }) return ""
            val id = UUID.randomUUID().toString()
            val job = Job()
            jobs[id] = job
            startForegroundService(Intent(applicationContext, DownloadService::class.java))
            pool.execute {
                val dir = File(cacheDir, "dl/$id")
                try {
                    ready.get()
                    Jobs.updated?.get()
                    val h = if (quality in listOf("1080", "720", "480", "360")) "[height<=$quality]" else ""
                    fun request(fast: Boolean): YoutubeDLRequest {
                        val r = YoutubeDLRequest(url)
                        r.addOption("--no-playlist")
                        r.addOption("--max-filesize", "1G")
                        r.addOption("-o", "${dir.absolutePath}/%(title).80B [%(id)s].%(ext)s")
                        when (format) {
                            "mp3" -> { r.addOption("-f", "bestaudio/best"); r.addOption("-x"); r.addOption("--audio-format", "mp3") }
                            "webm" -> r.addOption("-f", "bv*[ext=webm]$h+ba[ext=webm]/b[ext=webm]$h")
                            "mp4" -> { r.addOption("-f", "bv*[ext=mp4]$h+ba[ext=m4a]/b[ext=mp4]$h/bv*$h+ba/b$h"); r.addOption("--merge-output-format", "mp4"); r.addOption("-S", "vcodec:h264,acodec:m4a") }
                            else -> r.addOption("-f", "bv*$h+ba/b$h")
                        }
                        // Skips the web page and JavaScript steps, which are slow on a phone.
                        if (fast) r.addOption("--extractor-args", "youtube:player_skip=webpage,configs;player_client=android_vr")
                        return r
                    }
                    val youtube = Uri.parse(url).host.orEmpty().let { it.endsWith("youtube.com") || it == "youtu.be" }
                    if (job.status != "running") return@execute
                    fun attempt(r: YoutubeDLRequest) {
                        YoutubeDL.getInstance().execute(r, id) { p, _, _ -> job.progress = p.toInt().coerceIn(0, 99) }
                    }
                    // YouTube: try the fast way first, then the normal way.
                    fun download() {
                        if (youtube) {
                            try { attempt(request(true)); return } catch (e: Exception) {
                                if (job.status != "running") throw e
                                dir.deleteRecursively()
                                job.progress = 0
                            }
                        }
                        attempt(request(false))
                    }
                    val saved = infoFile(url)
                    if (!youtube && saved.exists() && System.currentTimeMillis() - saved.lastModified() < 10 * 60 * 1000) {
                        val r = request(false)
                        r.addOption("--load-info-json", saved.absolutePath)
                        try { attempt(r) } catch (e: Exception) {
                            if (job.status != "running") return@execute
                            // The saved links may have expired: look the video up again.
                            saved.delete()
                            error("লিংকের মেয়াদ শেষ, আবার Download চাপুন")
                        }
                    } else download()
                    if (job.status != "running") return@execute
                    val f = dir.listFiles()?.filter { it.extension !in listOf("part", "ytdl") }?.maxByOrNull { it.length() }
                        ?: error("No file downloaded")
                    export(f)
                    job.file = f
                    job.progress = 100
                    job.status = "done"
                } catch (e: Exception) {
                    if (job.status == "running") { val m = e.message ?: "Failed"
                        job.error = if ("429" in m || "not a bot" in m) "HTTP 429" else m.substringAfter("ERROR:").trim().take(250); job.status = "error" }
                }
            }
            return id
        }

        @JavascriptInterface
        fun status(id: String): String {
            val j = jobs[id] ?: return "{\"status\":\"error\",\"error\":\"Not found\"}"
            return JSONObject().put("status", j.status).put("progress", j.progress).put("error", j.error).toString()
        }

        @JavascriptInterface
        fun cancel(id: String) {
            jobs[id]?.status = "cancelled"
            YoutubeDL.getInstance().destroyProcessById(id)
        }
    }
}
