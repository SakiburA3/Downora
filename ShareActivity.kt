package app.trisave

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.graphics.BitmapFactory
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import com.yausername.youtubedl_android.YoutubeDL
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

// Links downloaded from the share popup, waiting for the app page to add them to History.
object SharedHistory {
    private fun prefs(c: Context) = c.getSharedPreferences("app", Context.MODE_PRIVATE)

    @Synchronized
    fun add(c: Context, url: String) {
        val host = Uri.parse(url).host.orEmpty().lowercase()
        val platform = when {
            host.endsWith("youtube.com") || host == "youtu.be" -> "YouTube"
            host.endsWith("instagram.com") -> "Instagram"
            else -> "Facebook"
        }
        val list = JSONArray(prefs(c).getString("history", "[]"))
        list.put(JSONObject().put("platform", platform).put("url", url).put("at", System.currentTimeMillis()))
        prefs(c).edit().putString("history", list.toString()).apply()
    }

    @Synchronized
    fun take(c: Context): String {
        val list = prefs(c).getString("history", "[]") ?: "[]"
        prefs(c).edit().remove("history").apply()
        return list
    }
}

// Asks YouTube directly which qualities a video has. Much faster than starting yt-dlp.
// Returns null if YouTube refuses, so the caller can fall back to yt-dlp.
private fun fastYouTube(url: String): JSONObject? = runCatching {
    val u = Uri.parse(url)
    val host = u.host.orEmpty().lowercase()
    val parts = u.pathSegments
    val id = when {
        host == "youtu.be" -> parts.firstOrNull()
        !host.endsWith("youtube.com") -> null
        parts.firstOrNull() in listOf("shorts", "live", "embed") -> parts.getOrNull(1)
        else -> u.getQueryParameter("v")
    } ?: return@runCatching null
    val version = "1.65.10"
    val client = JSONObject().put("clientName", "ANDROID_VR").put("clientVersion", version)
        .put("deviceMake", "Oculus").put("deviceModel", "Quest 3").put("androidSdkVersion", 32)
        .put("osName", "Android").put("osVersion", "12L").put("hl", "en")
    val body = JSONObject().put("context", JSONObject().put("client", client)).put("videoId", id)
    val c = URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection() as HttpURLConnection
    c.connectTimeout = 3000
    c.readTimeout = 3000
    c.doOutput = true
    c.setRequestProperty("Content-Type", "application/json")
    c.setRequestProperty("User-Agent", "com.google.android.apps.youtube.vr.oculus/$version (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip")
    c.setRequestProperty("X-Youtube-Client-Name", "28")
    c.setRequestProperty("X-Youtube-Client-Version", version)
    c.outputStream.use { it.write(body.toString().toByteArray()) }
    val reply = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
    val streams = reply.getJSONObject("streamingData")
    val formats = JSONArray()
    for (key in listOf("formats", "adaptiveFormats")) {
        val list = streams.optJSONArray(key) ?: continue
        for (n in 0 until list.length()) {
            val f = list.getJSONObject(n)
            formats.put(f)
        }
    }
    if (formats.length() == 0) null
    else JSONObject().put("thumbnail", reply.optJSONObject("videoDetails")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        ?.let { it.optJSONObject(it.length() - 1)?.optString("url") }.orEmpty()).put("title", reply.optJSONObject("videoDetails")?.optString("title").orEmpty()).put("formats", formats)
}.getOrNull()

// Popup shown over the other app when a link is shared to Downora.
class ShareActivity : Activity() {
    private var dialog: AlertDialog? = null
    private var pending: (() -> Unit)? = null
    private val lookupId = UUID.randomUUID().toString()
    @Volatile private var looking = false
    private var chosen = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = Regex("https?://[^\\s<>\"']+").find(text)?.value
        if (url == null || !Engine.valid(url)) return close(tr(this, "This link is not supported", "এই লিংকটি সাপোর্ট করে না"))

        // A remembered choice skips the popup.
        getSharedPreferences("app", 0).getString("pref", null)?.split(":")?.let { (q, f) ->
            return askThen {
                Engine.start(applicationContext, url, q, f, "Video", false)
                SharedHistory.add(applicationContext, url)
                close(tr(this, "Download started", "ডাউনলোড শুরু হয়েছে"))
            }
        }

        dialog = builder().setTitle("Downora").setMessage(tr(this, "Checking qualities…", "কোয়ালিটি দেখা হচ্ছে…"))
            // For people who do not want to wait for the list.
            .setPositiveButton(tr(this, "Best quality now", "সেরা কোয়ালিটি এখনই")) { _, _ ->
                chosen = true
                askThen {
                    Engine.start(applicationContext, url, "1080", "mp4", "Video", false)
                    SharedHistory.add(applicationContext, url)
                    close(tr(this, "Download started", "ডাউনলোড শুরু হয়েছে"))
                }
            }
            .setNegativeButton(tr(this, "Cancel", "বাতিল")) { _, _ -> finish() }
            .show()
        Engine.ready(applicationContext)
        looking = true
        Engine.pool.execute {
            val result = runCatching {
                fastYouTube(url) ?: Engine.lookup(applicationContext, url, lookupId) { isDestroyed }
            }
            looking = false
            runOnUiThread {
                if (chosen || isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { choose(url, it) }.onFailure { failed(it.message) }
            }
        }
    }

    private fun builder() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
        .setOnCancelListener { finish() }

    private fun failed(message: String?) {
        val m = message.orEmpty()
        val shown = if ("429" in m || "not a bot" in m) tr(this, "Try again later, or switch between Wi-Fi and mobile data.", "কিছুক্ষণ পরে আবার চেষ্টা করুন, অথবা Wi-Fi/মোবাইল ডেটা বদলান।")
            else m.substringAfter("ERROR:").trim().take(200)
        dialog?.dismiss()
        dialog = builder().setTitle(tr(this, "Video not found", "ভিডিও পাওয়া যায়নি")).setMessage(shown)
            .setPositiveButton("OK") { _, _ -> finish() }
            .show()
    }

    private fun choose(url: String, info: JSONObject) {
        val title = info.optString("title").ifBlank { "Video" }.take(80)
        val formats = info.optJSONArray("formats")
        val found = sortedSetOf<Int>(reverseOrder())
        for (n in 0 until (formats?.length() ?: 0)) {
            val f = formats!!.getJSONObject(n)
            if (f.optString("vcodec") == "none" || f.optString("mimeType").startsWith("audio/")) continue
            val w = f.optInt("width")
            val h = f.optInt("height")
            val p = if (w > 0 && h > 0) minOf(w, h) else h
            if (p in 144..1080) found.add(p)
        }
        // Approximate size: the video stream plus the audio stream.
        fun size(f: JSONObject) = f.optLong("contentLength", f.optLong("filesize", f.optLong("filesize_approx", 0)))
        val all = (0 until (formats?.length() ?: 0)).map { formats!!.getJSONObject(it) }
        val audio = all.filter { it.optString("vcodec") == "none" || it.optString("mimeType").startsWith("audio/") }
            .maxOfOrNull { size(it) } ?: 0L
        fun label(p: Int): String {
            val video = all.filter { f ->
                val w = f.optInt("width"); val h = f.optInt("height")
                (if (w > 0 && h > 0) minOf(w, h) else h) == p
            }.maxOfOrNull { size(it) } ?: 0L
            return "${p}p  (MP4)" + if (video > 0) "  •  ~${(video + audio) / 1048576 + 1} MB" else ""
        }
        val choices = found.map { Triple(label(it), "$it", "mp4") }.toMutableList()
        if (found.isEmpty()) choices.add(Triple(tr(this, "Best quality (MP4)", "সেরা কোয়ালিটি (MP4)"), "best", "mp4"))
        choices.add(Triple(tr(this, "Audio only (MP3)", "শুধু অডিও (MP3)"), "best", "mp3"))
        val prefs = getSharedPreferences("app", 0)
        val always = CheckBox(this).apply { text = tr(this@ShareActivity, "Always use this choice", "সবসময় এটাই ব্যবহার করো") }
        val wifi = RadioGroup(this).apply {
            val only = RadioButton(context).apply { id = 1; text = tr(context, "Wi-Fi only", "শুধু Wi-Fi") }
            val data = RadioButton(context).apply { id = 2; text = tr(context, "Wi-Fi or mobile data", "Wi-Fi অথবা মোবাইল ডেটা") }
            addView(only)
            addView(data)
            check(if (prefs.getBoolean("wifi", true)) 1 else 2)
            setOnCheckedChangeListener { _, n -> prefs.edit().putBoolean("wifi", n == 1).apply() }
        }
        val options = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 0, 48, 0)
            addView(always)
            addView(wifi)
        }
        val image = ImageView(this).apply { adjustViewBounds = true; maxHeight = 400 }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 16)
            addView(image)
            addView(TextView(context).apply { text = title; textSize = 16f; maxLines = 2; setTextColor(0xFF222222.toInt()) })
        }
        val thumbnail = info.optString("thumbnail")
        if (thumbnail.startsWith("https://")) Engine.pool.execute {
            runCatching {
                val c = URL(thumbnail).openConnection()
                c.connectTimeout = 4000
                c.readTimeout = 4000
                val bitmap = c.getInputStream().use { BitmapFactory.decodeStream(it) }
                runOnUiThread { image.setImageBitmap(bitmap) }
            }
        }
        dialog?.dismiss()
        dialog = builder().setCustomTitle(header).setView(options)
            .setItems(choices.map { it.first }.toTypedArray()) { _, n ->
                val c = choices[n]
                if (always.isChecked) prefs.edit().putString("pref", "${c.second}:${c.third}").apply()
                askThen {
                    Engine.start(applicationContext, url, c.second, c.third, title, false)
                    SharedHistory.add(applicationContext, url)
                    close(tr(this, "Download started", "ডাউনলোড শুরু হয়েছে"))
                }
            }
            .setNegativeButton(tr(this, "Cancel", "বাতিল")) { _, _ -> finish() }
            .show()
    }

    // Without this permission the progress notification stays hidden on Android 13+.
    private fun askThen(action: () -> Unit) {
        val permission = "android.permission.POST_NOTIFICATIONS"
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            pending = action
            requestPermissions(arrayOf(permission), 3)
        } else action()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        pending?.invoke()
        pending = null
    }

    private fun close(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        if (looking) runCatching { YoutubeDL.getInstance().destroyProcessById(lookupId) }
        dialog?.dismiss()
        super.onDestroy()
    }
}
