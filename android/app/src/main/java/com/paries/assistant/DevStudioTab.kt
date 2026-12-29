package com.paries.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DevCodeAndCloudSection(
    ctx: Context,
    vault: VaultStore,
    mode: String // "code" | "cloud"
) {
    if (mode == "code") {
        var lang by remember { mutableStateOf("HTML/CSS/JS") }
        var model by remember { mutableStateOf("gemini-3.8-flash") }
        var prompt by remember { mutableStateOf("") }
        var filename by remember { mutableStateOf("index.html") }
        var code by remember {
            mutableStateOf(
                "<!doctype html><html dir='rtl'><head><meta charset='utf-8'><style>" +
                    "body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;background:linear-gradient(135deg,#072B59,#00A8FF);color:#fff;font-family:sans-serif}" +
                    "button{padding:14px 26px;border-radius:14px;border:0;background:#22E58B;color:#041019;font-size:18px;font-weight:bold}" +
                    "</style></head><body><div style='text-align:center'><h2>استودیو کد پریس 🚀</h2><button onclick=\"this.innerText='کلیک شد ✓'\">تست پیش‌نمایش زنده</button></div></body></html>"
            )
        }
        var showPreview by remember { mutableStateOf(true) }
        var busy by remember { mutableStateOf(false) }
        var statusMsg by remember { mutableStateOf("آماده تولید کد، پیش‌نمایش زنده (WebView)، اجرای Python یا بیلد ابری APK/EXE!") }
        var consoleLog by remember { mutableStateOf("") }

        DevCard("💻 استودیو کدنویسی چندمدله + پیش‌نمایش زنده + کامپایلر ابری") {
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
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                listOf("gemini-3.8-flash", "gemini-4-neon", "gemini-4-carbon", "gpt-4o-mini").forEach { m ->
                    DevChip(m.replace("gemini-", "G ").replace("gpt-4o-mini", "GPT"), Modifier.weight(1f), active = model == m) { model = m }
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = { Text("مثلاً: یک ماشین‌حساب شیشه‌ای مدرن فارسی با انیمیشن بساز...", color = Color(0x88CCE6FF), fontSize = 11.sp) },
                minLines = 2, maxLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    enabled = !busy && prompt.isNotBlank(),
                    onClick = {
                        busy = true; statusMsg = "در حال تولید کد با $model..."
                        CloudDevBridge.generateCode(vault, lang, model, prompt) { r ->
                            busy = false
                            if (r.ok) {
                                code = r.text
                                statusMsg = "✓ کد تولید شد (${r.data}) — در حال نمایش پیش‌نمایش!"
                                if (lang == "HTML/CSS/JS") showPreview = true
                            } else statusMsg = "⚠️ ${r.text}"
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                    modifier = Modifier.weight(1.3f)
                ) { Text(if (busy) "در حال کد..." else "⚡ تولید کد با AI", fontWeight = FontWeight.Bold, fontSize = 11.sp) }
                DevChip(if (showPreview) "🙈 بستن پیش‌نمایش" else "👁 پیش‌نمایش زنده", Modifier.weight(1f), active = showPreview) {
                    showPreview = !showPreview
                }
            }
        }

        if (showPreview && (lang == "HTML/CSS/JS" || filename.endsWith(".html"))) {
            DevCard("👁 پیش‌نمایش زنده (Live WebView)") {
                AndroidView(
                    factory = { c ->
                        WebView(c).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webChromeClient = object : WebChromeClient() {
                                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                                    if (cm != null) consoleLog = "${cm.messageLevel()}: ${cm.message()}"
                                    return true
                                }
                            }
                            loadDataWithBaseURL("https://paries.local/", code, "text/html", "UTF-8", null)
                        }
                    },
                    update = { wv ->
                        wv.loadDataWithBaseURL("https://paries.local/", code, "text/html", "UTF-8", null)
                    },
                    modifier = Modifier.fillMaxWidth().height(230.dp).clip(RoundedCornerShape(12.dp))
                )
                if (consoleLog.isNotBlank()) {
                    Text("Console: $consoleLog", color = Color(0xFFFFD6A5), fontSize = 9.5.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }

        DevCard("📝 ویرایشگر کد ($filename)") {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    minLines = 7,
                    maxLines = 14,
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = Color(0xFFCCF2FF)),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                DevChip("💾 ذخیره گوشی", Modifier.weight(1f)) {
                    val path = CloudDevBridge.saveProjectFile(ctx, "project", filename, code)
                    statusMsg = "✓ ذخیره شد: $path"
                    Toast.makeText(ctx, "ذخیره شد ✓", Toast.LENGTH_SHORT).show()
                }
                DevChip("🐍 اجرای Python", Modifier.weight(1f)) {
                    busy = true; statusMsg = "در حال اجرای کد در سندباکس ابری Gemini..."
                    GeminiStudioClient.runCodeSandbox(vault, "Run and verify this code, return stdout/errors:\n```\n$code\n```") { r ->
                        busy = false; statusMsg = if (r.ok) r.text else "⚠️ ${r.text}"
                    }
                }
                DevChip("🚀 بیلد ابری", Modifier.weight(1f), active = true) {
                    if (vault.githubToken.isBlank() || vault.githubOwner.isBlank() || vault.githubRepo.isBlank()) {
                        statusMsg = "ابتدا در تب «تنظیمات» یا «گیت‌هاب & کلودفلر» توکن و نام ریپوی GitHub را ثبت کنید."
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
        var fileContent by remember { mutableStateOf("export default { async fetch() { return new Response('Paries Studio Live!'); } };") }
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
            .padding(horizontal = 4.dp, vertical = 8.dp)
    ) {
        Text(
            text,
            color = if (active) Color(0xFF041019) else Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}
