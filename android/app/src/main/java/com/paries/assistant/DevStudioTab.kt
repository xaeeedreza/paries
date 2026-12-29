package com.paries.assistant

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DevCodeAndCloudSection(
    ctx: Context,
    vault: VaultStore,
    mode: String, // "code" | "cloud"
    onToggleCall: () -> Unit = {}
) {
    if (mode == "code") {
        val convStore = remember { ConversationStore(ctx) }
        var studioThreads by remember { mutableStateOf(convStore.loadAll().filter { it.scope == "studio" }) }
        var activeStudioId by remember { mutableStateOf(studioThreads.firstOrNull()?.id ?: "studio_default") }
        var studioPane by remember { mutableStateOf("ide") } // ide | skills | social
        var lang by remember { mutableStateOf(studioThreads.firstOrNull()?.codeLang ?: "HTML/CSS/JS") }
        var model by remember { mutableStateOf(vault.geminiModel.ifBlank { "gemini-4-neon" }) }
        var prompt by remember { mutableStateOf("") }
        var filename by remember { mutableStateOf(studioThreads.firstOrNull()?.filename ?: "index.html") }
        var code by remember {
            mutableStateOf(
                studioThreads.firstOrNull()?.code?.takeIf { it.isNotBlank() } ?: (
                "<!doctype html><html dir='rtl'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                    "<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:radial-gradient(circle at top,#0b4f9c,#04101f 70%);color:#e0f2fe;font-family:system-ui,sans-serif}" +
                    ".card{padding:28px;border-radius:24px;background:rgba(12,48,96,.55);border:1px solid rgba(0,229,255,.5);backdrop-filter:blur(16px);text-align:center;box-shadow:0 24px 60px rgba(0,0,0,.45)}" +
                    "button{margin-top:14px;padding:12px 24px;border-radius:14px;border:0;background:linear-gradient(90deg,#00e5ff,#22e58b);color:#041019;font-size:15px;font-weight:800;cursor:pointer}</style></head>" +
                    "<body><div class='card'><h2>⚡ استودیو کد پریس v5.2.0</h2><p>استریم زنده کد (Gemini 4 / Claude Code speed) + پیش‌نمایش WebView تمام‌دسترسی</p>" +
                    "<button onclick=\"console.log('Paries Preview OK');alert('پیش‌نمایش تعاملی فعال است ✓')\">تست JS و Alert</button></div></body></html>"
                )
            )
        }
        val uiHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
        var showPreview by remember { mutableStateOf(true) }
        var fullscreenPreview by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var statusMsg by remember { mutableStateOf("آماده تولید جریانی کد (Helium / Neon / Carbon / Hydrogen / Claude / OpenAI) + WebView تمام‌دسترسی!") }

        // Full-access WebView state
        var previewUrl by remember { mutableStateOf("about:blank") }
        var desktopMode by remember { mutableStateOf(false) }
        var zoomPct by remember { mutableStateOf(100) }
        var loadProgress by remember { mutableStateOf(0) }
        var showConsole by remember { mutableStateOf(false) }
        var consoleLogs by remember { mutableStateOf(listOf<String>()) }
        var webViewRef by remember { mutableStateOf<WebView?>(null) }
        var pendingFileCb by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

        val webFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            pendingFileCb?.onReceiveValue(uris.toTypedArray())
            pendingFileCb = null
        }

        // Studio Sub-Header (Antigravity / Claude Command IDE style)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Brush.horizontalGradient(listOf(Color(0xEE07192E), Color(0xEE0C315E))))
                .border(1.2.dp, if (BuildConfig.IS_OWNER) Color(0xAAFFD166) else Color(0x8800E5FF), RoundedCornerShape(18.dp))
                .padding(8.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (BuildConfig.IS_OWNER) "⚡ Paries IDE v5.2 · مالک" else "⚡ Paries Code Studio v5.2",
                        color = if (BuildConfig.IS_OWNER) Color(0xFFFFD166) else Color(0xFF00E5FF),
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    DevChip("📞 تماس صوتی", Modifier.width(86.dp), active = PariesRuntimeState.connected.value) {
                        PariesRuntimeState.activeThreadId.value = activeStudioId
                        onToggleCall()
                    }
                }
                // Studio Conversation Threads Strip
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                ) {
                    DevChip("➕ جدید", Modifier.width(64.dp), active = true) {
                        val t = convStore.create("studio")
                        studioThreads = convStore.loadAll().filter { it.scope == "studio" }
                        activeStudioId = t.id
                        PariesRuntimeState.activeThreadId.value = t.id
                        code = ""; filename = "index.html"; lang = "HTML/CSS/JS"
                    }
                    studioThreads.forEach { t ->
                        DevChip(t.title.take(16), Modifier.widthIn(min = 68.dp, max = 120.dp), active = t.id == activeStudioId) {
                            activeStudioId = t.id
                            PariesRuntimeState.activeThreadId.value = t.id
                            if (t.code.isNotBlank()) code = t.code
                            lang = t.codeLang; filename = t.filename
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    DevChip("💻 کد & Preview", Modifier.weight(1f), active = studioPane == "ide") { studioPane = "ide" }
                    DevChip("🧩 Skills & Plugins", Modifier.weight(1f), active = studioPane == "skills") { studioPane = "skills" }
                    DevChip("🔗 سوشال", Modifier.weight(1f), active = studioPane == "social") { studioPane = "social" }
                }
            }
        }

        // ---------- SKILLS & PLUGINS PANE ----------
        if (studioPane == "skills") {
            var skills by remember { mutableStateOf(SkillsPluginsStore.loadSkills(vault)) }
            var plugins by remember { mutableStateOf(SkillsPluginsStore.loadPlugins(vault)) }
            var newSkillName by remember { mutableStateOf("") }
            var newSkillPrompt by remember { mutableStateOf("") }
            var newPlName by remember { mutableStateOf("") }
            var newPlUrl by remember { mutableStateOf("") }
            var newPlAuth by remember { mutableStateOf("") }
            var newPlMethod by remember { mutableStateOf("POST") }
            var plResult by remember { mutableStateOf("") }

            DevCard("🧩 Skills (مهارت‌های قابل تزریق به Gemini / Claude / OpenAI)") {
                skills.forEach { sk ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x4403162D)).padding(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(sk.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
                            Text(sk.prompt, color = Color(0xFFBBDDF7), fontSize = 9.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Switch(checked = sk.enabled, onCheckedChange = { skills = SkillsPluginsStore.toggleSkill(vault, sk.id) })
                        if (!sk.id.startsWith("builtin_")) {
                            Text("×", color = Color(0xFFFF6B8A), fontSize = 16.sp, modifier = Modifier.clickable {
                                skills = SkillsPluginsStore.deleteSkill(vault, sk.id)
                            }.padding(horizontal = 6.dp))
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = newSkillName, onValueChange = { newSkillName = it }, singleLine = true, placeholder = { Text("نام Skill جدید (مثلاً معمار Flutter)", fontSize = 10.5.sp) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = newSkillPrompt, onValueChange = { newSkillPrompt = it }, minLines = 2, maxLines = 3, placeholder = { Text("دستورالعمل دقیق Skill...", fontSize = 10.5.sp) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(5.dp))
                DevChip("➕ افزودن Skill", Modifier.fillMaxWidth(), active = true) {
                    if (newSkillName.isNotBlank() && newSkillPrompt.isNotBlank()) {
                        skills = SkillsPluginsStore.addSkill(vault, newSkillName, newSkillPrompt)
                        newSkillName = ""; newSkillPrompt = ""
                        Toast.makeText(ctx, "Skill فعال و ذخیره شد ✓", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            DevCard("🔌 Plugins & Webhooks (اتصال ابزارهای خارجی / MCP HTTP)") {
                plugins.forEach { pl ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x4403162D)).padding(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${pl.name} [${pl.method}]", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
                            Text(pl.url, color = Color(0xFFBBDDF7), fontSize = 9.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        DevChip("اجرا", Modifier.width(58.dp), active = true) {
                            SkillsPluginsStore.callPlugin(pl, "{}") { ok, resp ->
                                plResult = "${if (ok) "✓" else "✗"} [${pl.name}]\n$resp"
                            }
                        }
                        Text("×", color = Color(0xFFFF6B8A), fontSize = 16.sp, modifier = Modifier.clickable {
                            plugins = SkillsPluginsStore.deletePlugin(vault, pl.id)
                        }.padding(horizontal = 6.dp))
                    }
                }
                Spacer(Modifier.height(6.dp))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(value = newPlName, onValueChange = { newPlName = it }, singleLine = true, placeholder = { Text("Plugin Name (e.g. n8n_hook)", fontSize = 10.sp) }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(value = newPlUrl, onValueChange = { newPlUrl = it }, singleLine = true, placeholder = { Text("https://api.example.com/hook", fontSize = 10.sp) }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(value = newPlAuth, onValueChange = { newPlAuth = it }, singleLine = true, placeholder = { Text("Token or Header:Val (optional)", fontSize = 10.sp) }, modifier = Modifier.weight(1.6f))
                        DevChip(newPlMethod, Modifier.weight(0.55f)) { newPlMethod = if (newPlMethod == "POST") "GET" else "POST" }
                    }
                }
                Spacer(Modifier.height(5.dp))
                DevChip("➕ ثبت پلاگین", Modifier.fillMaxWidth(), active = true) {
                    if (newPlName.isNotBlank() && newPlUrl.startsWith("http")) {
                        plugins = SkillsPluginsStore.addPlugin(vault, newPlName, newPlUrl, newPlMethod, newPlAuth, "")
                        newPlName = ""; newPlUrl = ""; newPlAuth = ""
                    } else {
                        plResult = "نام و آدرس https:// معتبر لازم است."
                    }
                }
                if (plResult.isNotBlank()) {
                    Spacer(Modifier.height(5.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF041326)).padding(8.dp)) {
                        Text(plResult, color = Color(0xFF93E5FF), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
            return
        }

        // ---------- SOCIAL CONNECTORS PANE ----------
        if (studioPane == "social") {
            var draft by remember { mutableStateOf("") }
            var socialMsg by remember { mutableStateOf("") }
            DevCard("🔗 اتصال سریع به شبکه‌های اجتماعی (رسمی + اشتراک‌گذاری + تحلیل)") {
                Text(
                    "مسیرهای مجاز: باز کردن مستقیم، پیش‌نویس و اشتراک‌گذاری در Instagram / YouTube / X / Telegram، انتشار مستقیم در کانال تلگرام خودتان (Bot API) و تحلیل الگوریتم.",
                    color = Color(0xFFBBDDF7), fontSize = 10.5.sp, lineHeight = 15.sp
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = draft, onValueChange = { draft = it }, minLines = 2, maxLines = 4, placeholder = { Text("کپشن، اسکریپت یا پست...", fontSize = 10.5.sp) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                SocialMediaEngine.PLATFORMS.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        row.forEach { p ->
                            DevChip(p.name.substringBefore(" "), Modifier.weight(1f), active = true) {
                                if (draft.isBlank()) {
                                    PariesAccessibilityService.instance?.launchAppByName(p.id)
                                    socialMsg = "باز کردن ${p.name}"
                                } else {
                                    SocialMediaEngine.shareDraft(ctx, p.id, draft)
                                    socialMsg = "ارسال پیش‌نویس به ${p.name} ✓"
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(5.dp))
                DevChip("📨 انتشار در کانال تلگرام (Bot API)", Modifier.fillMaxWidth()) {
                    if (draft.isNotBlank()) Thread {
                        val r = SocialMediaEngine.postToTelegramChannelSync(vault.telegramBotToken, vault.telegramChatId, draft)
                        socialMsg = r.second
                    }.start()
                }
                if (socialMsg.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(socialMsg, color = Color(0xFF6EE7B7), fontSize = 10.5.sp)
                }
            }
            return
        }

        // ---------- IDE: GENERATOR + EDITOR ----------
        DevCard("🧠 انتخاب زبان و موتور AI (Gemini · Claude · OpenAI)") {
            val langs = listOf("HTML/CSS/JS", "Python", "Kotlin/Android", "C#/WPF", "Cloudflare JS", "Swift")
            langs.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    row.forEach { l ->
                        DevChip(l, Modifier.weight(1f), active = lang == l) {
                            lang = l
                            filename = when (l) {
                                "Python" -> "main.py"
                                "Kotlin/Android" -> "MainActivity.kt"
                                "C#/WPF" -> "Program.cs"
                                "Cloudflare JS" -> "worker.js"
                                "Swift" -> "App.swift"
                                else -> "index.html"
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(5.dp))
            val models = listOf(
                "gemini-4-helium" to "Helium",
                "gemini-4-neon" to "Neon",
                "gemini-4-carbon" to "Carbon",
                "gemini-4-hydrogen" to "Hydrogen",
                "gemini-3.8-flash" to "G 3.8 Flash",
                "gemini-3.1-pro-preview" to "G 3.1 Pro",
                "claude-sonnet-4-5" to "Claude Sonnet",
                "claude-opus-4-5" to "Claude Opus",
                "gpt-4o-mini" to "GPT-4o mini"
            )
            models.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    row.forEach { (id, lbl) ->
                        DevChip(lbl, Modifier.weight(1f), active = model == id) { model = id }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = { Text("مثلاً: یک اپلیکیشن مدیریت مالی فارسی تعاملی با نمودار بساز...", color = Color(0x88CCE6FF), fontSize = 11.sp) },
                minLines = 2, maxLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    enabled = !busy && prompt.isNotBlank(),
                    onClick = {
                        busy = true; statusMsg = "⚡ در حال استریم زنده کد با $model..."
                        var lastPaint = 0L
                        CloudDevBridge.generateCodeStream(
                            vault, lang, model, prompt,
                            onChunk = { partial ->
                                val now = System.currentTimeMillis()
                                if (now - lastPaint > 90L) {
                                    lastPaint = now
                                    uiHandler.post { code = partial }
                                }
                            },
                            onDone = { r ->
                                uiHandler.post {
                                    busy = false
                                    if (r.ok) {
                                        code = r.text
                                        convStore.updateCode(activeStudioId, r.text, lang, filename)
                                        previewUrl = "about:blank"
                                        statusMsg = "✓ کد با استریم زنده تولید شد (${r.data})!"
                                        if (lang == "HTML/CSS/JS") showPreview = true
                                    } else statusMsg = "⚠️ ${r.text}"
                                }
                            }
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                    modifier = Modifier.weight(1.3f)
                ) { Text(if (busy) "در حال کد..." else "⚡ تولید کد با AI", fontWeight = FontWeight.Bold, fontSize = 11.sp) }
                DevChip(if (showPreview) "🙈 بستن پیش‌نمایش" else "👁 پیش‌نمایش", Modifier.weight(0.9f), active = showPreview) {
                    showPreview = !showPreview
                }
                DevChip("⛶ تمام‌صفحه", Modifier.weight(0.85f), active = fullscreenPreview) {
                    showPreview = true
                    fullscreenPreview = true
                }
            }
        }

        // ---------- FULL-ACCESS WEBVIEW PREVIEW (INLINE + FULLSCREEN!) ----------
        @Composable
        fun FullAccessWebPreview(heightMod: Modifier) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // Browser Toolbar: Address bar + Back/Forward/Reload/Viewport/Zoom/External
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        DevChip("◀", Modifier.width(30.dp)) { webViewRef?.goBack() }
                        DevChip("▶", Modifier.width(30.dp)) { webViewRef?.goForward() }
                        DevChip("↻", Modifier.width(30.dp)) {
                            val wv = webViewRef ?: return@DevChip
                            if (previewUrl.startsWith("http")) wv.loadUrl(previewUrl)
                            else wv.loadDataWithBaseURL("https://paries.local/", code, "text/html", "UTF-8", null)
                        }
                        OutlinedTextField(
                            value = if (previewUrl == "about:blank") "local://preview/$filename" else previewUrl,
                            onValueChange = { previewUrl = it },
                            singleLine = true,
                            textStyle = LocalTextStyle.current.copy(fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = Color.White),
                            modifier = Modifier.weight(1f)
                        )
                        DevChip("Go", Modifier.width(34.dp), active = true) {
                            val u = previewUrl.trim()
                            if (u.startsWith("http://") || u.startsWith("https://")) webViewRef?.loadUrl(u)
                            else { previewUrl = "about:blank"; webViewRef?.loadDataWithBaseURL("https://paries.local/", code, "text/html", "UTF-8", null) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                    DevChip(if (desktopMode) "🖥 دسکتاپ" else "📱 موبایل", Modifier.weight(1f), active = desktopMode) {
                        desktopMode = !desktopMode
                        webViewRef?.settings?.userAgentString = if (desktopMode)
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
                        else null
                        webViewRef?.reload()
                    }
                    DevChip("−", Modifier.width(32.dp)) { zoomPct = (zoomPct - 15).coerceIn(50, 220); webViewRef?.settings?.textZoom = zoomPct }
                    DevChip("${zoomPct}%", Modifier.width(46.dp)) { zoomPct = 100; webViewRef?.settings?.textZoom = 100 }
                    DevChip("+", Modifier.width(32.dp)) { zoomPct = (zoomPct + 15).coerceIn(50, 220); webViewRef?.settings?.textZoom = zoomPct }
                    DevChip("Console (${consoleLogs.size})", Modifier.weight(1f), active = showConsole) { showConsole = !showConsole }
                    DevChip("↗ مرورگر", Modifier.weight(0.9f)) {
                        try {
                            if (previewUrl.startsWith("http")) {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(previewUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } else {
                                val p = CloudDevBridge.saveProjectFile(ctx, "preview", filename, code)
                                Toast.makeText(ctx, "ذخیره شد در:\n$p", Toast.LENGTH_LONG).show()
                            }
                        } catch (t: Throwable) { Toast.makeText(ctx, "${t.message}", Toast.LENGTH_SHORT).show() }
                    }
                }
                if (loadProgress in 1..99) {
                    LinearProgressIndicator(progress = { loadProgress / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp))
                }
                AndroidView(
                    factory = { c ->
                        WebView(c).apply {
                            webViewRef = this
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                databaseEnabled = true
                                allowFileAccess = true
                                allowContentAccess = true
                                mediaPlaybackRequiresUserGesture = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                useWideViewPort = true
                                loadWithOverviewMode = true
                                setSupportZoom(true)
                                builtInZoomControls = true
                                displayZoomControls = false
                                textZoom = zoomPct
                            }
                            webViewClient = object : WebViewClient() {
                                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    consoleLogs = (consoleLogs + "ERR: ${error?.description} (${request?.url})").takeLast(40)
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) { loadProgress = newProgress }
                                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                                    if (cm != null) consoleLogs = (consoleLogs + "[${cm.messageLevel()}] ${cm.message()}").takeLast(40)
                                    return true
                                }
                                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                                    AlertDialog.Builder(c).setTitle("Paries Preview").setMessage(message ?: "").setPositiveButton("باشه") { _, _ -> result?.confirm() }.setOnCancelListener { result?.cancel() }.show()
                                    return true
                                }
                                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                                    AlertDialog.Builder(c).setTitle("تأیید").setMessage(message ?: "").setPositiveButton("بله") { _, _ -> result?.confirm() }.setNegativeButton("خیر") { _, _ -> result?.cancel() }.show()
                                    return true
                                }
                                override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                                    val et = EditText(c).apply { setText(defaultValue ?: "") }
                                    AlertDialog.Builder(c).setTitle(message ?: "ورودی").setView(et).setPositiveButton("تأیید") { _, _ -> result?.confirm(et.text.toString()) }.setNegativeButton("انصراف") { _, _ -> result?.cancel() }.show()
                                    return true
                                }
                                override fun onPermissionRequest(request: PermissionRequest?) {
                                    try { request?.grant(request.resources) } catch (_: Throwable) {}
                                }
                                override fun onShowFileChooser(webView: WebView?, filePathCallback: ValueCallback<Array<Uri>>?, fileChooserParams: FileChooserParams?): Boolean {
                                    pendingFileCb?.onReceiveValue(null)
                                    pendingFileCb = filePathCallback
                                    webFilePicker.launch(arrayOf("*/*"))
                                    return true
                                }
                            }
                            if (previewUrl.startsWith("http")) loadUrl(previewUrl)
                            else loadDataWithBaseURL("https://paries.local/", code, "text/html", "UTF-8", null)
                        }
                    },
                    update = { wv ->
                        webViewRef = wv
                        wv.settings.textZoom = zoomPct
                        if (!previewUrl.startsWith("http")) {
                            val tag = code.hashCode().toString()
                            if (wv.tag != tag) {
                                wv.tag = tag
                                wv.loadDataWithBaseURL("https://paries.local/", code, "text/html", "UTF-8", null)
                            }
                        }
                    },
                    modifier = heightMod.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, Color(0x8800E5FF), RoundedCornerShape(12.dp))
                )
                if (showConsole) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp, max = 120.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF040D1A)).verticalScroll(rememberScrollState()).padding(6.dp)) {
                            Text(
                                if (consoleLogs.isEmpty()) "Console ready — zero errors." else consoleLogs.joinToString("\n"),
                                color = Color(0xFFFFD6A5), fontSize = 9.5.sp, fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }

        if (showPreview && !fullscreenPreview && (lang == "HTML/CSS/JS" || filename.endsWith(".html") || previewUrl.startsWith("http"))) {
            DevCard("👁 پیش‌نمایش تعاملی کامل (WebView)") {
                FullAccessWebPreview(Modifier.height(310.dp))
            }
        }

        if (fullscreenPreview) {
            Dialog(onDismissRequest = { fullscreenPreview = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Column(
                    modifier = Modifier.fillMaxSize().background(Color(0xFF04101E)).statusBarsPadding().navigationBarsPadding().padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("⛶ پیش‌نمایش تمام‌صفحه WebView ($filename)", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        DevChip("✕ بستن", Modifier.width(72.dp), active = true) { fullscreenPreview = false }
                    }
                    FullAccessWebPreview(Modifier.weight(1f))
                }
            }
        }

        DevCard("📝 ویرایشگر کد ($filename)") {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    minLines = 7, maxLines = 16,
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = Color(0xFFCCF2FF)),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                DevChip("💾 ذخیره", Modifier.weight(1f)) {
                    val path = CloudDevBridge.saveProjectFile(ctx, "project", filename, code)
                    statusMsg = "✓ ذخیره شد: $path"
                    Toast.makeText(ctx, "ذخیره شد ✓", Toast.LENGTH_SHORT).show()
                }
                DevChip("🐍 اجرا", Modifier.weight(1f)) {
                    busy = true; statusMsg = "در حال اجرای کد در سندباکس ابری Gemini..."
                    GeminiStudioClient.runCodeSandbox(vault, "Run and verify this code, return stdout/errors:\n```\n$code\n```") { r ->
                        busy = false; statusMsg = if (r.ok) r.text else "⚠️ ${r.text}"
                    }
                }
                DevChip("🚀 بیلد ابری", Modifier.weight(1f), active = true) {
                    if (vault.githubToken.isBlank() || vault.githubOwner.isBlank() || vault.githubRepo.isBlank()) {
                        statusMsg = "ابتدا در تب تنظیمات یا گیت/کلود توکن و نام ریپوی GitHub را ثبت کنید."
                    } else {
                        busy = true; statusMsg = "در حال ارسال به GitHub Actions..."
                        CloudDevBridge.pushCloudWebApkWorkflow(vault.githubToken, vault.githubOwner, vault.githubRepo, code, filename) { r ->
                            busy = false; statusMsg = r.text
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF041326)).padding(8.dp)) {
                Text(statusMsg, color = Color(0xFF93E5FF), fontSize = 10.5.sp, lineHeight = 15.sp)
            }
        }
    } else {
        // ---------- GitHub & Cloudflare Direct Manager ----------
        var owner by remember { mutableStateOf(vault.githubOwner) }
        var repo by remember { mutableStateOf(vault.githubRepo) }
        var filePath by remember { mutableStateOf("studio/app.js") }
        var fileContent by remember { mutableStateOf("export default { async fetch() { return new Response('Paries Studio v5.1.1 Live!'); } };") }
        var relTag by remember { mutableStateOf("v1.0.0") }
        var workerName by remember { mutableStateOf("paries-studio-worker") }
        var outLog by remember { mutableStateOf("آماده اتصال مستقیم به GitHub (Push/Release/Actions) و Cloudflare Workers!") }
        var busy by remember { mutableStateOf(false) }

        DevCard("🐙 مدیریت مستقیم GitHub (فایل، ریلیز و بیلد APK/EXE)") {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(value = owner, onValueChange = { owner = it; vault.githubOwner = it }, singleLine = true, label = { Text("owner", fontSize = 10.sp) }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = repo, onValueChange = { repo = it; vault.githubRepo = it }, singleLine = true, label = { Text("repo", fontSize = 10.sp) }, modifier = Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                DevChip("📋 لیست ریپوها", Modifier.weight(1f)) {
                    busy = true; CloudDevBridge.listRepos(vault.githubToken) { r -> busy = false; outLog = r.text }
                }
                DevChip("⚙️ اجرای بیلد CI", Modifier.weight(1f), active = true) {
                    busy = true; CloudDevBridge.triggerWorkflow(vault.githubToken, owner, repo, "ci-release.yml", "main") { r -> busy = false; outLog = r.text }
                }
            }
            Spacer(Modifier.height(4.dp))
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(value = filePath, onValueChange = { filePath = it }, singleLine = true, label = { Text("مسیر فایل در ریپو", fontSize = 10.sp) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(value = fileContent, onValueChange = { fileContent = it }, minLines = 3, maxLines = 6, textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp), modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                DevChip("⬆ Push فایل", Modifier.weight(1f), active = true) {
                    busy = true; CloudDevBridge.pushFile(vault.githubToken, owner, repo, filePath, fileContent, "feat: push via Paries Studio") { r -> busy = false; outLog = r.text }
                }
                OutlinedTextField(value = relTag, onValueChange = { relTag = it }, singleLine = true, placeholder = { Text("v1.0.0") }, modifier = Modifier.weight(0.75f))
                DevChip("🏷 Release", Modifier.weight(0.85f)) {
                    busy = true; CloudDevBridge.createRelease(vault.githubToken, owner, repo, relTag, "Release $relTag", "Published from Paries Dev Studio") { r -> busy = false; outLog = r.text }
                }
            }
        }

        DevCard("☁️ مدیریت مستقیم Cloudflare Workers") {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(value = workerName, onValueChange = { workerName = it }, singleLine = true, label = { Text("نام Worker", fontSize = 10.sp) }, modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                DevChip("📋 لیست ورکرها", Modifier.weight(1f)) {
                    busy = true; CloudDevBridge.listWorkers(vault.cloudflareToken, vault.cloudflareAccountId) { r -> busy = false; outLog = r.text }
                }
                DevChip("🚀 دیپلوی Worker", Modifier.weight(1f), active = true) {
                    busy = true; CloudDevBridge.deployWorker(vault.cloudflareToken, vault.cloudflareAccountId, workerName, fileContent) { r -> busy = false; outLog = r.text }
                }
            }
        }

        DevCard("📤 خروجی عملیات ${if (busy) "(در حال اجرا...)" else ""}") {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF041326)).padding(8.dp)) {
                    Text(outLog, color = Color(0xFF93E5FF), fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun DevCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0x660A4485))
            .border(1.dp, Color(0x77A5F3FC), RoundedCornerShape(18.dp))
            .padding(12.dp)
    ) {
        Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun DevChip(text: String, modifier: Modifier = Modifier, active: Boolean = false, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) Color(0xFF00E5FF) else Color(0x33FFFFFF))
            .border(1.dp, if (active) Color(0xFF00E5FF) else Color(0x66A5F3FC), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 7.dp)
    ) {
        Text(
            text,
            color = if (active) Color(0xFF041019) else Color.White,
            fontSize = 9.8.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}
