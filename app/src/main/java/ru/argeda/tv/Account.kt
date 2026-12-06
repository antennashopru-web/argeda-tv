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
 * Аккаунт клиента ARGEDA TV 2 и связь с диспетчером (свой сервер: server/google/Code.gs на своём VPS).
 *
 * Клиент входит по логину и паролю (или регистрируется сам). Своих плейлистов у клиента нет:
 * плейлист, срок оплаты, приостановку и экран «Оплатите по QR-коду» задаёт диспетчер в «ARGEDA Админ».
 * Приложение спрашивает сервер раз в 5 минут, пока открыто (сразу — при каждом открытии; каждые 15 секунд — пока висит
 * экран оплаты или ТВ ждёт подключения). Без связи работает по последнему ответу.
 */
internal object Account {
    private const val PERIOD = 5 * 60_000L
    private const val FAST = 15_000L
    private const val DAY = 24 * 3600_000L
    const val SRC_ID = "acct"

    enum class Mode { OFF, LOGIN, OK, WAIT, SUSPENDED, PAY, EXPIRED }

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

    /** Подключено ли приложение к серверу аккаунтов (в сборке задан адрес сервера). */
    @JvmStatic
    fun enabled(c: Context): Boolean {
        init(c)
        return url.isNotEmpty()
    }

    private fun init(c: Context) {
        if (::p.isInitialized) return
        app = c.applicationContext
        p = app.getSharedPreferences("account", Context.MODE_PRIVATE)
        url = app.getString(R.string.acct_url).trim()
        // Сервер переехал после сборки этой версии — адрес из server.json (см. followServer).
        if (url.isNotEmpty()) p.getString("srvUrl", "")?.takeIf { goodUrl(it) }?.let { url = it }
    }

    // ---------- Адрес сервера ----------

    /**
     * Свой сервер раздаёт и обновления приложения: https://<сервер>/update/ (копия ветки update2).
     * Для сервера Google такого нет — null. Старые приставки без доверия к сертификату — по http.
     */
    @JvmStatic
    fun updateBase(): String? {
        if (!::p.isInitialized) return null
        val host = Regex("^https?://([^/]+)/").find(url)?.groupValues?.get(1) ?: return null
        if (host.endsWith("google.com")) return null
        return (if (p.getBoolean("plainHttp", false)) "http://" else "https://") + host + "/update/"
    }

    /** Где лежит текущий адрес сервера: ветка update2 через jsDelivr и напрямую (её пишет сборка из account.xml). */
    private val SERVER_INFO = listOf(
        "https://cdn.jsdelivr.net/gh/antennashopru-web/argeda-tv@update2/server.json",
        "https://raw.githubusercontent.com/antennashopru-web/argeda-tv/update2/server.json",
    )
    private const val SERVER_EVERY = 6 * 3600_000L

    private fun goodUrl(u: String) = Regex("^https://[A-Za-z0-9.-]+/[A-Za-z0-9/._~%-]*$").matches(u)

    /**
     * Узнать, не переехал ли сервер аккаунтов. Так было уже дважды: приставка со старым адресом не видела
     * клиентов, которых диспетчер создал на новом сервере («Неверный логин или пароль»).
     * Возвращает true, если адрес поменялся. Вызывать не на главном потоке.
     */
    private fun followServer(force: Boolean): Boolean {
        val now = System.currentTimeMillis()
        // Своё имя «srvChk»: раньше здесь было «srvAt» — то же, что время сервера из каждого ответа, и проверка почти не запускалась.
        if (!force && now - p.getLong("srvChk", 0) < SERVER_EVERY) return false
        for (src in SERVER_INFO) {
            try {
                val u = JSONObject(Net.getTextQuick(src, null, 4096)).optString("url").trim()
                p.edit().putLong("srvChk", now).apply()
                if (!goodUrl(u) || u == url) return false
                url = u
                p.edit().putString("srvUrl", u).putBoolean("plainHttp", false).apply()
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    // ---------- Сведения для экранов ----------

    fun loggedIn(c: Context): Boolean = enabled(c) && !p.getString("login", "").isNullOrEmpty()

    fun login(c: Context): String {
        init(c)
        return p.getString("login", "") ?: ""
    }

    private fun ctl(): JSONObject = try {
        JSONObject(p.getString("ctl", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    fun settings(): JSONObject = try {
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

    private fun billing(): Boolean = ctl().optBoolean("bill", true)

    fun paidUntil(): Long = ctl().optLong("paidUntil", 0)

    /** Диспетчер включил этому клиенту короткую рекламу при переключении каналов. */
    fun ads(c: Context): Boolean = mode(c) == Mode.OK && ctl().optBoolean("ads")

    /** Номер пакета каналов от диспетчера, 0 — показывать весь плейлист. */
    fun packId(c: Context): Int {
        init(c)
        if (!loggedIn(c)) return 0
        return ctl().optJSONObject("playlist")?.optInt("pkg", 0) ?: 0
    }

    fun mode(c: Context): Mode {
        if (!enabled(c)) return Mode.OFF
        if (!loggedIn(c)) return Mode.LOGIN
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
        if (!ctl.has("playlist")) return Mode.WAIT
        return Mode.OK
    }

    /** Текст на пустом главном экране, пока диспетчер не подключил плейлист. */
    fun waitText(c: Context): String {
        val sb = StringBuilder(settings().optString("waitText").ifBlank { "Ожидайте подключения. Оператор подключит каналы в ближайшее время." })
        sb.append("\n\nВаш логин: ").append(login(c))
        settings().optString("phone").takeIf { it.isNotBlank() }?.let { sb.append("\nТелефон оператора: ").append(it) }
        return sb.toString()
    }

    private fun date(t: Long): String = SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date(t))

    /** Строка в настройках: «Аккаунт: ivan · оплачено до 1 марта 2027». */
    fun label(c: Context): String {
        val sb = StringBuilder("Аккаунт: ").append(login(c))
        val until = paidUntil()
        if (billing() && until > 0) sb.append(" · оплачено до ").append(date(until))
        return sb.toString()
    }

    fun showInfo(a: Activity) {
        if (!loggedIn(a)) return
        val ctl = ctl()
        val set = settings()
        val sb = StringBuilder("Логин: ").append(login(a))
        ctl.optString("name").takeIf { it.isNotBlank() }?.let { sb.append("\nИмя: ").append(it) }
        val until = paidUntil()
        if (!billing()) sb.append("\nПодписка: без срока")
        else if (until > 0) {
            sb.append("\nОплачено до: ").append(date(until))
            ctl.optString("plan").takeIf { it.isNotBlank() }?.let { sb.append(" (").append(it).append(")") }
        }
        set.optString("phone").takeIf { it.isNotBlank() }?.let { sb.append("\n\nТелефон оператора: ").append(it) }
        val b = AlertDialog.Builder(a).setTitle("Мой аккаунт").setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .setNegativeButton("Выйти из аккаунта") { _, _ ->
                AlertDialog.Builder(a).setMessage("Выйти из аккаунта на этом устройстве?")
                    .setPositiveButton("Выйти") { _, _ -> logout(a) }.setNegativeButton("Отмена", null).show()
            }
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
            // Пока висит экран оплаты или ТВ ждёт подключения, проверяем чаще: ТВ включится через несколько секунд.
            val fast = block != null || (::p.isInitialized && mode(app) == Mode.WAIT)
            H.postDelayed(this, if (fast) FAST else PERIOD)
        }
    }

    private fun dismiss(d: Dialog?) {
        try {
            d?.dismiss()
        } catch (_: Exception) {
        }
    }

    // ---------- Сервер ----------

    /** Запрос к серверу. Старые приставки (Android 5–7) могут не доверять сертификату сайта — тогда тот же адрес по http. */
    private fun call(action: String, body: JSONObject): JSONObject {
        body.put("key", key()).put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim()).put("ver", ver())
            .put("android", Build.VERSION.RELEASE).put("err", p.getString("err", "") ?: "")
        val u = "$url?a=$action"
        // На http перешли из-за ошибки сертификата (часто — сбитые часы на приставке): раз в сутки снова пробуем https.
        val plain = p.getBoolean("plainHttp", false)
        if (!plain || System.currentTimeMillis() - p.getLong("plainAt", 0) > DAY) {
            try {
                val r = post(u, body.toString())
                if (plain) p.edit().putBoolean("plainHttp", false).apply()
                return r
            } catch (e: java.io.IOException) {
                // Сбой самого https (сертификат, часы) — уходим на http; обычная ошибка связи — как раньше, наверх.
                if (!u.startsWith("https://") || (!plain && e !is javax.net.ssl.SSLException)) throw e
                p.edit().putBoolean("plainHttp", true).putLong("plainAt", System.currentTimeMillis()).apply()
            }
        }
        return post(u.replaceFirst("https://", "http://"), body.toString())
    }

    class ServerError(msg: String) : Exception(msg)

    private fun post(u: String, body: String): JSONObject {
        val c = URL(u).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.useCaches = false
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            c.instanceFollowRedirects = true // Apps Script отдаёт ответ через переадресацию
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val s = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(Net.readAll(it, 1 shl 20)) } ?: ""
            val j = try {
                JSONObject(s)
            } catch (_: Exception) {
                throw java.io.IOException("Сервер ответил ошибкой $code")
            }
            // Сервер Google Apps Script всегда отвечает 200, ошибка — в поле error.
            if (code !in 200..299 || j.has("error")) throw ServerError(j.optString("error").ifBlank { "Ошибка сервера $code" })
            return j
        } finally {
            c.disconnect()
        }
    }

    /** Сохранить ответ сервера: вошёл ли клиент, его настройки и время сервера. */
    private fun save(r: JSONObject) {
        val e = p.edit()
        if (r.optBoolean("auth")) e.putString("login", r.optString("login")).putString("ctl", (r.optJSONObject("ctl") ?: JSONObject()).toString())
        else e.remove("login").remove("ctl")
        val promo = settings().optString("promo")
        r.optJSONObject("settings")?.let { e.putString("set", it.toString()) }
        if (r.optLong("now") > 0) e.putLong("srvAt", r.getLong("now")).putLong("locAt", System.currentTimeMillis())
        e.apply()
        if (settings().optString("promo") != promo) H.post { Store.get(app).argedaChanged() }
    }

    /**
     * Проблема с показом (например, «звук есть, картинки нет»): уходит диспетчеру со следующим опросом,
     * в «ARGEDA Админ» видна в карточке клиента у этой приставки. Пустая строка — проблем нет.
     */
    @JvmStatic
    fun report(c: Context, problem: String) {
        init(c)
        if ((p.getString("err", "") ?: "") != problem) p.edit().putString("err", problem.take(300)).apply()
    }

    /** Канал снова показывает картинку — убираем его проблему из отчёта. */
    @JvmStatic
    fun clearReport(c: Context, channel: String) {
        init(c)
        if ((p.getString("err", "") ?: "").contains("«$channel»")) p.edit().putString("err", "").apply()
    }

    /** Вход или регистрация с экрана входа. Ответ — на главном потоке: null — вошли, иначе текст ошибки. */
    fun signIn(c: Context, register: Boolean, fields: JSONObject, done: (String?) -> Unit) {
        init(c)
        IO.execute {
            val err = try {
                val r = try {
                    call(if (register) "register" else "login", fields)
                } catch (e: Exception) {
                    // Логин не найден или сервер молчит: возможно, сервер переехал — спросим новый адрес и повторим.
                    if (e is ServerError && !(e.message ?: "").startsWith("Неверный")) throw e
                    if (!followServer(true)) throw e
                    call(if (register) "register" else "login", fields)
                }
                save(r)
                if (r.optBoolean("auth")) null else "Не удалось войти"
            } catch (e: ServerError) {
                e.message
            } catch (_: Exception) {
                "Нет связи с сервером. Проверьте интернет и попробуйте ещё раз"
            }
            H.post { done(err) }
        }
    }

    /** Узнать настройки (телефон оператора, открыта ли регистрация) до входа. */
    fun refresh(c: Context, done: () -> Unit) {
        init(c)
        IO.execute {
            try {
                followServer(false)
                save(call("hello", JSONObject()))
            } catch (_: Exception) {
            }
            H.post { done() }
        }
    }

    fun logout(a: Activity) {
        IO.execute {
            try {
                call("logout", JSONObject())
            } catch (_: Exception) {
            }
        }
        p.edit().remove("login").remove("ctl").remove("plSig").apply()
        Pack.save(a, null, "")
        dismiss(block)
        block = null
        Playback.get(a).stop()
        val st = Store.get(a)
        st.byId(SRC_ID)?.let { st.removeSource(it) }
        apply(false)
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

    private var lastSync = 0L

    private fun sync() {
        if (busy) return
        // Переход между экранами (список ↔ полный экран) снова запускает опрос: чаще раза в минуту не спрашиваем.
        val t = android.os.SystemClock.elapsedRealtime()
        if (block == null && mode(app) != Mode.WAIT && lastSync > 0 && t - lastSync < 60_000L) return
        lastSync = t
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
        if (!loggedIn(app)) return
        followServer(false)
        val r = call("hello", JSONObject())
        save(r)
        syncPack()
        H.post { apply(true) }
    }

    /** Скачать пакет каналов, если диспетчер его выбрал или изменил. Не вышло — попробуем при следующей связи. */
    private fun syncPack() {
        val pl = ctl().optJSONObject("playlist")
        val id = pl?.optInt("pkg", 0) ?: 0
        val want = if (id > 0) id.toString() + ":" + pl!!.optLong("pkgV") else ""
        if (want == Pack.version(app)) return
        try {
            if (id > 0) Pack.save(app, call("pack", JSONObject()).optJSONObject("pack"), want)
            else Pack.save(app, null, "")
            // Плейлист перечитается с новым пакетом.
            p.edit().remove("plSig").apply()
        } catch (_: Exception) {
        }
    }

    // ---------- Применить ответ сервера ----------

    private fun apply(fresh: Boolean) {
        val a = top.get()?.takeUnless { it.isFinishing } ?: return
        if (fresh || !loggedIn(a)) applyPlaylist(a)
        val m = mode(a)
        if (m == Mode.LOGIN) {
            dismiss(block)
            block = null
            if (a is PlayerActivity) a.finish()
            else if (a !is LoginActivity) a.startActivity(android.content.Intent(a, LoginActivity::class.java))
            return
        }
        if (m == Mode.OK || m == Mode.OFF || m == Mode.WAIT) {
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

    /** Плейлист от диспетчера — единственный источник «acct»: своих плейлистов у клиента нет. */
    private fun applyPlaylist(a: Activity) {
        val st = Store.get(a)
        for (o in ArrayList(st.sources)) if (o.id != SRC_ID) st.removeSource(o)
        val pl = if (loggedIn(a)) ctl().optJSONObject("playlist") else null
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
        Ui.toast(a, if (old != null) "Оператор обновил список каналов" else "Оператор подключил плейлист «" + s.name + "»")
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
        return q.replace("{sum}", price().toString()).replace("{login}", p.getString("login", "") ?: "")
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
        val login = p.getString("login", "") ?: ""
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val pad = Ui.dp(a, 32)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            setBackgroundResource(R.drawable.bg_glass)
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
            Mode.WAIT -> "Ожидайте подключения."
            Mode.EXPIRED -> "Оплачено было до " + date(until) + ". Отсканируйте QR-код камерой телефона и оплатите. ТВ включится, как только оплата поступит."
            else -> set.optString("payText").ifBlank { "Отсканируйте QR-код камерой телефона или в приложении банка и оплатите. ТВ включится, как только оплата поступит." }
        }
        ctl().optString("msg").takeIf { it.isNotBlank() }?.let { col.addView(text(it, 20f, "#FDE68A")) }
        col.addView(text(body, 20f, "#DCEFF8"))
        val sum = price()
        if (sum > 0 && m != Mode.SUSPENDED && m != Mode.WAIT) col.addView(text("Сумма: $sum ₽", 26f, "#FFFFFF", true))
        if (login.isNotEmpty()) col.addView(text("Ваш логин: $login", 22f, "#C4B5FD", true))
        set.optString("phone").takeIf { it.isNotBlank() }?.let { col.addView(text("Телефон: $it", 20f, "#DCEFF8")) }
        if (closable) col.addView(text("«Назад» — закрыть", 16f, "#7FA6BB"))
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
        d.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#0A3352")))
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
