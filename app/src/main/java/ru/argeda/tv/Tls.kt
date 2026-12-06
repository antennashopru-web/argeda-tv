package ru.argeda.tv

import android.content.Context
import android.os.Build
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 5–7.1.0 не знают корневой сертификат Let's Encrypt (ISRG Root X1/X2), а наш сервер работает именно с ним.
 * Без этого старые приставки переходят на незашифрованный http, и пароль и ссылки плейлиста идут открыто.
 * Добавляем оба корня к системным (системные проверяются первыми, проверка имени сайта остаётся прежней).
 */
object Tls {
    @JvmStatic
    fun install(c: Context) {
        if (Build.VERSION.SDK_INT >= 25) return
        try {
            val cf = CertificateFactory.getInstance("X.509")
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null, null)
            listOf(R.raw.isrg_root_x1, R.raw.isrg_root_x2).forEachIndexed { i, id ->
                c.resources.openRawResource(id).use { ks.setCertificateEntry("isrg$i", cf.generateCertificate(it)) }
            }
            val sys = tm(null)
            val extra = tm(ks)
            val both = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) = sys.checkClientTrusted(chain, auth)
                override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                    try {
                        sys.checkServerTrusted(chain, auth)
                    } catch (e: CertificateException) {
                        extra.checkServerTrusted(chain, auth)
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = sys.acceptedIssuers + extra.acceptedIssuers
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(both), null)
            HttpsURLConnection.setDefaultSSLSocketFactory(ctx.socketFactory)
        } catch (_: Exception) {
            // Не вышло — работаем как раньше (системные сертификаты, при ошибке — http).
        }
    }

    private fun tm(ks: KeyStore?): X509TrustManager {
        val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        f.init(ks)
        return f.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }
}
