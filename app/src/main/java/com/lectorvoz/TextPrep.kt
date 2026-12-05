package com.lectorvoz

/** Limpieza del texto, división en frases/pausas y preparación para que la voz no deletree. */
object TextPrep {

    /** Un trozo que se lee de una vez: posición en el texto mostrado y pausa posterior. */
    data class Seg(val start: Int, val end: Int, val kind: Int)

    /** Une líneas cortadas (PDF) y conserva los párrafos (línea en blanco). */
    fun clean(raw: String): String {
        var t = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "")
        t = t.replace(Regex("(\\p{L})-\\n(\\p{L})"), "$1$2")
        t = t.replace(Regex("[ \\t\\u00A0\\u200B]+"), " ")
        t = t.replace(Regex(" *\\n *"), "\n")
        t = t.replace(Regex("\\n{2,}"), "\u0001").replace("\n", " ").replace("\u0001", "\n\n")
        return t.trim()
    }

    /** Texto sin líneas en blanco y con líneas cortas (poemas, listas): cada línea es un párrafo. */
    fun paragraphize(t: String): String {
        if (Regex("\\n\\s*\\n").containsMatchIn(t)) return t
        val lines = t.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return t
        val avg = lines.sumOf { it.length } / lines.size
        return if (avg < 55) t.replace("\n", "\n\n") else t
    }

    private val urlRe = Regex("https?://\\S+|www\\.\\S+")
    private val capsRe = Regex("\\b\\p{Lu}{4,}\\b")
    private val symbolsRe = Regex("[_*#|~^=<>\\[\\]{}\\\\•●■◆▪►→←]+")
    private val dashesRe = Regex("[-–—]{2,}|\\.{4,}")

    /** Lo que realmente se le pasa a la voz: sin símbolos raros ni siglas en mayúsculas que se deletrean. */
    fun speakable(s: String): String {
        var t = urlRe.replace(s, " enlace ")
        t = capsRe.replace(t) { it.value.lowercase() }
        t = t.replace("&", " y ")
        t = symbolsRe.replace(t, " ")
        t = dashesRe.replace(t, " ")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    private fun pauseFor(c: Char): Int = when (c) {
        '.', '!', '?', '…' -> Pauses.PUNTO
        ';', ':' -> Pauses.PUNTO_COMA
        else -> Pauses.COMA
    }

    /** Parte el texto en trozos respetando los signos de puntuación. */
    fun segment(text: String): List<Seg> {
        val res = ArrayList<Seg>()
        val n = text.length
        var segStart = 0
        var i = 0

        fun flush(end: Int, kind: Int) {
            var s = segStart
            var e = end
            while (s < e && text[s].isWhitespace()) s++
            while (e > s && text[e - 1].isWhitespace()) e--
            if (e > s && text.substring(s, e).any { it.isLetterOrDigit() }) res.add(Seg(s, e, kind))
        }

        while (i < n) {
            val c = text[i]
            if (c == '\n') {
                val before = res.size
                flush(i, Pauses.PARRAFO)
                if (res.size == before && res.isNotEmpty()) {
                    res[res.size - 1] = res.last().copy(kind = Pauses.PARRAFO) // pausa larga de párrafo
                }
                while (i < n && text[i].isWhitespace()) i++
                segStart = i
                continue
            }
            if (c in ".!?…;:,") {
                var j = i + 1
                while (j < n && text[j] in "\"')”»]") j++
                if (j >= n || text[j].isWhitespace()) {
                    flush(j, pauseFor(c))
                    segStart = j
                    i = j
                    continue
                }
            } else if (c == ' ' && i - segStart > 350) {
                flush(i, Pauses.LARGA) // frase larguísima sin signos
                segStart = i
            }
            i++
        }
        flush(n, Pauses.FINAL)
        return res
    }
}
