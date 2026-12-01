package ru.argeda.admin

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView

/**
 * «ARGEDA Админ»: панель диспетчера (клиенты, плейлисты, оплата, настройки) с сервера аккаунтов.
 * Вход по паролю диспетчера; приложение помнит вход.
 */
class AdminActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.parseColor("#0A3D5C")
        // Панель лежит внутри приложения (server/www/panel), сервер — по адресу api_url (Google Apps Script или Beget).
        val api = getString(R.string.api_url).trim()
        val url = "file:///android_asset/panel/index.html?api=" + java.net.URLEncoder.encode(api, "UTF-8")
        if (api.isEmpty()) {
            setContentView(TextView(this).apply {
                text = "Сервер ещё не подключён.\nОбновите приложение, когда появится адрес сервера."
                gravity = Gravity.CENTER
                textSize = 18f
            })
            return
        }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // Страница из приложения обращается к серверу на другом адресе.
        @Suppress("DEPRECATION")
        web.settings.allowUniversalAccessFromFileURLs = true
        CookieManager.getInstance().setAcceptCookie(true)
        // Кнопка «Проверить обновления» в настройках панели вызывает приложение через этот мостик.
        web.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface fun version(): String = Updater.versionName(this@AdminActivity)
            @android.webkit.JavascriptInterface fun checkUpdate() { runOnUiThread { Updater.check(this@AdminActivity, true) } }
            // «Отправить клиенту» логин и пароль: WhatsApp, Telegram, SMS…
            @android.webkit.JavascriptInterface fun share(text: String) {
                runOnUiThread {
                    val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text)
                    startActivity(android.content.Intent.createChooser(i, "Отправить клиенту"))
                }
            }
            // Кнопка «Вставить» у ссылки на плейлист.
            @android.webkit.JavascriptInterface fun paste(): String {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@AdminActivity)?.toString() ?: ""
            }
        }, "ArgedaApp")
        web.webChromeClient = WebChromeClient() // окна подтверждения и ввода (confirm, prompt)
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) v.loadData(
                    "<html><body style='font-family:sans-serif;text-align:center;padding:40px'>" +
                        "<p>Нет связи с сервером.</p><p><a href='" + url + "'>Попробовать ещё раз</a></p></body></html>",
                    "text/html; charset=utf-8", "UTF-8"
                )
            }
        }
        // Android 15 рисует приложение под строкой состояния и под клавиатурой — отодвигаем панель от краёв.
        val root = android.widget.FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#0A3D5C"))
        root.addView(web)
        if (android.os.Build.VERSION.SDK_INT >= 35) root.setOnApplyWindowInsetsListener { v, insets ->
            val t = android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime() or android.view.WindowInsets.Type.displayCutout()
            val i = insets.getInsets(t)
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }
        window.navigationBarColor = Color.parseColor("#071D45")
        setContentView(root)
        if (b != null) web.restoreState(b) else web.loadUrl(url)
        if (b == null) Updater.check(this, false)
    }

    override fun onResume() {
        super.onResume()
        Updater.resume(this)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (::web.isInitialized) web.saveState(out)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!::web.isInitialized) return super.onBackPressed()
        // Сначала закрываем открытую карточку клиента, потом выходим.
        web.evaluateJavascript("(function(){var s=document.getElementById('sheet');if(s&&s.classList.contains('open')){closeSheet();return 1}return 0})()") {
            if (it != "1") {
                if (web.canGoBack()) web.goBack() else finish()
            }
        }
    }
}
