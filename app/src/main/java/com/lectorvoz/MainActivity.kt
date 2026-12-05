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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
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
import android.widget.LinearLayout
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
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), ReaderService.Listener {

    private var svc: ReaderService? = null
    private var pendingText: String? = null
    private var pendingIdx = 0
    private var currentId: String? = null
    private var suspendSave = false
    private var busy = false
    private var textSizeSp = 12f // tamaño mínimo por defecto; lo subes tú con A+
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

    // Resaltado de lo que se está leyendo: fondo dorado + subrayado
    private val hiBg = BackgroundColorSpan(0xFFFFE08A.toInt())
    private val hiUl = UnderlineSpan()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            val s = (b as ReaderService.LocalBinder).service()
            svc = s
            s.listener = this@MainActivity
            seek.progress = ((s.rate - 0.5f) / 0.05f).roundToInt()
            onState(s.playing)
            if (s.noSpanishVoice) toast("No hay voz en español instalada. Instálala en Ajustes → Texto a voz.")

            val pt = pendingText
            if (pt != null) {
                pendingText = null
                applyToService(s, pt, pendingIdx)
            } else if (tv.text.isEmpty()) {
                if (s.text.isNotEmpty()) {
                    // El servicio seguía leyendo mientras la app estaba cerrada
                    currentId = PageStore.current(this@MainActivity)
                    tv.setText(SpannableString(s.text), TextView.BufferType.SPANNABLE)
                    if (s.index in s.segs.indices) onSegment(s.index, s.segs[s.index])
                } else loadLast()
            }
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
        Pauses.load(this)
        tv = findViewById(R.id.tvText)
        scroll = findViewById(R.id.scroll)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        btnPlay = findViewById(R.id.btnPlay)
        swTranslate = findViewById(R.id.swTranslate)
        seek = findViewById(R.id.seek)
        seekLabel = findViewById(R.id.seekLabel)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)

        val btnPages = findViewById<Button>(R.id.btnPages)
        val btnText = findViewById<Button>(R.id.btnText)
        val btnFile = findViewById<Button>(R.id.btnFile)
        val btnCamera = findViewById<Button>(R.id.btnCamera)
        val btnWeb = findViewById<Button>(R.id.btnWeb)
        actionButtons = listOf(btnText, btnFile, btnCamera, btnWeb)

        if (Build.VERSION.SDK_INT >= 33) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)

        bindService(Intent(this, ReaderService::class.java), conn, Context.BIND_AUTO_CREATE)

        btnPages.setOnClickListener { dialogPages() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { dialogSettings() }
        btnText.setOnClickListener { dialogText() }
        btnFile.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        btnCamera.setOnClickListener { openCamera() }
        btnWeb.setOnClickListener { dialogWeb() }

        btnPlay.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            if (s.segs.isEmpty()) { toast("Primero elige qué quieres que lea"); return@setOnClickListener }
            if (s.playing) s.pause() else { startReader(); s.play(); firstPlayBatteryHint() }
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

        // Tocar el texto = marcar desde dónde empezar (no empieza solo; pulsa «Leer»)
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (tv.text.isEmpty()) return false
                val off = tv.getOffsetForPosition(e.x, e.y)
                svc?.seekToOffset(off)
                if (svc?.playing != true) say("Empezará desde la frase marcada. Pulsa «Leer».")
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

    private fun loadUri(uri: Uri) = process { TextExtractor.fromUri(this, uri) { say(it) } }
    private fun loadUrl(url: String) = process { TextExtractor.fromUrl(url) { say(it) } }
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
            .setTitle("Texto nuevo")
            .setView(et)
            .setPositiveButton("Agregar página") { _, _ ->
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

    // ---------- Ajustes: pausas ----------

    private fun dialogSettings() {
        val act = this
        val d = resources.displayMetrics.density
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * d).toInt(), (8 * d).toInt(), (18 * d).toInt(), 0)
        }
        val values = ArrayList<TextView>()
        fun fmt(ms: Int) = String.format(Locale.US, "%.2f", ms / 1000f).replace('.', ',') + " s"
        fun refresh() { values.forEachIndexed { i, t -> t.text = fmt(Pauses.value(i)) } }

        root.addView(TextView(act).apply {
            text = "Pausas al leer. Cada toque en + o − cambia 0,05 s y se aplica enseguida."
            textSize = 13f
            setPadding(0, 0, 0, (10 * d).toInt())
        })
        for (i in 0 until Pauses.COUNT) {
            val row = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(
                TextView(act).apply { text = Pauses.NAMES[i]; textSize = 15f },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(Button(act).apply {
                text = "−"
                minWidth = 0
                minimumWidth = (46 * d).toInt()
                setOnClickListener { Pauses.set(act, i, Pauses.value(i) - 50); refresh() }
            })
            val v = TextView(act).apply {
                gravity = Gravity.CENTER
                textSize = 15f
                minWidth = (70 * d).toInt()
            }
            values.add(v)
            row.addView(v)
            row.addView(Button(act).apply {
                text = "+"
                minWidth = 0
                minimumWidth = (46 * d).toInt()
                setOnClickListener { Pauses.set(act, i, Pauses.value(i) + 50); refresh() }
            })
            root.addView(row)
        }
        root.addView(Button(act).apply {
            text = "🔋 Permitir lectura con pantalla apagada"
            setOnClickListener { requestBattery() }
        })
        root.addView(TextView(act).apply {
            text = "Si tu teléfono aún corta la lectura: Ajustes del teléfono → Apps → Entrelineas → " +
                "Batería → Sin restricciones. Y en «🗣 Voz» elige una voz sin la etiqueta (online)."
            textSize = 12f
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
        })
        refresh()
        AlertDialog.Builder(act)
            .setTitle("⚙️ Ajustes")
            .setView(ScrollView(act).apply { addView(root) })
            .setNeutralButton("Restablecer") { _, _ -> Pauses.reset(act); dialogSettings() }
            .setPositiveButton("Listo", null)
            .show()
    }

    // ---------- Batería: que no se corte con la pantalla apagada ----------

    private fun batteryAllowed(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun requestBattery() {
        if (batteryAllowed()) { toast("Ya está permitido ✔"); return }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("Abre Ajustes → Apps → Entrelineas → Batería → Sin restricciones")
            }
        }
    }

    private fun firstPlayBatteryHint() {
        val p = getSharedPreferences("lector", MODE_PRIVATE)
        if (p.getBoolean("avisoBateria", false) || batteryAllowed()) return
        p.edit().putBoolean("avisoBateria", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Que no se corte con la pantalla apagada")
            .setMessage("Para seguir leyendo cuando la pantalla se apague, permite que Entrelineas funcione sin restricciones de batería.")
            .setPositiveButton("Permitir") { _, _ -> requestBattery() }
            .setNegativeButton("Ahora no", null)
            .show()
    }

    // ---------- Páginas guardadas ----------

    private fun dialogPages() {
        val pages = PageStore.list(this)
        if (pages.isEmpty()) { toast("Aún no hay páginas guardadas. Agrega un texto, archivo, foto o web."); return }
        val names = pages.map { (if (it.id == currentId) "▶ " else "") + it.title }.toTypedArray()
        val dlg = AlertDialog.Builder(this)
            .setTitle("Mis páginas\nToca para abrir · mantén pulsado para borrar")
            .setItems(names) { _, i -> openSaved(pages[i]) }
            .setNegativeButton("Cerrar", null)
            .create()
        dlg.setOnShowListener {
            dlg.listView.setOnItemLongClickListener { _, _, i, _ -> confirmDelete(pages[i], dlg); true }
        }
        dlg.show()
    }

    private fun openSaved(p: PageStore.Page) {
        if (p.id == currentId) return
        val t = PageStore.text(this, p.id)
        if (t == null) { toast("No encontré el texto de esa página"); return }
        openPage(p.id, t, p.index)
    }

    private fun confirmDelete(p: PageStore.Page, parent: AlertDialog) {
        AlertDialog.Builder(this)
            .setTitle("¿Borrar esta página?")
            .setMessage(p.title)
            .setPositiveButton("Borrar") { _, _ ->
                PageStore.delete(this, p.id)
                if (p.id == currentId) {
                    currentId = null
                    tv.text = ""
                    svc?.let { it.load(""); it.stopAll() }
                    say("Página borrada. Agrega otra o abre una de «Páginas».")
                }
                parent.dismiss()
                if (PageStore.list(this).isNotEmpty()) dialogPages()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun loadLast() {
        val id = PageStore.current(this) ?: return
        val p = PageStore.list(this).firstOrNull { it.id == id } ?: return
        val t = PageStore.text(this, id) ?: return
        openPage(id, t, p.index)
    }

    /** Muestra una página y la prepara en el servicio, en la frase donde se quedó. */
    private fun openPage(id: String, t: String, startIndex: Int) {
        currentId = id
        PageStore.setCurrent(this, id)
        tv.setText(SpannableString(t), TextView.BufferType.SPANNABLE)
        scroll.scrollTo(0, 0)
        val s = svc
        if (s != null) applyToService(s, t, startIndex) else { pendingText = t; pendingIdx = startIndex }
    }

    private fun applyToService(s: ReaderService, t: String, idx: Int) {
        suspendSave = true
        s.load(t)
        if (idx > 0 && idx < s.segs.size) s.seekTo(idx)
        Handler(Looper.getMainLooper()).post { suspendSave = false }
        val n = s.segs.size
        say(
            if (idx > 0 && idx < n) "Sigues donde lo dejaste (frase ${idx + 1} de $n). Toca el texto para elegir otro punto de inicio."
            else "Listo · $n frases. Empezará desde el principio. Toca el texto para elegir dónde empezar."
        )
    }

    private fun makeTitle(t: String): String {
        val l = t.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "Sin título"
        return if (l.length > 45) l.take(45).trimEnd() + "…" else l
    }

    // ---------- Procesar: extraer → (traducir) → nueva página ----------

    private fun process(block: suspend () -> String) {
        if (busy) { toast("Espera, estoy procesando…"); return }
        lifecycleScope.launch {
            setBusy(true)
            try {
                val raw = block()
                if (raw.isBlank()) { say("No encontré texto para leer."); return@launch }
                var t = withContext(Dispatchers.Default) { TextPrep.clean(raw) }
                if (swTranslate.isChecked) {
                    try {
                        t = Spanishizer.toSpanish(t) { say(it) }
                        t = withContext(Dispatchers.Default) { TextPrep.clean(t) }
                    } catch (e: Exception) {
                        toast("No pude traducir (la primera vez de cada idioma necesita internet). Leeré el original.")
                    }
                }
                val page = PageStore.add(this@MainActivity, makeTitle(t), t)
                openPage(page.id, t, 0)
            } catch (e: Exception) {
                say("Error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        progress.visibility = if (b) View.VISIBLE else View.GONE
        actionButtons.forEach { it.isEnabled = !b }
    }

    private fun say(s: String) { status.text = s }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun setTextSize(sp: Float) {
        textSizeSp = sp.coerceIn(12f, 40f)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
    }

    private fun scrollToOffset(off: Int) {
        val l = tv.layout
        if (l == null) { tv.post { scrollToOffset(off) }; return }
        val y = l.getLineTop(l.getLineForOffset(off)) + tv.paddingTop
        scroll.smoothScrollTo(0, (y - scroll.height / 3).coerceAtLeast(0))
    }

    // ---------- Escucha del servicio ----------

    override fun onSegment(index: Int, seg: TextPrep.Seg) {
        val sp = tv.text as? Spannable ?: return
        sp.removeSpan(hiBg)
        sp.removeSpan(hiUl)
        if (seg.end <= sp.length) {
            sp.setSpan(hiBg, seg.start, seg.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(hiUl, seg.start, seg.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            scrollToOffset(seg.start)
        }
        if (!suspendSave) currentId?.let { PageStore.setIndex(this, it, index) }
    }

    override fun onState(playing: Boolean) {
        btnPlay.text = if (playing) "⏸ Pausa" else "▶ Leer"
    }

    override fun onFinished() {
        currentId?.let { PageStore.setIndex(this, it, 0) }
        say("Lectura terminada. Pulsa «Leer» para volver a empezar.")
    }
}
