package com.lectorvoz

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Guarda en el teléfono cada texto ("página") y por dónde iba la lectura. */
object PageStore {
    data class Page(val id: String, var title: String, var index: Int)

    private fun prefs(c: Context) = c.getSharedPreferences("paginas", Context.MODE_PRIVATE)
    private fun dir(c: Context) = File(c.filesDir, "paginas").apply { mkdirs() }

    fun list(c: Context): MutableList<Page> {
        val arr = try { JSONArray(prefs(c).getString("lista", "[]")) } catch (_: Exception) { JSONArray() }
        return MutableList(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Page(o.getString("id"), o.getString("titulo"), o.optInt("pos", 0))
        }
    }

    private fun save(c: Context, l: List<Page>) {
        val arr = JSONArray()
        l.forEach { arr.put(JSONObject().put("id", it.id).put("titulo", it.title).put("pos", it.index)) }
        prefs(c).edit().putString("lista", arr.toString()).apply()
    }

    /** Agrega una página nueva (arriba de la lista) y la deja como la actual. */
    fun add(c: Context, title: String, text: String): Page {
        val p = Page(System.currentTimeMillis().toString(), title, 0)
        File(dir(c), p.id + ".txt").writeText(text)
        val l = list(c)
        l.add(0, p)
        save(c, l)
        setCurrent(c, p.id)
        return p
    }

    fun text(c: Context, id: String): String? =
        File(dir(c), "$id.txt").takeIf { it.exists() }?.readText()

    fun setIndex(c: Context, id: String, idx: Int) {
        val l = list(c)
        val p = l.firstOrNull { it.id == id } ?: return
        if (p.index == idx) return
        p.index = idx
        save(c, l)
    }

    fun delete(c: Context, id: String) {
        File(dir(c), "$id.txt").delete()
        save(c, list(c).filter { it.id != id })
        if (current(c) == id) setCurrent(c, null)
    }

    fun current(c: Context): String? = prefs(c).getString("actual", null)

    fun setCurrent(c: Context, id: String?) {
        prefs(c).edit().putString("actual", id).apply()
    }
}
