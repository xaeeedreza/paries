package com.paries.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {

    private lateinit var vault: VaultStore

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (vault.floatingOrbEnabled) FloatingOverlayService.start(this)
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vault = VaultStore(this)
        requestBasePermissions()
        if (vault.keepAliveBackground || vault.floatingOrbEnabled) {
            FloatingOverlayService.start(this)
        }

        setContent {
            PariesHarmonyTheme {
                PariesScreen(
                    vault = vault,
                    onToggleCall = {
                        FloatingOverlayService.start(this)
                        startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_TOGGLE_CALL))
                    },
                    onSendText = { txt ->
                        FloatingOverlayService.start(this)
                        startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_SEND_TEXT).putExtra(FloatingOverlayService.EXTRA_TEXT, txt))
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
                    onRefreshOverlay = {
                        startService(Intent(this, FloatingOverlayService::class.java).setAction(FloatingOverlayService.ACTION_REFRESH_UI))
                    },
                    onStopService = { FloatingOverlayService.stop(this) },
                    onStartService = { FloatingOverlayService.start(this) }
                )
            }
        }
    }

    private fun requestBasePermissions() {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) list.add(Manifest.permission.POST_NOTIFICATIONS)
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
    onSendText: (String) -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestAccessibility: () -> Unit,
    onRequestProjection: () -> Unit,
    onRefreshOverlay: () -> Unit,
    onStopService: () -> Unit,
    onStartService: () -> Unit,
) {
    val connected by PariesRuntimeState.connected.collectAsState()
    val statusLabel by PariesRuntimeState.statusLabel.collectAsState()
    val recording by PariesRuntimeState.recording.collectAsState()
    val transcript by PariesRuntimeState.transcript.collectAsState()
    val activeVoice by PariesRuntimeState.voice.collectAsState()

    var tab by remember { mutableStateOf("home") }
    var cmd by remember { mutableStateOf("") }
    var keyDraft by remember { mutableStateOf(vault.apiKey) }
    var orbOn by remember { mutableStateOf(vault.floatingOrbEnabled) }
    var keepBg by remember { mutableStateOf(vault.keepAliveBackground) }
    var explainOn by remember { mutableStateOf(vault.explainMode) }
    var opacity by remember { mutableStateOf(vault.orbOpacity) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0A3E82), Color(0xFF06254E))))
            .padding(14.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Dynamic Island Top Pill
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
                Spacer(Modifier.width(10.dp))
                Text("پریس · Paries v4.0", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(
                    if (recording) "● ضبط" else statusLabel,
                    color = if (connected) Color(0xFF22E58B) else Color(0xFFD8EEFF),
                    fontSize = 11.5.sp
                )
            }

            Spacer(Modifier.height(10.dp))

            if (tab == "home") {
                // Hero Portrait Voice Core
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xBD0C57A3))
                        .border(1.2.dp, Color(0xBB00E5FF), RoundedCornerShape(22.dp))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(R.drawable.paries_portrait),
                        contentDescription = "Paries Orb",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(72.dp).clip(RoundedCornerShape(20.dp)).border(2.dp, Color(0xFF00E5FF), RoundedCornerShape(20.dp))
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("دستیار صوتی لایو اندروید", color = Color(0xFFD8EEFF), fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = onToggleCall,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (connected) Color(0xFFE11D48) else Color(0xFF00E5FF),
                                contentColor = if (connected) Color.White else Color(0xFF041019)
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (connected) "قطع تماس" else "شروع تماس صوتی", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Quick Permissions & Overlay Actions
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassChip("🫧 دکمه شناور", Modifier.weight(1f)) { onRequestOverlay() }
                    GlassChip("♿ کنترل لمس", Modifier.weight(1f)) { onRequestAccessibility() }
                    GlassChip("🎬 ضبط صفحه", Modifier.weight(1f)) { onRequestProjection() }
                }

                Spacer(Modifier.height(10.dp))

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

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = cmd,
                        onValueChange = { cmd = it },
                        placeholder = { Text("فرمان متنی به پریس...", color = Color(0xAACCE6FF)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Button(
                        onClick = { if (cmd.isNotBlank()) { onSendText(cmd); cmd = "" } },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("ارسال", fontWeight = FontWeight.Bold) }
                }
            } else {
                // Settings Tab: Keystore Vault, 6 Voices, Floating Orb & Background Keep-Alive
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    GlassCard("🔑 کلید API (رمزنگاری Android Keystore)") {
                        OutlinedTextField(
                            value = keyDraft,
                            onValueChange = { keyDraft = it },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = { vault.apiKey = keyDraft },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("ذخیره امن کلید", fontWeight = FontWeight.Bold) }
                    }

                    GlassCard("🎙️ صدای دستیار ($activeVoice)") {
                        PariesVoices.ALL.chunked(2).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                row.forEach { v ->
                                    val selected = v.id == activeVoice
                                    GlassChip(v.label, Modifier.weight(1f), active = selected) {
                                        vault.voice = v.id
                                        PariesRuntimeState.voice.value = v.id
                                    }
                                }
                            }
                        }
                    }

                    GlassCard("🫧 دکمه شناور بیرون برنامه و پس‌زمینه") {
                        SwitchRow("نمایش دکمه شناور روی همه برنامه‌ها", orbOn) {
                            orbOn = it; vault.floatingOrbEnabled = it
                            if (it) onStartService()
                            onRefreshOverlay()
                        }
                        SwitchRow("فعال‌ماندن پس از خروج از برنامه", keepBg) {
                            keepBg = it; vault.keepAliveBackground = it
                            if (it) onStartService() else onStopService()
                        }
                        SwitchRow("توضیح صوتی (خاموش = فقط اجرا)", explainOn) {
                            explainOn = it; vault.explainMode = it
                        }
                        Text("شفافیت دکمه شناور: ${(opacity * 100).toInt()}%", color = Color(0xFFD8EEFF), fontSize = 12.sp)
                        Slider(value = opacity, onValueChange = { opacity = it; vault.orbOpacity = it; onRefreshOverlay() }, valueRange = 0.45f..1.0f)
                        Button(
                            onClick = onStopService,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBE123C)),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("توقف کامل سرویس پس‌زمینه", color = Color.White, fontWeight = FontWeight.Bold) }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0x550D589B))
                    .border(1.dp, Color(0x70A5F3FC), RoundedCornerShape(18.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                GlassChip("✦ خانه", Modifier.weight(1f), active = tab == "home") { tab = "home" }
                GlassChip("⚙ تنظیمات", Modifier.weight(1f), active = tab == "settings") { tab = "settings" }
            }
        }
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
            .padding(horizontal = 8.dp, vertical = 9.dp)
    ) {
        Text(text, color = if (active) Color(0xFF041019) else Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, color = Color.White, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
