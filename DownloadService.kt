package app.trisave

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

// English unless Bengali is selected in the app.
fun tr(c: Context, en: String, bn: String) = if (c.getSharedPreferences("app", 0).getString("lang", "en") == "bn") bn else en

// Remembers where each download was saved, so the Files page needs no second copy.
object Library {
    private fun prefs(c: Context) = c.getSharedPreferences("library", 0)

    @Synchronized
    fun add(c: Context, f: File, uri: Uri, fromShare: Boolean) {
        val edit = prefs(c).edit().putString("media:${f.name}", "${f.length()}|$uri")
        if (fromShare) {
            val list = org.json.JSONArray(pending(c))
            list.put(JSONObject().put("name", f.name).put("media", uri.toString()).put("size", f.length())
                .put("type", MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension) ?: "video/mp4"))
            edit.putString("pending", list.toString())
        }
        edit.apply()
    }

    fun pending(c: Context) = prefs(c).getString("pending", "[]") ?: "[]"

    @Synchronized
    fun done(c: Context, uri: String) {
        val list = org.json.JSONArray(pending(c))
        val rest = org.json.JSONArray()
        for (n in 0 until list.length()) if (list.getJSONObject(n).getString("media") != uri) rest.put(list.getJSONObject(n))
        prefs(c).edit().putString("pending", rest.toString()).apply()
    }

    fun find(c: Context, name: String, size: Long): String {
        val saved = prefs(c).getString("media:$name", null) ?: return ""
        return if (saved.substringBefore('|') == size.toString()) saved.substringAfter('|') else ""
    }
}

class Job(val title: String, val order: Int) {
    @Volatile var status = "running"
    @Volatile var progress = 0
    @Volatile var error = ""
    var file: File? = null
}

// Download code shared by the app screen and the share popup.
object Engine {
    val jobs = ConcurrentHashMap<String, Job>()
    val pool = Executors.newCachedThreadPool()
    // One download at a time; later ones wait in line.
    private val queue = Executors.newSingleThreadExecutor()
    private val counter = AtomicInteger((System.currentTimeMillis() % 1000000).toInt() + 100)
    private var setup: Future<*>? = null
    private var updated: Future<*>? = null

    @Synchronized
    fun ready(context: Context): Future<*> = setup ?: context.applicationContext.let { app ->
        pool.submit {
            YoutubeDL.getInstance().init(app)
            // Remove the large FFmpeg files left by older versions.
            File(app.noBackupFilesDir, "youtubedl-android/packages/ffmpeg").deleteRecursively()
        }.also { first ->
            setup = first
            // Check for a new yt-dlp at most every 12 hours, so downloads rarely wait.
            updated = pool.submit {
                first.get()
                val prefs = app.getSharedPreferences("app", 0)
                if (System.currentTimeMillis() - prefs.getLong("updated", 0) > 12 * 60 * 60 * 1000) runCatching {
                    YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.NIGHTLY)
                    prefs.edit().putLong("updated", System.currentTimeMillis()).apply()
                }
            }
        }
    }

    fun valid(url: String): Boolean {
        val u = Uri.parse(url)
        val h = u.host?.lowercase() ?: return false
        return u.scheme in listOf("http", "https") &&
            listOf("facebook.com", "fb.watch", "youtube.com", "youtu.be", "instagram.com").any { h == it || h.endsWith(".$it") }
    }

    private fun youtube(url: String) = Uri.parse(url).host.orEmpty().let { it.endsWith("youtube.com") || it == "youtu.be" }

    private fun request(url: String) = YoutubeDLRequest(url).apply {
        addOption("--no-playlist")
        addOption("--socket-timeout", "15")
    }

    private fun infoFile(context: Context, url: String) = File(context.cacheDir, "info-${url.hashCode()}.json")

    private fun waitFirstUpdate(c: Context) {
        if (c.getSharedPreferences("app", 0).getLong("updated", 0) == 0L) runCatching { updated?.get() }
    }

    // Full lookup. Must run on a background thread.
    fun lookup(context: Context, url: String, processId: String? = null, cancelled: () -> Boolean = { false }): JSONObject {
        ready(context).get()
        waitFirstUpdate(context)
        fun run(): String {
            check(!cancelled()) { "Cancelled" }
            val q = request(url)
            q.addOption("--dump-single-json")
            return YoutubeDL.getInstance().execute(q, processId).out
        }
        val raw = run()
        infoFile(context, url).writeText(raw)
        return JSONObject(raw)
    }

    fun start(context: Context, url: String, quality: String, format: String, title: String, keepFile: Boolean): String {
        val app = context.applicationContext
        val id = UUID.randomUUID().toString()
        val job = Job(title, counter.incrementAndGet())
        jobs[id] = job
        app.startForegroundService(Intent(app, DownloadService::class.java))
        queue.execute {
            if (job.status != "running") return@execute
            val prefs = app.getSharedPreferences("app", 0)
                var blocked = false
                // Wi-Fi only is the default.
                fun noWifi() = prefs.getBoolean("wifi", true) && app.getSystemService(android.net.ConnectivityManager::class.java).let { m ->
                    m.getNetworkCapabilities(m.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) != true
                }
                val wifiMessage = tr(app, "Wi-Fi only is on. Connect to Wi-Fi, or allow mobile data in Settings.", "শুধু Wi-Fi চালু আছে। Wi-Fi-তে যুক্ত হও, অথবা Settings থেকে মোবাইল ডেটা চালু করো।")
            val dir = File(app.cacheDir, "dl/$id")
            try {
                if (noWifi()) error(wifiMessage)
                ready(app).get()
                waitFirstUpdate(app)
                fun build(): YoutubeDLRequest {
                    val r = request(url)
                    r.addOption("-N", "4")
                    r.addOption("--http-chunk-size", "10M")
                    r.addOption("-o", "${dir.absolutePath}/%(title).80B [%(id)s].%(ext)s")
                    // "res" is the shorter side, so it also works for vertical videos.
                    val res = if (quality.toIntOrNull() != null) "res:$quality," else ""
                    when (format) {
                        "mp3" -> { r.addOption("-f", "bestaudio/best"); r.addOption("-x"); r.addOption("--audio-format", "mp3") }
                        "webm" -> { r.addOption("-f", "bv*[ext=webm]+ba[ext=webm]/b[ext=webm]"); if (res.isNotEmpty()) r.addOption("-S", res.dropLast(1)) }
                        "mp4" -> { r.addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b"); r.addOption("--merge-output-format", "mp4"); r.addOption("-S", "${res}vcodec:h264,acodec:m4a") }
                        else -> { r.addOption("-f", "bv*+ba/b"); if (res.isNotEmpty()) r.addOption("-S", res.dropLast(1)) }
                    }
                    return r
                }
                fun attempt(r: YoutubeDLRequest) {
                    YoutubeDL.getInstance().execute(r, id) { p, _, _ ->
                        job.progress = p.toInt().coerceIn(0, 99)
                        // Stop if Wi-Fi drops, so that mobile data is not used.
                        if (noWifi()) { blocked = true; YoutubeDL.getInstance().destroyProcessById(id) }
                    }
                    if (blocked) error(wifiMessage)
                }
                // If it fails, finish any pending update and try once more.
                fun download() {
                    try { attempt(build()) } catch (e: Exception) {
                        if (job.status != "running" || noWifi()) error(if (noWifi()) wifiMessage else e.message ?: "Failed")
                        dir.deleteRecursively()
                        job.progress = 0
                        runCatching { updated?.get() }
                        attempt(build())
                    }
                }
                val saved = infoFile(app, url)
                if (saved.exists() && System.currentTimeMillis() - saved.lastModified() < 10 * 60 * 1000) {
                    val r = build()
                    r.addOption("--load-info-json", saved.absolutePath)
                    try { attempt(r) } catch (e: Exception) {
                        if (job.status != "running") throw e
                        // The saved links may have expired: look the video up again.
                        saved.delete()
                        download()
                    }
                } else download()
                if (job.status != "running") return@execute
                val f = dir.listFiles()?.filter { it.extension !in listOf("part", "ytdl") }?.maxByOrNull { it.length() }
                    ?: error("No file downloaded")
                val uri = export(app, f)
                job.file = f
                Library.add(app, f, uri, !keepFile)
                job.progress = 100
                job.status = "done"
                DownloadService.result(app, job, uri, f.extension)
            } catch (e: Exception) {
                if (job.status == "running") {
                    val m = if (noWifi() && prefs.getBoolean("wifi", true)) wifiMessage else e.message ?: "Failed"
                    job.error = if ("429" in m || "not a bot" in m) "HTTP 429" else m.substringAfter("ERROR:").trim().take(250)
                    job.status = "error"
                    DownloadService.result(app, job, null, "", arrayOf(url, quality, format, title))
                }
            } finally {
                // The app screen still reads its file after the download ends.
                if (!keepFile) dir.deleteRecursively()
            }
        }
        return id
    }

    fun cancel(id: String) {
        jobs[id]?.status = "cancelled"
        YoutubeDL.getInstance().destroyProcessById(id)
    }

    private fun export(context: Context, f: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name)
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension)?.let { put(MediaStore.Downloads.MIME_TYPE, it) }
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Downora")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Save failed")
        resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        return uri
    }
}

// Keeps the app alive and shows progress while downloads run.
class DownloadService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var lock: PowerManager.WakeLock? = null
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(i: Intent?): IBinder? = null

    private val tick = object : Runnable {
        override fun run() {
            val running = Engine.jobs.entries.filter { it.value.status == "running" }.sortedBy { it.value.order }
            val current = running.firstOrNull() ?: return stopSelf()
            manager.notify(1, progressNote(current.key, current.value, running.size - 1))
            handler.postDelayed(this, 1000)
        }
    }

    private fun progressNote(id: String?, job: Job?, waiting: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val progress = job?.progress ?: 0
        val b = Notification.Builder(this, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(job?.title ?: "Downora")
            .setContentText((if (progress == 0) tr(this, "Preparing…", "প্রস্তুত হচ্ছে…") else "$progress%") + if (waiting > 0) tr(this, " • $waiting more waiting", " • আরও $waiting টি অপেক্ষায়") else "")
            .setContentIntent(open)
            .setProgress(100, progress, progress == 0)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (id != null) {
            val stop = PendingIntent.getService(this, 1, Intent(this, DownloadService::class.java).putExtra("cancel", id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, tr(this, "Cancel", "বাতিল"), stop).build())
        }
        if (getSharedPreferences("app", 0).contains("pref")) {
            val ask = PendingIntent.getService(this, 2, Intent(this, DownloadService::class.java).putExtra("ask", true), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, tr(this, "Ask next time", "পরেরবার জিজ্ঞেস করো"), ask).build())
        }
        return b.build()
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        channel(this)
        startForeground(1, progressNote(null, null, 0))
        if (i?.getBooleanExtra("ask", false) == true) getSharedPreferences("app", 0).edit().remove("pref").apply()
        i?.getStringExtra("cancel")?.let { Engine.cancel(it) }
        i?.getStringArrayExtra("retry")?.let {
            manager.cancel(i.getIntExtra("note", 0))
            Engine.start(this, it[0], it[1], it[2], it[3], false)
        }
        val l = lock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "downora:download")
            .also { it.setReferenceCounted(false); lock = it }
        l.acquire(6 * 60 * 60 * 1000L)
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        lock?.let { if (it.isHeld) it.release() }
    }

    companion object {
        private fun channel(c: Context) = c.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW))

        // "Done" or "failed" message; tapping a finished one opens the file.
        fun result(c: Context, job: Job, uri: Uri?, extension: String, retry: Array<String>? = null) {
            channel(c)
            val tap = if (uri != null) Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            else Intent(c, MainActivity::class.java)
            val n = Notification.Builder(c, "downloads")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(if (uri != null) tr(c, "Download complete", "ডাউনলোড সম্পন্ন") else tr(c, "Download failed", "ডাউনলোড ব্যর্থ"))
                .setContentText(if (uri != null) job.file?.nameWithoutExtension ?: job.title else job.error)
                .setContentIntent(PendingIntent.getActivity(c, job.order, tap, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
            if (uri == null && retry != null) {
                val again = PendingIntent.getForegroundService(c, job.order,
                    Intent(c, DownloadService::class.java).putExtra("retry", retry).putExtra("note", job.order),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                n.addAction(Notification.Action.Builder(null, tr(c, "Retry", "আবার চেষ্টা"), again).build())
            }
            if (c.getSharedPreferences("app", 0).contains("pref")) {
                val ask = PendingIntent.getForegroundService(c, 2, Intent(c, DownloadService::class.java).putExtra("ask", true), PendingIntent.FLAG_IMMUTABLE)
                n.addAction(Notification.Action.Builder(null, tr(c, "Ask next time", "পরেরবার জিজ্ঞেস করো"), ask).build())
            }
            c.getSystemService(NotificationManager::class.java).notify(job.order, n.build())
        }
    }
}
