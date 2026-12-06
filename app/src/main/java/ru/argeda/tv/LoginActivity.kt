package ru.argeda.tv

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * Вход в ARGEDA TV 2: логин и пароль от оператора или регистрация (имя, телефон, логин, пароль).
 * После регистрации клиент сразу виден диспетчеру в «ARGEDA Админ»; каналы появятся, когда тот подключит плейлист.
 */
internal class LoginActivity : Activity() {
    private lateinit var title: TextView
    private lateinit var hint: TextView
    private lateinit var err: TextView
    private lateinit var name: EditText
    private lateinit var phone: EditText
    private lateinit var login: EditText
    private lateinit var pass: EditText
    private lateinit var go: Button
    private lateinit var swap: Button
    private var register = false
    private var busy = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Themes.apply(this, base, false)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val dark = Color.parseColor("#0A3352")
        window.decorView.setBackgroundColor(dark)
        val pad = Ui.dp(this, 24)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }
        col.addView(ImageView(this).apply { setImageResource(R.drawable.brand_mark) }, LinearLayout.LayoutParams(Ui.dp(this, 72), Ui.dp(this, 72)))
        title = text(26f, "#FFFFFF", true)
        col.addView(title)
        hint = text(16f, "#CFE6F2", false)
        col.addView(hint)
        name = field("Имя", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        phone = field("Телефон", InputType.TYPE_CLASS_PHONE)
        login = field("Логин", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        pass = field("Пароль", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        for (e in listOf(name, phone, login, pass)) col.addView(e, fieldLp())
        pass.imeOptions = EditorInfo.IME_ACTION_DONE
        pass.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        err = text(16f, "#FCA5A5", false)
        col.addView(err)
        go = button(true)
        go.setOnClickListener { submit() }
        col.addView(go, fieldLp())
        swap = button(false)
        swap.setOnClickListener { setMode(!register) }
        col.addView(swap, fieldLp())
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val outer = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_glass)
            addView(scroll, LinearLayout.LayoutParams(minOf(Ui.dp(this@LoginActivity, 460), resources.displayMetrics.widthPixels), ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(outer)
        Ui.tvSafeArea(this)
        setMode(false)
        // Телефон оператора и «открыта ли регистрация» знает сервер.
        Account.refresh(this) {
            if (Account.loggedIn(this)) finish() else setMode(register)
        }
    }

    private fun text(sp: Float, color: String, bold: Boolean) = TextView(this).apply {
        textSize = sp
        setTextColor(Color.parseColor(color))
        gravity = Gravity.CENTER
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, Ui.dp(this@LoginActivity, 8), 0, Ui.dp(this@LoginActivity, 8))
    }

    private fun bg(fill: String, stroke: String) = GradientDrawable().apply {
        cornerRadius = Ui.dp(this@LoginActivity, 12).toFloat()
        setColor(Color.parseColor(fill))
        setStroke(Ui.dp(this@LoginActivity, 2), Color.parseColor(stroke))
    }

    private fun field(h: String, type: Int) = EditText(this).apply {
        hint = h
        inputType = type
        setSingleLine()
        textSize = 18f
        setTextColor(Color.WHITE)
        setHintTextColor(Color.parseColor("#7FA6BB"))
        val p = Ui.dp(this@LoginActivity, 14)
        setPadding(p, p, p, p)
        background = bg("#1FFFFFFF", "#3DFFFFFF")
        setOnFocusChangeListener { v, f -> v.background = if (f) bg("#33FFFFFF", "#D8C8FF") else bg("#1FFFFFFF", "#3DFFFFFF") }
    }

    private fun button(primary: Boolean) = Button(this).apply {
        isAllCaps = false
        textSize = 18f
        setTextColor(Color.WHITE)
        background = if (primary) bg("#7C3AED", "#7C3AED") else bg("#14FFFFFF", "#3DFFFFFF")
        setOnFocusChangeListener { v, f ->
            v.background = when {
                primary -> bg(if (f) "#9F67FF" else "#7C3AED", if (f) "#FFFFFF" else "#7C3AED")
                else -> bg(if (f) "#33FFFFFF" else "#14FFFFFF", if (f) "#D8C8FF" else "#3DFFFFFF")
            }
        }
    }

    private fun fieldLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = Ui.dp(this@LoginActivity, 10)
    }

    private fun setMode(reg: Boolean) {
        val set = Account.settings()
        val canRegister = !set.optBoolean("noSignup", false)
        register = reg && canRegister
        title.text = if (register) "Регистрация" else "Вход в ARGEDA TV"
        val phoneLine = set.optString("phone").takeIf { it.isNotBlank() }?.let { "\nТелефон оператора: $it" } ?: ""
        hint.text = (if (register) "Придумайте логин и пароль. После регистрации оператор подключит вам каналы."
        else "Введите логин и пароль, которые дал оператор.") + phoneLine
        name.visibility = if (register) View.VISIBLE else View.GONE
        phone.visibility = if (register) View.VISIBLE else View.GONE
        go.text = if (register) "Зарегистрироваться" else "Войти"
        swap.text = if (register) "У меня уже есть логин" else "Регистрация"
        swap.visibility = if (canRegister) View.VISIBLE else View.GONE
        err.text = ""
        (if (register) name else login).requestFocus()
    }

    private fun submit() {
        if (busy) return
        val l = login.text.toString().trim()
        val p = pass.text.toString()
        if (l.isEmpty() || p.isEmpty()) {
            err.text = "Введите логин и пароль"
            return
        }
        val f = JSONObject().put("login", l).put("password", p)
        if (register) f.put("name", name.text.toString().trim()).put("phone", phone.text.toString().trim())
        busy = true
        go.isEnabled = false
        err.text = "Подождите…"
        Account.signIn(this, register, f) { e ->
            busy = false
            go.isEnabled = true
            if (e == null) {
                Ui.toast(this, "Добро пожаловать!")
                finish()
            } else err.text = e
        }
    }

    override fun onResume() {
        super.onResume()
        // Старая сборка могла смотреть на прежний сервер: предложим обновление прямо на экране входа.
        Updater.check(this, false)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Без входа приложением пользоваться нельзя: «Назад» закрывает его.
        finishAffinity()
    }
}
