package com.lectorvoz

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.File
import java.net.URLDecoder
import java.util.zip.ZipInputStream

/** Saca el texto de PDF, Word, ODT, PowerPoint, Excel, EPUB, HTML, TXT, imágenes (OCR) y páginas web. */
object TextExtractor {
    private var pdfReady = false
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    fun displayName(ctx: Context, uri: Uri): String {
        var name = uri.lastPathSegment ?: ""
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
        } catch (_: Exception) {
        }
        return name
    }

    suspend fun fromUri(ctx: Context, uri: Uri, progress: (String) -> Unit): String = withContext(Dispatchers.IO) {
        val mime = ctx.contentResolver.getType(uri) ?: ""
        val name = displayName(ctx, uri).lowercase()
        fun ext(vararg e: String) = e.any { name.endsWith(it) }
        when {
            mime.startsWith("image/") || ext(".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif") -> {
                progress("Reconociendo el texto de la imagen…")
                ocr(InputImage.fromFilePath(ctx, uri))
            }
            mime == "application/pdf" || ext(".pdf") -> pdf(ctx, uri, progress)
            ext(".docx", ".docm") || mime.contains("wordprocessingml") ->
                zipText(ctx, uri, { it == "word/document.xml" }, "</w:p>")
            ext(".odt", ".ods", ".odp") || mime.startsWith("application/vnd.oasis") ->
                zipText(ctx, uri, { it == "content.xml" }, "</text:p>|</text:h>")
            ext(".pptx") || mime.contains("presentationml") ->
                zipText(ctx, uri, { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }, "</a:p>", sorted = true)
            ext(".xlsx") || mime.contains("spreadsheetml") ->
                zipText(ctx, uri, { it == "xl/sharedStrings.xml" }, "</si>")
            ext(".epub") || mime == "application/epub+zip" -> epub(ctx, uri)
            ext(".html", ".htm", ".xhtml") || mime == "text/html" -> htmlToText(Jsoup.parse(readText(ctx, uri)))
            else -> plain(ctx, uri)
        }
    }

    suspend fun fromUrl(url: String, progress: (String) -> Unit): String = withContext(Dispatchers.IO) {
        progress("Descargando la página…")
        var u = url.trim()
        if (!u.startsWith("http")) u = "https://$u"
        val doc = Jsoup.connect(u).userAgent(UA).timeout(20000).maxBodySize(8_000_000).followRedirects(true).get()
        val title = doc.title().trim().trimEnd('.')
        val body = htmlToText(doc)
        if (title.isNotBlank()) "$title.\n\n$body" else body
    }

    // ---------- OCR ----------

    suspend fun ocr(img: InputImage): String {
        suspend fun run(c: TextRecognizer): String = try {
            c.process(img).await().textBlocks.joinToString("\n\n") { it.text.replace("\n", " ") }
        } finally {
            c.close()
        }

        fun letters(s: String) = s.count { it.isLetter() }
        var best = run(TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS))
        if (letters(best) < 15) {
            // Poco texto latino: probar chino, japonés y coreano
            val others = listOf<() -> TextRecognizer>(
                { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) },
                { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) },
                { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
            )
            for (mk in others) {
                val r = try { run(mk()) } catch (_: Exception) { "" }
                if (letters(r) > letters(best)) best = r
            }
        }
        return best
    }

    // ---------- PDF ----------

    private suspend fun pdf(ctx: Context, uri: Uri, progress: (String) -> Unit): String {
        if (!pdfReady) {
            PDFBoxResourceLoader.init(ctx.applicationContext)
            pdfReady = true
        }
        val tmp = File(ctx.cacheDir, "entrada.pdf")
        ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        val doc = PDDocument.load(tmp)
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        try {
            val n = doc.numberOfPages
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            val sb = StringBuilder()
            for (p in 1..n) {
                progress("Leyendo página $p de $n…")
                stripper.startPage = p
                stripper.endPage = p
                var t = try { stripper.getText(doc).trim() } catch (_: Exception) { "" }
                if (t.count { it.isLetter() } < 25) {
                    // Página escaneada: reconocer el texto con OCR
                    progress("Reconociendo texto de la página $p de $n (OCR)…")
                    if (renderer == null) {
                        pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                        renderer = PdfRenderer(pfd)
                    }
                    val page = renderer.openPage(p - 1)
                    val w = 1800
                    val bmp = Bitmap.createBitmap(w, (page.height * (w.toFloat() / page.width)).toInt(), Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    page.close()
                    t = ocr(InputImage.fromBitmap(bmp, 0))
                    bmp.recycle()
                }
                sb.append(t)
                sb.append(if (t.isNotEmpty() && t.last() in ".!?…:;\"”") "\n\n" else "\n")
            }
            return sb.toString()
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            doc.close()
        }
    }

    // ---------- Documentos en ZIP (docx, odt, pptx, xlsx, epub) ----------

    private fun readZip(ctx: Context, uri: Uri, want: (String) -> Boolean): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        ctx.contentResolver.openInputStream(uri)!!.use { ins ->
            ZipInputStream(ins).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    if (!e.isDirectory && want(e.name)) out.add(e.name to z.readBytes().toString(Charsets.UTF_8))
                    e = z.nextEntry
                }
            }
        }
        return out
    }

    private fun zipText(ctx: Context, uri: Uri, want: (String) -> Boolean, paraEnd: String, sorted: Boolean = false): String {
        var files = readZip(ctx, uri, want)
        if (sorted) files = files.sortedBy { it.first.filter(Char::isDigit).toIntOrNull() ?: 0 }
        return files.joinToString("\n\n") { xmlToText(it.second, paraEnd) }
    }

    private fun xmlToText(xml: String, paraEnd: String): String {
        var t = xml
        t = t.replace(Regex("<w:instrText[^>]*>.*?</w:instrText>", RegexOption.DOT_MATCHES_ALL), "")
        t = t.replace(Regex("<w:delText[^>]*>.*?</w:delText>", RegexOption.DOT_MATCHES_ALL), "")
        t = t.replace(Regex(paraEnd), "\n\n")
        t = t.replace(Regex("<w:tab/>|<text:tab/>"), " ")
        t = t.replace(Regex("<w:br[^>]*/>|<text:line-break/>"), "\n")
        t = t.replace(Regex("<[^>]+>"), "")
        return unescape(t)
    }

    private fun unescape(s: String): String =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
            .replace(Regex("&#(\\d+);")) { it.groupValues[1].toInt().toChar().toString() }
            .replace("&amp;", "&")

    private fun epub(ctx: Context, uri: Uri): String {
        val files = readZip(ctx, uri) {
            it.endsWith(".opf") || it.endsWith(".xhtml") || it.endsWith(".html") || it.endsWith(".htm")
        }
        val opf = files.firstOrNull { it.first.endsWith(".opf") }
        val pages = files.filter { !it.first.endsWith(".opf") }.toMap()
        val ordered: List<String> = if (opf != null) {
            val doc = Jsoup.parse(opf.second, "", Parser.xmlParser())
            val base = opf.first.substringBeforeLast('/', "")
            val manifest = doc.select("manifest > item").associate { it.attr("id") to it.attr("href") }
            doc.select("spine > itemref").mapNotNull { manifest[it.attr("idref")] }
                .map { URLDecoder.decode(it, "UTF-8") }
                .map { if (base.isEmpty()) it else "$base/$it" }
                .mapNotNull { pages[it] }
        } else pages.toSortedMap().values.toList()
        return ordered.joinToString("\n\n") { htmlToText(Jsoup.parse(it)) }
    }

    // ---------- HTML y texto plano ----------

    fun htmlToText(doc: Document): String {
        doc.select("script,style,nav,header,footer,aside,form,noscript,svg,iframe,button,select").remove()
        val root = doc.selectFirst("article") ?: doc.selectFirst("main") ?: doc.body()
        val sel = "h1,h2,h3,h4,h5,h6,p,li,blockquote,pre,td,th,figcaption,dd,dt"
        val sb = StringBuilder()
        for (el in root.select(sel)) {
            if (el.select(sel).size > 1) continue // se procesan sus hijos
            var t = el.text().trim()
            if (t.isEmpty()) continue
            if (Regex("h[1-6]|li|td|th|dt|figcaption").matches(el.tagName()) && t.last() !in ".!?:;…\"”") t += "."
            sb.append(t).append("\n\n")
        }
        return if (sb.length < 50) root.text() else sb.toString()
    }

    private fun readText(ctx: Context, uri: Uri): String =
        ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun plain(ctx: Context, uri: Uri): String {
        val t = readText(ctx, uri)
        val bad = t.count { (it < ' ' && it !in "\n\r\t") || it == '\uFFFD' }
        if (t.isEmpty() || bad > t.length / 10) throw Exception("Este tipo de archivo no es compatible")
        return TextPrep.paragraphize(t)
    }
}
