package ru.argeda.tv

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/** Приложение: первым делом ставит перехват сбоев, чтобы вместо «снова произошёл сбой» был виден текст ошибки. */
class ArgedaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Crash.install(this)
        Tls.install(this)
    }
}

/**
 * Перехват падений. При сбое текст ошибки сохраняется в crash.txt и сразу открывается экран [CrashActivity]
 * (в отдельном процессе), его можно сфотографировать и прислать. Без этого на приставке не узнать, что сломалось.
 */
internal object Crash {
    private const val FILE = "crash.txt"

    fun install(app: Application) {
        // Экран ошибки работает в своём процессе «:crash»: там перехват не ставим, чтобы не зациклиться.
        if (processName(app).endsWith(":crash")) return
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val text = report(app, t, e)
                File(app.filesDir, FILE).writeText(text)
                val i = Intent(app, CrashActivity::class.java)
                    .putExtra("text", text)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                app.startActivity(i)
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } catch (_: Throwable) {
                prev?.uncaughtException(t, e)
            }
        }
    }

    /** Текст последнего сбоя (или пусто). */
    fun last(c: Context): String = try {
        File(c.filesDir, FILE).takeIf { it.exists() }?.readText().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun report(c: Context, t: Thread, e: Throwable): String {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val ver = try {
            @Suppress("DEPRECATION")
            c.packageManager.getPackageInfo(c.packageName, 0).versionName
        } catch (_: Throwable) {
            "?"
        }
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())
        return "ARGEDA TV $ver · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
            "${Build.MANUFACTURER} ${Build.MODEL}\n$time · поток ${t.name}\n\n" + short(sw.toString())
    }

    /** Самое важное сверху: первая строка ошибки, наш код и все «Caused by». Лишние строки библиотек убираем. */
    private fun short(trace: String): String {
        val out = ArrayList<String>()
        var lib = 0 // строк чужого кода подряд после заголовка ошибки
        for (line in trace.lines()) {
            val s = line.trim()
            if (s.isEmpty()) continue
            when {
                !s.startsWith("at ") -> { out.add(line); lib = 0 }
                s.contains("ru.argeda") -> out.add(line)
                lib < 4 -> { out.add(line); lib++ }
            }
            if (out.size >= 60) break
        }
        return out.joinToString("\n")
    }

    private fun processName(c: Context): String {
        if (Build.VERSION.SDK_INT >= 28) return Application.getProcessName() ?: ""
        return try {
            File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
        } catch (_: Throwable) {
            ""
        }
    }
}

/** Экран «Произошла ошибка» с текстом сбоя: крупно, чтобы было видно на фото с телевизора. */
class CrashActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val text = intent.getStringExtra("text") ?: Crash.last(this)
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setBackgroundColor(0xFF0B1630.toInt())
        col.setPadding(px(32), px(24), px(32), px(24))

        val title = TextView(this)
        title.text = "ARGEDA TV: произошла ошибка. Сфотографируйте этот экран и пришлите фото."
        title.setTextColor(Color.WHITE)
        title.textSize = 20f
        title.typeface = Typeface.DEFAULT_BOLD
        col.addView(title)

        val scroll = ScrollView(this)
        scroll.isFocusable = true
        val body = TextView(this)
        body.text = text
        body.setTextColor(0xFFE6E9F2.toInt())
        body.textSize = 13f
        body.typeface = Typeface.MONOSPACE
        body.setTextIsSelectable(false)
        scroll.addView(body)
        val sl = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        sl.topMargin = px(12)
        col.addView(scroll, sl)

        val row = LinearLayout(this)
        row.gravity = Gravity.END
        val again = Button(this)
        again.text = "Запустить снова"
        again.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
        }
        val close = Button(this)
        close.text = "Закрыть"
        close.setOnClickListener { finish() }
        row.addView(again)
        row.addView(close)
        col.addView(row)
        setContentView(col)
        close.requestFocus()
    }
}
