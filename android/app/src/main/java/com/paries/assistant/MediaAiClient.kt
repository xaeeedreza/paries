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
        onDone: (MediaAiResult) -> Unit
    ) {
        Thread {
            val provider = vault.aiProvider
            val useOpenAi = (provider == "openai" && vault.openAiKey.isNotBlank()) ||
                (provider == "auto" && vault.apiKey.isBlank() && vault.openAiKey.isNotBlank())

            if (useOpenAi) {
                onDone(callOpenAi(vault.openAiKey, prompt, attachmentBytes, attachmentMime, attachmentName))
            } else if (vault.apiKey.isNotBlank()) {
                val res = callGemini(vault.apiKey, prompt, attachmentBytes, attachmentMime, attachmentName)
                if (!res.ok && provider == "auto" && vault.openAiKey.isNotBlank()) {
                    onDone(callOpenAi(vault.openAiKey, prompt, attachmentBytes, attachmentMime, attachmentName))
                } else {
                    onDone(res)
                }
            } else {
                onDone(MediaAiResult(false, "هیچ کلید API (Gemini یا OpenAI) تنظیم نشده است."))
            }
        }.start()
    }

    private fun callGemini(key: String, prompt: String, bytes: ByteArray?, mime: String?, name: String?): MediaAiResult {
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
        parts.put(JSONObject().put("text", prompt.ifBlank { "این فایل/رسانه را دقیق و به فارسی تحلیل کن." }))
        val payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        val models = listOf("gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash")
        var lastErr = "خطای نامشخص"
        for (m in models) {
            try {
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent")
                    .addHeader("x-goog-api-key", key)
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

    private fun callOpenAi(key: String, prompt: String, bytes: ByteArray?, mime: String?, name: String?): MediaAiResult {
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
            val req = Request.Builder()
                .url("https://api.openai.com/v1/chat/completions")
                .addHeader("Authorization", "Bearer $key")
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
            if (vault.openAiKey.isNotBlank() && (vault.aiProvider == "openai" || vault.apiKey.isBlank())) {
                val r = generateImageOpenAi(ctx, vault.openAiKey, prompt)
                if (r.ok || vault.apiKey.isBlank()) { onDone(r); return@Thread }
            }
            if (vault.apiKey.isNotBlank()) {
                val r = generateImageGemini(ctx, vault.apiKey, prompt)
                if (r.ok) { onDone(r); return@Thread }
                if (vault.openAiKey.isNotBlank()) {
                    onDone(generateImageOpenAi(ctx, vault.openAiKey, prompt))
                    return@Thread
                }
                onDone(r); return@Thread
            }
            onDone(MediaAiResult(false, "برای تولید تصویر، کلید Gemini یا OpenAI لازم است."))
        }.start()
    }

    private fun generateImageGemini(ctx: Context, key: String, prompt: String): MediaAiResult {
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT")))
        val models = listOf("gemini-3.1-flash-lite-image", "gemini-2.5-flash-image")
        var lastErr = "تولید تصویر با Gemini ناموفق بود."
        for (m in models) {
            try {
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent")
                    .addHeader("x-goog-api-key", key)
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

    private fun generateImageOpenAi(ctx: Context, key: String, prompt: String): MediaAiResult {
        val body = JSONObject().put("model", "gpt-image-1").put("prompt", prompt).put("size", "1024x1024")
        return try {
            val req = Request.Builder()
                .url("https://api.openai.com/v1/images/generations")
                .addHeader("Authorization", "Bearer $key")
                .post(body.toString().toRequestBody(jsonType))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return MediaAiResult(false, "OpenAI Image HTTP ${resp.code}: ${raw.take(180)}", provider = "ChatGPT")
                val data0 = JSONObject(raw).getJSONArray("data").getJSONObject(0)
                val b64 = data0.optString("b64_json")
                if (b64.isNotEmpty()) {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val saved = saveToPictures(ctx, bytes, "png")
                    return MediaAiResult(true, "تصویر با ChatGPT ساخته و ذخیره شد ($saved)", bmp, saved, "OpenAI · gpt-image-1")
                }
                MediaAiResult(false, "پاسخ تصویر بدون بایت خام بود.", provider = "ChatGPT")
            }
        } catch (t: Throwable) {
            MediaAiResult(false, "خطای تولید تصویر OpenAI: ${t.message}", provider = "ChatGPT")
        }
    }

    fun generateVideo(vault: VaultStore, prompt: String, onDone: (MediaAiResult) -> Unit) {
        Thread {
            if (vault.apiKey.isBlank()) {
                onDone(MediaAiResult(false, "برای تولید ویدیو کلید Gemini فعال (با دسترسی Veo/Omni) لازم است."))
                return@Thread
            }
            val payload = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("VIDEO")))
            try {
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-omni-1.2-flash:generateContent")
                    .addHeader("x-goog-api-key", vault.apiKey)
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
