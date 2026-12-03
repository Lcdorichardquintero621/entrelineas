package com.lectorvoz

import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.common.model.DownloadConditions
import kotlinx.coroutines.tasks.await

/** Detecta el idioma de cada párrafo y lo traduce al español (ML Kit, sin enviar nada a servidores). */
object Spanishizer {
    private val idClient by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.4f).build()
        )
    }
    private val translators = HashMap<String, Translator>()

    suspend fun toSpanish(text: String, progress: (String) -> Unit): String {
        val paras = text.split("\n\n")
        val out = ArrayList<String>(paras.size)
        for ((i, p) in paras.withIndex()) {
            if (i % 3 == 0) progress("Traduciendo al español… ${i * 100 / paras.size}%")
            out.add(translatePara(p))
        }
        return out.joinToString("\n\n")
    }

    private suspend fun translatePara(p: String): String {
        if (p.count { it.isLetter() } < 4) return p
        val lang = idClient.identifyLanguage(p).await()
        if (lang == "und" || lang == "es") return p
        val tag = TranslateLanguage.fromLanguageTag(lang) ?: return p
        val tr = translators.getOrPut(tag) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(tag)
                    .setTargetLanguage(TranslateLanguage.SPANISH)
                    .build()
            )
        }
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
        val parts = ArrayList<String>()
        for (c in chunks(p)) parts.add(tr.translate(c).await())
        return parts.joinToString(" ")
    }

    private fun chunks(p: String, max: Int = 700): List<String> {
        if (p.length <= max) return listOf(p)
        val parts = p.split(Regex("(?<=[.!?…])\\s+"))
        val res = ArrayList<String>()
        val cur = StringBuilder()
        for (s in parts) {
            if (cur.isNotEmpty() && cur.length + s.length + 1 > max) {
                res.add(cur.toString()); cur.clear()
            }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(s)
        }
        if (cur.isNotEmpty()) res.add(cur.toString())
        return res
    }
}
