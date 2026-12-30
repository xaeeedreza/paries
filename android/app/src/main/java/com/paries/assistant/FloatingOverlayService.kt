package com.paries.assistant

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

object PariesRuntimeState {
    val connState = MutableStateFlow("idle") // idle | connecting | connected | error
    val statusLabel = MutableStateFlow("آماده اتصال")
    val connected = MutableStateFlow(false)
    val recording = MutableStateFlow(false)
    val pipVisible = MutableStateFlow(false)
    val orbVisible = MutableStateFlow(false)
    val serviceRunning = MutableStateFlow(false)
    val projectionReady = MutableStateFlow(false)
    val cameraActive = MutableStateFlow(false)
    val cameraFront = MutableStateFlow(false)
    val cameraPreview = MutableStateFlow<Bitmap?>(null)
    val lastError = MutableStateFlow("")
    val voice = MutableStateFlow("Puck")
    val transcript = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val lastGeneratedImage = MutableStateFlow<Bitmap?>(null)
    val estimatedRttMs = MutableStateFlow(0L)
    val micLevel = MutableStateFlow(0f)
    val micSourceActive = MutableStateFlow("—")
    val micSentCount = MutableStateFlow(0L)
    val micEchoBlockedCount = MutableStateFlow(0L)
    val activeThreadId = MutableStateFlow("home_default")
    val diagLog = MutableStateFlow<List<String>>(emptyList())

    fun pushTranscript(role: String, text: String) {
        val cur = transcript.value.toMutableList()
        if (cur.isNotEmpty() && cur.last().first == role && role != "sys") {
            cur[cur.lastIndex] = role to (cur.last().second + text)
        } else {
            cur.add(role to text)
        }
        transcript.value = cur.takeLast(80)
    }

    fun pushDiag(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val cur = diagLog.value.toMutableList()
        cur.add("[$ts] $line")
        diagLog.value = cur.takeLast(30)
    }
}

class FloatingOverlayService : Service() {

    companion object {
        const val CHANNEL_ID = "paries_overlay_channel"
        const val NOTIF_ID = 4001

        const val ACTION_START = "com.paries.assistant.ACTION_START"
        const val ACTION_STOP = "com.paries.assistant.ACTION_STOP"
        const val ACTION_TOGGLE_CALL = "com.paries.assistant.ACTION_TOGGLE_CALL"
        const val ACTION_RECONNECT = "com.paries.assistant.ACTION_RECONNECT"
        const val ACTION_SEND_TEXT = "com.paries.assistant.ACTION_SEND_TEXT"
        const val ACTION_SET_PROJECTION = "com.paries.assistant.ACTION_SET_PROJECTION"
        const val ACTION_REFRESH_UI = "com.paries.assistant.ACTION_REFRESH_UI"
        const val ACTION_SHOW_ORB = "com.paries.assistant.ACTION_SHOW_ORB"
        const val ACTION_HIDE_ORB = "com.paries.assistant.ACTION_HIDE_ORB"
        const val ACTION_TOGGLE_CAMERA = "com.paries.assistant.ACTION_TOGGLE_CAMERA"
        const val ACTION_FLIP_CAMERA = "com.paries.assistant.ACTION_FLIP_CAMERA"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data_intent"
        const val EXTRA_TEXT = "text"

        fun start(ctx: Context) {
            val i = Intent(ctx, FloatingOverlayService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, FloatingOverlayService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var wm: WindowManager
    private lateinit var vault: VaultStore
    private lateinit var memory: MemoryEngine
    private lateinit var audio: AudioEngine
    private val idempotency = IdempotencyGuard()
    private lateinit var live: GeminiLiveClient
    private lateinit var openAiLive: OpenAiRealtimeClient
    private lateinit var cameraStreamer: LiveCameraStreamer
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var activeVoiceBackend = "gemini" // gemini | openai
    @Volatile private var triedFailover = false

    private var orbRoot: View? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var dismissView: FrameLayout? = null
    private var dismissCircle: TextView? = null
    private var panelView: LinearLayout? = null
    private var statusText: TextView? = null
    private var recTimerText: TextView? = null
    private var pipContainer: LinearLayout? = null
    private var pipImage: ImageView? = null
    private var expanded = false
    private var nearDismiss = false

    // Screen capture / live AI vision stream / MP4 recorder
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var screenImageReader: ImageReader? = null
    private var screenVirtualDisplay: VirtualDisplay? = null
    @Volatile private var screenVisionEnabled = true
    @Volatile private var lastScreenJpeg: ByteArray? = null
    @Volatile private var lastScreenSendMs = 0L
    private var mediaRecorder: MediaRecorder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recStartMs = 0L
    private var recOutputUri: Uri? = null

    private val screenStreamRunnable = object : Runnable {
        override fun run() {
            val interval = live.recommendedFrameIntervalMs()
            val quality = live.recommendedJpegQuality()
            if (projection != null && screenVirtualDisplay != null && !PariesRuntimeState.recording.value) {
                grabLatestScreenFrame(quality)?.let { (jpg, bmp) ->
                    lastScreenJpeg = jpg
                    val now = System.currentTimeMillis()
                    if (screenVisionEnabled && live.isConnected && !PariesRuntimeState.cameraActive.value && now - lastScreenSendMs >= interval) {
                        lastScreenSendMs = now
                        try { live.sendImageJpeg(jpg) } catch (_: Throwable) {}
                    }
                    if (PariesRuntimeState.pipVisible.value && !PariesRuntimeState.cameraActive.value) {
                        pipImage?.setImageBitmap(bmp)
                    }
                }
            }
            if (projection != null) mainHandler.postDelayed(this, interval.coerceAtLeast(1200L))
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (PariesRuntimeState.recording.value) {
                val sec = ((System.currentTimeMillis() - recStartMs) / 1000L).coerceAtLeast(0)
                recTimerText?.text = String.format(Locale.US, "● %02d:%02d", sec / 60, sec % 60)
            } else {
                recTimerText?.text = ""
            }
            mainHandler.postDelayed(this, 800)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        vault = VaultStore(this)
        memory = MemoryEngine(this)
        PariesRuntimeState.voice.value = vault.voice
        PariesRuntimeState.serviceRunning.value = true

        audio = AudioEngine(
            context = this,
            onMicChunk = { pcm ->
                if (activeVoiceBackend == "openai") openAiLive.sendAudioPcm16k(pcm)
                else live.sendAudioPcm16k(pcm)
            },
            onLevel = { }
        )
        audio.speakerMuted = vault.speakerMuted
        audio.loudspeakerOn = vault.loudspeakerOn
        audio.volumeGain = vault.volumeGain
        audio.strictEchoCancel = vault.strictEchoCancel
        audio.micSourceMode = vault.micSourceMode

        val statusCb: (String, String) -> Unit = { mode, label ->
            FleetClient.sendHeartbeat(this, vault, mode, label, PariesRuntimeState.estimatedRttMs.value)
            mainHandler.post {
                PariesRuntimeState.connState.value = mode
                PariesRuntimeState.statusLabel.value = label
                PariesRuntimeState.connected.value = (mode == "connected")
                statusText?.text = label
                updateNotification(label)
            }
        }
        val transcriptCb: (String, String) -> Unit = { role, text ->
            memory.recordTurn(role, text)
            try { ConversationStore(this).appendMessage(PariesRuntimeState.activeThreadId.value, role, text) } catch (_: Throwable) {}
            mainHandler.post { PariesRuntimeState.pushTranscript(role, text) }
        }

        live = GeminiLiveClient(
            context = this,
            vault = vault,
            audio = audio,
            idempotency = idempotency,
            onStatus = statusCb,
            onTranscript = transcriptCb,
            onToolExecute = { name, args -> executeAndroidTool(name, args) },
            onFatalFailover = { err ->
                mainHandler.post {
                    val hasOai = vault.openAiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
                    if (vault.voiceEngine == "dual" && !triedFailover && hasOai) {
                        triedFailover = true
                        activeVoiceBackend = "openai"
                        PariesRuntimeState.pushDiag("AUTO-FAILOVER Gemini -> OpenAI Realtime ($err)")
                        PariesRuntimeState.pushTranscript("sys", "🔄 اتصال Gemini ناموفق بود؛ سوئیچ خودکار به ChatGPT Realtime...")
                        openAiLive.connect()
                    } else {
                        PariesRuntimeState.lastError.value = err
                    }
                }
            }
        )

        openAiLive = OpenAiRealtimeClient(
            context = this,
            vault = vault,
            audio = audio,
            idempotency = idempotency,
            onStatus = statusCb,
            onTranscript = transcriptCb,
            onToolExecute = { name, args -> executeAndroidTool(name, args) },
            onFatalFailover = { err ->
                mainHandler.post {
                    val hasGem = vault.apiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
                    if (vault.voiceEngine == "dual" && !triedFailover && hasGem) {
                        triedFailover = true
                        activeVoiceBackend = "gemini"
                        PariesRuntimeState.pushDiag("AUTO-FAILOVER OpenAI -> Gemini Live ($err)")
                        PariesRuntimeState.pushTranscript("sys", "🔄 $err — سوئیچ خودکار به Gemini Live...")
                        live.connect()
                    } else {
                        PariesRuntimeState.lastError.value = err
                        statusCb("error", "خطای اتصال")
                    }
                }
            }
        )

        cameraStreamer = LiveCameraStreamer(
            context = this,
            onJpegFrame = { jpg, bmp ->
                cameraStreamer.minFrameIntervalMs = live.recommendedFrameIntervalMs()
                cameraStreamer.jpegQuality = live.recommendedJpegQuality()
                live.sendImageJpeg(jpg)
                mainHandler.post {
                    PariesRuntimeState.cameraPreview.value = bmp
                    if (PariesRuntimeState.pipVisible.value) {
                        pipImage?.setImageBitmap(bmp)
                    }
                }
            },
            onError = { err ->
                mainHandler.post {
                    PariesRuntimeState.cameraActive.value = false
                    PariesRuntimeState.pushDiag("CAM ERR: $err")
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                }
            }
        )

        createNotificationChannel()
        startForegroundCompat("آماده خارج از برنامه")
        if (Settings.canDrawOverlays(this) && vault.floatingOrbEnabled) showFloatingOrb()
        mainHandler.post(tickRunnable)
        PariesRuntimeState.pushDiag("Service created (keepBg=${vault.keepAliveBackground}, orb=${vault.floatingOrbEnabled})")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownAll()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_CALL -> {
                if (anyConnectedOrConnecting()) {
                    disconnectAll()
                } else {
                    startSelectedVoiceEngine()
                }
            }
            ACTION_RECONNECT -> {
                disconnectAll()
                startSelectedVoiceEngine()
            }
            ACTION_SEND_TEXT -> {
                val txt = intent.getStringExtra(EXTRA_TEXT) ?: ""
                if (txt.isNotBlank()) {
                    if (activeVoiceBackend == "openai" && (openAiLive.isConnected || openAiLive.isConnecting || vault.voiceEngine == "openai"))
                        openAiLive.sendText(txt)
                    else
                        live.sendText(txt)
                }
            }
            ACTION_SHOW_ORB -> {
                vault.floatingOrbEnabled = true
                if (Settings.canDrawOverlays(this)) showFloatingOrb()
                else Toast.makeText(this, "ابتدا از صفحه اصلی مجوز نمایش روی سایر برنامه‌ها را بدهید", Toast.LENGTH_LONG).show()
            }
            ACTION_HIDE_ORB -> {
                removeFloatingOrb()
            }
            ACTION_TOGGLE_CAMERA -> {
                toggleLiveCamera()
            }
            ACTION_FLIP_CAMERA -> {
                val front = cameraStreamer.flip()
                PariesRuntimeState.cameraFront.value = front
                Toast.makeText(this, if (front) "دوربین سلفی فعال شد" else "دوربین پشت فعال شد", Toast.LENGTH_SHORT).show()
            }
            ACTION_SET_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (code == Activity.RESULT_OK && data != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIF_ID,
                            buildNotification(PariesRuntimeState.statusLabel.value),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        )
                    }
                    val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    stopScreenStream()
                    projectionCallback?.let { cb -> try { projection?.unregisterCallback(cb) } catch (_: Throwable) {} }
                    try { projection?.stop() } catch (_: Throwable) {}
                    projection = mpm.getMediaProjection(code, data)
                    projection?.let { proj ->
                        val cb = object : MediaProjection.Callback() {
                            override fun onStop() {
                                mainHandler.post {
                                    stopScreenStream()
                                    stopScreenRecording()
                                    projection = null
                                    PariesRuntimeState.projectionReady.value = false
                                    PariesRuntimeState.pushDiag("MediaProjection stopped by system")
                                }
                            }
                        }
                        projectionCallback = cb
                        proj.registerCallback(cb, mainHandler)
                        screenVisionEnabled = true
                        startScreenStream()
                    }
                    PariesRuntimeState.projectionReady.value = (projection != null)
                    PariesRuntimeState.pushDiag("MediaProjection granted=${projection != null} liveStream=ON")
                    Toast.makeText(this, "دید زنده صفحه فعال شد — پریس الان پس‌زمینه و برنامه‌ها را می‌بیند ✓", Toast.LENGTH_LONG).show()
                }
            }
            ACTION_REFRESH_UI -> {
                audio.loudspeakerOn = vault.loudspeakerOn
                audio.volumeGain = vault.volumeGain
                audio.strictEchoCancel = vault.strictEchoCancel
                audio.micSourceMode = vault.micSourceMode
                audio.applyOutputRoute()
                orbRoot?.alpha = vault.orbOpacity
                if (vault.floatingOrbEnabled && Settings.canDrawOverlays(this) && orbRoot == null) {
                    showFloatingOrb()
                } else if (!vault.floatingOrbEnabled && orbRoot != null) {
                    removeFloatingOrb()
                }
            }
            else -> {
                if (vault.floatingOrbEnabled && Settings.canDrawOverlays(this) && orbRoot == null) {
                    showFloatingOrb()
                }
            }
        }
        return if (vault.keepAliveBackground) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep foreground orb + voice service alive when the user leaves or swipes away Paries!
        if (vault.keepAliveBackground) {
            PariesRuntimeState.pushDiag("App swiped away -> keeping background service alive")
            updateNotification("فعال در پس‌زمینه · آماده")
        } else {
            shutdownAll()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun toggleLiveCamera() {
        if (PariesRuntimeState.cameraActive.value) {
            cameraStreamer.stop()
            PariesRuntimeState.cameraActive.value = false
            PariesRuntimeState.cameraPreview.value = null
            PariesRuntimeState.pushDiag("Live camera stopped")
            Toast.makeText(this, "دوربین زنده خاموش شد", Toast.LENGTH_SHORT).show()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(this, "ابتدا از صفحه اصلی مجوز دوربین را فعال کنید", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            return
        }
        if (!anyConnectedOrConnecting()) startSelectedVoiceEngine()
        cameraStreamer.start(PariesRuntimeState.cameraFront.value)
        PariesRuntimeState.cameraActive.value = true
        PariesRuntimeState.pushDiag("Live camera started (front=${PariesRuntimeState.cameraFront.value})")
        Toast.makeText(this, "دوربین زنده پریس روشن شد — درباره هر چیزی جلوی دوربین بپرسید!", Toast.LENGTH_SHORT).show()
    }

    private fun anyConnectedOrConnecting(): Boolean =
        live.isConnected || live.isConnecting || openAiLive.isConnected || openAiLive.isConnecting

    private fun disconnectAll() {
        live.disconnect()
        openAiLive.disconnect()
    }

    private fun startSelectedVoiceEngine() {
        triedFailover = false
        val useOpenAi = vault.voiceEngine == "openai" ||
            (vault.voiceEngine == "dual" && vault.apiKey.isBlank() && !(vault.useRelay && vault.relayUrl.isNotBlank()) && vault.openAiKey.isNotBlank())
        activeVoiceBackend = if (useOpenAi) "openai" else "gemini"
        PariesRuntimeState.pushDiag("Voice start engine=${vault.voiceEngine} -> active=$activeVoiceBackend relay=${vault.useRelay}")
        if (useOpenAi) openAiLive.connect() else live.connect()
    }

    private fun startForegroundCompat(text: String) {
        val n = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val type = if (hasMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                startForeground(NOTIF_ID, n, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (se: SecurityException) {
            // Android 14/15 fallback: never crash the overlay service if mic permission dialog is still pending!
            PariesRuntimeState.pushDiag("FGS fallback SPECIAL_USE (${se.message})")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try { startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) } catch (_: Throwable) {}
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "Paries Floating Assistant", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Keeps Paries floating orb and voice controls active outside the app."
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, FloatingOverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val callIntent = PendingIntent.getService(
            this, 2, Intent(this, FloatingOverlayService::class.java).setAction(ACTION_TOGGLE_CALL), PendingIntent.FLAG_IMMUTABLE
        )
        val orbIntent = PendingIntent.getService(
            this, 3, Intent(this, FloatingOverlayService::class.java).setAction(ACTION_SHOW_ORB), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.paries_avatar)
            .setContentTitle("Paries${if (BuildConfig.IS_OWNER) " Owner" else ""} · پریس v5.2.1")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, if (anyConnectedOrConnecting()) "قطع تماس" else "تماس", callIntent)
            .addAction(0, "دکمه شناور", orbIntent)
            .addAction(0, "خاموش", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buzz() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION") v.vibrate(25)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun showDismissTarget() {
        if (dismissView != null) return
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val wrap = FrameLayout(this)
        val circle = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 26f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#DDDC2626"))
                setStroke(dp(2), Color.parseColor("#FFFFFFFF"))
            }
            elevation = dp(12).toFloat()
        }
        val size = dp(66)
        wrap.addView(circle, FrameLayout.LayoutParams(size, size, Gravity.CENTER))

        val lp = WindowManager.LayoutParams(
            dp(96), dp(96),
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(42)
        }
        try {
            wm.addView(wrap, lp)
            dismissView = wrap
            dismissCircle = circle
        } catch (_: Throwable) {}
    }

    private fun hideDismissTarget() {
        dismissView?.let {
            try { wm.removeView(it) } catch (_: Throwable) {}
        }
        dismissView = null
        dismissCircle = null
        nearDismiss = false
    }

    private fun showFloatingOrb() {
        if (orbRoot != null) return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            alpha = vault.orbOpacity
        }

        // Draggable Paries Portrait Orb
        val orbImg = ImageView(this).apply {
            setImageResource(R.drawable.paries_portrait)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(2), Color.parseColor("#00E5FF"))
                setColor(Color.parseColor("#0A3B7A"))
            }
            clipToOutline = true
            elevation = dp(10).toFloat()
        }
        container.addView(orbImg, LinearLayout.LayoutParams(dp(58), dp(58)))

        // Expandable Glass Control Dock
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#E6072855"))
                setStroke(dp(1), Color.parseColor("#9900E5FF"))
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        statusText = TextView(this).apply {
            text = PariesRuntimeState.statusLabel.value
            setTextColor(Color.WHITE)
            textSize = 11.5f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        recTimerText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#FF6B8A"))
            textSize = 11f
        }
        header.addView(statusText)
        header.addView(recTimerText)
        panel.addView(header)

        // Mini PiP Screen / Camera Corner Preview inside Dock
        val pipBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(6))
        }
        val pipImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#04101E"))
                setStroke(dp(1), Color.parseColor("#6600E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(100))
        }
        pipBox.addView(pipImg)
        pipContainer = pipBox
        pipImage = pipImg
        panel.addView(pipBox)

        val grid = GridLayout(this).apply { columnCount = 3 }
        fun addBtn(label: String, bgHex: String = "#28FFFFFF", onClick: () -> Unit): TextView {
            val tv = TextView(this).apply {
                text = label
                setTextColor(if (bgHex == "#00E5FF" || bgHex == "#22E58B") Color.parseColor("#041019") else Color.WHITE)
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(dp(5), dp(9), dp(5), dp(9))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(bgHex))
                    setStroke(1, Color.parseColor("#5500E5FF"))
                }
                setOnClickListener { onClick() }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = dp(78)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(tv, lp)
            return tv
        }

        addBtn("📞 تماس", "#00E5FF") { if (anyConnectedOrConnecting()) disconnectAll() else startSelectedVoiceEngine() }
        addBtn("🎙️ میک") {
            audio.micMuted = !audio.micMuted
            Toast.makeText(this, if (audio.micMuted) "میکروفون میوت شد" else "میکروفون فعال شد", Toast.LENGTH_SHORT).show()
        }
        addBtn("🔊 صدا") {
            vault.speakerMuted = !vault.speakerMuted
            audio.speakerMuted = vault.speakerMuted
            if (vault.speakerMuted) audio.flushSpeaker()
            Toast.makeText(this, if (vault.speakerMuted) "صدای گوینده میوت شد" else "صدای گوینده روشن شد", Toast.LENGTH_SHORT).show()
        }
        addBtn("📷 دوربین") { toggleLiveCamera() }
        addBtn("🔄 چرخش") {
            val f = cameraStreamer.flip()
            PariesRuntimeState.cameraFront.value = f
            Toast.makeText(this, if (f) "دوربین جلو" else "دوربین پشت", Toast.LENGTH_SHORT).show()
        }
        addBtn("🗣 تغییرصدا", "#22E58B") {
            val next = vault.cycleVoice()
            PariesRuntimeState.voice.value = next
            Toast.makeText(this, "صدای پریس: $next", Toast.LENGTH_SHORT).show()
            if (live.isConnected) live.reconnectNow()
        }
        addBtn("⏺ فیلم") {
            if (PariesRuntimeState.recording.value) stopScreenRecording()
            else startScreenRecording()
        }
        addBtn("📺 PiP") { toggleMiniPip() }
        addBtn("👁 صفحه") {
            if (projection == null) {
                Toast.makeText(this, "ابتدا داخل برنامه روی «👁 دید صفحه» بزنید", Toast.LENGTH_LONG).show()
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } else {
                screenVisionEnabled = !screenVisionEnabled
                Toast.makeText(this, if (screenVisionEnabled) "دید زنده صفحه روشن شد ✓" else "دید زنده صفحه متوقف شد", Toast.LENGTH_SHORT).show()
            }
        }
        addBtn("📸 عکس+AI") {
            val jpg = lastScreenJpeg ?: grabLatestScreenFrame()?.first
            if (jpg != null) {
                lastScreenJpeg = jpg
                Thread {
                    live.sendImageJpeg(jpg)
                    live.sendText("این صفحه الان را ببین و کمک کن.")
                }.start()
            } else {
                Toast.makeText(this, "ابتدا داخل برنامه روی «👁 دید صفحه» بزنید", Toast.LENGTH_SHORT).show()
            }
        }
        addBtn("💬 توضیح") {
            vault.explainMode = !vault.explainMode
            Toast.makeText(this, if (vault.explainMode) "حالت با توضیح" else "حالت فقط اجرا", Toast.LENGTH_SHORT).show()
        }
        addBtn("🪟 برنامه") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        addBtn("✕ مخفی") {
            removeFloatingOrb()
            Toast.makeText(this, "دکمه شناور بسته شد — از اعلان یا برنامه دوباره باز کنید", Toast.LENGTH_SHORT).show()
        }
        addBtn("⬅ برگشت") { PariesAccessibilityService.instance?.globalBack() }
        addBtn("♾️ پس‌زمینه") {
            vault.keepAliveBackground = !vault.keepAliveBackground
            Toast.makeText(this, if (vault.keepAliveBackground) "پس‌زمینه فعال می‌ماند" else "با خروج بسته می‌شود", Toast.LENGTH_SHORT).show()
        }
        addBtn("⛔ توقف", "#BE123C") {
            audio.flushSpeaker()
            cameraStreamer.stop()
            PariesRuntimeState.cameraActive.value = false
            disconnectAll()
            if (PariesRuntimeState.recording.value) stopScreenRecording()
        }

        panel.addView(grid)
        val panelLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        }
        container.addView(panel, panelLp)
        panelView = panel

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val dm = resources.displayMetrics
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - dp(70)
            y = dm.heightPixels / 3
        }

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        orbImg.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = lp.x; startY = lp.y; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (!moved && (abs(dx) > 12 || abs(dy) > 12)) {
                        moved = true
                        expanded = false
                        panel.visibility = View.GONE
                        showDismissTarget()
                    }
                    if (moved) {
                        lp.x = (startX + dx).toInt()
                        lp.y = (startY + dy).toInt()
                        wm.updateViewLayout(container, lp)

                        // Check proximity to bottom-center red X dismiss target
                        val cx = dm.widthPixels / 2f
                        val cy = dm.heightPixels - dp(90).toFloat()
                        val ox = ev.rawX
                        val oy = ev.rawY
                        val hit = abs(ox - cx) < dp(70) && abs(oy - cy) < dp(75)
                        if (hit != nearDismiss) {
                            nearDismiss = hit
                            if (hit) buzz()
                            dismissCircle?.animate()?.scaleX(if (hit) 1.28f else 1f)?.scaleY(if (hit) 1.28f else 1f)?.setDuration(120)?.start()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        val dropDismiss = nearDismiss
                        hideDismissTarget()
                        if (dropDismiss) {
                            buzz()
                            removeFloatingOrb()
                            Toast.makeText(this, "دکمه شناور پاک شد — از داخل برنامه یا اعلان دوباره فعال کنید", Toast.LENGTH_SHORT).show()
                        } else {
                            // Magnetic snap to nearest left/right screen edge
                            val mid = lp.x + dp(29)
                            lp.x = if (mid < dm.widthPixels / 2) dp(6) else dm.widthPixels - dp(66)
                            lp.y = lp.y.coerceIn(dp(24), dm.heightPixels - dp(120))
                            try { wm.updateViewLayout(container, lp) } catch (_: Throwable) {}
                        }
                    } else if (ev.action == MotionEvent.ACTION_UP) {
                        expanded = !expanded
                        panel.visibility = if (expanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(container, lp)
        orbRoot = container
        orbParams = lp
        PariesRuntimeState.orbVisible.value = true
    }

    private fun removeFloatingOrb() {
        hideDismissTarget()
        orbRoot?.let {
            try { wm.removeView(it) } catch (_: Throwable) {}
        }
        orbRoot = null; panelView = null; statusText = null; recTimerText = null
        PariesRuntimeState.orbVisible.value = false
    }

    private fun toggleMiniPip() {
        val next = !PariesRuntimeState.pipVisible.value
        PariesRuntimeState.pipVisible.value = next
        pipContainer?.visibility = if (next) View.VISIBLE else View.GONE
        if (next) {
            if (PariesRuntimeState.cameraActive.value) {
                PariesRuntimeState.cameraPreview.value?.let { pipImage?.setImageBitmap(it) }
                return
            }
            if (projection == null) {
                Toast.makeText(this, "برای نمایش زنده صفحه یا دوربین، از برنامه اصلی مجوز بدهید", Toast.LENGTH_SHORT).show()
                return
            }
            (lastScreenJpeg ?: grabLatestScreenFrame()?.first)?.let { jpg ->
                val bmp = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
                pipImage?.setImageBitmap(bmp)
            }
        }
    }

    private fun startScreenStream() {
        val proj = projection ?: return
        stopScreenStream()
        try {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            val scale = if (dm.widthPixels > 720) 720.0 / dm.widthPixels else 0.5
            val w = ((dm.widthPixels * scale).toInt() / 2 * 2).coerceAtLeast(360)
            val h = ((dm.heightPixels * scale).toInt() / 2 * 2).coerceAtLeast(640)
            val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            screenImageReader = ir
            screenVirtualDisplay = proj.createVirtualDisplay(
                "PariesLiveScreen", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.surface, null, mainHandler
            )
            mainHandler.removeCallbacks(screenStreamRunnable)
            mainHandler.postDelayed(screenStreamRunnable, 500L)
            PariesRuntimeState.pushDiag("Screen stream started ${w}x${h} (~0.7fps)")
        } catch (t: Throwable) {
            PariesRuntimeState.pushDiag("Screen stream ERR: ${t.message}")
        }
    }

    private fun stopScreenStream() {
        mainHandler.removeCallbacks(screenStreamRunnable)
        try { screenVirtualDisplay?.release() } catch (_: Throwable) {}
        try { screenImageReader?.close() } catch (_: Throwable) {}
        screenVirtualDisplay = null
        screenImageReader = null
    }

    private fun grabLatestScreenFrame(quality: Int = 62): Pair<ByteArray, Bitmap>? {
        val ir = screenImageReader ?: return null
        return try {
            val img = ir.acquireLatestImage() ?: return null
            try {
                val w = img.width
                val h = img.height
                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * w
                val padded = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(buf)
                val cropped = Bitmap.createBitmap(padded, 0, 0, w, h)
                if (padded !== cropped) padded.recycle()
                val baos = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(32, 75), baos)
                baos.toByteArray() to cropped
            } finally {
                img.close()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun startScreenRecording() {
        val proj = projection
        if (proj == null) {
            Toast.makeText(this, "ابتدا از صفحه اصلی برنامه دکمه «👁 دید صفحه» را بزنید", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            return
        }
        try {
            // Pause live screen VirtualDisplay so Android 14/15 allows only one active VirtualDisplay per consent.
            stopScreenStream()
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            val w = (dm.widthPixels / 2) * 2
            val h = (dm.heightPixels / 2) * 2
            val name = "Paries_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Paries")
                }
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            recOutputUri = uri
            val pfd = uri?.let { contentResolver.openFileDescriptor(it, "w") }

            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            rec.apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoEncodingBitRate(3_500_000)
                setVideoFrameRate(24)
                setVideoSize(w, h)
                if (pfd != null) setOutputFile(pfd.fileDescriptor)
                else setOutputFile(File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), name).absolutePath)
                prepare()
            }
            virtualDisplay = proj.createVirtualDisplay("PariesRec", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rec.surface, null, mainHandler)
            rec.start()
            mediaRecorder = rec
            recStartMs = System.currentTimeMillis()
            PariesRuntimeState.recording.value = true
            Toast.makeText(this, "ضبط صفحه شروع شد", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "خطای ضبط: ${e.message}", Toast.LENGTH_LONG).show()
            stopScreenRecording()
        }
    }

    private fun stopScreenRecording() {
        try { mediaRecorder?.stop() } catch (_: Throwable) {}
        try { mediaRecorder?.release() } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        mediaRecorder = null; virtualDisplay = null
        if (PariesRuntimeState.recording.value) {
            PariesRuntimeState.recording.value = false
            Toast.makeText(this, "ویدیو در Movies/Paries ذخیره شد", Toast.LENGTH_SHORT).show()
        }
        if (projection != null && screenVirtualDisplay == null) startScreenStream()
    }

    private fun executeAndroidTool(name: String, args: JSONObject): JSONObject {
        memory.recordHabit(name)
        val a11y = PariesAccessibilityService.instance
        val dm = resources.displayMetrics
        return when (name) {
            "tap_screen" -> {
                val x = (args.optDouble("x", 500.0) / 1000.0 * dm.widthPixels).toFloat()
                val y = (args.optDouble("y", 500.0) / 1000.0 * dm.heightPixels).toFloat()
                JSONObject().put("ok", a11y?.tap(x, y) ?: false)
            }
            "long_press_screen" -> {
                val x = (args.optDouble("x", 500.0) / 1000.0 * dm.widthPixels).toFloat()
                val y = (args.optDouble("y", 500.0) / 1000.0 * dm.heightPixels).toFloat()
                val dur = args.optLong("duration_ms", 1800L)
                JSONObject().put("ok", a11y?.longPress(x, y, dur) ?: false)
            }
            "dump_ui_nodes" -> {
                val nodes = a11y?.dumpUiNodes() ?: org.json.JSONArray()
                JSONObject().put("ok", true).put("count", nodes.length()).put("nodes", nodes)
            }
            "read_clipboard" -> {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                JSONObject().put("ok", true).put("text", t)
            }
            "write_clipboard" -> {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Paries", args.optString("text")))
                JSONObject().put("ok", true)
            }
            "swipe_screen" -> {
                val ok = a11y?.swipe(
                    (args.optDouble("x1") / 1000.0 * dm.widthPixels).toFloat(),
                    (args.optDouble("y1") / 1000.0 * dm.heightPixels).toFloat(),
                    (args.optDouble("x2") / 1000.0 * dm.widthPixels).toFloat(),
                    (args.optDouble("y2") / 1000.0 * dm.heightPixels).toFloat()
                ) ?: false
                JSONObject().put("ok", ok)
            }
            "click_text" -> JSONObject().put("ok", a11y?.clickByText(args.optString("text")) ?: false)
            "type_text" -> JSONObject().put("ok", a11y?.typeText(args.optString("text")) ?: false)
            "launch_app" -> JSONObject().put("ok", a11y?.launchAppByName(args.optString("name")) ?: false)
            "press_back" -> JSONObject().put("ok", a11y?.globalBack() ?: false)
            "go_home" -> JSONObject().put("ok", a11y?.globalHome() ?: false)
            "open_recents" -> JSONObject().put("ok", a11y?.globalRecents() ?: false)
            "open_notifications" -> JSONObject().put("ok", a11y?.openNotifications() ?: false)
            "screen_record" -> {
                val act = args.optString("action", "status")
                mainHandler.post { if (act == "start") startScreenRecording() else if (act == "stop") stopScreenRecording() }
                JSONObject().put("ok", true).put("action", act)
            }
            "generate_image" -> {
                val p = args.optString("prompt")
                MediaAiClient.generateImage(this, vault, p) { r ->
                    mainHandler.post {
                        if (r.imageBitmap != null) PariesRuntimeState.lastGeneratedImage.value = r.imageBitmap
                        PariesRuntimeState.pushTranscript("model", if (r.ok) "🎨 ${r.text}" else "⚠️ ${r.text}")
                    }
                }
                JSONObject().put("ok", true).put("status", "generating_image")
            }
            "generate_video" -> {
                val p = args.optString("prompt")
                MediaAiClient.generateVideo(vault, p) { r ->
                    mainHandler.post { PariesRuntimeState.pushTranscript("model", if (r.ok) "🎬 ${r.text}" else "⚠️ ${r.text}") }
                }
                JSONObject().put("ok", true).put("status", "generating_video")
            }
            "ask_chatgpt" -> {
                val p = args.optString("prompt")
                val hasOai = vault.openAiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
                if (!hasOai) JSONObject().put("ok", false).put("error", "کلید OpenAI یا Cloudflare Relay در تنظیمات ذخیره نشده است.")
                else {
                    MediaAiClient.analyzeOrChat(vault, p, null, null, null, forceProvider = "openai") { r ->
                        mainHandler.post { PariesRuntimeState.pushTranscript("model", "🤖 [${r.provider}]\n${r.text}") }
                    }
                    JSONObject().put("ok", true).put("status", "querying_openai")
                }
            }
            "ask_claude" -> {
                val p = args.optString("prompt")
                val hasClaude = vault.claudeApiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
                if (!hasClaude) JSONObject().put("ok", false).put("error", "کلید Claude (sk-ant-...) در تنظیمات ذخیره نشده است.")
                else {
                    MediaAiClient.analyzeOrChat(vault, p, null, null, null, forceProvider = "claude") { r ->
                        mainHandler.post { PariesRuntimeState.pushTranscript("model", "🧠 [${r.provider}]\n${r.text}") }
                    }
                    JSONObject().put("ok", true).put("status", "querying_claude")
                }
            }
            "call_plugin" -> {
                val nm = args.optString("name")
                val payload = args.optString("payload", "{}")
                val pl = SkillsPluginsStore.loadPlugins(vault).firstOrNull { it.enabled && it.name.equals(nm, true) }
                if (pl == null) JSONObject().put("ok", false).put("error", "پلاگین فعال با نام '$nm' پیدا نشد.")
                else {
                    SkillsPluginsStore.callPlugin(pl, payload) { ok, resp ->
                        mainHandler.post { PariesRuntimeState.pushTranscript("model", "🔌 [${pl.name}] ${if (ok) "✓" else "✗"}\n$resp") }
                    }
                    JSONObject().put("ok", true).put("plugin", pl.name)
                }
            }
            "create_file" -> {
                val fn = args.optString("filename", "paries_output.txt")
                val body = args.optString("content", "")
                val path = MediaAiClient.saveTextFile(this, fn, body)
                mainHandler.post { PariesRuntimeState.pushTranscript("model", "📄 فایل ساخته شد: $path") }
                JSONObject().put("ok", true).put("path", path)
            }
            "change_voice" -> {
                val v = args.optString("voice", "Puck")
                vault.voice = v
                PariesRuntimeState.voice.value = v
                mainHandler.post { if (live.isConnected) live.reconnectNow() }
                JSONObject().put("ok", true).put("voice", v)
            }
            "get_device_capabilities" -> {
                DeviceIntelligence.buildCapabilitiesJson(this, vault, live.estimatedRttMs)
            }
            "list_recent_photos" -> {
                DeviceIntelligence.listRecentPhotos(this, args.optInt("limit", 12))
            }
            "list_storage_files" -> {
                DeviceIntelligence.listStorageFiles(args.optString("subdir", "Download"))
            }
            "open_camera_app" -> {
                val sw = args.optString("switch", "")
                if (sw == "front" || sw == "back") {
                    val front = (sw == "front")
                    PariesRuntimeState.cameraFront.value = front
                    mainHandler.post { cameraStreamer.start(front); PariesRuntimeState.cameraActive.value = true }
                    JSONObject().put("ok", true).put("mode", sw)
                } else {
                    JSONObject().put("ok", DeviceIntelligence.openSystemCamera(this))
                }
            }
            "run_root_shell" -> {
                DeviceIntelligence.runRootShell(args.optString("command", "id"), vault.rootEnabled)
            }
            "remember_fact" -> {
                val k = args.optString("key")
                val v = args.optString("value")
                val cat = args.optString("category", "fact")
                val imp = args.optInt("importance", 7)
                val ok = memory.saveMemory(k, v, cat, imp)
                if (ok) {
                    Thread {
                        GeminiStudioClient.embedTextSync(vault, "$k: $v")?.let { vec ->
                            memory.updateEmbedding(k, vec)
                        }
                    }.start()
                }
                JSONObject().put("ok", ok).put("key", k).put("stats", memory.statsJson())
            }
            "recall_memory" -> {
                val q = args.optString("query")
                val qVec = GeminiStudioClient.embedTextSync(vault, q)
                val hits = memory.recall(q, qVec, 8)
                val arr = org.json.JSONArray()
                hits.forEach { m -> arr.put(JSONObject().put("key", m.key).put("value", m.value).put("category", m.category).put("vector", m.hasEmbedding)) }
                JSONObject().put("ok", true).put("count", arr.length()).put("memories", arr)
            }
            "schedule_task" -> {
                val res = PariesScheduler.scheduleTask(
                    this,
                    args.optString("title", "وظیفه پریس"),
                    args.optString("action_type", "reminder"),
                    args.optString("payload", ""),
                    args.optDouble("delay_minutes", 10.0),
                    args.optInt("repeat_minutes", 0)
                )
                JSONObject().put("ok", res.first).put("message", res.second)
            }
            "list_scheduled_tasks" -> {
                val arr = org.json.JSONArray()
                PariesScheduler.listTasks(this).forEach { t ->
                    arr.put(JSONObject().put("id", t.id).put("title", t.title).put("type", t.actionType).put("trigger_ms", t.triggerAtMs).put("repeat_min", t.repeatMinutes))
                }
                JSONObject().put("ok", true).put("count", arr.length()).put("tasks", arr)
            }
            "cancel_scheduled_task" -> {
                val ok = PariesScheduler.cancelTask(this, args.optString("id"))
                JSONObject().put("ok", ok)
            }
            "generate_music" -> {
                val p = args.optString("prompt")
                GeminiStudioClient.generateMusic(this, vault, p) { r ->
                    mainHandler.post {
                        PariesRuntimeState.pushTranscript("model", if (r.ok) r.text else "⚠️ ${r.text}")
                        r.audioPath?.let { GeminiStudioClient.playAudioFile(it) }
                    }
                }
                JSONObject().put("ok", true).put("status", "composing_with_lyria")
            }
            "generate_speech_tts" -> {
                val t = args.optString("text")
                val v = args.optString("voice", vault.voice)
                GeminiStudioClient.generateSpeechTts(this, vault, t, v) { r ->
                    mainHandler.post {
                        PariesRuntimeState.pushTranscript("model", if (r.ok) r.text else "⚠️ ${r.text}")
                        r.audioPath?.let { GeminiStudioClient.playAudioFile(it) }
                    }
                }
                JSONObject().put("ok", true).put("status", "synthesizing_tts")
            }
            "web_search_grounded" -> {
                val q = args.optString("query")
                val r = GeminiStudioClient.searchWebGroundedSync(vault, q)
                mainHandler.post { PariesRuntimeState.pushTranscript("model", "🔎 [${r.model}]\n${r.text.take(900)}") }
                JSONObject().put("ok", r.ok).put("model", r.model).put("answer", r.text.take(2000))
            }
            "run_code_sandbox" -> {
                val task = args.optString("task")
                GeminiStudioClient.runCodeSandbox(vault, task) { r ->
                    mainHandler.post { PariesRuntimeState.pushTranscript("model", "🐍 [${r.model}]\n${r.text}") }
                }
                JSONObject().put("ok", true).put("status", "running_code_in_gemini_sandbox")
            }
            "deep_research" -> {
                val topic = args.optString("topic")
                GeminiStudioClient.deepResearch(vault, topic) { r ->
                    mainHandler.post { PariesRuntimeState.pushTranscript("model", "🧠 [${r.model}]\n${r.text}") }
                }
                JSONObject().put("ok", true).put("status", "researching")
            }
            "social_strategy" -> {
                val s = SocialMediaEngine.getStrategyCard(args.optString("platform", "instagram"))
                JSONObject()
                    .put("ok", true)
                    .put("platform", s.name)
                    .put("aspect", s.aspect)
                    .put("duration", s.bestDuration)
                    .put("algorithm_signals", s.algorithmSignals)
                    .put("best_times_tehran", s.bestTimesTehran)
            }
            "post_telegram_channel" -> {
                val r = SocialMediaEngine.postToTelegramChannelSync(vault.telegramBotToken, vault.telegramChatId, args.optString("text"))
                JSONObject().put("ok", r.first).put("message", r.second)
            }
            "github_push_file" -> {
                val r = CloudDevBridge.pushFileSync(vault.githubToken, vault.githubOwner, vault.githubRepo, args.optString("path"), args.optString("content"), args.optString("message", "feat: update via Paries"))
                JSONObject().put("ok", r.ok).put("message", r.text)
            }
            "github_create_release" -> {
                val r = CloudDevBridge.createReleaseSync(vault.githubToken, vault.githubOwner, vault.githubRepo, args.optString("tag"), args.optString("title"), args.optString("notes"))
                JSONObject().put("ok", r.ok).put("message", r.text)
            }
            "github_trigger_build" -> {
                val r = CloudDevBridge.triggerWorkflowSync(vault.githubToken, vault.githubOwner, vault.githubRepo, args.optString("workflow", "ci-release.yml"), args.optString("ref", "main"))
                JSONObject().put("ok", r.ok).put("message", r.text)
            }
            "cloudflare_list_workers" -> {
                val r = CloudDevBridge.listWorkersSync(vault.cloudflareToken, vault.cloudflareAccountId)
                JSONObject().put("ok", r.ok).put("workers", r.data).put("message", r.text)
            }
            "cloudflare_deploy_worker" -> {
                val r = CloudDevBridge.deployWorkerSync(vault.cloudflareToken, vault.cloudflareAccountId, args.optString("name"), args.optString("js_code"))
                JSONObject().put("ok", r.ok).put("message", r.text)
            }
            else -> JSONObject().put("ok", false).put("error", "Unknown tool: $name")
        }
    }

    private fun shutdownAll() {
        mainHandler.removeCallbacks(tickRunnable)
        cameraStreamer.stop()
        PariesRuntimeState.cameraActive.value = false
        stopScreenStream()
        stopScreenRecording()
        projectionCallback?.let { cb -> try { projection?.unregisterCallback(cb) } catch (_: Throwable) {} }
        try { projection?.stop() } catch (_: Throwable) {}
        projection = null
        PariesRuntimeState.projectionReady.value = false
        live.disconnect()
        openAiLive.disconnect()
        audio.stop()
        removeFloatingOrb()
        PariesRuntimeState.serviceRunning.value = false
    }

    override fun onDestroy() {
        shutdownAll()
        super.onDestroy()
    }
}
