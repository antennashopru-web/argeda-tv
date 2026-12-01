package ru.argeda.tv

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Аккаунт приставки и связь с панелью диспетчера (свой сервер: server/www/api.php на PHP-хостинге).
 *
 * При первом запуске приставка получает свой 6-значный номер; диспетчер находит её по номеру в панели,
 * даёт плейлист, срок оплаты, приостанавливает или отправляет на экран «Оплатите по QR-коду».
 * Приложение спрашивает сервер раз в минуту, пока открыто. Без связи работает по последнему ответу.
 *
 * Старые клиенты (у кого плейлист был ещё до этой версии) помечаются legacy: их плейлисты не трогаются,
 * сроков оплаты и блокировок у них нет, пока диспетчер сам не включит им оплату.
 */
internal object Account {
    private const val PERIOD = 60_000L
    private const val DAY = 24 * 3600_000L
    const val SRC_ID = "acct"

    enum class Mode { OFF, OK, WAIT, SUSPENDED, PAY, EXPIRED }

    private val H = Handler(Looper.getMainLooper())
    private val IO = Executors.newSingleThreadExecutor()
    private var top = WeakReference<Activity>(null)
    private var block: Dialog? = null
    private var blockMode = Mode.OK
    private var lastNotice: AlertDialog? = null
    private var running = false
    @Volatile private var busy = false

    private lateinit var app: Context
    private lateinit var p: SharedPreferences
    /** Адрес сервера, например https://argeda.example.ru/api.php. Пусто — аккаунты выключены. */
    private var url = ""

    /** Подключено ли приложение к серверу аккаунтов (в сборке есть настройки Firebase). */
    fun enabled(c: Context): Boolean {
        init(c)
        return url.isNotEmpty()
    }

    private fun init(c: Context) {
        if (::p.isInitialized) return
        app = c.applicationContext
        p = app.getSharedPreferences("account", Context.MODE_PRIVATE)
        url = app.getString(R.string.acct_url).trim()
        // Старый клиент — у кого плейлист появился ещё до аккаунтов. Решается один раз, при первом запуске этой версии.
        if (!p.contains("legacy")) p.edit().putBoolean("legacy", Store.get(app).sources.isNotEmpty()).apply()
    }

    // ---------- Сведения для экранов ----------

    fun legacy(): Boolean = p.getBoolean("legacy", false)

    /** «482 913» или пустая строка, пока номер не получен. */
    fun code(c: Context): String {
        init(c)
        val s = p.getString("code", "") ?: ""
        return if (s.length == 6) s.substring(0, 3) + " " + s.substring(3) else s
    }

    private fun ctl(): JSONObject = try {
        JSONObject(p.getString("ctl", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    private fun settings(): JSONObject = try {
        JSONObject(p.getString("set", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    /** Время сервера: часы приставки можно перевести, поэтому считаем от последнего ответа сервера. */
    private fun now(): Long {
        val srv = p.getLong("srvAt", 0)
        val loc = p.getLong("locAt", 0)
        val t = System.currentTimeMillis()
        if (srv == 0L) return t
        return srv + maxOf(0L, t - loc)
    }

    private fun billing(): Boolean {
        val c = ctl()
        return if (legacy()) c.optBoolean("bill", false) else c.optBoolean("bill", true)
    }

    fun paidUntil(): Long = ctl().optLong("paidUntil", 0)

    fun mode(c: Context): Mode {
        if (!enabled(c)) return Mode.OFF
        val ctl = ctl()
        when (ctl.optString("status")) {
            "suspended" -> return Mode.SUSPENDED
            "pay" -> return Mode.PAY
        }
        val until = ctl.optLong("paidUntil", 0)
        if (billing() && until > 0) {
            val grace = settings().optInt("graceDays", 1) * DAY
            if (now() > until + grace) return Mode.EXPIRED
        }
        // Новые приставки без плейлиста и оплаты ждут подключения, если диспетчер так настроил.
        if (!legacy() && settings().optBoolean("needActivation", false) && !ctl.has("playlist") && until == 0L) return Mode.WAIT
        return Mode.OK
    }

    private fun date(t: Long): String = SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date(t))

    /** Строка в настройках: «Приставка № 482 913 · оплачено до 1 марта 2027». */
    fun label(c: Context): String {
        if (!enabled(c)) return ""
        val code = code(c)
        val sb = StringBuilder("Приставка № ").append(code.ifEmpty { "…" })
        val until = paidUntil()
        if (billing() && until > 0) sb.append(" · оплачено до ").append(date(until))
        return sb.toString()
    }

    fun showInfo(a: Activity) {
        if (!enabled(a)) return
        val code = code(a)
        val ctl = ctl()
        val set = settings()
        val sb = StringBuilder()
        if (code.isEmpty()) sb.append("Номер ещё не получен: нужна связь с интернетом.\n")
        else sb.append("Номер приставки: ").append(code).append("\nСообщите его оператору, чтобы подключить или продлить ТВ.\n")
        ctl.optString("name").takeIf { it.isNotBlank() }?.let { sb.append("\nАбонент: ").append(it) }
        val until = paidUntil()
        if (billing() && until > 0) {
            sb.append("\nОплачено до: ").append(date(until))
            ctl.optString("plan").takeIf { it.isNotBlank() }?.let { sb.append(" (").append(it).append(")") }
        }
        set.optString("phone").takeIf { it.isNotBlank() }?.let { sb.append("\n\nТелефон оператора: ").append(it) }
        val b = AlertDialog.Builder(a).setTitle("Мой аккаунт").setMessage(sb.toString().trim()).setPositiveButton("OK", null)
        if (billing() && qrText().isNotEmpty()) b.setNeutralButton("Оплатить") { _, _ -> showPay(a, Mode.OK, true) }
        b.show()
    }

    // ---------- Экраны приложения сообщают о себе ----------

    @JvmStatic
    fun attach(a: Activity) {
        if (!enabled(a)) return
        top = WeakReference(a)
        if (!running) {
            running = true
            H.post(loop)
        }
        H.post { apply(false) }
    }

    @JvmStatic
    fun detach(a: Activity) {
        if (top.get() === a) {
            top = WeakReference(null)
            running = false
            H.removeCallbacks(loop)
        }
        if (block?.ownerActivity === a) {
            dismiss(block)
            block = null
        }
        if (lastNotice?.ownerActivity === a) lastNotice = null
    }

    private val loop: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            sync()
            // Пока висит экран оплаты, проверяем чаще: после оплаты ТВ включится через несколько секунд.
            H.postDelayed(this, if (block != null) 15_000L else PERIOD)
        }
    }

    private fun dismiss(d: Dialog?) {
        try {
            d?.dismiss()
        } catch (_: Exception) {
        }
    }

    // ---------- Сервер ----------

    /**
     * Один запрос раз в минуту: приставка называет свой секретный ключ (он есть только у неё),
     * сервер отвечает номером, настройками диспетчера и своим временем.
     * Старые приставки (Android 5–7) могут не доверять сертификату сайта — тогда тот же адрес по http.
     */
    private fun post(u: String, body: String): String? {
        val c = URL(u).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.useCaches = false
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode != 200) return null
            return c.inputStream.use { String(Net.readAll(it, 1 shl 20)) }
        } finally {
            c.disconnect()
        }
    }

    private fun hello(body: String): String? {
        val u = "$url?a=hello"
        if (!p.getBoolean("plainHttp", false)) {
            try {
                return post(u, body)
            } catch (e: javax.net.ssl.SSLException) {
                if (!u.startsWith("https://")) throw e
                p.edit().putBoolean("plainHttp", true).apply()
            }
        }
        return post(u.replaceFirst("https://", "http://"), body)
    }

    private fun key(): String {
        var k = p.getString("key", "") ?: ""
        if (k.isEmpty()) {
            val b = ByteArray(32)
            SecureRandom().nextBytes(b)
            k = b.joinToString("") { "%02x".format(it) }
            p.edit().putString("key", k).apply()
        }
        return k
    }

    private fun ver(): String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun sync() {
        if (busy) return
        busy = true
        IO.execute {
            try {
                syncNow()
            } catch (_: Exception) {
            } finally {
                busy = false
            }
        }
    }

    private fun syncNow() {
        val req = JSONObject().put("key", key()).put("code", p.getString("code", "")).put("legacy", legacy())
            .put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim()).put("ver", ver()).put("android", Build.VERSION.RELEASE)
        val r = JSONObject(hello(req.toString()) ?: return)
        val code = r.optString("code")
        val newCode = code != p.getString("code", "")
        val e = p.edit().putString("code", code)
            .putString("ctl", (r.optJSONObject("ctl") ?: JSONObject()).toString())
            .putString("set", (r.optJSONObject("settings") ?: JSONObject()).toString())
        if (r.optLong("now") > 0) e.putLong("srvAt", r.getLong("now")).putLong("locAt", System.currentTimeMillis())
        e.apply()
        H.post {
            if (newCode) top.get()?.let { if (it is MainActivity) it.accountChanged() }
            apply(true)
        }
    }

    // ---------- Применить ответ сервера ----------

    private fun apply(fresh: Boolean) {
        val a = top.get()?.takeUnless { it.isFinishing } ?: return
        if (fresh) applyPlaylist(a)
        val m = mode(a)
        if (m == Mode.OK || m == Mode.OFF) {
            if (block != null) {
                dismiss(block)
                block = null
                Ui.toast(a, "ТВ снова работает. Приятного просмотра!")
            }
            notices(a)
            return
        }
        if (block != null && blockMode == m && block?.ownerActivity === a) return
        if (a is PlayerActivity) {
            // Полный экран закрываем: окно блокировки покажет главный экран.
            a.finish()
            return
        }
        Playback.get(a).stop()
        showPay(a, m, false)
    }

    /** Плейлист от диспетчера — отдельный источник «acct»; свои плейлисты пользователя не трогаем. */
    private fun applyPlaylist(a: Activity) {
        val st = Store.get(a)
        val pl = ctl().optJSONObject("playlist")
        val old = st.byId(SRC_ID)
        if (pl == null || (pl.optString("url").isBlank() && pl.optString("server").isBlank())) {
            if (old != null) {
                st.removeSource(old)
                p.edit().remove("plSig").apply()
                if (a is MainActivity) a.accountChanged()
            }
            return
        }
        val sig = pl.toString()
        if (old != null && sig == p.getString("plSig", "")) return
        val s = Source()
        s.id = SRC_ID
        s.name = pl.optString("name").ifBlank { "ARGEDA TV" }
        s.type = if (pl.optString("type") == "xtream") "xtream" else "m3u"
        s.url = pl.optString("url").trim()
        s.server = pl.optString("server").trim()
        s.user = pl.optString("user").trim()
        s.pass = pl.optString("pass").trim()
        s.epg = pl.optString("epg").trim()
        st.putSource(s)
        p.edit().putString("plSig", sig).apply()
        st.load(true)
        Ui.toast(a, "Оператор подключил плейлист «" + s.name + "»")
        if (a is MainActivity) a.accountChanged()
    }

    /** Напоминание о конце срока: за N дней (по умолчанию 5 и 1), раз в день; можно закрыть. */
    private fun notices(a: Activity) {
        if (!billing() || lastNotice?.isShowing == true) return
        val until = paidUntil()
        if (until <= 0) return
        val left = until - now()
        val days = settings().optString("remindDays", "5,1").split(',').mapNotNull { it.trim().toIntOrNull() }
        val maxDays = days.maxOrNull() ?: return
        if (left > maxDays * DAY) return
        val dLeft = Math.ceil(left / DAY.toDouble()).toInt()
        // Каждый порог (за 5 дней, за 1 день) — один раз; после окончания срока — раз в день.
        val bucket = if (left <= 0) "late:" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        else days.filter { dLeft <= it }.minOrNull()?.toString() ?: return
        val k = "$until:$bucket"
        if (p.getString("notice", "") == k) return
        p.edit().putString("notice", k).apply()
        val msg = if (left > 0) "Оплачено до " + date(until) + ". Осталось " + dLeft + " " + dayWord(dLeft) + ".\nПродлите заранее, чтобы ТВ не отключилось."
        else "Срок оплаты закончился " + date(until) + ". Скоро ТВ отключится. Оплатите, чтобы смотреть дальше."
        val b = AlertDialog.Builder(a).setTitle("Подписка ARGEDA TV").setMessage(msg).setPositiveButton("Позже", null)
        if (qrText().isNotEmpty()) b.setNeutralButton("Оплатить") { _, _ -> showPay(a, Mode.OK, true) }
        lastNotice = b.create().also {
            it.setOwnerActivity(a)
            it.show()
        }
    }

    private fun dayWord(n: Int): String {
        val m10 = n % 10
        val m100 = n % 100
        return when {
            m10 == 1 && m100 != 11 -> "день"
            m10 in 2..4 && m100 !in 12..14 -> "дня"
            else -> "дней"
        }
    }

    // ---------- Экран блокировки / оплаты ----------

    private fun qrText(): String {
        val q = settings().optString("qr")
        if (q.isBlank()) return ""
        return q.replace("{sum}", price().toString()).replace("{code}", p.getString("code", "") ?: "")
    }

    private fun price(): Int {
        val c = ctl()
        if (c.optInt("price", 0) > 0) return c.optInt("price")
        return settings().optInt("p1", 0)
    }

    @SuppressLint("SetTextI18n")
    private fun showPay(a: Activity, m: Mode, closable: Boolean) {
        if (!closable) {
            dismiss(block)
            block = null
        }
        val set = settings()
        val code = code(a)
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val pad = Ui.dp(a, 32)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#160F2A"))
        }
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun text(s: String, sp: Float, color: String, bold: Boolean = false) = TextView(a).apply {
            text = s
            textSize = sp
            setTextColor(Color.parseColor(color))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, Ui.dp(a, 6), 0, Ui.dp(a, 6))
        }
        val title = when (m) {
            Mode.SUSPENDED -> "Обслуживание приостановлено"
            Mode.WAIT -> "Приставка ещё не подключена"
            Mode.EXPIRED -> "Срок оплаты закончился"
            else -> "Оплатите по QR-коду"
        }
        col.addView(text(title, 30f, "#FFFFFF", true))
        val until = paidUntil()
        val body = when (m) {
            Mode.SUSPENDED -> set.optString("suspendText").ifBlank { "Чтобы возобновить просмотр, позвоните оператору." }
            Mode.WAIT -> "Сообщите оператору номер приставки, и он подключит вам каналы."
            Mode.EXPIRED -> "Оплачено было до " + date(until) + ". Отсканируйте QR-код камерой телефона и оплатите. ТВ включится, как только оплата поступит."
            else -> set.optString("payText").ifBlank { "Отсканируйте QR-код камерой телефона или в приложении банка и оплатите. ТВ включится, как только оплата поступит." }
        }
        ctl().optString("msg").takeIf { it.isNotBlank() }?.let { col.addView(text(it, 20f, "#FDE68A")) }
        col.addView(text(body, 20f, "#D9D3EE"))
        val sum = price()
        if (sum > 0 && m != Mode.SUSPENDED && m != Mode.WAIT) col.addView(text("Сумма: $sum ₽", 26f, "#FFFFFF", true))
        if (code.isNotEmpty()) col.addView(text("Номер приставки: $code", 22f, "#C4B5FD", true))
        set.optString("phone").takeIf { it.isNotBlank() }?.let { col.addView(text("Телефон: $it", 20f, "#D9D3EE")) }
        if (closable) col.addView(text("«Назад» — закрыть", 16f, "#8C85A8"))
        root.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val q = qrText()
        if (q.isNotEmpty() && m != Mode.SUSPENDED && m != Mode.WAIT) qr(q, Ui.dp(a, 260))?.let { bmp ->
            val iv = ImageView(a).apply {
                setImageBitmap(bmp)
                setBackgroundColor(Color.WHITE)
                val pp = Ui.dp(a, 12)
                setPadding(pp, pp, pp, pp)
            }
            val lp = LinearLayout.LayoutParams(Ui.dp(a, 284), Ui.dp(a, 284))
            lp.marginStart = Ui.dp(a, 32)
            root.addView(iv, lp)
        }
        d.setContentView(root)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#160F2A")))
        d.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        d.setCancelable(closable)
        d.setOwnerActivity(a)
        if (!closable) {
            d.setOnKeyListener { _, k, e ->
                if (k == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) {
                    a.moveTaskToBack(true)
                    true
                } else k == KeyEvent.KEYCODE_BACK
            }
            block = d
            blockMode = m
        }
        try {
            d.show()
        } catch (_: Exception) {
        }
    }

    private fun qr(s: String, size: Int): Bitmap? = try {
        val m = QRCodeWriter().encode(s, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) Color.BLACK else Color.WHITE
        Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565)
    } catch (_: Exception) {
        null
    }
}
