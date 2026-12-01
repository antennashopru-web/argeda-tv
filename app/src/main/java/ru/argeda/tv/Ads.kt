package ru.argeda.tv

import android.content.Context

/**
 * Короткая реклама ARGEDA при переключении каналов. Включает диспетчер конкретному клиенту в «ARGEDA Админ».
 * Не чаще раза в [GAP], до [Playback.AD_MAX] секунд, пропустить можно кнопкой OK.
 * Ролик — настройка сервера «ad» или ролик ARGEDA по умолчанию (media/argeda-ad.mp4 через jsDelivr).
 */
internal object Ads {
    private const val GAP = 10 * 60_000L

    /** Ссылка на ролик, если перед этим каналом пора показать рекламу; иначе null. */
    fun before(c: Context, ch: Channel): String? {
        if (ch.loop || !Account.enabled(c) || !Account.ads(c)) return null
        val p = c.getSharedPreferences("ads", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = p.getLong("last", 0)
        if (now >= last && now - last < GAP) return null
        p.edit().putLong("last", now).apply()
        return Account.settings().optString("ad").trim().ifEmpty { Store.ARGEDA_AD }
    }
}
