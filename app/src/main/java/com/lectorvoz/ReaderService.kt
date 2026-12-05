package com.lectorvoz

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Servicio en primer plano: lee el texto frase por frase con la voz del teléfono,
 * con pausas según la puntuación, y sigue leyendo con la pantalla apagada.
 */
class ReaderService : Service(), TextToSpeech.OnInitListener {

    interface Listener {
        fun onSegment(index: Int, seg: TextPrep.Seg)
        fun onState(playing: Boolean)
        fun onFinished()
    }

    inner class LocalBinder : Binder() {
        fun service(): ReaderService = this@ReaderService
    }

    companion object {
        const val CH = "entrelineas"
        const val NOTIF_ID = 1
        const val ACTION_TOGGLE = "com.lectorvoz.TOGGLE"
        const val ACTION_NEXT = "com.lectorvoz.NEXT"
        const val ACTION_PREV = "com.lectorvoz.PREV"
        const val ACTION_STOP = "com.lectorvoz.STOP"
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    var listener: Listener? = null

    var text = ""; private set
    var segs: List<TextPrep.Seg> = emptyList(); private set
    var index = 0; private set
    var playing = false; private set
    var rate = 0.85f; private set
    var noSpanishVoice = false; private set

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingPlay = false
    private var gen = 0
    private var inForeground = false
    private var wake: PowerManager.WakeLock? = null
    private var focusReq: AudioFocusRequest? = null
    private var resumeOnFocus = false
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var session: MediaSessionCompat

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (playing) pause() // se desconectaron los audífonos
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocus = false; if (playing) pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) { resumeOnFocus = true; pause() }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) { resumeOnFocus = false; play() }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Pauses.load(this)
        rate = getSharedPreferences("lector", MODE_PRIVATE).getFloat("rate", 0.85f)
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH, "Entrelineas", NotificationManager.IMPORTANCE_LOW))
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        tts = TextToSpeech(this, this)

        // Sesión multimedia: el sistema (y los fabricantes) la tratan como un reproductor
        // y es mucho menos probable que corten la lectura al apagarse la pantalla.
        session = MediaSessionCompat(this, "Entrelineas").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { play() }
                override fun onPause() { pause() }
                override fun onSkipToNext() { nextPara() }
                override fun onSkipToPrevious() { prevPara() }
                override fun onStop() { stopAll() }
            })
            setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Entrelineas").build()
            )
            isActive = true
        }
        updateSession()
    }

    private fun updateSession() {
        val actions = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f
                ).build()
        )
    }

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        t.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        noSpanishVoice = !pickLocale()
        val saved = getSharedPreferences("lector", MODE_PRIVATE).getString("voice", null)
        if (saved != null) t.voices?.firstOrNull { it.name == saved }?.let { t.setVoice(it) }
        t.setSpeechRate(rate)
        t.setPitch(1.0f)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = advance(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = advance(utteranceId)
        })
        ready = true
        if (pendingPlay) { pendingPlay = false; play() }
    }

    private fun pickLocale(): Boolean {
        val t = tts ?: return false
        val cands = ArrayList<Locale>()
        val def = Locale.getDefault()
        if (def.language == "es") cands.add(def)
        cands.addAll(listOf(Locale("es", "PE"), Locale("es", "MX"), Locale("es", "US"), Locale("es", "ES"), Locale("es")))
        for (l in cands) {
            if (t.setLanguage(l) >= TextToSpeech.LANG_AVAILABLE) return true
        }
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        when (intent?.action) {
            ACTION_TOGGLE -> if (playing) pause() else play()
            ACTION_NEXT -> nextPara()
            ACTION_PREV -> prevPara()
            ACTION_STOP -> stopAll()
        }
        return START_NOT_STICKY
    }

    // ---------- Control ----------

    fun load(newText: String) {
        gen++
        tts?.stop()
        playing = false
        releaseWake()
        text = newText
        segs = TextPrep.segment(newText)
        index = 0
        main.post { listener?.onState(false) }
        if (segs.isNotEmpty()) main.post { listener?.onSegment(0, segs[0]) }
        updateNotification()
    }

    fun play() {
        if (!ready) { pendingPlay = true; return }
        if (segs.isEmpty()) return
        if (index >= segs.size) index = 0
        requestFocus()
        playing = true
        gen++
        acquireWake()
        main.post { listener?.onState(true) }
        speakCurrent()
        updateNotification()
    }

    fun pause() {
        playing = false
        gen++
        tts?.stop()
        releaseWake()
        main.post { listener?.onState(false) }
        updateNotification()
    }

    fun seekTo(i: Int) {
        if (segs.isEmpty()) return
        gen++
        tts?.stop()
        index = i.coerceIn(0, segs.size - 1)
        if (playing) speakCurrent() else {
            val sg = segs[index]; val idx = index
            main.post { listener?.onSegment(idx, sg) }
            updateNotification()
        }
    }

    fun seekToOffset(offset: Int) {
        if (segs.isEmpty()) return
        val i = segs.indexOfFirst { it.end > offset }.let { if (it < 0) segs.size - 1 else it }
        seekTo(i)
    }

    private fun isParaStart(i: Int) = i == 0 || text.substring(segs[i - 1].end, segs[i].start).contains('\n')

    fun nextPara() {
        var j = index + 1
        while (j < segs.size && !isParaStart(j)) j++
        if (j < segs.size) seekTo(j)
    }

    fun prevPara() {
        var j = index
        if (isParaStart(j)) j--
        while (j > 0 && !isParaStart(j)) j--
        seekTo(maxOf(j, 0))
    }

    fun setRate(r: Float) {
        rate = r
        getSharedPreferences("lector", MODE_PRIVATE).edit().putFloat("rate", r).apply()
        tts?.setSpeechRate(r)
        if (playing) { gen++; tts?.stop(); speakCurrent() }
    }

    fun spanishVoices(): List<Voice> =
        tts?.voices?.filter { it.locale.language == "es" && it.features?.contains("notInstalled") != true }
            ?.sortedWith(compareByDescending<Voice> { it.quality }.thenBy { it.name }) ?: emptyList()

    fun setVoice(v: Voice) {
        tts?.setVoice(v)
        getSharedPreferences("lector", MODE_PRIVATE).edit().putString("voice", v.name).apply()
        if (playing) { gen++; tts?.stop(); speakCurrent() }
    }

    fun stopAll() {
        pause()
        abandonFocus()
        inForeground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- Lectura ----------

    private fun speakCurrent() {
        val t = tts ?: return
        while (index < segs.size) {
            val seg = segs[index]
            val s = TextPrep.speakable(text.substring(seg.start, seg.end))
            if (s.any { it.isLetterOrDigit() }) {
                val idx = index
                main.post { listener?.onSegment(idx, seg) }
                updateNotification()
                t.speak(s, TextToSpeech.QUEUE_FLUSH, null, "s$gen:$idx")
                t.playSilentUtterance(Pauses.ms(seg.kind), TextToSpeech.QUEUE_ADD, "p$gen:$idx")
                return
            }
            index++
        }
        finish()
    }

    private fun advance(id: String?) {
        if (id == null || !id.startsWith("p")) return
        val parts = id.substring(1).split(":")
        val g = parts[0].toIntOrNull() ?: return
        val i = parts[1].toIntOrNull() ?: return
        main.post {
            if (playing && g == gen && i == index) {
                index++
                speakCurrent()
            }
        }
    }

    private fun finish() {
        playing = false
        gen++
        index = 0
        updateSession()
        releaseWake()
        abandonFocus()
        main.post { listener?.onState(false); listener?.onFinished() }
        inForeground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    // ---------- Segundo plano ----------

    private fun acquireWake() {
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lectorvoz:lectura")
        }
        if (wake?.isHeld != true) wake?.acquire(6 * 60 * 60 * 1000L)
        // Mantiene el WiFi activo con la pantalla apagada (por si la voz elegida es online)
        try {
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(
                    if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lectorvoz:wifi"
                )
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseWake() {
        if (wake?.isHeld == true) wake?.release()
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun requestFocus() {
        if (focusReq != null) return
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        am.requestAudioFocus(focusReq!!)
    }

    private fun abandonFocus() {
        focusReq?.let { (getSystemService(AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(it) }
        focusReq = null
    }

    // ---------- Notificación ----------

    private fun startFg() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotif(), type)
        inForeground = true
    }

    private fun updateNotification() {
        updateSession()
        if (!inForeground) return
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotif())
    }

    private fun action(icon: Int, title: String, a: String): NotificationCompat.Action {
        val pi = PendingIntent.getService(
            this, a.hashCode(), Intent(this, ReaderService::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Action(icon, title, pi)
    }

    private fun buildNotif(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val snippet = if (index in segs.indices) text.substring(segs[index].start, segs[index].end).take(90) else "Listo para leer"
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(if (playing) "Leyendo en voz alta" else "Lectura en pausa")
            .setContentText(snippet)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(action(android.R.drawable.ic_media_previous, "Anterior", ACTION_PREV))
            .addAction(
                if (playing) action(android.R.drawable.ic_media_pause, "Pausa", ACTION_TOGGLE)
                else action(android.R.drawable.ic_media_play, "Leer", ACTION_TOGGLE)
            )
            .addAction(action(android.R.drawable.ic_media_next, "Siguiente", ACTION_NEXT))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Cerrar", ACTION_STOP))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    override fun onDestroy() {
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        releaseWake()
        abandonFocus()
        try { session.release() } catch (_: Exception) {}
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
