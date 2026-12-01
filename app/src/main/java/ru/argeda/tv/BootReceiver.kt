package ru.argeda.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Автозапуск: после включения приставки открывает ARGEDA TV, если это включено в настройках. */
class BootReceiver : BroadcastReceiver() {
    companion object {
        /** На приставке автозапуск включён сразу (клиенту не нужно искать его в настройках), на телефоне — выключен. */
        @JvmStatic
        fun enabled(c: Context): Boolean = c.getSharedPreferences("argeda", Context.MODE_PRIVATE).getBoolean("autostart", Ui.isTv(c))
    }

    override fun onReceive(c: Context, i: Intent) {
        val a = i.action
        if (a != Intent.ACTION_BOOT_COMPLETED && a != "android.intent.action.QUICKBOOT_POWERON") return
        Plans.schedule(c) // будильники записей по расписанию после перезагрузки пропадают
        if (!enabled(c)) return
        try {
            c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            // Система не дала открыть окно из фона (Android 10+ без разрешения «Поверх других окон»).
        }
    }
}
