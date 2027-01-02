package app.trisave

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.webkit.*
import androidx.webkit.WebViewAssetLoader
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.Executors

private const val HOME = "https://appassets.androidplatform.net/assets/index.html"

object Jobs {
    val map = ConcurrentHashMap<String, Job>()
    val pool = Executors.newCachedThreadPool()
    var ready: Future<*>? = null
}

class Job { @Volatile var status = "running"; @Volatile var progress = 0; @Volatile var error = ""; var file: File? = null }

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var picker: ValueCallback<Array<Uri>>? = null
    private val jobs = Jobs.map
    private val pool = Jobs.pool
    private val ready: Future<*>
        get() = Jobs.ready ?: applicationContext.let { app ->
            pool.submit {
                YoutubeDL.getInstance().init(app)
                FFmpeg.getInstance().init(app)
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE) }
            }.also { Jobs.ready = it }
        }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (jobs.values.none { it.status == "running" }) File(cacheDir, "dl").deleteRecursively()
        ready
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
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
                    ready.get()
                    val i = YoutubeDL.getInstance().getInfo(url)
                    JSONObject().put("title", i.title).put("thumbnail", i.thumbnail).put("duration", i.duration)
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
                    val h = if (quality in listOf("1080", "720", "480", "360")) "[height<=$quality]" else ""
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
                    if (job.status != "running") return@execute
                    YoutubeDL.getInstance().execute(r, id) { p, _, _ -> job.progress = p.toInt().coerceIn(0, 99) }
                    if (job.status != "running") return@execute
                    val f = dir.listFiles()?.filter { it.extension !in listOf("part", "ytdl") }?.maxByOrNull { it.length() }
                        ?: error("No file downloaded")
                    export(f)
                    job.file = f
                    job.progress = 100
                    job.status = "done"
                } catch (e: Exception) {
                    if (job.status == "running") { job.error = e.message?.take(250) ?: "Failed"; job.status = "error" }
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
