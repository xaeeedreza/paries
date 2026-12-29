package com.paries.assistant

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun StudioTab(
    ctx: Context,
    vault: VaultStore,
    activeVoice: String,
    onToggleCall: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var activeTool by remember { mutableStateOf("lyria") }
    var subTab by remember { mutableStateOf("media") } // media | code | cloud | fleet
    var outputText by remember { mutableStateOf("یک ابزار از بالا انتخاب کنید و پرامپت را بنویسید (یا از چت صوتی مستقیم بگویید!).") }
    var outputAudio by remember { mutableStateOf<String?>(null) }
    var outputBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var fleetDevices by remember { mutableStateOf<List<FleetDevice>>(emptyList()) }
    var fleetMsg by remember { mutableStateOf("برای دیدن دستگاه‌های آنلاین، روی «به‌روزرسانی» بزنید.") }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Unified Studio Sub-Tabs (Zero interference with live voice call!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x550A4485))
                .border(1.dp, Color(0x66A5F3FC), RoundedCornerShape(14.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            StudioChip("🎵 رسانه AI", Modifier.weight(1f), active = subTab == "media") { subTab = "media" }
            StudioChip("💻 کد", Modifier.weight(1f), active = subTab == "code") { subTab = "code" }
            StudioChip("🐙 گیت/کلود", Modifier.weight(1f), active = subTab == "cloud") { subTab = "cloud" }
            StudioChip("🖥 دستگاه‌ها", Modifier.weight(1f), active = subTab == "fleet") {
                subTab = "fleet"
                FleetClient.fetchDevices(vault) { ok, msg, list -> fleetMsg = msg; if (ok) fleetDevices = list }
            }
        }

        if (subTab == "code" || subTab == "cloud") {
            DevCodeAndCloudSection(ctx = ctx, vault = vault, mode = subTab, onToggleCall = onToggleCall)
            Spacer(Modifier.height(14.dp))
            return@Column
        }

        if (subTab == "fleet") {
            var licenses by remember { mutableStateOf<List<LicenseRecord>>(emptyList()) }
            var inbox by remember { mutableStateOf<List<SupportMessageItem>>(emptyList()) }
            var licMsg by remember { mutableStateOf("") }

            StudioCard("🖥 داشبورد زنده همه دستگاه‌ها (Cloudflare KV · PARIES_FLEET)") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    StudioChip("🔄 به‌روزرسانی ناوگان", Modifier.weight(1f), active = true) {
                        FleetClient.sendHeartbeat(ctx, vault, PariesRuntimeState.connState.value, PariesRuntimeState.statusLabel.value, PariesRuntimeState.estimatedRttMs.value)
                        FleetClient.fetchDevices(vault) { ok, msg, list -> fleetMsg = msg; if (ok) fleetDevices = list }
                        if (BuildConfig.IS_OWNER) {
                            LicenseManager.fetchLicenses(vault) { ok, msg, list -> licMsg = msg; if (ok) licenses = list }
                            LicenseManager.fetchInbox(vault) { ok, _, list -> if (ok) inbox = list }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(fleetMsg, color = Color(0xFFA5F3FC), fontSize = 11.sp)
                fleetDevices.forEach { d ->
                    val agoSec = ((System.currentTimeMillis() - d.lastSeenMs) / 1000L).coerceAtLeast(0L)
                    val alive = agoSec < 120L
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x33041326)).padding(9.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${if (alive) "🟢" else "⚪"} ${d.name} [${d.edition.uppercase()}]", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
                            Text("${d.platform} · v${d.version} · PoP: ${d.cfColo} · ${if (d.batteryPct >= 0) "🔋${d.batteryPct}%" else ""}", color = Color(0xFFBBDDF7), fontSize = 10.sp)
                            Text("وضعیت: ${d.status} ${if (d.activeAction.isNotBlank()) "— ${d.activeAction}" else ""} · RTT ${d.rttMs}ms · ${agoSec}s پیش", color = Color(0xFF93E5FF), fontSize = 10.sp)
                        }
                    }
                }
            }

            if (BuildConfig.IS_OWNER) {
                StudioCard("🔐 کنترل لایسنس ۱۴ساعته کاربران (فقط مالک)") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        StudioChip("🔄 لیست کاربران", Modifier.weight(1f), active = true) {
                            LicenseManager.fetchLicenses(vault) { ok, msg, list -> licMsg = msg; if (ok) licenses = list }
                        }
                        StudioChip("🔒 قفل همه قبلی‌ها", Modifier.weight(1f)) {
                            LicenseManager.lockAllExistingUsers(vault) { _, m ->
                                licMsg = m
                                LicenseManager.fetchLicenses(vault) { ok, _, list -> if (ok) licenses = list }
                            }
                        }
                    }
                    if (licMsg.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(licMsg, color = Color(0xFFFFD166), fontSize = 10.5.sp)
                    }
                    licenses.forEach { rec ->
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x4403162D)).padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("${if (rec.locked) "🔒" else if (rec.approved) "✅" else "⏳"} ${rec.name} (${rec.deviceId})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            Text("${rec.platform} · v${rec.version} · ${rec.reason} · ${LicenseManager.formatRemaining(rec.remainingMs)}", color = Color(0xFFBBDDF7), fontSize = 9.8.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                                StudioChip("تأیید", Modifier.weight(1f), active = rec.approved) {
                                    LicenseManager.setLicenseAction(vault, rec.deviceId, "approve") { _, m -> licMsg = m; LicenseManager.fetchLicenses(vault) { ok, _, l -> if (ok) licenses = l } }
                                }
                                StudioChip("قفل", Modifier.weight(1f)) {
                                    LicenseManager.setLicenseAction(vault, rec.deviceId, "revoke") { _, m -> licMsg = m; LicenseManager.fetchLicenses(vault) { ok, _, l -> if (ok) licenses = l } }
                                }
                                StudioChip("+۲۴س", Modifier.weight(1f)) {
                                    LicenseManager.setLicenseAction(vault, rec.deviceId, "extend24h") { _, m -> licMsg = m; LicenseManager.fetchLicenses(vault) { ok, _, l -> if (ok) licenses = l } }
                                }
                                StudioChip("ریست ۱۴س", Modifier.weight(1f)) {
                                    LicenseManager.setLicenseAction(vault, rec.deviceId, "reset14h") { _, m -> licMsg = m; LicenseManager.fetchLicenses(vault) { ok, _, l -> if (ok) licenses = l } }
                                }
                            }
                        }
                    }
                }

                StudioCard("📬 صندوق پیام‌های خرید / تمدید (${inbox.size})") {
                    StudioChip("🔄 دریافت پیام‌ها", Modifier.fillMaxWidth(), active = true) {
                        LicenseManager.fetchInbox(vault) { ok, msg, list -> licMsg = msg; if (ok) inbox = list }
                    }
                    if (inbox.isEmpty()) {
                        Text("پیامی در صندوق نیست.", color = Color(0x99CBE7FF), fontSize = 10.5.sp, modifier = Modifier.padding(top = 4.dp))
                    }
                    inbox.forEach { m ->
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x4403162D)).padding(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${m.name.ifBlank { "کاربر" }} · ${m.contact}", color = Color(0xFFFFD166), fontWeight = FontWeight.Bold, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                Text("حذف", color = Color(0xFFFF6B8A), fontSize = 10.5.sp, modifier = Modifier.clickable {
                                    LicenseManager.deleteInbox(vault, m.id) { ok -> if (ok) inbox = inbox.filterNot { it.id == m.id } }
                                }.padding(4.dp))
                            }
                            Text(m.message, color = Color.White, fontSize = 11.sp)
                            Text("دستگاه: ${m.deviceId} · ${m.platform} v${m.version}", color = Color(0xFF93E5FF), fontSize = 9.5.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            return@Column
        }

        StudioCard("🎛 استودیو کامل جمینای (v5.1 · Lyria 4 · Nano Banana 3 · TTS · Omni)") {
            val tools = listOf(
                "lyria" to "🎵 آهنگ Lyria",
                "tts" to "🎙 گوینده TTS",
                "image" to "🎨 عکس Nano",
                "video" to "🎬 ویدیو Omni",
                "search" to "🔎 وب زنده",
                "code" to "🐍 اجرای کد",
                "research" to "🧠 تحقیق عمیق"
            )
            tools.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    row.forEach { (id, lbl) ->
                        StudioChip(lbl, Modifier.weight(1f), active = activeTool == id) { activeTool = id }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = {
                    Text(
                        when (activeTool) {
                            "lyria" -> "مثلاً: آهنگ سینت‌ویو ۹۰ ثانیه‌ای، ریتم ۱۱۰، آرام و سینمایی..."
                            "tts" -> "متنی که می‌خواهید با صدای استودیویی خوانده شود..."
                            "image" -> "توضیح عکس یا پوستر حرفه‌ای..."
                            "video" -> "توضیح صحنه ویدیو ۳ تا ۱۵ ثانیه‌ای..."
                            "search" -> "چه موضوع به‌روزی در گوگل جستجو شود؟"
                            "code" -> "چه کد پایتونی نوشته و در سندباکس اجرا شود؟"
                            else -> "موضوع تحقیق عمیق با منابع..."
                        },
                        color = Color(0x99CCE6FF),
                        fontSize = 11.5.sp
                    )
                },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Button(
                enabled = !busy && prompt.isNotBlank(),
                onClick = {
                    val p = prompt.trim()
                    busy = true
                    outputText = "در حال پردازش با آخرین مدل‌های Gemini..."
                    when (activeTool) {
                        "lyria" -> GeminiStudioClient.generateMusic(ctx, vault, p) { r ->
                            busy = false; outputText = r.text; outputAudio = r.audioPath
                            PariesRuntimeState.pushTranscript("model", r.text)
                        }
                        "tts" -> GeminiStudioClient.generateSpeechTts(ctx, vault, p, activeVoice) { r ->
                            busy = false; outputText = r.text; outputAudio = r.audioPath
                            PariesRuntimeState.pushTranscript("model", r.text)
                        }
                        "image" -> GeminiStudioClient.generateOrEditImage(ctx, vault, p) { r ->
                            busy = false; outputText = r.text; outputBmp = r.bitmap
                            if (r.bitmap != null) PariesRuntimeState.lastGeneratedImage.value = r.bitmap
                            PariesRuntimeState.pushTranscript("model", r.text)
                        }
                        "video" -> MediaAiClient.generateVideo(vault, p) { r ->
                            busy = false; outputText = r.text
                            PariesRuntimeState.pushTranscript("model", r.text)
                        }
                        "search" -> GeminiStudioClient.searchWebGrounded(vault, p) { r ->
                            busy = false; outputText = "[${r.model}]\n${r.text}"
                            PariesRuntimeState.pushTranscript("model", "🔎 ${r.text.take(800)}")
                        }
                        "code" -> GeminiStudioClient.runCodeSandbox(vault, p) { r ->
                            busy = false; outputText = "[${r.model}]\n${r.text}"
                            PariesRuntimeState.pushTranscript("model", "🐍 ${r.text.take(800)}")
                        }
                        else -> GeminiStudioClient.deepResearch(vault, p) { r ->
                            busy = false; outputText = "[${r.model}]\n${r.text}"
                            PariesRuntimeState.pushTranscript("model", "🧠 ${r.text.take(800)}")
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF041019)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (busy) "در حال اجرا..." else "🚀 اجرا در استودیو", fontWeight = FontWeight.Bold)
            }
        }

        outputAudio?.let { ap ->
            StudioCard("🎧 خروجی صوتی آماده") {
                Text(ap.substringAfterLast('/'), color = Color(0xFFA5F3FC), fontSize = 11.sp)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    StudioChip("▶ پخش", Modifier.weight(1f), active = true) {
                        if (!GeminiStudioClient.playAudioFile(ap)) {
                            Toast.makeText(ctx, "خطا در پخش فایل صوتی", Toast.LENGTH_SHORT).show()
                        }
                    }
                    StudioChip("⏹ توقف", Modifier.weight(1f)) { GeminiStudioClient.stopAudio() }
                }
            }
        }

        outputBmp?.let { bmp ->
            StudioCard("🖼️ خروجی تصویر") {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Studio Image",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(210.dp).clip(RoundedCornerShape(12.dp))
                )
            }
        }

        StudioCard("📤 نتیجه") {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF041326)).padding(10.dp)
            ) {
                Text(outputText, color = Color(0xFFE0F2FE), fontSize = 11.5.sp, lineHeight = 17.sp)
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
fun HubTab(
    ctx: Context,
    vault: VaultStore,
    modifier: Modifier = Modifier
) {
    val memory = remember { MemoryEngine(ctx) }
    var tasks by remember { mutableStateOf(PariesScheduler.listTasks(ctx)) }
    var memories by remember { mutableStateOf(memory.listMemories(30)) }
    var memStats by remember { mutableStateOf(memory.statsJson()) }

    var schedTitle by remember { mutableStateOf("") }
    var schedPayload by remember { mutableStateOf("") }
    var schedType by remember { mutableStateOf("reminder") }
    var schedDelay by remember { mutableStateOf("10") }
    var schedRepeat by remember { mutableStateOf("0") }
    var schedStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var memKey by remember { mutableStateOf("") }
    var memVal by remember { mutableStateOf("") }
    var socialPlat by remember { mutableStateOf("instagram") }
    var draftPost by remember { mutableStateOf("") }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ---------- 1) Real Android AlarmManager Scheduler ----------
        StudioCard("⏰ زمان‌بندی واقعی (AlarmManager · بعد از ریست هم فعال)") {
            val types = listOf(
                "reminder" to "یادآوری",
                "check_news" to "چک اخبار",
                "social_post_draft" to "پست سوشال",
                "telegram_post" to "کانال تلگرام",
                "sms_draft" to "پیامک",
                "call_prompt" to "تماس",
                "ai_task" to "دستور AI",
                "open_app" to "باز کردن اپ",
                "music_job" to "آهنگ Lyria"
            )
            types.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    row.forEach { (id, lbl) -> StudioChip(lbl, Modifier.weight(1f), active = schedType == id) { schedType = id } }
                }
            }
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(value = schedTitle, onValueChange = { schedTitle = it }, singleLine = true, placeholder = { Text("عنوان وظیفه", color = Color(0x88CCE6FF)) }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = schedPayload,
                onValueChange = { schedPayload = it },
                placeholder = { Text(if (schedType == "sms_draft") "شماره|متن پیامک" else if (schedType == "call_prompt") "شماره تماس" else "متن / پرامپت / موضوع / نام اپ", color = Color(0x88CCE6FF)) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(value = schedDelay, onValueChange = { schedDelay = it }, singleLine = true, label = { Text("دقیقه بعد", fontSize = 10.sp) }, modifier = Modifier.weight(1f))
                OutlinedTextField(value = schedRepeat, onValueChange = { schedRepeat = it }, singleLine = true, label = { Text("تکرار (۰=یکبار)", fontSize = 10.sp) }, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                StudioChip("+۱۰ دقیقه", Modifier.weight(1f)) { schedDelay = "10" }
                StudioChip("+۱ ساعت", Modifier.weight(1f)) { schedDelay = "60" }
                StudioChip("روزانه", Modifier.weight(1f)) { schedRepeat = "1440" }
            }
            Spacer(Modifier.height(6.dp))
            Button(
                onClick = {
                    val d = schedDelay.toDoubleOrNull() ?: 10.0
                    val r = schedRepeat.toIntOrNull() ?: 0
                    val res = PariesScheduler.scheduleTask(ctx, schedTitle, schedType, schedPayload, d, r)
                    schedStatus = res
                    tasks = PariesScheduler.listTasks(ctx)
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22E58B), contentColor = Color(0xFF041019)),
                modifier = Modifier.fillMaxWidth()
            ) { Text("✓ ثبت زمان‌بندی", fontWeight = FontWeight.Bold) }
            schedStatus?.let { (ok, msg) ->
                Spacer(Modifier.height(4.dp))
                Text(msg, color = if (ok) Color(0xFF6EE7B7) else Color(0xFFFFB4C4), fontSize = 11.sp)
            }
            if (tasks.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                tasks.forEach { t ->
                    val timeStr = SimpleDateFormat("MM/dd HH:mm", Locale.US).format(Date(t.triggerAtMs))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x33041326)).padding(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${t.title} · $timeStr", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Text("${t.actionType}${if (t.repeatMinutes > 0) " (هر ${t.repeatMinutes}m)" else ""}", color = Color(0xFFA5F3FC), fontSize = 10.sp)
                        }
                        Text("حذف", color = Color(0xFFFF6B8A), fontSize = 11.sp, modifier = Modifier.clickable {
                            PariesScheduler.cancelTask(ctx, t.id)
                            tasks = PariesScheduler.listTasks(ctx)
                        }.padding(6.dp))
                    }
                }
            }
        }

        // ---------- 2) Social Media Strategy & Safe Posting Hub ----------
        StudioCard("📲 مرکز هوشمند شبکه‌های اجتماعی و الگوریتم‌ها") {
            val spec = SocialMediaEngine.getStrategyCard(socialPlat)
            SocialMediaEngine.PLATFORMS.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    row.forEach { p -> StudioChip(p.name.substringBefore(" "), Modifier.weight(1f), active = socialPlat == p.id) { socialPlat = p.id } }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("نسبت: ${spec.aspect} | مدت بهینه: ${spec.bestDuration}\nزمان طلایی (تهران): ${spec.bestTimesTehran}\nالگوریتم: ${spec.algorithmSignals}", color = Color(0xFFD9F1FF), fontSize = 10.8.sp, lineHeight = 16.sp)
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(value = draftPost, onValueChange = { draftPost = it }, placeholder = { Text("پیش‌نویس کپشن / پست / اسکریپت...", color = Color(0x88CCE6FF)) }, minLines = 2, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                StudioChip("📤 ارسال به اپ", Modifier.weight(1f), active = true) {
                    if (draftPost.isNotBlank()) SocialMediaEngine.shareDraft(ctx, socialPlat, draftPost)
                }
                StudioChip("📨 پست کانال تلگرام", Modifier.weight(1f)) {
                    if (draftPost.isNotBlank()) Thread {
                        val r = SocialMediaEngine.postToTelegramChannelSync(vault.telegramBotToken, vault.telegramChatId, draftPost)
                        PariesRuntimeState.pushTranscript("sys", r.second)
                    }.start()
                }
            }
            Text("نکته: اتوماسیون گروهی فالو/آنفالو/لایک برای جلوگیری از بن اکانت پشتیبانی نمی‌شود.", color = Color(0xFFFFD6A5), fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
        }

        // ---------- 3) 3-Tier Technical AI Memory Viewer ----------
        StudioCard("🧠 حافظه سه‌لایه هوش مصنوعی (کوتاه‌مدت · بلندمدت · برداری)") {
            Text(
                "کوتاه‌مدت: ${memStats.optInt("short_term_turns")} نوبت | بلندمدت: ${memStats.optInt("long_term_memories")} خاطره | بردار Embedding: ${memStats.optInt("vector_embedded_count")}",
                color = Color(0xFF93E5FF), fontSize = 11.sp
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(value = memKey, onValueChange = { memKey = it }, singleLine = true, placeholder = { Text("کلید (مثلاً شغل)", color = Color(0x88CCE6FF), fontSize = 11.sp) }, modifier = Modifier.weight(1f))
                OutlinedTextField(value = memVal, onValueChange = { memVal = it }, singleLine = true, placeholder = { Text("مقدار...", color = Color(0x88CCE6FF), fontSize = 11.sp) }, modifier = Modifier.weight(1.3f))
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                StudioChip("✓ ذخیره + بردار", Modifier.weight(1f), active = true) {
                    if (memVal.isNotBlank()) {
                        val k = memKey.ifBlank { "note_${System.currentTimeMillis() % 10000}" }
                        val v = memVal
                        memory.saveMemory(k, v, "user", 8)
                        memKey = ""; memVal = ""
                        memories = memory.listMemories(30); memStats = memory.statsJson()
                        Thread {
                            GeminiStudioClient.embedTextSync(vault, "$k: $v")?.let { vec ->
                                memory.updateEmbedding(k, vec)
                                memories = memory.listMemories(30); memStats = memory.statsJson()
                            }
                        }.start()
                    }
                }
                StudioChip("🗑 پاکسازی حافظه", Modifier.weight(1f)) {
                    memory.clearAllMemories()
                    memories = emptyList(); memStats = memory.statsJson()
                }
            }
            memories.take(10).forEach { m ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x33041326)).padding(8.dp)
                ) {
                    Text("${if (m.hasEmbedding) "🧬" else "📝"} ${m.key}: ${m.value.take(70)}", color = Color.White, fontSize = 10.5.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("×", color = Color(0xFFFF6B8A), fontSize = 14.sp, modifier = Modifier.clickable {
                        memory.deleteMemory(m.key)
                        memories = memory.listMemories(30); memStats = memory.statsJson()
                    }.padding(horizontal = 6.dp))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun StudioCard(title: String, content: @Composable ColumnScope.() -> Unit) {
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
private fun StudioChip(text: String, modifier: Modifier = Modifier, active: Boolean = false, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) Color(0xFF00E5FF) else Color(0x33FFFFFF))
            .border(1.dp, if (active) Color(0xFF00E5FF) else Color(0x66A5F3FC), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 5.dp, vertical = 8.dp)
    ) {
        Text(
            text,
            color = if (active) Color(0xFF041019) else Color.White,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}
