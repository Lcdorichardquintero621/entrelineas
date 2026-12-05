package com.lectorvoz

import android.content.Context

/** Pausas de lectura (en milisegundos) que el usuario puede cambiar desde ⚙️ Ajustes. */
object Pauses {
    const val COMA = 0
    const val PUNTO_COMA = 1
    const val PUNTO = 2
    const val PARRAFO = 3
    const val LARGA = 4
    const val FINAL = 5
    const val COUNT = 6

    val NAMES = arrayOf(
        "Coma",
        "Punto y coma / dos puntos",
        "Punto, ¡!, ¿?, puntos suspensivos",
        "Cambio de párrafo",
        "Frase larga sin signos",
        "Final del texto"
    )
    private val DEFAULTS = intArrayOf(280, 450, 650, 650, 150, 900)
    private val v = DEFAULTS.clone()

    private fun prefs(c: Context) = c.getSharedPreferences("pausas", Context.MODE_PRIVATE)

    fun load(c: Context) {
        val p = prefs(c)
        for (i in v.indices) v[i] = p.getInt("p$i", DEFAULTS[i])
    }

    fun value(kind: Int): Int = v[kind]

    /** Pausa real usada al leer (mínimo 20 ms para que la voz no se trabe). */
    fun ms(kind: Int): Long = maxOf(20, v[kind]).toLong()

    fun set(c: Context, kind: Int, ms: Int) {
        v[kind] = ms.coerceIn(0, 3000)
        prefs(c).edit().putInt("p$kind", v[kind]).apply()
    }

    fun reset(c: Context) {
        for (i in v.indices) v[i] = DEFAULTS[i]
        prefs(c).edit().clear().apply()
    }
}
