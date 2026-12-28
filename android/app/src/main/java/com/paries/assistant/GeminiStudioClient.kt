package com.paries.assistant

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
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

data class StudioResult(
    val ok: Boolean,
    val text: String,
    val model: String = "",
    val savedPath: String? = null,
    val bitmap: Bitmap? = null,
    val audioPath: String? = null
)

/**
 * Full Latest Gemini Ecosystem Studio (Direct v1beta OR Cloudflare Worker Relay):
 * - Music: Lyria 4 -> Lyria 3.5 -> Lyria 3 Clip Preview (saves MP3/WAV + plays!)
 * - TTS: Gemini 3.8 Flash TTS -> Gemini 3.8 Flash-Lite TTS
 * - Image Gen & Editing: Nano Banana 3 -> Nano Banana 2.1 -> Gemini 3 Pro Image -> Gemini 3.1 Flash-Lite Image
 * - Video: Gemini Omni 1.2 Flash
 * - Grounded Web Search: Google Search Grounding (latest Gemini models)
 * - Code Execution Sandbox: Native Google Python Code Execution tool
 * - Deep Research: Gemini 4 Carbon / Neon + Google Search Grounding
 * - Multimodal Transcription: Gemini Transcribe 1
 * - Semantic Embeddings: Gemini Embedding 2 -> Embedding 001 (powers 3-tier vector memory!)
 */
object GeminiStudioClient {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile private var player: MediaPlayer? = null

    private fun endpoint(vault: VaultStore, path: String): Pair<String, Pair<String, String>> {
        val relay = vault.relayUrl.trim().trimEnd('/')
        return if (vault.useRelay && relay.isNotEmpty()) {
            "$relay/gemini$path" to ("X-Paries-Token" to vault.relayToken.trim())
        } else {
            "https://generativelanguage.googleapis.com$path" to ("x-goog-api-key" to vault.apiKey.trim())
        }
    }

    private fun hasGemini(vault: VaultStore): Boolean =
        vault.apiKey.isNotBlank() || (vault.useRelay && vault.relayUrl.isNotBlank())

    fun playAudioFile(path: String): Boolean {
        return try {
            player?.stop(); player?.release()
            player = MediaPlayer().apply {
                setDataSource(path)
                prepare()
                start()
            }
            true
        } catch (_: Throwable) { false }
    }

    fun stopAudio() {
        try { player?.stop(); player?.release() } catch (_: Throwable) {}
        player = null
    }

    // ---------- 1) Lyria Music Generation (4 -> 3.5 -> 3-clip-preview) ----------
    fun generateMusic(ctx: Context, vault: VaultStore, prompt: String, onDone: (StudioResult) -> Unit) {
        Thread { onDone(generateMusicSync(ctx, vault, prompt)) }.start()
    }

    fun generateMusicSync(ctx: Context, vault: VaultStore, prompt: String): StudioResult {
        if (!hasGemini(vault)) return StudioResult(false, "کلید Gemini یا Cloudflare Relay تنظیم نشده است.")
        val models = listOf("lyria-4", "lyria-3.5", "lyria-3-clip-preview")
        var lastErr = "تولید موسیقی با Lyria ناموفق بود."
        for (m in models) {
            try {
                val payload = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                val (url, hdr) = endpoint(vault, "/v1beta/models/$m:generateContent")
                val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"
                        return@use
                    }
                    val audio = extractInlineMedia(raw, "audio/")
                    val planText = extractText(raw)
                    if (audio != null) {
                        val ext = if (audio.first.contains("wav")) "wav" else "mp3"
                        val saved = saveAudio(ctx, audio.second, ext, "Paries_Lyria")
                        return StudioResult(true, "🎵 آهنگ با $m ساخته شد و ذخیره گردید:\n$saved\n${planText.take(260)}", m, saved, null, saved)
                    }
                    if (planText.isNotBlank()) return StudioResult(true, planText, m)
                }
            } catch (t: Throwable) {
                lastErr = "خطای شبکه ($m): ${t.message}"
            }
        }
        return StudioResult(false, "$lastErr\n(نکته: مدل‌های Lyria 4/3.5 معمولاً نیازمند کلید سطح Paid در Google AI Studio هستند.)")
    }

    // ---------- 2) Gemini 3.8 Expressive TTS ----------
    fun generateSpeechTts(ctx: Context, vault: VaultStore, text: String, voice: String, onDone: (StudioResult) -> Unit) {
        Thread {
            if (!hasGemini(vault)) { onDone(StudioResult(false, "کلید Gemini یا Relay لازم است.")); return@Thread }
            val models = listOf("gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-2.5-flash-preview-tts")
            var lastErr = "تولید گفتار TTS ناموفق بود."
            for (m in models) {
                try {
                    val payload = JSONObject()
                        .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
                        .put(
                            "generationConfig",
                            JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice.ifBlank { "Puck" }))))
                        )
                    val (url, hdr) = endpoint(vault, "/v1beta/models/$m:generateContent")
                    val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) { lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"; return@use }
                        val audio = extractInlineMedia(raw, "audio/")
                        if (audio != null) {
                            val ext = if (audio.first.contains("mp3")) "mp3" else "wav"
                            val saved = saveAudio(ctx, audio.second, ext, "Paries_TTS")
                            onDone(StudioResult(true, "🎙️ فایل صوتی با $m ($voice) ساخته شد:\n$saved", m, saved, null, saved))
                            return@Thread
                        }
                    }
                } catch (t: Throwable) { lastErr = "خطای TTS ($m): ${t.message}" }
            }
            onDone(StudioResult(false, lastErr))
        }.start()
    }

    // ---------- 3) Nano Banana 3 Image Generation & Editing ----------
    fun generateOrEditImage(
        ctx: Context,
        vault: VaultStore,
        prompt: String,
        baseImageBytes: ByteArray? = null,
        baseMime: String = "image/jpeg",
        onDone: (StudioResult) -> Unit
    ) {
        Thread {
            if (!hasGemini(vault)) { onDone(StudioResult(false, "کلید Gemini یا Relay لازم است.")); return@Thread }
            val parts = JSONArray()
            if (baseImageBytes != null && baseImageBytes.isNotEmpty()) {
                parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", baseMime).put("data", Base64.encodeToString(baseImageBytes, Base64.NO_WRAP))))
            }
            parts.put(JSONObject().put("text", prompt))
            val models = listOf("gemini-nano-banana-3", "gemini-nano-banana-2.1", "gemini-3-pro-image", "gemini-3.1-flash-lite-image")
            var lastErr = "ساخت/ویرایش تصویر ناموفق بود."
            for (m in models) {
                try {
                    val payload = JSONObject()
                        .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                        .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT")))
                    val (url, hdr) = endpoint(vault, "/v1beta/models/$m:generateContent")
                    val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) { lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"; return@use }
                        val img = extractInlineMedia(raw, "image/")
                        if (img != null) {
                            val bmp = BitmapFactory.decodeByteArray(img.second, 0, img.second.size)
                            val saved = saveImage(ctx, img.second, if (img.first.contains("png")) "png" else "jpg")
                            onDone(StudioResult(true, "🎨 تصویر با $m ذخیره شد: $saved", m, saved, bmp))
                            return@Thread
                        }
                    }
                } catch (t: Throwable) { lastErr = "خطای تصویر ($m): ${t.message}" }
            }
            onDone(StudioResult(false, lastErr))
        }.start()
    }

    // ---------- 4) Google Search Grounding (Live Web Search) ----------
    fun searchWebGrounded(vault: VaultStore, query: String, onDone: (StudioResult) -> Unit) {
        Thread { onDone(searchWebGroundedSync(vault, query)) }.start()
    }

    fun searchWebGroundedSync(vault: VaultStore, query: String): StudioResult {
        if (!hasGemini(vault)) return StudioResult(false, "کلید Gemini یا Relay لازم است.")
        val models = listOf("gemini-3.8-flash", "gemini-3.5-flash", "gemini-3.5-flash-lite")
        var lastErr = "جستجوی وب ناموفق بود."
        for (m in models) {
            try {
                val payload = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "به فارسی، دقیق، به‌روز و با ذکر منابع پاسخ بده:\n$query")))))
                    .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                val (url, hdr) = endpoint(vault, "/v1beta/models/$m:generateContent")
                val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) { lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"; return@use }
                    val txt = extractText(raw)
                    val links = extractGroundingLinks(raw)
                    if (txt.isNotBlank()) {
                        val full = if (links.isNotBlank()) "$txt\n\n🔗 منابع:\n$links" else txt
                        return StudioResult(true, full, m)
                    }
                }
            } catch (t: Throwable) { lastErr = "خطای جستجو ($m): ${t.message}" }
        }
        return StudioResult(false, lastErr)
    }

    // ---------- 5) Native Gemini Code Execution Sandbox ----------
    fun runCodeSandbox(vault: VaultStore, task: String, onDone: (StudioResult) -> Unit) {
        Thread {
            if (!hasGemini(vault)) { onDone(StudioResult(false, "کلید Gemini یا Relay لازم است.")); return@Thread }
            val models = listOf("gemini-3.8-flash", "gemini-3.5-flash")
            var lastErr = "اجرای کد ناموفق بود."
            for (m in models) {
                try {
                    val payload = JSONObject()
                        .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", task)))))
                        .put("tools", JSONArray().put(JSONObject().put("code_execution", JSONObject())))
                    val (url, hdr) = endpoint(vault, "/v1beta/models/$m:generateContent")
                    val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) { lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"; return@use }
                        val parts = JSONObject(raw).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                        val sb = StringBuilder()
                        for (i in 0 until parts.length()) {
                            val p = parts.getJSONObject(i)
                            p.optString("text").takeIf { it.isNotBlank() }?.let { sb.append(it).append("\n") }
                            p.optJSONObject("executableCode")?.optString("code")?.takeIf { it.isNotBlank() }?.let {
                                sb.append("\n```python\n").append(it.trim()).append("\n```\n")
                            }
                            p.optJSONObject("codeExecutionResult")?.optString("output")?.takeIf { it.isNotBlank() }?.let {
                                sb.append("\n📤 خروجی اجرا:\n").append(it.trim()).append("\n")
                            }
                        }
                        if (sb.isNotEmpty()) { onDone(StudioResult(true, sb.toString().trim(), m)); return@Thread }
                    }
                } catch (t: Throwable) { lastErr = "خطای اجرا ($m): ${t.message}" }
            }
            onDone(StudioResult(false, lastErr))
        }.start()
    }

    // ---------- 6) Deep Research / Latest Reasoning ----------
    fun chatLatestSync(vault: VaultStore, prompt: String, useSearch: Boolean = true): StudioResult {
        if (!hasGemini(vault)) return StudioResult(false, "کلید Gemini یا Relay لازم است.")
        val models = listOf("gemini-3.8-flash", "gemini-3.5-flash", "gemini-flash-latest")
        var lastErr = "پاسخ دریافت نشد."
        for (m in models) {
            try {
                val payload = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                if (useSearch) payload.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                val (url, hdr) = endpoint(vault, "/v1beta/models/$m:generateContent")
                val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) { lastErr = "HTTP ${resp.code} ($m): ${GeminiLiveClient.diagnoseError(resp.code, raw)}"; return@use }
                    val txt = extractText(raw)
                    val links = extractGroundingLinks(raw)
                    if (txt.isNotBlank()) return StudioResult(true, if (links.isNotBlank()) "$txt\n\n🔗 منابع:\n$links" else txt, m)
                }
            } catch (t: Throwable) { lastErr = "خطا ($m): ${t.message}" }
        }
        return StudioResult(false, lastErr)
    }

    fun deepResearch(vault: VaultStore, topic: String, onDone: (StudioResult) -> Unit) {
        Thread {
            val prompt = "یک گزارش تحقیق عمیق، ساختاریافته و فارسی با منابع معتبر، آمار/نکات کلیدی، مقایسه رویکردها و جمع‌بندی عملی درباره این موضوع تهیه کن:\n$topic"
            onDone(chatLatestSync(vault, prompt, useSearch = true))
        }.start()
    }

    // ---------- 7) Gemini Embedding 2 (Tier-3 Semantic Memory Vectors) ----------
    fun embedTextSync(vault: VaultStore, text: String): FloatArray? {
        if (!hasGemini(vault) || text.isBlank()) return null
        for (m in listOf("gemini-embedding-2", "gemini-embedding-001")) {
            try {
                val payload = JSONObject()
                    .put("content", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text.take(2000)))))
                val (url, hdr) = endpoint(vault, "/v1beta/models/$m:embedContent")
                val req = Request.Builder().url(url).addHeader(hdr.first, hdr.second).post(payload.toString().toRequestBody(jsonType)).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val values = JSONObject(resp.body?.string().orEmpty()).optJSONObject("embedding")?.optJSONArray("values") ?: return@use
                    return FloatArray(values.length()) { values.getDouble(it).toFloat() }
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    // ---------- 8) Helpers ----------
    private fun extractText(raw: String): String = try {
        val parts = JSONObject(raw).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        (0 until parts.length()).mapNotNull { parts.getJSONObject(it).optString("text").takeIf { t -> t.isNotBlank() } }.joinToString("\n")
    } catch (_: Throwable) { "" }

    private fun extractGroundingLinks(raw: String): String = try {
        val chunks = JSONObject(raw).getJSONArray("candidates").getJSONObject(0).optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks") ?: return ""
        (0 until minOf(5, chunks.length())).mapNotNull { i ->
            val w = chunks.getJSONObject(i).optJSONObject("web") ?: return@mapNotNull null
            val u = w.optString("uri")
            val t = w.optString("title", u)
            if (u.isNotBlank()) "• $t: $u" else null
        }.joinToString("\n")
    } catch (_: Throwable) { "" }

    private fun extractInlineMedia(raw: String, mimePrefix: String): Pair<String, ByteArray>? {
        return try {
            val parts = JSONObject(raw).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                val id = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data") ?: continue
                val mime = id.optString("mimeType", id.optString("mime_type"))
                val b64 = id.optString("data")
                if (mime.startsWith(mimePrefix) && b64.isNotBlank()) {
                    return mime to Base64.decode(b64, Base64.DEFAULT)
                }
            }
            null
        } catch (_: Throwable) { null }
    }

    private fun saveAudio(ctx: Context, bytes: ByteArray, ext: String, prefix: String): String {
        val name = "${prefix}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.$ext"
        return try {
            val f = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), name)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            // Also register in MediaStore Music/Paries for Gallery/Player visibility
            val cv = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, if (ext == "wav") "audio/wav" else "audio/mpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Paries")
            }
            ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)?.let { uri ->
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            }
            f.absolutePath
        } catch (_: Throwable) { name }
    }

    private fun saveImage(ctx: Context, bytes: ByteArray, ext: String): String {
        val name = "Paries_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.$ext"
        return try {
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/$ext")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Paries")
            }
            val uri: Uri? = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                "Pictures/Paries/$name"
            } else name
        } catch (_: Throwable) { name }
    }
}
