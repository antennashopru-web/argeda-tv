package ru.argeda.admin

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновление «ARGEDA Админ»: ищет в релизах GitHub файл argeda-admin-КОД.apk новее установленного,
 * запасной путь — latest-admin.json в ветке update2 через jsDelivr (если провайдер не пускает на GitHub).
 */
object Updater {
    private const val REPO = "antennashopru-web/argeda-tv"
    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=20"
    private const val CDN = "https://cdn.jsdelivr.net/gh/$REPO@update2/"
    private val ASSET = Regex("argeda-admin-(\\d+)\\.apk")
    private val main = Handler(Looper.getMainLooper())
    private var pending: File? = null
    private var busy = false

    class Release(val code: Long, val tag: String, val notes: String, val urls: List<String>, val size: Long)

    fun installedCode(a: Activity): Long = try {
        val p = a.packageManager.getPackageInfo(a.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    } catch (_: Exception) { 0 }

    fun versionName(a: Activity): String = try {
        a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("User-Agent", "ARGEDA-Admin")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        try {
            if (c.responseCode !in 200..299) throw IOException("сервер ответил " + c.responseCode)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun fromApi(json: String): Release? {
        val arr = JSONArray(json)
        var best: Release? = null
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val assets = r.optJSONArray("assets") ?: continue
            for (k in 0 until assets.length()) {
                val a = assets.getJSONObject(k)
                val m = ASSET.matchEntire(a.optString("name")) ?: continue
                val code = m.groupValues[1].toLong()
                if (best == null || code > best.code) {
                    val tag = r.optString("tag_name")
                    best = Release(code, tag, r.optString("body").lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "",
                        listOf(a.optString("browser_download_url"), CDN + "argeda-admin-$code.apk"), a.optLong("size"))
                }
            }
        }
        return best
    }

    private fun fromMirror(json: String): Release {
        val j = JSONObject(json)
        val code = j.getLong("code")
        return Release(code, j.optString("tag"), j.optString("notes"),
            listOf(CDN + "argeda-admin-$code.apk", "https://github.com/$REPO/releases/download/${j.optString("tag")}/argeda-admin-$code.apk"), j.optLong("size"))
    }

    /** Свой сервер ARGEDA раздаёт обновления: https://<сервер>/update/ (ставит AdminActivity по адресу api). */
    @Volatile var own: String? = null

    private fun find(): Release? = try {
        val o = own ?: throw IOException("нет своего сервера")
        val r = fromMirror(get(o + "latest-admin.json"))
        Release(r.code, r.tag, r.notes, listOf(o + "argeda-admin-${r.code}.apk") + r.urls, r.size)
    } catch (_: Exception) { findGithub() }

    private fun findGithub(): Release? = try {
        fromApi(get(API))
    } catch (e: Exception) {
        try { fromMirror(get(CDN + "latest-admin.json")) } catch (_: Exception) { throw e }
    }

    /** manual = нажата кнопка: сообщаем и «у вас последняя версия», и ошибки. */
    fun check(a: Activity, manual: Boolean) {
        if (busy) return
        busy = true
        if (manual) toast(a, "Проверяю обновления…")
        Thread {
            val res = try { Result.success(find()) } catch (e: Exception) { Result.failure(e) }
            main.post {
                busy = false
                if (a.isFinishing) return@post
                val r = res.getOrNull()
                when {
                    res.isFailure -> if (manual) toast(a, "Не удалось проверить: " + (res.exceptionOrNull()?.message ?: "нет связи"))
                    r == null || r.code <= installedCode(a) -> if (manual) toast(a, "У вас последняя версия " + versionName(a))
                    else -> AlertDialog.Builder(a)
                        .setTitle("Есть обновление " + r.tag.removePrefix("v"))
                        .setMessage((if (r.notes.isNotBlank()) r.notes + "\n\n" else "") + "Сейчас у вас " + versionName(a) + ".")
                        .setPositiveButton("Обновить") { _, _ -> download(a, r) }
                        .setNegativeButton("Позже", null)
                        .show()
                }
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun download(a: Activity, r: Release) {
        val pd = ProgressDialog(a).apply {
            setTitle("Скачиваю обновление")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            setCancelable(false)
            show()
        }
        Thread {
            val dir = File(a.cacheDir, "updates").apply { mkdirs() }
            val f = File(dir, "argeda-admin-${r.code}.apk")
            var err: Exception? = null
            for (u in r.urls) {
                try {
                    val c = URL(u).openConnection() as HttpURLConnection
                    c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", "ARGEDA-Admin")
                    if (c.responseCode !in 200..299) throw IOException("сервер ответил " + c.responseCode)
                    val total = if (r.size > 0) r.size else c.contentLength.toLong()
                    c.inputStream.use { inp ->
                        FileOutputStream(f).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            while (true) {
                                val n = inp.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n
                                if (total > 0) { val p = (done * 100 / total).toInt(); main.post { pd.progress = p } }
                            }
                        }
                    }
                    if (r.size > 0 && f.length() != r.size) throw IOException("файл скачался не полностью")
                    err = null
                    break
                } catch (e: Exception) { err = e }
            }
            main.post {
                try { pd.dismiss() } catch (_: Exception) {}
                if (err != null) toast(a, "Не удалось скачать: " + err.message) else install(a, f)
            }
        }.start()
    }

    private fun install(a: Activity, f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !a.packageManager.canRequestPackageInstalls()) {
            pending = f
            toast(a, "Разрешите «ARGEDA Админ» устанавливать приложения и вернитесь назад")
            try {
                a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.packageName)))
            } catch (_: Exception) {}
            return
        }
        pending = null
        val u = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(a, a.packageName + ".files", f) else Uri.fromFile(f)
        try {
            a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { toast(a, "Не удалось открыть установщик: " + e.message) }
    }

    /** Из onResume: вернулись из настроек с разрешением на установку. */
    fun resume(a: Activity) {
        val f = pending ?: return
        if (Build.VERSION.SDK_INT < 26 || a.packageManager.canRequestPackageInstalls()) install(a, f)
    }

    private fun toast(a: Activity, s: String) = Toast.makeText(a, s, Toast.LENGTH_LONG).show()
}
