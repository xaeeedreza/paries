package com.paries.assistant

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class MediaAiResult(
    val ok: Boolean,
    val text: String,
    val imageBitmap: Bitmap? = null,
    val savedPath: String? = null,
    val provider: String = ""
)

object MediaAiClient {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    fun testRelay(relayUrl: String, relayToken: String, onDone: (Boolean, String) -> Unit) {
        val base = relayUrl.trim().trimEnd('/')
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            onDone(false, "آدرس Cloudflare Worker باید با https:// شروع شود.")
            return
        }
        val tok = relayToken.trim()
        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val req = Request.Builder().url("$base/health").get().build()
                http.newCall(req).execute().use { resp ->
                    val ms = System.currentTimeMillis() - t0
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        onDone(false, "Relay HTTP ${resp.code} (${ms}ms)")
                        return@Thread
                    }
                    val j = JSONObject(body)
                    val gCount = j.optInt("geminiKeyCount", 0)
                    val oai = j.optBoolean("openaiConfigured", false)
                    val colo = j.optString("cfColo", "?")
                    if (tok.isEmpty()) {
                        PariesRuntimeState.pushDiag("RELAY HEALTH OK (${ms}ms) colo=$colo (توکن وارد نشده)")
                        onDone(false, "Relay در دسترس (${ms}ms · $colo) اما RELAY_TOKEN خالی است!")
                        return@Thread
                    }
                    val authReq = Request.Builder()
                        .url("$base/gemini/v1beta/models?pageSize=1")
                        .addHeader("X-Paries-Token", tok)
                        .get()
                        .build()
                    http.newCall(authReq).execute().use { ar ->
                        val totalMs = System.currentTimeMillis() - t0
                        if (ar.code == 401) {
                            PariesRuntimeState.pushDiag("RELAY AUTH FAIL HTTP 401 (${totalMs}ms)")
                            onDone(false, "آدرس درست است اما RELAY_TOKEN اشتباه است (HTTP 401)!")
                            return@Thread
                        }
                        if (!ar.isSuccessful) {
                            PariesRuntimeState.pushDiag("RELAY UPSTREAM HTTP ${ar.code} (${totalMs}ms)")
                            onDone(false, "Relay متصل ($colo) ولی پاسخ Gemini: HTTP ${ar.code} (${totalMs}ms)")
                            return@Thread
                        }
                        val slot = ar.header("X-Paries-Key-Slot") ?: "1"
                        PariesRuntimeState.pushDiag("RELAY FULL OK (${totalMs}ms) colo=$colo slot=$slot geminiKeys=$gCount openai=$oai")
                        onDone(true, "✓ Relay + توکن تأیید شد (${totalMs}ms · $colo · کلید #$slot از $gCount · OpenAI: ${if (oai) "✓" else "✗"})")
                    }
                }
            } catch (t: Throwable) {
                onDone(false, "خطای اتصال به Relay: ${t.message}")
            }
        }.start()
    }

    private fun geminiEndpoint(vault: VaultStore, path: String): Pair<String, Pair<String, String>> {
        val relay = vault.relayUrl.trim().trimEnd('/')
        return if (vault.useRelay && relay.isNotEmpty()) {
            "$relay/gemini$path" to ("X-Paries-Token" to vault.relayToken.trim())
        } else {
            "https://generativelanguage.googleapis.com$path" to ("x-goog-api-key" to vault.apiKey.trim())
        }
    }

    private fun openAiEndpoint(vault: VaultStore, path: String): Pair<String, Pair<String, String>> {
        val relay = vault.relayUrl.trim().trimEnd('/')
        return if (vault.useRelay && relay.isNotEmpty()) {
            "$relay/openai$path" to ("X-Paries-Token" to vault.relayToken.trim())
        } else {
            "https://api.openai.com$path" to ("Authorization" to "Bearer ${vault.openAiKey.trim()}")
        }
    }

    private fun claudeEndpoint(vault: VaultStore, path: String): Pair<String, Map<String, String>> {
        val relay = vault.relayUrl.trim().trimEnd('/')
        val hdrs = mutableMapOf("anthropic-version" to "2023-06-01")
        return if (vault.useRelay && relay.isNotEmpty()) {
            hdrs["X-Paries-Token"] = vault.relayToken.trim()
            if (vault.claudeApiKey.isNotBlank()) hdrs["x-api-key"] = vault.claudeApiKey.trim()
            "$relay/claude$path" to hdrs
        } else {
            hdrs["x-api-key"] = vault.claudeApiKey.trim()
            "https://api.anthropic.com$path" to hdrs
        }
    }

    fun testClaudeKey(vault: VaultStore, rawKey: String, model: String = "claude-sonnet-4-5", onDone: (Boolean, String) -> Unit) {
        val key = rawKey.trim()
        val relayReady = vault.useRelay && vault.relayUrl.isNotBlank()
        if (!relayReady && (key.length < 15 || key.any { it.isWhitespace() })) {
            onDone(false, "فرمت کلید Claude نامعتبر است (با sk-ant- شروع می‌شود).")
            return
        }
        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val tmp = JSONObject()
                    .put("model", model.ifBlank { "claude-sonnet-4-5" })
                    .put("max_tokens", 16)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "OK")))
                val relay = vault.relayUrl.trim().trimEnd('/')
                val url = if (relayReady) "$relay/claude/v1/messages" else "https://api.anthropic.com/v1/messages"
                val rb = Request.Builder().url(url).addHeader("anthropic-version", "2023-06-01")
                if (relayReady) rb.addHeader("X-Paries-Token", vault.relayToken.trim())
                if (key.isNotBlank()) rb.addHeader("x-api-key", key)
                http.newCall(rb.post(tmp.toString().toRequestBody(jsonType)).build()).execute().use { resp ->
                    val ms = System.currentTimeMillis() - t0
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        PariesRuntimeState.pushDiag("CLAUDE TEST FAIL HTTP ${resp.code}: ${body.take(160)}")
                        onDone(false, "Claude HTTP ${resp.code} (${ms}ms): ${body.take(130)}")
                        return@Thread
                    }
                    PariesRuntimeState.pushDiag("CLAUDE TEST OK HTTP 200 (${ms}ms) model=$model")
                    onDone(true, "✓ Claude متصل شد (${ms}ms) · $model")
                }
            } catch (t: Throwable) {
                onDone(false, "خطای شبکه Claude: ${t.message}")
            }
        }.start()
    }

    fun testOpenAiKey(rawKey: String, onDone: (Boolean, String) -> Unit) {
        val key = rawKey.trim()
        if (key.length < 15 || key.any { it.isWhitespace() }) {
            onDone(false, "فرمت کلید OpenAI نامعتبر است (معمولاً با sk- شروع می‌شود).")
            return
        }
        Thread {
            val t0 = System.currentTimeMillis()
            try {
                val req = Request.Builder()
                    .url("https://api.openai.com/v1/models")
                    .addHeader("Authorization", "Bearer $key")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    val ms = System.currentTimeMillis() - t0
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        PariesRuntimeState.pushDiag("OPENAI TEST FAIL HTTP ${resp.code}: ${body.take(160)}")
                        onDone(false, "HTTP ${resp.code} (${ms}ms) — کلید یا سهمیه OpenAI نامعتبر است.")
                        return@Thread
                    }
                    val count = try { JSONObject(body).optJSONArray("data")?.length() ?: 0 } catch (_: Throwable) { 0 }
                    PariesRuntimeState.pushDiag("OPENAI TEST OK HTTP 200 (${ms}ms) models=$count")
                    onDone(true, "ChatGPT متصل (${ms}ms) · $count مدل فعال ✓")
                }
            } catch (t: Throwable) {
                PariesRuntimeState.pushDiag("OPENAI TEST ERR: ${t.message}")
                onDone(false, "خطای شبکه OpenAI: ${t.message} — VPN را بررسی کنید.")
            }
        }.start()
    }

    fun analyzeOrChat(
        vault: VaultStore,
        prompt: String,
        attachmentBytes: ByteArray?,
        attachmentMime: String?,
        attachmentName: String?,
        forceProvider: String? = null,
        onDone: (MediaAiResult) -> Unit
    ) {
        Thread {
            val provider = forceProvider ?: vault.aiProvider
            val hasGem = vault.apiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
            val hasOai = vault.openAiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
            val hasClaude = vault.claudeApiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())
            val skillHint = SkillsPluginsStore.buildActiveSkillsPrompt(vault)
            val fullPrompt = if (skillHint.isNotBlank()) "$prompt\n$skillHint" else prompt

            if (provider == "claude" && hasClaude) {
                onDone(callClaude(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName))
                return@Thread
            }
            // Native audio/video attachments ALWAYS route directly to Gemini multimodal (NOT text STT or OpenAI text-only!)
            val isNativeAudioOrVideo = !attachmentMime.isNullOrBlank() && (attachmentMime.startsWith("audio/") || attachmentMime.startsWith("video/"))
            if (isNativeAudioOrVideo && hasGem) {
                onDone(callGemini(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName))
                return@Thread
            }
            val useOpenAi = (provider == "openai" && hasOai) || (provider == "auto" && !hasGem && hasOai)

            if (useOpenAi) {
                onDone(callOpenAi(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName))
            } else if (hasGem) {
                val res = callGemini(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName)
                if (!res.ok && provider == "auto" && hasClaude && vault.claudeApiKey.isNotBlank()) {
                    onDone(callClaude(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName))
                } else if (!res.ok && provider == "auto" && hasOai) {
                    onDone(callOpenAi(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName))
                } else {
                    onDone(res)
                }
            } else if (hasClaude) {
                onDone(callClaude(vault, fullPrompt, attachmentBytes, attachmentMime, attachmentName))
            } else {
                onDone(MediaAiResult(false, "هیچ کلید API یا Cloudflare Relay تنظیم نشده است."))
            }
        }.start()
    }

    private fun callClaude(vault: VaultStore, prompt: String, bytes: ByteArray?, mime: String?, name: String?): MediaAiResult {
        val content = JSONArray()
        var effectivePrompt = prompt.ifBlank { "این محتوا را دقیق و به فارسی تحلیل کن." }
        if (bytes != null && bytes.isNotEmpty() && !mime.isNullOrBlank()) {
            if (mime.startsWith("image/") && bytes.size < 5 * 1024 * 1024) {
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                content.put(
                    JSONObject().put("type", "image").put(
                        "source",
                        JSONObject().put("type", "base64").put("media_type", mime).put("data", b64)
                    )
                )
            } else if (mime.startsWith("text/") || mime.contains("json") || (name != null && isCodeExt(name))) {
                val textBody = String(bytes.take(30_000).toByteArray(), Charsets.UTF_8)
                effectivePrompt = "Attached file (${name ?: "file"}):\n```\n$textBody\n```\n\n$effectivePrompt"
            }
        }
        content.put(JSONObject().put("type", "text").put("text", effectivePrompt))
        val model = vault.claudeModel.ifBlank { "claude-sonnet-4-5" }
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        return try {
            val (url, hdrs) = claudeEndpoint(vault, "/v1/messages")
            val rb = Request.Builder().url(url)
            hdrs.forEach { (k, v) -> rb.addHeader(k, v) }
            http.newCall(rb.post(body.toString().toRequestBody(jsonType)).build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return MediaAiResult(false, "Claude HTTP ${resp.code}: ${raw.take(200)}", provider = "Claude")
                }
                val arr = JSONObject(raw).optJSONArray("content") ?: JSONArray()
                val txt = (0 until arr.length()).mapNotNull {
                    val o = arr.getJSONObject(it)
                    if (o.optString("type") == "text") o.optString("text") else null
                }.joinToString("\n")
                MediaAiResult(true, txt, provider = "Claude · $model")
            }
        } catch (t: Throwable) {
            MediaAiResult(false, "خطای شبکه Claude: ${t.message}", provider = "Claude")
        }
    }

    private fun callGemini(vault: VaultStore, prompt: String, bytes: ByteArray?, mime: String?, name: String?): MediaAiResult {
        val parts = JSONArray()
        if (bytes != null && bytes.isNotEmpty() && !mime.isNullOrBlank()) {
            if (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") || mime.contains("javascript") || mime.contains("python") || (name != null && isCodeExt(name))) {
                val textBody = String(bytes.take(24_000).toByteArray(), Charsets.UTF_8)
                parts.put(JSONObject().put("text", "Attached file (${name ?: "file"}):\n```\n$textBody\n```"))
            } else {
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", mime).put("data", b64)))
            }
        }
        parts.put(JSONObject().put("text", prompt.ifBlank { "این صدا/تصویر/فایل را مستقیماً درک و به فارسی دقیق تحلیل کن." }))
        val payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        val models = listOf(vault.geminiModel, "gemini-4-neon", "gemini-4-helium", "gemini-4-carbon", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.5-flash").filter { it.isNotBlank() }.distinct()
        var lastErr = "خطای نامشخص"
        for (m in models) {
            try {
                val (url, hdr) = geminiEndpoint(vault, "/v1beta/models/$m:generateContent")
                val req = Request.Builder()
                    .url(url)
                    .addHeader(hdr.first, hdr.second)
                    .post(payload.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"
                        return@use
                    }
                    val txt = extractGeminiText(raw)
                    if (txt.isNotBlank()) return MediaAiResult(true, txt, provider = "Gemini · $m")
                }
            } catch (t: Throwable) {
                lastErr = "خطای شبکه ($m): ${t.message}"
            }
        }
        return MediaAiResult(false, lastErr, provider = "Gemini")
    }

    private fun callOpenAi(vault: VaultStore, prompt: String, bytes: ByteArray?, mime: String?, name: String?): MediaAiResult {
        val content = JSONArray()
        var effectivePrompt = prompt.ifBlank { "این محتوا را دقیق و به فارسی تحلیل کن." }
        if (bytes != null && bytes.isNotEmpty() && !mime.isNullOrBlank()) {
            if (mime.startsWith("image/")) {
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                content.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:$mime;base64,$b64")))
            } else if (mime.startsWith("text/") || mime.contains("json") || (name != null && isCodeExt(name))) {
                val textBody = String(bytes.take(24_000).toByteArray(), Charsets.UTF_8)
                effectivePrompt = "Attached file (${name ?: "file"}):\n```\n$textBody\n```\n\n$effectivePrompt"
            } else {
                effectivePrompt = "(توجه: ChatGPT در این مسیر فقط تصویر/متن را می‌پذیرد؛ برای تحلیل مستقیم ویدیو/صدا، Gemini را انتخاب کنید.)\n$effectivePrompt"
            }
        }
        content.put(JSONObject().put("type", "text").put("text", effectivePrompt))
        val body = JSONObject()
            .put("model", "gpt-4o-mini")
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        return try {
            val (url, hdr) = openAiEndpoint(vault, "/v1/chat/completions")
            val req = Request.Builder()
                .url(url)
                .addHeader(hdr.first, hdr.second)
                .post(body.toString().toRequestBody(jsonType))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return MediaAiResult(false, "OpenAI HTTP ${resp.code}: ${raw.take(180)}", provider = "ChatGPT")
                }
                val txt = JSONObject(raw).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
                MediaAiResult(true, txt, provider = "ChatGPT · gpt-4o-mini")
            }
        } catch (t: Throwable) {
            MediaAiResult(false, "خطای شبکه OpenAI: ${t.message}", provider = "ChatGPT")
        }
    }

    fun generateImage(ctx: Context, vault: VaultStore, prompt: String, onDone: (MediaAiResult) -> Unit) {
        Thread {
            val relayReady = vault.useRelay && vault.relayUrl.isNotBlank()
            val canOpenAi = relayReady || vault.openAiKey.isNotBlank()
            val canGemini = relayReady || vault.apiKey.isNotBlank()
            if (canOpenAi && (vault.aiProvider == "openai" || !canGemini)) {
                val r = generateImageOpenAi(ctx, vault, prompt)
                if (r.ok || !canGemini) { onDone(r); return@Thread }
            }
            if (canGemini) {
                val r = generateImageGemini(ctx, vault, prompt)
                if (r.ok) { onDone(r); return@Thread }
                if (canOpenAi) {
                    onDone(generateImageOpenAi(ctx, vault, prompt))
                    return@Thread
                }
                onDone(r); return@Thread
            }
            onDone(MediaAiResult(false, "برای تولید تصویر، کلید Gemini یا OpenAI (یا Cloudflare Relay) لازم است."))
        }.start()
    }

    private fun generateImageGemini(ctx: Context, vault: VaultStore, prompt: String): MediaAiResult {
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT")))
        val models = listOf("gemini-3.1-flash-lite-image", "gemini-2.5-flash-image")
        var lastErr = "تولید تصویر با Gemini ناموفق بود."
        for (m in models) {
            try {
                val (url, hdr) = geminiEndpoint(vault, "/v1beta/models/$m:generateContent")
                val req = Request.Builder()
                    .url(url)
                    .addHeader(hdr.first, hdr.second)
                    .post(payload.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"
                        return@use
                    }
                    val imgBytes = extractGeminiImage(raw)
                    if (imgBytes != null) {
                        val bmp = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size)
                        val saved = saveToPictures(ctx, imgBytes, "png")
                        return MediaAiResult(true, "تصویر ساخته و در گالری ذخیره شد ($saved)", bmp, saved, "Gemini · $m")
                    }
                }
            } catch (t: Throwable) {
                lastErr = "خطای شبکه ($m): ${t.message}"
            }
        }
        return MediaAiResult(false, lastErr, provider = "Gemini")
    }

    private fun generateImageOpenAi(ctx: Context, vault: VaultStore, prompt: String): MediaAiResult {
        var lastErr = "تولید تصویر OpenAI ناموفق بود."
        for (model in listOf("gpt-image-2.5-flare", "gpt-image-2", "gpt-image-1")) {
            val body = JSONObject().put("model", model).put("prompt", prompt).put("size", "1024x1024")
            try {
                val (url, hdr) = openAiEndpoint(vault, "/v1/images/generations")
                val req = Request.Builder()
                    .url(url)
                    .addHeader(hdr.first, hdr.second)
                    .post(body.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) { lastErr = "OpenAI Image HTTP ${resp.code} ($model): ${raw.take(150)}"; return@use }
                    val data0 = JSONObject(raw).getJSONArray("data").getJSONObject(0)
                    val b64 = data0.optString("b64_json")
                    if (b64.isNotEmpty()) {
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        val saved = saveToPictures(ctx, bytes, "png")
                        return MediaAiResult(true, "تصویر با ChatGPT ($model) ساخته و ذخیره شد ($saved)", bmp, saved, "OpenAI · $model")
                    }
                }
            } catch (t: Throwable) {
                lastErr = "خطای تولید تصویر OpenAI ($model): ${t.message}"
            }
        }
        return MediaAiResult(false, lastErr, provider = "ChatGPT")
    }

    fun generateVideo(vault: VaultStore, prompt: String, onDone: (MediaAiResult) -> Unit) {
        Thread {
            val relayReady = vault.useRelay && vault.relayUrl.isNotBlank()
            if (vault.apiKey.isBlank() && !relayReady) {
                onDone(MediaAiResult(false, "برای تولید ویدیو کلید Gemini فعال (با دسترسی Veo/Omni) یا Cloudflare Relay لازم است."))
                return@Thread
            }
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("VIDEO")))
            try {
                val (url, hdr) = geminiEndpoint(vault, "/v1beta/models/gemini-omni-1.2-flash:generateContent")
                val req = Request.Builder()
                    .url(url)
                    .addHeader(hdr.first, hdr.second)
                    .post(payload.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        onDone(MediaAiResult(false, "تولید ویدیو HTTP ${resp.code}: ${GeminiLiveClient.diagnoseError(resp.code, raw)}", provider = "Gemini Video"))
                        return@use
                    }
                    onDone(MediaAiResult(true, "درخواست ویدیو پاسخ گرفت: ${raw.take(240)}", provider = "Gemini Video"))
                }
            } catch (t: Throwable) {
                onDone(MediaAiResult(false, "خطای تولید ویدیو: ${t.message}", provider = "Gemini Video"))
            }
        }.start()
    }

    fun saveTextFile(ctx: Context, filename: String, content: String): String {
        val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "paries_output.txt" }
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "Paries").apply { mkdirs() }
        val f = File(dir, safeName)
        f.writeText(content, Charsets.UTF_8)
        return f.absolutePath
    }

    private fun saveToPictures(ctx: Context, bytes: ByteArray, ext: String): String {
        val name = "Paries_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.$ext"
        return try {
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/$ext")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Paries")
                }
            }
            val uri: Uri? = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                "Pictures/Paries/$name"
            } else name
        } catch (_: Throwable) {
            val f = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), name)
            f.writeBytes(bytes)
            f.absolutePath
        }
    }

    private fun extractGeminiText(raw: String): String = try {
        val parts = JSONObject(raw).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        (0 until parts.length()).mapNotNull { parts.getJSONObject(it).optString("text").takeIf { t -> t.isNotEmpty() } }.joinToString("\n")
    } catch (_: Throwable) { "" }

    private fun extractGeminiImage(raw: String): ByteArray? {
        return try {
            val parts = JSONObject(raw).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                val id = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data")
                val b64 = id?.optString("data").orEmpty()
                if (b64.isNotEmpty()) return Base64.decode(b64, Base64.DEFAULT)
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isCodeExt(name: String): Boolean =
        listOf(".kt", ".java", ".cs", ".py", ".js", ".ts", ".html", ".css", ".json", ".xml", ".md", ".txt", ".sql", ".sh", ".ps1", ".yaml", ".yml")
            .any { name.lowercase().endsWith(it) }
}
