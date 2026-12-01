package ru.argeda.tv

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Пакет каналов от диспетчера: из большого плейлиста провайдера клиент видит только отобранные каналы,
 * разложенные по категориям диспетчера и в его порядке. Пакет собирается в «ARGEDA Админ» (вкладка «Пакеты»),
 * приставка скачивает его с сервера аккаунтов (a=pack), когда в ответе hello меняется версия пакета.
 * Каналы сопоставляются по названию (без учёта регистра, «ё» = «е», лишние пробелы не важны).
 */
internal object Pack {
    private class Data(val ver: String, val names: Map<String, IntArray>, val cats: List<String>)

    @Volatile private var cached: Data? = null

    private fun file(c: Context) = File(c.filesDir, "pack.json")

    @JvmStatic
    fun norm(s: String): String = s.lowercase(Locale.ROOT).replace('ё', 'е').replace(SPACES, " ").trim()

    /** Версия сохранённого пакета: «id:время изменения», пусто — пакета нет. */
    fun version(c: Context): String = load(c)?.ver ?: ""

    /** Сохранить пакет с сервера (null — у клиента нет пакета). */
    @Synchronized
    fun save(c: Context, pack: JSONObject?, ver: String) {
        val f = file(c)
        if (pack == null) {
            f.delete()
            cached = null
            return
        }
        Store.writeFile(f, JSONObject().put("ver", ver).put("cats", pack.optJSONArray("cats")).toString())
        cached = null
    }

    @Synchronized
    private fun load(c: Context): Data? {
        cached?.let { return it }
        val t = Store.readFile(file(c)) ?: return null
        return try {
            val o = JSONObject(t)
            val arr = o.optJSONArray("cats")
            val names = HashMap<String, IntArray>()
            val cats = ArrayList<String>()
            var pos = 0
            if (arr != null) for (i in 0 until arr.length()) {
                val cat = arr.optJSONObject(i) ?: continue
                val ch = cat.optJSONArray("ch") ?: continue
                val ci = cats.size
                cats.add(cat.optString("n").ifBlank { "Каналы" })
                for (j in 0 until ch.length()) {
                    val k = norm(ch.optString(j))
                    if (k.isNotEmpty() && !names.containsKey(k)) names[k] = intArrayOf(ci, pos++)
                }
            }
            Data(o.optString("ver"), names, cats).also { cached = it }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Оставить только каналы пакета, в порядке пакета, с категориями диспетчера.
     * Если у клиента нет пакета — список без изменений. Если пакет ещё не скачан — пусто (не показываем лишнего).
     */
    @JvmStatic
    fun filter(c: Context, list: MutableList<Channel>): MutableList<Channel> {
        if (Account.packId(c) <= 0) return list
        val d = load(c) ?: return ArrayList()
        val taken = HashMap<String, Channel>()
        for (ch in list) {
            val k = norm(ch.name)
            if (!d.names.containsKey(k) || taken.containsKey(k)) continue
            taken[k] = ch
        }
        val r = ArrayList<Channel>(taken.size)
        for ((k, ch) in taken.entries.sortedBy { d.names[it.key]!![1] }) {
            ch.group = d.cats[d.names[k]!![0]]
            ch.adult = ch.adult || M3u.ADULT.matcher(ch.group).find()
            ch.num = r.size + 1
            r.add(ch)
        }
        return r
    }

    private val SPACES = Regex("\\s+")
}
