package ir.shenasa.track

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// In-app updater: checks GitHub releases of this app, downloads the APK and
// hands it to the system installer.
class Updater(private val ctx: Context) {

    companion object {
        const val REPO = "arani2020-lgtm/shenasa"
        fun currentVersion(): String = BuildConfig.VERSION_NAME
    }

    fun interface Callback {
        fun onResult(hasUpdate: Boolean, latest: String, downloadUrl: String?, msg: String)
    }

    fun check(cb: Callback) {
        Thread {
            var res: Triple<Boolean, String, String?>? = null
            var msg = "update_fail"
            try {
                val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 15000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                if (c.responseCode == 200) {
                    val body = c.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val tag = json.optString("tag_name", "")
                    val latest = tag.removePrefix("v")
                    val current = currentVersion()
                    val assetUrl = json.optJSONArray("assets")?.let { arr ->
                        (0 until arr.length()).mapNotNull { k ->
                            val a = arr.getJSONObject(k)
                            if (a.optString("name").endsWith(".apk")) a.optString("browser_download_url") else null
                        }.firstOrNull()
                    }
                    res = Triple(isNewer(latest, current), latest, assetUrl)
                    msg = if (isNewer(latest, current)) "update_available" else "update_none"
                }
                c.disconnect()
            } catch (e: Exception) { msg = "update_fail" }
            val finalRes = res
            (ctx as Activity).runOnUiThread {
                cb.onResult(finalRes?.first ?: false, finalRes?.second ?: "", finalRes?.third, ctx.getString(ctx.resources.getIdentifier(msg, "string", ctx.packageName)))
            }
        }.start()
    }

    private fun isNewer(latest: String, current: String): Boolean {
        fun parts(s: String) = s.split('.').map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(latest); val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    fun downloadAndInstall(url: String, progress: (Int) -> Unit, done: (Boolean) -> Unit) {
        Thread {
            try {
                val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
                val f = File(dir, "shenasa-update.apk")
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 20000; c.readTimeout = 30000
                val total = c.contentLengthLong
                c.inputStream.use { input ->
                    f.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L; var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            output.write(buf, 0, n); read += n
                            if (total > 0) progress((read * 100 / total).toInt())
                        }
                    }
                }
                c.disconnect()
                // install intent
                val uri: Uri = FileProvider.getUriForFile(ctx, "ir.shenasa.track.files", f)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                (ctx as Activity).runOnUiThread { done(true) }
            } catch (e: Exception) {
                (ctx as Activity).runOnUiThread { done(false) }
            }
        }.start()
    }
}
