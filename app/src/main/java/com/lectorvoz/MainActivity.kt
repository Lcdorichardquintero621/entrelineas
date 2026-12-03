package com.lectorvoz

import android.Manifest
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.mlkit.vision.common.InputImage
import java.io.File
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), ReaderService.Listener {

    private var svc: ReaderService? = null
    private var pendingLoad: String? = null
    private var busy = false
    private var textSizeSp = 20f
    private var cameraUri: Uri? = null

    private lateinit var tv: TextView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnPlay: Button
    private lateinit var swTranslate: SwitchCompat
    private lateinit var seek: SeekBar
    private lateinit var seekLabel: TextView
    private lateinit var actionButtons: List<Button>

    // Resaltado de lo que se está leyendo: fondo amarillo + subrayado
    private val hiBg = BackgroundColorSpan(0xFFFFE08A.toInt())
    private val hiUl = UnderlineSpan()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            val s = (b as ReaderService.LocalBinder).service()
            svc = s
            s.listener = this@MainActivity
            pendingLoad?.let { s.load(it); pendingLoad = null; setReadyStatus() }
            if (tv.text.isEmpty() && s.text.isNotEmpty()) {
                showText(s.text, restore = true)
                if (s.index in s.segs.indices) onSegment(s.index, s.segs[s.index])
            }
            seek.progress = ((s.rate - 0.5f) / 0.05f).roundToInt()
            onState(s.playing)
            if (s.noSpanishVoice) toast("No hay voz en español instalada. Instálala en Ajustes → Texto a voz.")
        }

        override fun onServiceDisconnected(n: ComponentName?) { svc = null }
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadUri(uri)
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) cameraUri?.let { loadUri(it) }
    }
    private val askNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tv = findViewById(R.id.tvText)
        scroll = findViewById(R.id.scroll)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        btnPlay = findViewById(R.id.btnPlay)
        swTranslate = findViewById(R.id.swTranslate)
        seek = findViewById(R.id.seek)
        seekLabel = findViewById(R.id.seekLabel)

        val btnText = findViewById<Button>(R.id.btnText)
        val btnFile = findViewById<Button>(R.id.btnFile)
        val btnCamera = findViewById<Button>(R.id.btnCamera)
        val btnWeb = findViewById<Button>(R.id.btnWeb)
        actionButtons = listOf(btnText, btnFile, btnCamera, btnWeb)

        if (Build.VERSION.SDK_INT >= 33) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)

        bindService(Intent(this, ReaderService::class.java), conn, Context.BIND_AUTO_CREATE)

        btnText.setOnClickListener { dialogText() }
        btnFile.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        btnCamera.setOnClickListener { openCamera() }
        btnWeb.setOnClickListener { dialogWeb() }

        btnPlay.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            if (s.segs.isEmpty()) { toast("Primero elige qué quieres que lea"); return@setOnClickListener }
            if (s.playing) s.pause() else { startReader(); s.play() }
        }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { svc?.prevPara() }
        findViewById<Button>(R.id.btnNext).setOnClickListener { svc?.nextPara() }
        findViewById<Button>(R.id.btnVoice).setOnClickListener { dialogVoice() }
        findViewById<Button>(R.id.btnSmaller).setOnClickListener { setTextSize(textSizeSp - 2f) }
        findViewById<Button>(R.id.btnBigger).setOnClickListener { setTextSize(textSizeSp + 2f) }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                seekLabel.text = "Velocidad " + String.format("%.2f", 0.5f + p * 0.05f) + "×"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { svc?.setRate(0.5f + (sb?.progress ?: 7) * 0.05f) }
        })

        // Tocar una frase del texto = empezar a leer desde ahí
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (tv.text.isEmpty()) return false
                val off = tv.getOffsetForPosition(e.x, e.y)
                startReader()
                svc?.seekToOffset(off)
                return true
            }
        })
        tv.setOnTouchListener { _, e -> gd.onTouchEvent(e); false }

        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        svc?.listener = null
        unbindService(conn)
        super.onDestroy()
    }

    private fun startReader() {
        ContextCompat.startForegroundService(this, Intent(this, ReaderService::class.java))
    }

    // ---------- Entrada de contenido ----------

    private fun handleIntent(i: Intent?) {
        i ?: return
        when (i.action) {
            Intent.ACTION_SEND -> {
                val stream: Uri? = if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
                val txt = i.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    stream != null -> loadUri(stream)
                    txt != null && Regex("^https?://\\S+$").matches(txt.trim()) -> loadUrl(txt.trim())
                    txt != null -> loadText(txt)
                }
            }
            Intent.ACTION_VIEW -> i.data?.let {
                if (it.scheme == "http" || it.scheme == "https") loadUrl(it.toString()) else loadUri(it)
            }
        }
    }

    private fun loadUri(uri: Uri) = process { TextExtractor.fromUri(this, uri) { status(it) } }
    private fun loadUrl(url: String) = process { TextExtractor.fromUrl(url) { status(it) } }
    private fun loadText(t: String) = process { TextPrep.paragraphize(t) }

    private fun openCamera() {
        val dir = File(cacheDir, "images").apply { mkdirs() }
        val f = File(dir, "foto.jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        cameraUri = uri
        takePhoto.launch(uri)
    }

    private fun dialogText() {
        val et = EditText(this).apply {
            hint = "Pega o escribe el texto aquí"
            minLines = 6
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        AlertDialog.Builder(this)
            .setTitle("Texto")
            .setView(et)
            .setPositiveButton("Preparar") { _, _ ->
                val t = et.text.toString()
                if (t.isNotBlank()) loadText(t)
            }
            .setNeutralButton("Usar portapapeles") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (t.isNotBlank()) loadText(t) else toast("El portapapeles está vacío")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun dialogWeb() {
        val et = EditText(this).apply {
            hint = "https://…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Dirección de la página")
            .setView(et)
            .setPositiveButton("Leer página") { _, _ ->
                val u = et.text.toString().trim()
                if (u.isNotEmpty()) loadUrl(u)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun dialogVoice() {
        val s = svc ?: return
        val voices = s.spanishVoices()
        if (voices.isEmpty()) { toast("No encontré voces en español. Instálalas en Ajustes → Texto a voz."); return }
        val names = voices.map {
            it.name + " · " + it.locale.displayCountry + if (it.isNetworkConnectionRequired) " (online)" else ""
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Elegir voz")
            .setItems(names) { _, i -> s.setVoice(voices[i]) }
            .show()
    }

    // ---------- Procesar: extraer → (traducir) → mostrar ----------

    private fun process(block: suspend () -> String) {
        if (busy) { toast("Espera, estoy procesando…"); return }
        lifecycleScope.launch {
            setBusy(true)
            try {
                val raw = block()
                if (raw.isBlank()) { status("No encontré texto para leer."); return@launch }
                var t = withContext(Dispatchers.Default) { TextPrep.clean(raw) }
                if (swTranslate.isChecked) {
                    try {
                        t = Spanishizer.toSpanish(t) { status(it) }
                        t = withContext(Dispatchers.Default) { TextPrep.clean(t) }
                    } catch (e: Exception) {
                        toast("No pude traducir (la primera vez de cada idioma necesita internet). Leeré el original.")
                    }
                }
                showText(t, restore = false)
            } catch (e: Exception) {
                status("Error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun showText(t: String, restore: Boolean) {
        tv.setText(SpannableString(t), TextView.BufferType.SPANNABLE)
        scroll.scrollTo(0, 0)
        if (!restore) {
            val s = svc
            if (s != null) { s.load(t); setReadyStatus() } else pendingLoad = t
        } else setReadyStatus()
    }

    private fun setReadyStatus() {
        val n = svc?.segs?.size ?: 0
        status("Listo · $n frases. Pulsa «Leer» o toca una frase para empezar desde ahí.")
    }

    private fun setBusy(b: Boolean) {
        busy = b
        progress.visibility = if (b) View.VISIBLE else View.GONE
        actionButtons.forEach { it.isEnabled = !b }
    }

    private fun status(s: String) { status.text = s }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun setTextSize(sp: Float) {
        textSizeSp = sp.coerceIn(12f, 40f)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
    }

    // ---------- Escucha del servicio ----------

    override fun onSegment(index: Int, seg: TextPrep.Seg) {
        val sp = tv.text as? Spannable ?: return
        sp.removeSpan(hiBg)
        sp.removeSpan(hiUl)
        if (seg.end <= sp.length) {
            sp.setSpan(hiBg, seg.start, seg.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(hiUl, seg.start, seg.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tv.layout?.let { l ->
                val line = l.getLineForOffset(seg.start)
                val y = l.getLineTop(line) + tv.paddingTop
                scroll.smoothScrollTo(0, (y - scroll.height / 3).coerceAtLeast(0))
            }
        }
    }

    override fun onState(playing: Boolean) {
        btnPlay.text = if (playing) "⏸ Pausa" else "▶ Leer"
    }

    override fun onFinished() { status("Lectura terminada.") }
}
