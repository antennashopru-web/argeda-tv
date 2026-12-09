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
        val built = getString(R.string.api_url).trim()
        // Сервер переехал после сборки — адрес из server.json (тот же, по которому переходят приставки).
        val api = if (built.isEmpty()) "" else getSharedPreferences("admin", MODE_PRIVATE).getString("srvUrl", null)?.takeIf { goodUrl(it) } ?: built
        val url = panelUrl(api)
        setOwnUpdates(api)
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
            // «Скачать копию базы»: файл отправляется в Telegram, на почту или сохраняется на телефон.
            @android.webkit.JavascriptInterface fun shareFile(name: String, text: String) {
                runOnUiThread {
                    try {
                        val dir = java.io.File(cacheDir, "backup").apply { mkdirs() }
                        dir.listFiles()?.forEach { it.delete() }
                        val f = java.io.File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                        f.writeText(text)
                        val uri = androidx.core.content.FileProvider.getUriForFile(this@AdminActivity, "$packageName.files", f)
                        val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("application/json")
                            .putExtra(android.content.Intent.EXTRA_STREAM, uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startActivity(android.content.Intent.createChooser(i, "Сохранить копию базы"))
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(this@AdminActivity, "Не удалось сохранить: " + e.message, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            // Копия базы раз в день сама сохраняется на телефон (последние 14): если сервер пропадёт, данные останутся.
            @android.webkit.JavascriptInterface fun saveBackup(name: String, text: String): Boolean = try {
                val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "backups").apply { mkdirs() }
                java.io.File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_")).writeText(text)
                dir.listFiles()?.sortedByDescending { it.name }?.drop(14)?.forEach { it.delete() }
                true
            } catch (_: Exception) {
                false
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
        followServer(api)
    }

    /** Обновления Админа — со своего сервера ARGEDA, если он не Google. */
    private fun setOwnUpdates(api: String) {
        val host = Regex("^https?://([^/]+)/").find(api)?.groupValues?.get(1)
        Updater.own = if (host == null || host.endsWith("google.com")) null else "https://$host/update/"
    }

    private fun panelUrl(api: String) = "file:///android_asset/panel/index.html?api=" + java.net.URLEncoder.encode(api, "UTF-8")

    private fun goodUrl(u: String) = Regex("^https://[A-Za-z0-9.-]+/[A-Za-z0-9/._~%-]*$").matches(u)

    /** Проверить в фоне, не переехал ли сервер; если да — запомнить новый адрес и открыть панель уже с ним. */
    private fun followServer(current: String) {
        Thread {
            for (src in listOf(
                "https://cdn.jsdelivr.net/gh/antennashopru-web/argeda-tv@update2/server.json",
                "https://raw.githubusercontent.com/antennashopru-web/argeda-tv/update2/server.json",
            )) {
                val u = try {
                    val c = java.net.URL(src).openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 8000
                    c.readTimeout = 10000
                    try {
                        org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("url").trim()
                    } finally {
                        c.disconnect()
                    }
                } catch (_: Exception) {
                    continue
                }
                if (goodUrl(u) && u != current) {
                    getSharedPreferences("admin", MODE_PRIVATE).edit().putString("srvUrl", u).apply()
                    setOwnUpdates(u)
                    runOnUiThread { if (!isFinishing && ::web.isInitialized) web.loadUrl(panelUrl(u)) }
                }
                return@Thread
            }
        }.start()
    }

    // ---------- Замок: Админ открывается только после отпечатка, PIN или рисунка телефона ----------
    private var asking = false
    private var unlocked = false
    private var pausedAt = 0L
    private var active = false

    /** Потерянный телефон не должен открывать базу клиентов. Если у телефона нет блокировки экрана — без замка. */
    private fun lock() {
        if (asking) return
        // Уже открыт и свёрнут меньше 2 минут назад (или вообще не сворачивался) — не спрашиваем снова.
        if (unlocked && (pausedAt == 0L || System.currentTimeMillis() - pausedAt < 2 * 60_000L)) return
        val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        if (!km.isKeyguardSecure) { opened(); return }
        unlocked = false
        if (::web.isInitialized) web.visibility = android.view.View.INVISIBLE
        asking = true
        // Android 10+: системное окно с отпечатком (и кнопкой «PIN/рисунок», если палец не подошёл).
        if (android.os.Build.VERSION.SDK_INT >= 29) try { askBiometric(); return } catch (_: Exception) { }
        @Suppress("DEPRECATION")
        val i = km.createConfirmDeviceCredentialIntent("ARGEDA Админ", "Подтвердите, что это вы")
        if (i == null) { asking = false; opened(); return }
        @Suppress("DEPRECATION")
        startActivityForResult(i, LOCK)
    }

    @android.annotation.TargetApi(29)
    private fun askBiometric() {
        val bp = android.hardware.biometrics.BiometricPrompt.Builder(this)
            .setTitle("ARGEDA Админ")
            .setSubtitle("Подтвердите, что это вы")
            .setConfirmationRequired(false)
        if (android.os.Build.VERSION.SDK_INT >= 30) bp.setAllowedAuthenticators(
            android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
        ) else {
            @Suppress("DEPRECATION")
            bp.setDeviceCredentialAllowed(true)
        }
        val cancel = android.os.CancellationSignal()
        bp.build().authenticate(cancel, mainExecutor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(r: android.hardware.biometrics.BiometricPrompt.AuthenticationResult) {
                asking = false
                opened()
            }

            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                asking = false
                // Окно закрыла сама система (приложение свернули, звонок) — спросим снова при возврате.
                if (code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_CANCELED && !active) return
                // Пользователь отказался — закрываем Админ.
                if (code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) { finish(); return }
                // Отпечаток недоступен (не настроен, датчик сломан) — обычный экран PIN/рисунка.
                val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
                @Suppress("DEPRECATION")
                val i = km.createConfirmDeviceCredentialIntent("ARGEDA Админ", "Подтвердите, что это вы")
                if (i == null) { opened(); return }
                asking = true
                @Suppress("DEPRECATION")
                startActivityForResult(i, LOCK)
            }
        })
    }

    private fun opened() {
        unlocked = true
        pausedAt = 0L
        if (::web.isInitialized) web.visibility = android.view.View.VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(req, res, data)
        if (req != LOCK) return
        asking = false
        if (res == RESULT_OK) opened() else finish()
    }

    override fun onResume() {
        super.onResume()
        active = true
        lock()
        Updater.resume(this)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (::web.isInitialized) web.saveState(out)
    }

    override fun onPause() {
        super.onPause()
        active = false
        if (!asking) pausedAt = System.currentTimeMillis()
        CookieManager.getInstance().flush()
    }

    companion object {
        private const val LOCK = 77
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
