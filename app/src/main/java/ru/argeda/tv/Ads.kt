package ru.argeda.tv

import android.content.Context

/**
 * Короткая реклама ARGEDA при переключении каналов. Включает диспетчер конкретному клиенту в «ARGEDA Админ».
 * До [Playback.AD_MAX] секунд, пропустить можно кнопкой OK.
 *
 * Настройка сервера «ad» (одна строка, чтобы не менять сервер): «every=N» — не чаще раза в N минут
 * (по умолчанию [GAP_MIN]), остальное — до 10 ссылок на ролики, они идут по очереди.
 * Пусто — ролик ARGEDA по умолчанию (media/argeda-ad.mp4 через jsDelivr).
 */
internal object Ads {
    private const val GAP_MIN = 10
    private const val MAX_CLIPS = 10

    class Plan(@JvmField val gapMin: Int, @JvmField val urls: List<String>)

    fun plan(raw: String): Plan {
        var gap = GAP_MIN
        val urls = ArrayList<String>()
        for (w in raw.split(Regex("\\s+"))) {
            if (w.isEmpty()) continue
            if (w.startsWith("every=")) w.removePrefix("every=").toIntOrNull()?.let { if (it > 0) gap = it }
            else if (urls.size < MAX_CLIPS && (w.startsWith("http://") || w.startsWith("https://"))) urls.add(w)
        }
        if (urls.isEmpty()) urls.add(Store.ARGEDA_AD)
        return Plan(gap, urls)
    }

    /** Ссылка на ролик, если перед этим каналом пора показать рекламу; иначе null. */
    fun before(c: Context, ch: Channel): String? {
        if (ch.loop || !Account.enabled(c) || !Account.ads(c)) return null
        val plan = plan(Account.settings().optString("ad"))
        val p = c.getSharedPreferences("ads", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = p.getLong("last", 0)
        if (now >= last && now - last < plan.gapMin * 60_000L) return null
        val i = p.getInt("next", 0).let { if (it in plan.urls.indices) it else 0 }
        p.edit().putLong("last", now).putInt("next", (i + 1) % plan.urls.size).apply()
        return plan.urls[i]
    }
}
