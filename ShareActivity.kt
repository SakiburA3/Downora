package app.trisave

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONArray
import org.json.JSONObject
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

// Popup shown over the other app when a link is shared to Downora.
class ShareActivity : Activity() {
    private var dialog: AlertDialog? = null
    private val lookupId = UUID.randomUUID().toString()
    @Volatile private var looking = false
    private var pending: (() -> Unit)? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = Regex("https?://[^\\s<>\"']+").find(text)?.value
        if (url == null || !Engine.valid(url)) return close("এই লিংকটি সাপোর্ট করে না")

        show(builder().setTitle("Downora").setMessage("ভিডিও খোঁজা হচ্ছে…")
            .setNegativeButton("বাতিল") { _, _ -> finish() })
        looking = true
        Engine.pool.execute {
            val result = runCatching { Engine.lookup(applicationContext, url, lookupId) }
            looking = false
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { choose(url, it) }.onFailure { failed(it.message) }
            }
        }
    }

    private fun builder() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
        .setOnCancelListener { finish() }

    private fun show(b: AlertDialog.Builder) {
        dialog?.dismiss()
        dialog = b.show()
    }

    private fun failed(message: String?) {
        val m = message.orEmpty()
        val shown = if ("429" in m || "not a bot" in m) "কিছুক্ষণ পরে আবার চেষ্টা করুন, অথবা Wi-Fi/মোবাইল ডেটা বদলান।"
            else m.substringAfter("ERROR:").trim().take(200)
        show(builder().setTitle("ভিডিও পাওয়া যায়নি").setMessage(shown)
            .setPositiveButton("ঠিক আছে") { _, _ -> finish() })
    }

    private fun choose(url: String, info: JSONObject) {
        val title = info.optString("title").ifBlank { "ভিডিও" }
        val formats = info.optJSONArray("formats")
        val found = sortedSetOf<Int>(reverseOrder())
        for (n in 0 until (formats?.length() ?: 0)) {
            val f = formats!!.getJSONObject(n)
            if (f.optString("vcodec") == "none") continue
            val w = f.optInt("width")
            val h = f.optInt("height")
            val p = if (w > 0 && h > 0) minOf(w, h) else h
            if (p in 144..1080) found.add(p)
        }
        val choices = mutableListOf<Triple<String, String, String>>() // label, quality, format
        found.forEach { choices.add(Triple("${it}p  (MP4)", "$it", "mp4")) }
        if (found.isEmpty()) choices.add(Triple("সেরা কোয়ালিটি (MP4)", "best", "mp4"))
        choices.add(Triple("শুধু অডিও (MP3)", "best", "mp3"))

        show(builder().setTitle(title.take(80))
            .setItems(choices.map { it.first }.toTypedArray()) { _, n ->
                val c = choices[n]
                askThen {
                    Engine.start(applicationContext, url, c.second, c.third, title.take(80), false)
                    SharedHistory.add(applicationContext, url)
                    close("ডাউনলোড শুরু হয়েছে")
                }
            }
            .setNegativeButton("বাতিল") { _, _ -> finish() })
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
