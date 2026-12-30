package com.paries.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

private data class GuideDialog(val title: String, val steps: List<String>, val buttonText: String, val onConfirm: () -> Unit)

class MainActivity : ComponentActivity() {

    private lateinit var vault: VaultStore

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (vault.floatingOrbEnabled || vault.keepAliveBackground) FloatingOverlayService.start(this)
    }

    private val camPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) {
            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_TOGGLE_CAMERA))
        } else {
            Toast.makeText(this, "مجوز دوربین رد شد — از تنظیمات گوشی دسترسی دوربین را روشن کنید.", Toast.LENGTH_LONG).show()
        }
    }

    private val mediaProjLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val i = Intent(this, FloatingOverlayService::class.java).apply {
                action = FloatingOverlayService.ACTION_SET_PROJECTION
                putExtra(FloatingOverlayService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(FloatingOverlayService.EXTRA_DATA, res.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        }
    }

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vault = VaultStore(this)
        requestBasePermissions()
        if (vault.keepAliveBackground || vault.floatingOrbEnabled) {
            FloatingOverlayService.start(this)
        }

        setContent {
            PariesHarmonyTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    PariesScreen(
                        vault = vault,
                        onToggleCall = {
                            FloatingOverlayService.start(this)
                            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_TOGGLE_CALL))
                        },
                        onReconnect = {
                            FloatingOverlayService.start(this)
                            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_RECONNECT))
                        },
                        onSendText = { txt ->
                            FloatingOverlayService.start(this)
                            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_SEND_TEXT).putExtra(FloatingOverlayService.EXTRA_TEXT, txt))
                        },
                        onToggleCamera = {
                            val ok = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                            if (ok) {
                                FloatingOverlayService.start(this)
                                startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_TOGGLE_CAMERA))
                            } else {
                                camPermLauncher.launch(Manifest.permission.CAMERA)
                            }
                        },
                        onFlipCamera = {
                            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_FLIP_CAMERA))
                        },
                        onShowOrb = {
                            FloatingOverlayService.start(this)
                            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_SHOW_ORB))
                        },
                        onRequestOverlay = {
                            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                        },
                        onRequestAccessibility = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onRequestProjection = {
                            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                            mediaProjLauncher.launch(mpm.createScreenCaptureIntent())
                        },
                        onRequestBattery = {
                            try {
                                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                            } catch (_: Throwable) {
                                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        },
                        onRefreshOverlay = {
                            startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_REFRESH_UI))
                        },
                        onStopService = { FloatingOverlayService.stop(this) },
                        onStartService = { FloatingOverlayService.start(this) }
                    )
                }
            }
        }
    }

    private fun requestBasePermissions() {
        val list = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.READ_MEDIA_VIDEO)
            list.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        permLauncher.launch(list.toTypedArray())
    }
}

@Composable
private fun PariesHarmonyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF00E5FF),
            onPrimary = Color(0xFF041019),
            secondary = Color(0xFF22E58B),
            background = Color(0xFF073168),
            surface = Color(0xFF0B4282),
            onSurface = Color.White,
        ),
        content = content
    )
}

@Composable
private fun PariesScreen(
    vault: VaultStore,
    onToggleCall: () -> Unit,
    onReconnect: () -> Unit,
    onSendText: (String) -> Unit,
    onToggleCamera: () -> Unit,
    onFlipCamera: () -> Unit,
    onShowOrb: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onRequestProjection: () -> Unit,
    onRequestBattery: () -> Unit,
    onRefreshOverlay: () -> Unit,
    onStopService: () -> Unit,
    onStartService: () -> Unit,
) {
    val ctx = LocalContext.current
    val connState by PariesRuntimeState.connState.collectAsState()
    val statusLabel by PariesRuntimeState.statusLabel.collectAsState()
    val recording by PariesRuntimeState.recording.collectAsState()
    val transcript by PariesRuntimeState.transcript.collectAsState()
    val activeVoice by PariesRuntimeState.voice.collectAsState()
    val lastError by PariesRuntimeState.lastError.collectAsState()
    val diagLog by PariesRuntimeState.diagLog.collectAsState()
    val orbVisible by PariesRuntimeState.orbVisible.collectAsState()
    val projReady by PariesRuntimeState.projectionReady.collectAsState()
    val camActive by PariesRuntimeState.cameraActive.collectAsState()
    val camPreview by PariesRuntimeState.cameraPreview.collectAsState()
    val genImage by PariesRuntimeState.lastGeneratedImage.collectAsState()
    val svcRunning by PariesRuntimeState.serviceRunning.collectAsState()
    val micLevel by PariesRuntimeState.micLevel.collectAsState()
    val micSourceActive by PariesRuntimeState.micSourceActive.collectAsState()
    val micSentCount by PariesRuntimeState.micSentCount.collectAsState()
    val micEchoBlockedCount by PariesRuntimeState.micEchoBlockedCount.collectAsState()

    var tab by remember { mutableStateOf("home") }
    var cmd by remember { mutableStateOf("") }
    var attachName by remember { mutableStateOf<String?>(null) }
    var attachMime by remember { mutableStateOf<String?>(null) }
    var attachBytes by remember { mutableStateOf<ByteArray?>(null) }
    var aiBusy by remember { mutableStateOf(false) }

    var keyDraft by remember { mutableStateOf(vault.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    var keySavedMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var keyTestMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var testingKey by remember { mutableStateOf(false) }

    var oaiDraft by remember { mutableStateOf(vault.openAiKey) }
    var showOaiKey by remember { mutableStateOf(false) }
    var oaiSavedMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var oaiTestMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var testingOai by remember { mutableStateOf(false) }
    var claudeDraft by remember { mutableStateOf(vault.claudeApiKey) }
    var claudeModel by remember { mutableStateOf(vault.claudeModel) }
    var showClaudeKey by remember { mutableStateOf(false) }
    var claudeSavedMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var claudeTestMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var testingClaude by remember { mutableStateOf(false) }
    var geminiModel by remember { mutableStateOf(vault.geminiModel) }
    var voiceModel by remember { mutableStateOf(vault.voiceModel) }
    var thinkingLevel by remember { mutableStateOf(vault.thinkingLevel) }
    val convStore = remember { ConversationStore(ctx) }
    var homeThreads by remember { mutableStateOf(convStore.loadAll().filter { it.scope == "home" }) }
    var activeHomeId by remember { mutableStateOf(homeThreads.firstOrNull()?.id ?: "home_default") }
    val voiceRecorder = remember { VoiceNoteRecorder() }
    var recordingVoiceNote by remember { mutableStateOf(false) }
    var loudspeakerOn by remember { mutableStateOf(vault.loudspeakerOn) }
    var volumeGain by remember { mutableStateOf(vault.volumeGain) }
    var licenseState by remember { mutableStateOf(LicenseState(locked = false, reason = if (BuildConfig.IS_OWNER) "owner" else "checking")) }
    var showBuyDialog by remember { mutableStateOf(false) }
    var aiProvider by remember { mutableStateOf(vault.aiProvider) }
    var voiceEngine by remember { mutableStateOf(vault.voiceEngine) }
    var useRelay by remember { mutableStateOf(vault.useRelay) }
    var relayUrl by remember { mutableStateOf(vault.relayUrl) }
    var relayToken by remember { mutableStateOf(vault.relayToken) }
    var relayMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var testingRelay by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!BuildConfig.IS_OWNER) {
            LicenseManager.checkAsync(ctx, vault) { st -> licenseState = st }
        }
    }

    val filePicker = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
                val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (raw != null) {
                    if (raw.size > 16 * 1024 * 1024) {
                        Toast.makeText(ctx, "حجم فایل زیاد است (حداکثر 16MB).", Toast.LENGTH_LONG).show()
                    } else {
                        attachBytes = raw; attachMime = mime; attachName = name
                        Toast.makeText(ctx, "فایل پیوست شد: $name", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (t: Throwable) {
                Toast.makeText(ctx, "خطای خواندن فایل: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
    var orbOn by remember { mutableStateOf(vault.floatingOrbEnabled) }
    var keepBg by remember { mutableStateOf(vault.keepAliveBackground) }
    var explainOn by remember { mutableStateOf(vault.explainMode) }
    var opacity by remember { mutableStateOf(vault.orbOpacity) }
    var guide by remember { mutableStateOf<GuideDialog?>(null) }

    val overlayOk = Settings.canDrawOverlays(ctx)
    val a11yOk = PariesAccessibilityService.instance != null
    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    val batteryOk = pm.isIgnoringBatteryOptimizations(ctx.packageName)

    val dotColor = when (connState) {
        "connected" -> Color(0xFF22E58B)
        "connecting" -> Color(0xFFFBBF24)
        "error" -> Color(0xFFFF4D7E)
        else -> Color(0xFF94A3B8)
    }

    guide?.let { g ->
        AlertDialog(
            onDismissRequest = { guide = null },
            containerColor = Color(0xFF0A346B),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFE0F2FE),
            title = { Text(g.title, fontWeight = FontWeight.Bold, fontSize = 15.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    g.steps.forEachIndexed { idx, s ->
                        Text("${idx + 1}. $s", fontSize = 13.sp, lineHeight = 20.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { guide = null; g.onConfirm() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019))
                ) { Text(g.buttonText, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { guide = null }) { Text("انصراف", color = Color(0xFFD8EEFF)) }
            }
        )
    }

    // ---------- 14-Hour Trial Lock Screen (USER Edition ONLY — Owner is NEVER locked!) ----------
    if (!BuildConfig.IS_OWNER && licenseState.locked) {
        var buyerName by remember { mutableStateOf("") }
        var buyerContact by remember { mutableStateOf("") }
        var buyerMsg by remember { mutableStateOf("سلام، لطفاً لایسنس دستگاه من را فعال کنید.") }
        var sendStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        var sending by remember { mutableStateOf(false) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF0A1935), Color(0xFF040A16))))
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xEE0B274D))
                    .border(1.4.dp, Color(0xAAFF4D7E), RoundedCornerShape(24.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("🔒 پایان دوره استفاده آزمایشی ۱۴ ساعته", color = Color(0xFFFFB4C4), fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                Text(
                    when (licenseState.reason) {
                        "revoked" -> "دسترسی این دستگاه توسط مالک لغو شده است."
                        "policy_cutoff" -> "نسخه آزمایشی دستگاه‌های قبلی پایان یافته است."
                        else -> "مهلت ۱۴ ساعته نسخه کاربری برای این دستگاه به پایان رسیده است."
                    },
                    color = Color(0xFFE0F2FE), fontSize = 12.sp, lineHeight = 18.sp
                )
                Text("شناسه دستگاه: ${licenseState.deviceId}", color = Color(0xFF93E5FF), fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                OutlinedTextField(value = buyerName, onValueChange = { buyerName = it }, singleLine = true, placeholder = { Text("نام شما", fontSize = 11.sp) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = buyerContact, onValueChange = { buyerContact = it }, singleLine = true, placeholder = { Text("آیدی تلگرام یا شماره تماس", fontSize = 11.sp) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = buyerMsg, onValueChange = { buyerMsg = it }, minLines = 2, maxLines = 4, placeholder = { Text("پیام برای مالک...", fontSize = 11.sp) }, modifier = Modifier.fillMaxWidth())
                Button(
                    enabled = !sending && buyerMsg.trim().length >= 3,
                    onClick = {
                        sending = true; sendStatus = null
                        LicenseManager.sendSupportMessage(ctx, vault, buyerName, buyerContact, buyerMsg) { ok, msg ->
                            sending = false; sendStatus = ok to msg
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (sending) "در حال ارسال..." else "📨 ارسال پیام به مالک برای خرید / تمدید", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                GlassChip("🔄 بررسی مجدد وضعیت لایسنس", Modifier.fillMaxWidth()) {
                    LicenseManager.checkAsync(ctx, vault) { st -> licenseState = st }
                }
                sendStatus?.let { (ok, m) -> StatusPill(ok, m) }
            }
        }
        return
    }

    if (showBuyDialog && !BuildConfig.IS_OWNER) {
        var bName by remember { mutableStateOf("") }
        var bContact by remember { mutableStateOf("") }
        var bMsg by remember { mutableStateOf("درخواست خرید/تمدید اشتراک Paries") }
        var bStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        AlertDialog(
            onDismissRequest = { showBuyDialog = false },
            containerColor = Color(0xFF0A346B),
            title = { Text("📨 پیام مستقیم به مالک (خرید / تمدید)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("باقی‌مانده: ${LicenseManager.formatRemaining(licenseState.remainingMs)}", color = Color(0xFFFFD166), fontSize = 11.sp)
                    OutlinedTextField(value = bName, onValueChange = { bName = it }, singleLine = true, placeholder = { Text("نام شما", fontSize = 11.sp) }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = bContact, onValueChange = { bContact = it }, singleLine = true, placeholder = { Text("تلگرام / شماره تماس", fontSize = 11.sp) }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = bMsg, onValueChange = { bMsg = it }, minLines = 2, modifier = Modifier.fillMaxWidth())
                    bStatus?.let { (ok, m) -> StatusPill(ok, m) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    LicenseManager.sendSupportMessage(ctx, vault, bName, bContact, bMsg) { ok, m -> bStatus = ok to m }
                }) { Text("ارسال پیام") }
            },
            dismissButton = { TextButton(onClick = { showBuyDialog = false }) { Text("بستن", color = Color(0xFFD8EEFF)) } }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0A3E82), Color(0xFF06254E))))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Dynamic Island Top Pill (Single-line safe RTL!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0x550D589B))
                    .border(1.dp, Color(0x88A5F3FC), RoundedCornerShape(20.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(R.drawable.paries_portrait),
                    contentDescription = "Paries",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(30.dp).clip(CircleShape).border(1.5.dp, Color(0xFF00E5FF), CircleShape)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (BuildConfig.IS_OWNER) "پریس مالک · v${BuildConfig.VERSION_NAME}" else "پریس · v${BuildConfig.VERSION_NAME}",
                    color = if (BuildConfig.IS_OWNER) Color(0xFFFFD166) else Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.weight(1f)
                )
                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (recording) "● در حال ضبط" else statusLabel,
                    color = dotColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 155.dp).clickable { onToggleCall() }
                )
            }

            Spacer(Modifier.height(10.dp))

            if (tab == "home") {
                // Multi-Conversation Thread Strip (v5.2.0) — voice & text stay scoped to active conversation!
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassChip("➕ جدید", Modifier.width(68.dp), active = true) {
                        val t = convStore.create("home")
                        homeThreads = convStore.loadAll().filter { it.scope == "home" }
                        activeHomeId = t.id
                        PariesRuntimeState.activeThreadId.value = t.id
                        PariesRuntimeState.transcript.value = emptyList()
                    }
                    homeThreads.forEach { t ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (t.id == activeHomeId) Color(0xCC00A8FF) else Color(0x33FFFFFF))
                                .border(1.dp, if (t.id == activeHomeId) Color(0xFF00E5FF) else Color(0x55A5F3FC), RoundedCornerShape(12.dp))
                                .clickable {
                                    activeHomeId = t.id
                                    PariesRuntimeState.activeThreadId.value = t.id
                                    PariesRuntimeState.transcript.value = t.messages.map { it.role to it.text }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(t.title.take(16), color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            if (homeThreads.size > 1) {
                                Spacer(Modifier.width(4.dp))
                                Text("×", color = Color(0xFFFFB4C4), fontSize = 12.sp, modifier = Modifier.clickable {
                                    convStore.delete(t.id)
                                    homeThreads = convStore.loadAll().filter { it.scope == "home" }
                                    val fb = homeThreads.first()
                                    activeHomeId = fb.id
                                    PariesRuntimeState.activeThreadId.value = fb.id
                                    PariesRuntimeState.transcript.value = fb.messages.map { it.role to it.text }
                                })
                            }
                        }
                    }
                }
                // Hero Portrait Voice Core
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xBD0C57A3))
                        .border(1.2.dp, Color(0xBB00E5FF), RoundedCornerShape(22.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(R.drawable.paries_portrait),
                        contentDescription = "Paries Orb",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(68.dp).clip(RoundedCornerShape(18.dp)).border(2.dp, Color(0xFF00E5FF), RoundedCornerShape(18.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("دستیار صوتی، دوربین و کنترل اندروید", color = Color(0xFFD8EEFF), fontSize = 11.5.sp, maxLines = 1)
                        Spacer(Modifier.height(6.dp))
                        val btnColor = when (connState) {
                            "connected" -> Color(0xFFE11D48)
                            "connecting" -> Color(0xFFF59E0B)
                            else -> Color(0xFF00E5FF)
                        }
                        val btnText = when (connState) {
                            "connected" -> "قطع تماس"
                            "connecting" -> "در حال اتصال... (لغو)"
                            else -> "شروع تماس صوتی"
                        }
                        Button(
                            onClick = onToggleCall,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = btnColor,
                                contentColor = if (connState == "connected") Color.White else Color(0xFF041019)
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(btnText, fontWeight = FontWeight.Bold, maxLines = 1, fontSize = 12.5.sp)
                        }
                    }
                }

                if (connState == "connected" || connState == "connecting") {
                    Spacer(Modifier.height(6.dp))
                    val barPct = (micLevel * 8f).coerceIn(0.03f, 1f)
                    val meterColor = when {
                        micLevel > 0.04f -> Color(0xFF22E58B)
                        micLevel > 0.008f -> Color(0xFF00E5FF)
                        else -> Color(0x55FFFFFF)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x44072855))
                            .border(1.dp, Color(0x5500E5FF), RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "🎙 $micSourceActive",
                            color = if (micLevel > 0.015f) Color(0xFF22E58B) else Color(0xFFD8EEFF),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0x33FFFFFF))
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(barPct)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(meterColor)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "ارسال:$micSentCount · اکو:$micEchoBlockedCount",
                            color = Color(0xFFBBDDF7),
                            fontSize = 9.5.sp,
                            maxLines = 1
                        )
                    }
                }

                if (!BuildConfig.IS_OWNER && licenseState.reason != "approved") {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x440D4A82))
                            .border(1.dp, Color(0x66FFD166), RoundedCornerShape(12.dp))
                            .clickable { showBuyDialog = true }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("⏳ آزمایشی: ${LicenseManager.formatRemaining(licenseState.remainingMs)}", color = Color(0xFFFFE599), fontSize = 10.5.sp, modifier = Modifier.weight(1f))
                        Text("خرید / پیام به مالک", color = Color(0xFF00E5FF), fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                    }
                }
                // Clear live error banner (never leave user guessing why it won't connect!)
                if (lastError.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x55BE123C))
                            .border(1.dp, Color(0xAAFF4D7E), RoundedCornerShape(14.dp))
                            .clickable { tab = "settings" }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("⚠️ $lastError", color = Color(0xFFFFE4E6), fontSize = 11.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(6.dp))
                        Text("بررسی", color = Color(0xFF00E5FF), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Guided Permission & Feature Bar with Live Status Dots
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    GlassChip(
                        if (overlayOk) "✅ شناور" else "⚠️ شناور",
                        Modifier.weight(1f),
                        active = orbVisible
                    ) {
                        if (!overlayOk) {
                            guide = GuideDialog(
                                title = "راهنمای فعال‌سازی دکمه شناور روی برنامه‌ها",
                                steps = listOf(
                                    "با زدن دکمه زیر، به صفحه «نمایش روی سایر برنامه‌ها» می‌روید.",
                                    "در لیست برنامه‌ها گزینه «Paries · پریس» را پیدا کنید.",
                                    "سوییچ «Allow display over other apps / اجازه نمایش» را روشن کنید.",
                                    "سپس به پریس برگردید؛ دکمه شناور به‌صورت خودکار روی صفحه ظاهر می‌شود (برای بستنش آن را به پایین روی علامت ✕ بکشید)."
                                ),
                                buttonText = "رفتن به تنظیمات",
                                onConfirm = onRequestOverlay
                            )
                        } else {
                            onShowOrb()
                        }
                    }
                    GlassChip(
                        if (a11yOk) "✅ لمس" else "⚠️ لمس",
                        Modifier.weight(1f)
                    ) {
                        guide = GuideDialog(
                            title = "راهنمای فعال‌سازی کنترل لمس (Accessibility)",
                            steps = listOf(
                                "در صفحه تنظیمات بعدی، وارد بخش «سرویس‌های نصب‌شده / Downloaded apps» شوید.",
                                "گزینه «Paries Accessibility» را انتخاب کنید.",
                                "سوییچ آن را روشن کرده و روی Allow / تأیید بزنید.",
                                "در اندروید ۱۳+ اگر گزینه خاکستری بود: App Info ← منوی سه‌نقطه بالا ← Allow restricted settings را بزنید."
                            ),
                            buttonText = "باز کردن دسترسی",
                            onConfirm = onRequestAccessibility
                        )
                    }
                    GlassChip(
                        if (projReady) "✅ دید صفحه" else "👁 دید صفحه",
                        Modifier.weight(1f),
                        active = projReady
                    ) {
                        guide = GuideDialog(
                            title = "راهنمای دید زنده صفحه و ضبط ویدیو",
                            steps = listOf(
                                "با زدن «ادامه»، پیام سیستم اندروید نمایش داده می‌شود.",
                                "گزینه «کل صفحه / Entire screen» را انتخاب کنید و روی Start now بزنید.",
                                "پس از تأیید، پریس به‌صورت زنده صفحه گوشی و برنامه‌های پس‌زمینه را می‌بیند (~0.7fps) و دکمه‌های «فیلم»، «PiP» و «عکس+AI» هم فعال می‌شوند."
                            ),
                            buttonText = "ادامه و فعال‌سازی",
                            onConfirm = onRequestProjection
                        )
                    }
                    GlassChip(
                        if (camActive) "📷 روشن" else "📷 دوربین",
                        Modifier.weight(1f),
                        active = camActive
                    ) { onToggleCamera() }
                }

                // Live Camera Vision Preview Card (when active)
                if (camActive) {
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(142.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF04101E))
                            .border(1.4.dp, Color(0xFF22E58B), RoundedCornerShape(16.dp))
                    ) {
                        camPreview?.let { bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "Live Camera",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("در حال راه‌اندازی دوربین...", color = Color(0xFFD8EEFF), fontSize = 12.sp)
                        }
                        Row(
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x9904101E)).padding(6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("● دوربین زنده برای چت هوش مصنوعی", color = Color(0xFF22E58B), fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            GlassChip("🔄 چرخش", onClick = onFlipCamera)
                            GlassChip("خاموش", onClick = onToggleCamera)
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Live Transcript Feed
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0x4403162D))
                        .border(1.dp, Color(0x55A5F3FC), RoundedCornerShape(18.dp))
                        .padding(10.dp)
                ) {
                    if (transcript.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                "تماس را بزنید، دوربین را روشن کنید، یا فرمان بنویسید.\nبرای بستن دکمه شناور: آن را به پایین روی علامت ✕ بکشید.",
                                color = Color(0x99CBE7FF),
                                fontSize = 12.sp,
                                lineHeight = 19.sp
                            )
                        }
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(transcript) { (role, text) ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (role == "user") Color(0x4000E5FF) else Color(0x3322E58B))
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text(text, color = Color.White, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }

                // Latest Generated Image Card (if any)
                genImage?.let { bmp ->
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(130.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.2.dp, Color(0xFF00E5FF), RoundedCornerShape(14.dp))
                    ) {
                        Image(bitmap = bmp.asImageBitmap(), contentDescription = "Generated", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        Text(
                            "✕",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).clip(CircleShape).background(Color(0xAA000000)).clickable { PariesRuntimeState.lastGeneratedImage.value = null }.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))
                if (attachName != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0x4400E5FF)).padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("📎 $attachName (${(attachBytes?.size ?: 0) / 1024} KB)", color = Color.White, fontSize = 11.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("حذف ✕", color = Color(0xFFFFB4C4), fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.clickable { attachName = null; attachBytes = null; attachMime = null })
                    }
                    Spacer(Modifier.height(4.dp))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    GlassChip(if (recordingVoiceNote) "⏹ ارسال ویس" else "🎙 ویس مستقیم", Modifier.weight(1.1f), active = recordingVoiceNote) {
                        if (!recordingVoiceNote) {
                            val ok = voiceRecorder.start()
                            recordingVoiceNote = ok
                            if (!ok) Toast.makeText(ctx, "مجوز میکروفون برای ضبط مستقیم لازم است.", Toast.LENGTH_SHORT).show()
                        } else {
                            recordingVoiceNote = false
                            val wav = voiceRecorder.stopAndBuildWav()
                            if (wav != null) {
                                val p = cmd.trim().ifBlank { "این صدای ضبط‌شده را با لحن و احساسش مستقیماً درک کن و به فارسی دقیق پاسخ بده." }
                                cmd = ""; aiBusy = true
                                convStore.appendMessage(activeHomeId, "user", "🎙 ویس مستقیم (${wav.size / 1024} KB)")
                                PariesRuntimeState.pushTranscript("user", "🎙 ویس مستقیم (${wav.size / 1024} KB) — ارسال خام بدون STT")
                                MediaAiClient.analyzeOrChat(vault, p, wav, "audio/wav", "voice_note.wav", forceProvider = "gemini") { r ->
                                    aiBusy = false
                                    val txt = if (r.ok) "[${r.provider}]\n${r.text}" else "⚠️ ${r.text}"
                                    convStore.appendMessage(activeHomeId, "model", txt)
                                    PariesRuntimeState.pushTranscript("model", txt)
                                }
                            } else {
                                Toast.makeText(ctx, "صدای ضبط‌شده خیلی کوتاه بود.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    GlassChip("📎 فایل/عکس", Modifier.weight(1f)) {
                        filePicker.launch(arrayOf("image/*", "video/*", "audio/*", "application/pdf", "text/*"))
                    }
                    GlassChip("🎨 عکس", Modifier.weight(0.75f)) {
                        val p = cmd.trim().ifBlank { "یک تصویر مدرن و حرفه‌ای بساز" }
                        cmd = ""; aiBusy = true
                        PariesRuntimeState.pushTranscript("user", "🎨 تولید عکس: $p")
                        MediaAiClient.generateImage(ctx, vault, p) { r ->
                            aiBusy = false
                            if (r.imageBitmap != null) PariesRuntimeState.lastGeneratedImage.value = r.imageBitmap
                            PariesRuntimeState.pushTranscript("model", if (r.ok) "🎨 [${r.provider}] ${r.text}" else "⚠️ ${r.text}")
                        }
                    }
                    GlassChip("🎬 ویدیو", Modifier.weight(0.75f)) {
                        val p = cmd.trim().ifBlank { "یک ویدیوی کوتاه سینمایی بساز" }
                        cmd = ""; aiBusy = true
                        PariesRuntimeState.pushTranscript("user", "🎬 تولید ویدیو: $p")
                        MediaAiClient.generateVideo(vault, p) { r ->
                            aiBusy = false
                            PariesRuntimeState.pushTranscript("model", if (r.ok) "🎬 ${r.text}" else "⚠️ ${r.text}")
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = cmd,
                        onValueChange = { cmd = it },
                        placeholder = { Text("فرمان، سؤال کد یا پرامپت...", color = Color(0xAACCE6FF), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = !aiBusy,
                        onClick = {
                            val txt = cmd.trim()
                            if (attachBytes != null || aiProvider == "openai" || aiProvider == "claude") {
                                val b = attachBytes; val m = attachMime; val n = attachName
                                attachBytes = null; attachMime = null; attachName = null; cmd = ""
                                PariesRuntimeState.pushTranscript("user", if (n != null) "📎 $n\n$txt" else txt)
                                aiBusy = true
                                MediaAiClient.analyzeOrChat(vault, txt, b, m, n) { r ->
                                    aiBusy = false
                                    PariesRuntimeState.pushTranscript("model", if (r.ok) "[${r.provider}]\n${r.text}" else "⚠️ ${r.text}")
                                }
                            } else if (txt.isNotBlank()) {
                                cmd = ""
                                onSendText(txt)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                        shape = RoundedCornerShape(14.dp)
                    ) { Text(if (aiBusy) "..." else "ارسال", fontWeight = FontWeight.Bold) }
                }
            } else if (tab == "studio") {
                StudioTab(ctx = ctx, vault = vault, activeVoice = activeVoice, onToggleCall = onToggleCall, modifier = Modifier.weight(1f))
            } else if (tab == "hub") {
                HubTab(ctx = ctx, vault = vault, modifier = Modifier.weight(1f))
            } else {
                // Settings Tab: Keystore Vault + Live Test + 6 Voices + Guided Background/Battery + Diagnostics
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    GlassCard("🔑 کلید API (رمزنگاری Android Keystore)") {
                        Text(
                            "فرمت‌های پشتیبانی‌شده: AIza... (Google AI Studio) یا AQ.... (Gemini API جدید). پس از ذخیره، حتماً دکمه «تست اتصال» را بزنید.",
                            color = Color(0xFFC7E6FF),
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = keyDraft,
                            onValueChange = { keyDraft = it; keySavedMsg = null },
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                            singleLine = true,
                            placeholder = { Text("AIza... یا AQ....", color = Color(0x88CCE6FF)) },
                            trailingIcon = {
                                Text(
                                    if (showKey) "مخفی" else "نمایش",
                                    color = Color(0xFF00E5FF),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { showKey = !showKey }.padding(horizontal = 8.dp)
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    val clean = keyDraft.trim()
                                    if (clean.length < 12 || clean.any { it.isWhitespace() }) {
                                        keySavedMsg = false to "✗ فرمت کلید نامعتبر است (نباید فاصله یا خط جدید داشته باشد)"
                                    } else {
                                        vault.apiKey = clean
                                        keyDraft = clean
                                        keySavedMsg = true to "✓ کلید (${clean.length} کاراکتر، شروع با ${clean.take(4)}) با موفقیت ذخیره شد!"
                                        Toast.makeText(ctx, "کلید API امن ذخیره شد ✓", Toast.LENGTH_SHORT).show()
                                        testingKey = true
                                        keyTestMsg = null
                                        GeminiLiveClient.testApiKey(clean) { ok, msg ->
                                            testingKey = false
                                            keyTestMsg = ok to msg
                                            if (ok) PariesRuntimeState.lastError.value = ""
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22E58B), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text("✓ ذخیره امن کلید", fontWeight = FontWeight.Bold, fontSize = 12.sp) }

                            Button(
                                enabled = !testingKey,
                                onClick = {
                                    val k = keyDraft.trim().ifBlank { vault.apiKey.trim() }
                                    testingKey = true
                                    keyTestMsg = null
                                    GeminiLiveClient.testApiKey(k) { ok, msg ->
                                        testingKey = false
                                        keyTestMsg = ok to msg
                                        if (ok) PariesRuntimeState.lastError.value = ""
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text(if (testingKey) "در حال تست..." else "🔍 تست اتصال", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                        }

                        keySavedMsg?.let { (ok, msg) ->
                            Spacer(Modifier.height(6.dp))
                            StatusPill(ok, msg)
                        }
                        keyTestMsg?.let { (ok, msg) ->
                            Spacer(Modifier.height(6.dp))
                            StatusPill(ok, msg)
                        }
                        if (keySavedMsg == null && vault.apiKey.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            StatusPill(true, "کلید ذخیره‌شده فعال است: ${vault.apiKey.take(4)}••••${vault.apiKey.takeLast(4)} (${vault.apiKey.length} کاراکتر)")
                        }
                    }

                    GlassCard("🤖 کلید OpenAI / ChatGPT (اختیاری + انتخاب موتور)") {
                        Text("هم Gemini و هم ChatGPT را همزمان می‌توانید ذخیره کنید (ذخیره‌سازی رمزنگاری‌شده در Keystore).", color = Color(0xFFC7E6FF), fontSize = 11.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("auto" to "خودکار", "gemini" to "Gemini", "claude" to "Claude", "openai" to "ChatGPT").forEach { (id, lbl) ->
                                GlassChip(lbl, Modifier.weight(1f), active = aiProvider == id) {
                                    aiProvider = id; vault.aiProvider = id
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = oaiDraft,
                            onValueChange = { oaiDraft = it; oaiSavedMsg = null },
                            visualTransformation = if (showOaiKey) VisualTransformation.None else PasswordVisualTransformation(),
                            singleLine = true,
                            placeholder = { Text("sk-...", color = Color(0x88CCE6FF)) },
                            trailingIcon = {
                                Text(
                                    if (showOaiKey) "مخفی" else "نمایش",
                                    color = Color(0xFF00E5FF),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { showOaiKey = !showOaiKey }.padding(horizontal = 8.dp)
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    val clean = oaiDraft.trim()
                                    if (clean.length < 15 || clean.any { it.isWhitespace() }) {
                                        oaiSavedMsg = false to "✗ کلید OpenAI نامعتبر است."
                                    } else {
                                        vault.openAiKey = clean; oaiDraft = clean
                                        oaiSavedMsg = true to "✓ کلید ChatGPT ذخیره شد!"
                                        testingOai = true; oaiTestMsg = null
                                        MediaAiClient.testOpenAiKey(clean) { ok, msg -> testingOai = false; oaiTestMsg = ok to msg }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22E58B), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text("✓ ذخیره ChatGPT", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                            Button(
                                enabled = !testingOai,
                                onClick = {
                                    testingOai = true; oaiTestMsg = null
                                    MediaAiClient.testOpenAiKey(oaiDraft.trim().ifBlank { vault.openAiKey }) { ok, msg -> testingOai = false; oaiTestMsg = ok to msg }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text(if (testingOai) "تست..." else "🔍 تست OpenAI", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                        }
                        oaiSavedMsg?.let { (ok, msg) -> Spacer(Modifier.height(6.dp)); StatusPill(ok, msg) }
                        oaiTestMsg?.let { (ok, msg) -> Spacer(Modifier.height(6.dp)); StatusPill(ok, msg) }
                    }

                    GlassCard("🧠 کلید Claude / Anthropic API (قابل استفاده در همه بخش‌ها)") {
                        Text("فرمت: sk-ant-... — فعال در چت چندوجهی، استودیو کد، مهارت‌ها (Skills) و ابزارهای صوتی ask_claude.", color = Color(0xFFC7E6FF), fontSize = 11.sp, lineHeight = 16.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("claude-sonnet-4-5" to "Sonnet 4.5", "claude-opus-4-5" to "Opus 4.5", "claude-haiku-4-5" to "Haiku 4.5").forEach { (id, lbl) ->
                                GlassChip(lbl, Modifier.weight(1f), active = claudeModel == id) {
                                    claudeModel = id; vault.claudeModel = id
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = claudeDraft,
                                onValueChange = { claudeDraft = it; claudeSavedMsg = null },
                                visualTransformation = if (showClaudeKey) VisualTransformation.None else PasswordVisualTransformation(),
                                singleLine = true,
                                placeholder = { Text("sk-ant-...", color = Color(0x88CCE6FF)) },
                                trailingIcon = {
                                    Text(
                                        if (showClaudeKey) "مخفی" else "نمایش",
                                        color = Color(0xFF00E5FF),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.clickable { showClaudeKey = !showClaudeKey }.padding(horizontal = 8.dp)
                                    )
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    val clean = claudeDraft.trim()
                                    if (clean.length < 15 || clean.any { it.isWhitespace() }) {
                                        claudeSavedMsg = false to "✗ فرمت کلید Claude نامعتبر است (با sk-ant- شروع می‌شود)."
                                    } else {
                                        vault.claudeApiKey = clean; claudeDraft = clean
                                        claudeSavedMsg = true to "✓ کلید Claude امن در Keystore ذخیره شد!"
                                        testingClaude = true; claudeTestMsg = null
                                        MediaAiClient.testClaudeKey(vault, clean, claudeModel) { ok, msg -> testingClaude = false; claudeTestMsg = ok to msg }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22E58B), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text("✓ ذخیره Claude", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                            Button(
                                enabled = !testingClaude,
                                onClick = {
                                    testingClaude = true; claudeTestMsg = null
                                    MediaAiClient.testClaudeKey(vault, claudeDraft.trim().ifBlank { vault.claudeApiKey }, claudeModel) { ok, msg -> testingClaude = false; claudeTestMsg = ok to msg }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text(if (testingClaude) "تست..." else "🔍 تست Claude", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                        }
                        claudeSavedMsg?.let { (ok, msg) -> Spacer(Modifier.height(6.dp)); StatusPill(ok, msg) }
                        claudeTestMsg?.let { (ok, msg) -> Spacer(Modifier.height(6.dp)); StatusPill(ok, msg) }
                    }

                    GlassCard("🌌 مدل‌های جدید Gemini 4 (Helium / Neon / Carbon / Hydrogen) + مدل صوتی Pro") {
                        Text("مدل چت، درک مستقیم صدا/تصویر و کدنویسی:", color = Color(0xFFC7E6FF), fontSize = 11.sp)
                        Spacer(Modifier.height(4.dp))
                        val gModels = listOf(
                            "gemini-4-helium" to "Helium",
                            "gemini-4-neon" to "Neon",
                            "gemini-4-carbon" to "Carbon",
                            "gemini-4-hydrogen" to "Hydrogen",
                            "gemini-3.8-flash" to "3.8 Flash",
                            "gemini-3.1-pro-preview" to "3.1 Pro"
                        )
                        gModels.chunked(3).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                row.forEach { (id, lbl) ->
                                    GlassChip(lbl, Modifier.weight(1f), active = geminiModel == id) {
                                        geminiModel = id; vault.geminiModel = id
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("مدل تماس صوتی زنده (Live Voice):", color = Color(0xFFC7E6FF), fontSize = 11.sp)
                        Spacer(Modifier.height(4.dp))
                        val vModels = listOf(
                            "gemini-4-live" to "G4 Live (سریع)",
                            "gemini-3.8-live-extended-thinking" to "3.8 Pro Think",
                            "gemini-3.8-live" to "3.8 Live",
                            "gemini-2.5-flash-native-audio-preview-12-2025" to "2.5 Native Audio"
                        )
                        vModels.chunked(2).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                row.forEach { (id, lbl) ->
                                    GlassChip(lbl, Modifier.weight(1f), active = voiceModel == id) {
                                        voiceModel = id; vault.voiceModel = id
                                        if (connState == "connected" || connState == "connecting") onReconnect()
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("عمق تفکر صوتی (Thinking Level):", color = Color(0xFFC7E6FF), fontSize = 11.sp)
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("minimal" to "حداقل", "low" to "کم", "medium" to "متوسط", "high" to "عمیق Pro").forEach { (id, lbl) ->
                                GlassChip(lbl, Modifier.weight(1f), active = thinkingLevel == id) {
                                    thinkingLevel = id; vault.thinkingLevel = id
                                }
                            }
                        }
                    }

                    GlassCard("🌐 موتور تماس صوتی (دوکاناله واقعی)") {
                        Text("انتخاب کنید دکمه «شروع تماس» از کدام کانال صوتی استفاده کند (در حالت دوکاناله اگر یکی قطع یا تحریم باشد خودکار روی دیگری سوئیچ می‌شود).", color = Color(0xFFC7E6FF), fontSize = 11.sp, lineHeight = 16.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("dual" to "دوکاناله", "gemini" to "فقط Gemini", "openai" to "فقط OpenAI").forEach { (id, lbl) ->
                                GlassChip(lbl, Modifier.weight(1f), active = voiceEngine == id) {
                                    voiceEngine = id; vault.voiceEngine = id
                                }
                            }
                        }
                    }

                    GlassCard("☁️ اتصال غیرمستقیم Cloudflare Relay (بدون فیلترشکن)") {
                        Text("آدرس Worker کلودفلر خود (مثل https://paries-relay.xxx.workers.dev) و RELAY_TOKEN را وارد کنید تا بدون VPN و با چرخش خودکار کلیدهای Gemini/OpenAI متصل شوید.", color = Color(0xFFC7E6FF), fontSize = 11.sp, lineHeight = 16.sp)
                        SwitchRow("استفاده از Cloudflare Relay (دور زدن تحریم)", useRelay) {
                            useRelay = it; vault.useRelay = it
                        }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = relayUrl,
                                onValueChange = { relayUrl = it; relayMsg = null },
                                singleLine = true,
                                placeholder = { Text("https://paries-relay.YOUR.workers.dev", color = Color(0x88CCE6FF)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = relayToken,
                                onValueChange = { relayToken = it; relayMsg = null },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                placeholder = { Text("RELAY_TOKEN", color = Color(0x88CCE6FF)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    vault.relayUrl = relayUrl.trim()
                                    vault.relayToken = relayToken.trim()
                                    vault.useRelay = useRelay
                                    relayMsg = true to "✓ تنظیمات Relay ذخیره شد!"
                                    testingRelay = true
                                    MediaAiClient.testRelay(relayUrl, relayToken) { ok, msg -> testingRelay = false; relayMsg = ok to msg }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22E58B), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text("✓ ذخیره و تست", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                            Button(
                                enabled = !testingRelay,
                                onClick = {
                                    testingRelay = true; relayMsg = null
                                    MediaAiClient.testRelay(relayUrl, relayToken) { ok, msg -> testingRelay = false; relayMsg = ok to msg }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text(if (testingRelay) "تست..." else "🔍 تست Relay", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                        }
                        relayMsg?.let { (ok, msg) -> Spacer(Modifier.height(6.dp)); StatusPill(ok, msg) }
                    }

                    GlassCard("🔊 بلندی صدا، میکروفون و حذف اکو (Zero-Deafness DSP v5.2.1)") {
                        var strictAec by remember { mutableStateOf(vault.strictEchoCancel) }
                        var micMode by remember { mutableStateOf(vault.micSourceMode) }
                        SwitchRow("پخش از اسپیکر اصلی (Loudspeaker — رفع مشکل صدای ضعیف!)", loudspeakerOn) {
                            loudspeakerOn = it
                            vault.loudspeakerOn = it
                            onRefreshOverlay()
                        }
                        Text("تقویت هوشمند حجم صدا: ${(volumeGain * 100).toInt()}%", color = Color(0xFFD8EEFF), fontSize = 11.5.sp)
                        Slider(
                            value = volumeGain,
                            onValueChange = { volumeGain = it; vault.volumeGain = it; onRefreshOverlay() },
                            valueRange = 1.0f..2.2f
                        )
                        Text("منبع میکروفون (اگر گوشی در تماس صدا را نمی‌گیرد روی «MIC خام» یا «هوشمند» بگذارید):", color = Color(0xFFD8EEFF), fontSize = 11.sp)
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                            GlassChip("هوشمند Auto", Modifier.weight(1f), active = micMode == "auto") {
                                micMode = "auto"; vault.micSourceMode = "auto"; onReconnect()
                            }
                            GlassChip("AEC ارتباطی", Modifier.weight(1f), active = micMode == "voice_comm") {
                                micMode = "voice_comm"; vault.micSourceMode = "voice_comm"; onReconnect()
                            }
                            GlassChip("MIC خام", Modifier.weight(1f), active = micMode == "mic_raw") {
                                micMode = "mic_raw"; vault.micSourceMode = "mic_raw"; onReconnect()
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        SwitchRow("قفل سخت‌گیرانه ضد بازگشت صدا (محیط پرسروصدا / کنار اسپیکر)", strictAec) {
                            strictAec = it
                            vault.strictEchoCancel = it
                            onRefreshOverlay()
                            onReconnect()
                        }
                        Text("اصلاح v5.2.1: حذف قفل ۲برابری اکو، ارسال پیوسته PCM به VAD جمینای، حذف فیلتر معیوب ZCR (برای حروف س/ش/ص)، فالبک خودکار به MIC در اندروید ۸ (SM-A720F) و نمایش زنده میتر میکروفون در صفحه اصلی.", color = Color(0xFFBBDDF7), fontSize = 10.5.sp, lineHeight = 15.sp)
                    }

                    GlassCard("🐙 توکن‌های توسعه‌دهنده (GitHub & Cloudflare — Keystore)") {
                        var ghTok by remember { mutableStateOf(vault.githubToken) }
                        var cfTok by remember { mutableStateOf(vault.cloudflareToken) }
                        var cfAcc by remember { mutableStateOf(vault.cloudflareAccountId) }
                        var devMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(value = ghTok, onValueChange = { ghTok = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), placeholder = { Text("GitHub PAT (ghp_ / github_pat_)", color = Color(0x88CCE6FF)) }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            OutlinedTextField(value = cfTok, onValueChange = { cfTok = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), placeholder = { Text("Cloudflare API Token", color = Color(0x88CCE6FF)) }, modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            OutlinedTextField(value = cfAcc, onValueChange = { cfAcc = it }, singleLine = true, placeholder = { Text("Cloudflare Account ID (auto-detected on test)", color = Color(0x88CCE6FF)) }, modifier = Modifier.fillMaxWidth())
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            GlassChip("✓ ذخیره و تست GitHub", Modifier.weight(1f), active = true) {
                                vault.githubToken = ghTok
                                CloudDevBridge.testGitHub(ghTok) { r -> devMsg = r.ok to r.text }
                            }
                            GlassChip("☁ تست Cloudflare", Modifier.weight(1f)) {
                                vault.cloudflareToken = cfTok
                                vault.cloudflareAccountId = cfAcc
                                CloudDevBridge.testCloudflare(cfTok) { r ->
                                    devMsg = r.ok to r.text
                                    if (r.ok && r.data.isNotBlank()) { cfAcc = r.data; vault.cloudflareAccountId = r.data }
                                }
                            }
                        }
                        devMsg?.let { (ok, m) -> Spacer(Modifier.height(4.dp)); StatusPill(ok, m) }
                    }

                    GlassCard("📨 Telegram Bot API (اختیاری — ارسال پست زمان‌بندی‌شده به کانال خودتان)") {
                        var tgTok by remember { mutableStateOf(vault.telegramBotToken) }
                        var tgChat by remember { mutableStateOf(vault.telegramChatId) }
                        var tgMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = tgTok, onValueChange = { tgTok = it }, singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                placeholder = { Text("123456:ABC... (BotFather Token)", color = Color(0x88CCE6FF)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            OutlinedTextField(
                                value = tgChat, onValueChange = { tgChat = it }, singleLine = true,
                                placeholder = { Text("@mychannel or -100123456", color = Color(0x88CCE6FF)) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        GlassChip("✓ ذخیره تلگرام", Modifier.fillMaxWidth(), active = true) {
                            vault.telegramBotToken = tgTok
                            vault.telegramChatId = tgChat
                            tgMsg = true to "✓ تنظیمات ربات تلگرام ذخیره شد!"
                        }
                        tgMsg?.let { (ok, m) -> Spacer(Modifier.height(4.dp)); StatusPill(ok, m) }
                    }

                    GlassCard("🎙️ صدای دستیار ($activeVoice)") {
                        PariesVoices.ALL.chunked(2).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                row.forEach { v ->
                                    val selected = v.id == activeVoice
                                    GlassChip(v.label, Modifier.weight(1f), active = selected) {
                                        vault.voice = v.id
                                        PariesRuntimeState.voice.value = v.id
                                        if (connState == "connected" || connState == "connecting") onReconnect()
                                    }
                                }
                            }
                        }
                    }

                    GlassCard("🫧 دکمه شناور، پس‌زمینه و باتری") {
                        StatusPill(svcRunning, if (svcRunning) "سرویس پس‌زمینه: فعال ✅" else "سرویس پس‌زمینه: خاموش")
                        Spacer(Modifier.height(6.dp))
                        SwitchRow("نمایش دکمه شناور روی همه برنامه‌ها", orbOn) {
                            orbOn = it; vault.floatingOrbEnabled = it
                            if (it) { onStartService(); onShowOrb() }
                            onRefreshOverlay()
                        }
                        SwitchRow("فعال‌ماندن پس از خروج از برنامه", keepBg) {
                            keepBg = it; vault.keepAliveBackground = it
                            if (it) onStartService() else onStopService()
                        }
                        SwitchRow("توضیح صوتی (خاموش = فقط اجرا)", explainOn) {
                            explainOn = it; vault.explainMode = it
                        }
                        Spacer(Modifier.height(4.dp))
                        Button(
                            onClick = {
                                guide = GuideDialog(
                                    title = "راهنمای جلوگیری از بسته شدن پریس در پس‌زمینه",
                                    steps = listOf(
                                        "با زدن دکمه زیر، اجازه «بدون محدودیت باتری / Unrestricted» برای Paries باز می‌شود.",
                                        "روی Allow / مجاز بزنید تا اندروید وقتی از برنامه خارج می‌شوید پریس را نبندد.",
                                        "در گوشی‌های شیائومی/هواوی/سامسونگ: داخل App Info ← Battery گزینه Unrestricted را انتخاب کنید و Autostart را روشن بگذارید."
                                    ),
                                    buttonText = "باز کردن تنظیمات باتری",
                                    onConfirm = onRequestBattery
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (batteryOk) Color(0xFF22E58B) else Color(0xFFF59E0B),
                                contentColor = Color(0xFF041019)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (batteryOk) "✅ محدودیت باتری برداشته شده" else "⚡ برداشتن محدودیت باتری (راهنما)", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("شفافیت دکمه شناور: ${(opacity * 100).toInt()}%", color = Color(0xFFD8EEFF), fontSize = 12.sp)
                        Slider(value = opacity, onValueChange = { opacity = it; vault.orbOpacity = it; onRefreshOverlay() }, valueRange = 0.45f..1.0f)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = onShowOrb,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                                modifier = Modifier.weight(1f)
                            ) { Text("🫧 باز کردن دکمه", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                            Button(
                                onClick = onStopService,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBE123C)),
                                modifier = Modifier.weight(1f)
                            ) { Text("توقف سرویس", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
                        }
                    }

                    GlassCard("🧠 شناخت سخت‌افزار، دسترسی کامل و Root (su)") {
                        val rtt by PariesRuntimeState.estimatedRttMs.collectAsState()
                        var rootOn by remember { mutableStateOf(vault.rootEnabled) }
                        var hwSummary by remember { mutableStateOf(DeviceIntelligence.buildCompactSystemCard(ctx, vault, rtt)) }
                        var rootTestMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF041326)).padding(8.dp)
                            ) {
                                Text(hwSummary, color = Color(0xFF93E5FF), fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            GlassChip("🔄 اسکن مجدد", Modifier.weight(1f)) {
                                hwSummary = DeviceIntelligence.buildCompactSystemCard(ctx, vault, rtt)
                            }
                            GlassChip("📁 دسترسی همه فایل‌ها", Modifier.weight(1f), active = DeviceIntelligence.hasAllFilesAccess()) {
                                try {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                                    } else {
                                        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                                    }
                                } catch (_: Throwable) {
                                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        SwitchRow("دسترسی اختیاری Root (su — نیازمند Magisk/KernelSU)", rootOn) {
                            rootOn = it
                            vault.rootEnabled = it
                            hwSummary = DeviceIntelligence.buildCompactSystemCard(ctx, vault, rtt)
                        }
                        Text(
                            if (DeviceIntelligence.isSuBinaryPresent()) "باینری su روی این گوشی پیدا شد — با روشن‌کردن سوییچ بالا، Magisk/KernelSU مجوز Root را می‌پرسد."
                            else "اندروید بدون روت اجازه دسترسی Root به هیچ اپی نمی‌دهد؛ در این گوشی دسترسی کامل رسمی (دوربین، عکس، فایل، Accessibility، Overlay، دید صفحه) فعال می‌شود.",
                            color = Color(0xFFBBDDF7), fontSize = 10.5.sp, lineHeight = 15.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        GlassChip("🔍 تست Root (su -c id)", Modifier.fillMaxWidth()) {
                            Thread {
                                val res = DeviceIntelligence.runRootShell("id", rootOn, 8L)
                                val ok = res.optBoolean("ok")
                                val msg = if (ok) "Root فعال ✓: ${res.optString("output").take(80)}" else res.optString("error")
                                rootTestMsg = ok to msg
                            }.start()
                        }
                        rootTestMsg?.let { (ok, m) -> Spacer(Modifier.height(4.dp)); StatusPill(ok, m) }
                    }

                    GlassCard("🩺 گزارش زنده اتصال و عیب‌یابی") {
                        val logText = if (diagLog.isEmpty()) "هنوز لاگی ثبت نشده — روی «تست اتصال» یا «شروع تماس» بزنید." else diagLog.takeLast(12).joinToString("\n")
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF041326))
                                    .padding(8.dp)
                            ) {
                                Text(logText, color = Color(0xFF93E5FF), fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            GlassChip("📋 کپی لاگ", Modifier.weight(1f)) {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Paries Diag", diagLog.joinToString("\n")))
                                Toast.makeText(ctx, "لاگ اتصال کپی شد ✓", Toast.LENGTH_SHORT).show()
                            }
                            GlassChip("🔄 اتصال مجدد", Modifier.weight(1f), active = true) { onReconnect() }
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0x550D589B))
                    .border(1.dp, Color(0x70A5F3FC), RoundedCornerShape(18.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                GlassChip("✦ خانه", Modifier.weight(1f), active = tab == "home") { tab = "home" }
                GlassChip("🎛 استودیو", Modifier.weight(1f), active = tab == "studio") { tab = "studio" }
                GlassChip("⏰ زمان‌بندی", Modifier.weight(1f), active = tab == "hub") { tab = "hub" }
                GlassChip("⚙ تنظیمات", Modifier.weight(1f), active = tab == "settings") { tab = "settings" }
            }
        }
    }
}

@Composable
private fun StatusPill(ok: Boolean, text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (ok) Color(0x3322E58B) else Color(0x44BE123C))
            .border(1.dp, if (ok) Color(0xAA22E58B) else Color(0xAAFF4D7E), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(text, color = if (ok) Color(0xFFD1FAE5) else Color(0xFFFFE4E6), fontSize = 11.5.sp, lineHeight = 16.sp)
    }
}

@Composable
private fun GlassCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0x660A4485))
            .border(1.dp, Color(0x77A5F3FC), RoundedCornerShape(18.dp))
            .padding(12.dp)
    ) {
        Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun GlassChip(text: String, modifier: Modifier = Modifier, active: Boolean = false, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) Color(0xFF00E5FF) else Color(0x33FFFFFF))
            .border(1.dp, if (active) Color(0xFF00E5FF) else Color(0x66A5F3FC), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 6.dp, vertical = 9.dp)
    ) {
        Text(
            text,
            color = if (active) Color(0xFF041019) else Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, color = Color.White, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
