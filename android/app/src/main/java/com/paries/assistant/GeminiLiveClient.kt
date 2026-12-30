package com.paries.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val context: Context,
    private val vault: VaultStore,
    private val audio: AudioEngine,
    private val idempotency: IdempotencyGuard,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onToolExecute: (String, JSONObject) -> JSONObject,
    private val onFatalFailover: (String) -> Unit = {}
) {
    // Force HTTP/1.1 + high-ping resilient timeouts for mobile VPNs & laggy cellular links.
    private val client = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile var estimatedRttMs: Long = 0L
        private set

    fun recommendedFrameIntervalMs(): Long = when {
        estimatedRttMs > 450L || (ws?.queueSize() ?: 0L) > 48_000L -> 3800L
        estimatedRttMs > 200L -> 2400L
        else -> 1300L
    }

    fun recommendedJpegQuality(): Int = when {
        estimatedRttMs > 450L || (ws?.queueSize() ?: 0L) > 48_000L -> 36
        estimatedRttMs > 200L -> 48
        else -> 62
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTexts = ConcurrentLinkedQueue<String>()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var setupCompleted = false
    @Volatile private var userDisconnected = false
    @Volatile private var resumeHandle: String? = null
    @Volatile private var prevTurnText = ""
    @Volatile private var currTurnText = ""
    @Volatile private var lastModelEndMs = 0L
    private val recentModelHistory = ArrayDeque<String>()
    @Volatile private var hadNewInputOrTool = true
    @Volatile private var suppressAudio = false
    @Volatile private var reconnectAttempts = 0
    @Volatile private var connectStartMs = 0L

    private val watchdogRunnable = Runnable {
        if (!setupCompleted && ws != null && !userDisconnected) {
            val err = "زمان اتصال به پایان رسید (25s) — VPN یا دسترسی به Google API را بررسی کنید."
            PariesRuntimeState.pushDiag("TIMEOUT: $err")
            PariesRuntimeState.lastError.value = err
            userDisconnected = true
            try { ws?.cancel() } catch (_: Throwable) {}
            ws = null
            onStatus("error", "خطای اتصال (تایم‌اوت)")
        }
    }

    val isConnected: Boolean get() = ws != null && setupCompleted
    val isConnecting: Boolean get() = ws != null && !setupCompleted

    companion object {
        private val diagHttp = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()

        fun testApiKey(rawKey: String, onDone: (ok: Boolean, message: String) -> Unit) {
            val key = rawKey.trim()
            if (key.length < 12 || key.any { it.isWhitespace() }) {
                onDone(false, "فرمت کلید نامعتبر است (حداقل ۱۲ کاراکتر بدون فاصله؛ مثل AIza... یا AQ....)")
                return
            }
            Thread {
                val t0 = System.currentTimeMillis()
                try {
                    val req = Request.Builder()
                        .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
                        .addHeader("x-goog-api-key", key)
                        .get()
                        .build()
                    diagHttp.newCall(req).execute().use { resp ->
                        val ms = System.currentTimeMillis() - t0
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            val hint = diagnoseError(resp.code, body)
                            PariesRuntimeState.pushDiag("TEST FAIL HTTP ${resp.code} (${ms}ms): ${body.take(180)}")
                            onDone(false, "HTTP ${resp.code} (${ms}ms) — $hint")
                            return@Thread
                        }
                        val count = try { JSONObject(body).optJSONArray("models")?.length() ?: 0 } catch (_: Throwable) { 0 }
                        val hasLive = body.contains("gemini-4-live", ignoreCase = true)
                        PariesRuntimeState.pushDiag("TEST OK HTTP 200 (${ms}ms) models=$count live=$hasLive")
                        onDone(true, "متصل (${ms}ms) · $count مدل · Gemini 4 Live: ${if (hasLive) "✓" else "✗"}")
                    }
                } catch (t: Throwable) {
                    val ms = System.currentTimeMillis() - t0
                    val msg = "خطای شبکه (${ms}ms): ${t.javaClass.simpleName}: ${t.message ?: "no detail"}"
                    PariesRuntimeState.pushDiag("TEST ERR: $msg")
                    onDone(false, "$msg — VPN یا اینترنت را بررسی کنید.")
                }
            }.start()
        }

        fun diagnoseError(httpCode: Int?, raw: String): String {
            val l = raw.lowercase()
            return when {
                l.contains("user location is not supported") -> "محدودیت موقعیت جغرافیایی (IP ایران/VPN ناسازگار) — VPN را روی آمریکا/اروپا بگذارید."
                l.contains("api_key_invalid") || l.contains("api key not valid") || httpCode == 400 && l.contains("key") -> "کلید API نامعتبر یا ناقص است (کلید AIza... یا AQ.... را دوباره کپی کنید)."
                httpCode == 401 -> "احراز هویت رد شد (کلید اشتباه است)."
                httpCode == 403 || l.contains("permission") || l.contains("billing") -> "دسترسی کلید محدود یا Generative Language API غیرفعال است."
                httpCode == 429 || l.contains("quota") -> "سقف استفاده (Quota) پر شده است."
                l.contains("timeout") || l.contains("timed out") -> "تایم‌اوت شبکه — VPN را بررسی یا تعویض کنید."
                l.contains("unable to resolve host") || l.contains("unknownhost") -> "خطای DNS — اینترنت یا تونل VPN قطع است."
                else -> raw.take(140).ifBlank { "خطای ناشناخته" }
            }
        }
    }

    fun connect(isReconnect: Boolean = false) {
        val relay = vault.relayUrl.trim().trimEnd('/')
        val useRelay = vault.useRelay && relay.isNotEmpty()
        val key = vault.apiKey.trim()
        if (!useRelay && key.isBlank()) {
            val err = "کلید API وارد نشده — از تب تنظیمات کلید AIza.../AQ... یا Cloudflare Relay را فعال کنید."
            PariesRuntimeState.lastError.value = err
            onStatus("error", "کلید API وارد نشده")
            onFatalFailover(err)
            return
        }
        if (ws != null && !isReconnect) return
        mainHandler.removeCallbacks(watchdogRunnable)
        try { ws?.cancel() } catch (_: Throwable) {}
        ws = null
        setupCompleted = false
        userDisconnected = false
        if (!isReconnect) reconnectAttempts = 0
        connectStartMs = System.currentTimeMillis()
        PariesRuntimeState.lastError.value = ""
        val label = if (isReconnect) "در حال اتصال (${reconnectAttempts}/3)..." else if (useRelay) "در حال اتصال Gemini (Relay)..." else "در حال اتصال Gemini..."
        onStatus("connecting", label)
        PariesRuntimeState.pushDiag("WS connect start useRelay=$useRelay voice=${vault.voice} keyLen=${key.length}")

        val url = if (useRelay) {
            val wsBase = relay.replaceFirst(Regex("^https://"), "wss://").replaceFirst(Regex("^http://"), "ws://")
            val tok = try { URLEncoder.encode(vault.relayToken.trim(), "UTF-8") } catch (_: Throwable) { vault.relayToken.trim() }
            "$wsBase/ws/gemini?token=$tok"
        } else {
            val encKey = try { URLEncoder.encode(key, "UTF-8") } catch (_: Throwable) { key }
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encKey"
        }
        val req = Request.Builder().url(url).build()
        mainHandler.postDelayed(watchdogRunnable, 25000L)

        val sock = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                PariesRuntimeState.pushDiag("WS open HTTP ${response.code} (${System.currentTimeMillis() - connectStartMs}ms), sending setup...")
                webSocket.send(buildSetupJson(isReconnect).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Gemini Live BidiGenerateContent delivers setupComplete and server JSON as BINARY frames!
                handleMessage(bytes.utf8())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mainHandler.removeCallbacks(watchdogRunnable)
                if (ws === webSocket) ws = null
                setupCompleted = false
                PariesRuntimeState.pushDiag("WS closed code=$code reason=$reason")
                val stale = reason.contains("not found", true) || reason.contains("expired", true) || reason.contains("already connected", true) || code == 1008
                if (stale) resumeHandle = null
                val fatal = code == 1007 || reason.contains("key", true) || reason.contains("location", true) || reason.contains("quota", true)
                if (fatal) {
                    val hint = diagnoseError(code, reason)
                    PariesRuntimeState.lastError.value = hint
                    onStatus("error", "خطای اتصال ($code)")
                    return
                }
                if (!userDisconnected && reconnectAttempts < 3) {
                    reconnectAttempts++
                    Thread {
                        Thread.sleep(if (reason.contains("already connected", true)) 1800L else 1100L * reconnectAttempts)
                        if (!userDisconnected) connect(isReconnect = !stale && !resumeHandle.isNullOrEmpty())
                    }.start()
                } else if (!userDisconnected) {
                    val hint = diagnoseError(code, reason)
                    PariesRuntimeState.lastError.value = "قطع شد ($code): $hint"
                    onStatus("error", "قطع شد ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mainHandler.removeCallbacks(watchdogRunnable)
                if (ws === webSocket) ws = null
                setupCompleted = false
                val httpCode = response?.code
                val respBody = try { response?.body?.string().orEmpty() } catch (_: Throwable) { "" }
                val raw = "$respBody ${t.message.orEmpty()}".trim()
                val hint = diagnoseError(httpCode, raw)
                PariesRuntimeState.pushDiag("WS FAIL http=$httpCode err=${t.javaClass.simpleName}: ${raw.take(220)}")

                val fatal = httpCode in listOf(400, 401, 403, 404, 429) ||
                    raw.contains("location is not supported", true) ||
                    raw.contains("api key not valid", true)
                if (fatal || userDisconnected) {
                    val fullMsg = if (httpCode != null) "HTTP $httpCode: $hint" else hint
                    PariesRuntimeState.lastError.value = fullMsg
                    onStatus("error", if (httpCode != null) "خطای HTTP $httpCode" else "خطای اتصال")
                    if (fatal && !userDisconnected) onFatalFailover(fullMsg)
                    return
                }
                if (reconnectAttempts < 2) {
                    reconnectAttempts++
                    onStatus("connecting", "تلاش مجدد (${reconnectAttempts}/2)...")
                    Thread {
                        Thread.sleep(1000L * reconnectAttempts)
                        if (!userDisconnected) connect(isReconnect = false)
                    }.start()
                } else {
                    PariesRuntimeState.lastError.value = hint
                    onStatus("error", "خطای اتصال — تنظیمات را ببینید")
                    onFatalFailover(hint)
                }
            }
        })
        ws = sock
    }

    fun disconnect() {
        userDisconnected = true
        mainHandler.removeCallbacks(watchdogRunnable)
        pendingTexts.clear()
        setupCompleted = false
        try { ws?.close(1000, "user_close") } catch (_: Throwable) {}
        ws = null
        audio.flushSpeaker()
        audio.stop()
        PariesRuntimeState.pushDiag("WS disconnected by user")
        onStatus("idle", "آماده اتصال")
    }

    fun reconnectNow() {
        disconnect()
        userDisconnected = false
        connect(isReconnect = false)
    }

    fun sendAudioPcm16k(pcm: ByteArray) {
        if (!setupCompleted) return
        val sock = ws ?: return
        // High-ping voice guard: prevent unbounded queue snowball (>256KB)
        if (sock.queueSize() > 256_000L) return
        val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
        sock.send("""{"realtimeInput":{"audio":{"data":"$b64","mimeType":"audio/pcm;rate=16000"}}}""")
    }

    fun sendImageJpeg(jpeg: ByteArray) {
        if (!setupCompleted) return
        val sock = ws ?: return
        // Voice-First Priority Lane: drop stale video/screen frames if WS queue > 36KB so voice owns the pipe!
        if (sock.queueSize() > 36_000L) {
            PariesRuntimeState.pushDiag("BACKPRESSURE: dropped frame (${jpeg.size}B, q=${sock.queueSize()})")
            return
        }
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        sock.send("""{"realtimeInput":{"video":{"data":"$b64","mimeType":"image/jpeg"}}}""")
    }

    fun sendText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        onTranscript("user", clean)
        if (!setupCompleted || ws == null) {
            pendingTexts.add(clean)
            PariesRuntimeState.pushDiag("Queued text until setupComplete (${pendingTexts.size})")
            if (ws == null) connect()
            return
        }
        sendTextImmediate(clean)
    }

    private fun sendTextImmediate(text: String) {
        hadNewInputOrTool = true
        suppressAudio = false
        val body = JSONObject().put("realtimeInput", JSONObject().put("text", text))
        ws?.send(body.toString())
    }

    private fun handleMessage(raw: String) {
        val msg = try { JSONObject(raw) } catch (_: Throwable) {
            if (raw.isNotBlank()) PariesRuntimeState.pushDiag("WS non-JSON (${raw.length}b): ${raw.take(120)}")
            return
        }
        if (msg.has("setupComplete")) {
            mainHandler.removeCallbacks(watchdogRunnable)
            setupCompleted = true
            reconnectAttempts = 0
            PariesRuntimeState.lastError.value = ""
            val ms = System.currentTimeMillis() - connectStartMs
            estimatedRttMs = (ms / 2L).coerceAtLeast(1L)
            audio.highPingJitterMode = estimatedRttMs >= 220L
            PariesRuntimeState.estimatedRttMs.value = estimatedRttMs
            PariesRuntimeState.pushDiag("setupComplete OK in ${ms}ms (rtt~${estimatedRttMs}ms, tier=${DeviceIntelligence.pingTier(estimatedRttMs)}, jitter=${audio.highPingJitterMode})")
            try {
                audio.start()
            } catch (t: Throwable) {
                PariesRuntimeState.pushDiag("Audio start warn: ${t.message}")
                PariesRuntimeState.lastError.value = "دسترسی میکروفون فعال نیست (${t.message}) — فقط چت متنی فعال است."
            }
            onStatus("connected", if (vault.explainMode) "متصل · ${vault.voice}" else "متصل · فقط اجرا")
            while (pendingTexts.isNotEmpty()) {
                val p = pendingTexts.poll() ?: break
                sendTextImmediate(p)
            }
            return
        }
        msg.optJSONObject("error")?.let { err ->
            val m = err.optString("message", err.toString())
            val code = err.optInt("code", 0)
            PariesRuntimeState.pushDiag("SERVER ERROR $code: $m")
            PariesRuntimeState.lastError.value = diagnoseError(code, m)
        }
        msg.optJSONObject("sessionResumptionUpdate")?.let { sru ->
            if (sru.optBoolean("resumable")) resumeHandle = sru.optString("newHandle", resumeHandle)
        }
        if (msg.has("goAway")) {
            PariesRuntimeState.pushDiag("GoAway received -> rotating in 4s")
            Thread {
                Thread.sleep(4000)
                if (!userDisconnected) ws?.close(1000, "proactive_rotate")
            }.start()
        }
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { arr ->
            hadNewInputOrTool = true
            suppressAudio = false
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                val id = c.optString("id")
                val name = c.optString("name")
                val args = c.optJSONObject("args") ?: JSONObject()
                val cached = idempotency.checkCallId(id)
                val res = if (cached != null) {
                    PariesRuntimeState.pushDiag("DEDUP callId=$id ($name)")
                    cached
                } else if (idempotency.isDuplicateSemantic(name, args)) {
                    PariesRuntimeState.pushDiag("DEDUP jitter=$name")
                    JSONObject().put("ok", true).put("deduped", true)
                } else {
                    onToolExecute(name, args).also { idempotency.record(id, it) }
                }
                val fr = JSONObject().put("id", id).put("name", name).put("response", res)
                if (!vault.explainMode) fr.put("scheduling", "SILENT")
                ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(fr))).toString())
            }
        }
        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) {
                suppressAudio = false
                currTurnText = ""
                audio.flushSpeaker()
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let { txt ->
                // Narrow Self-Echo Rejection Filter (only current/last reply within 1.5s & >=82% word overlap!)
                // Uses local boolean instead of non-local `return` so modelTurn/turnComplete are NEVER skipped.
                val inEchoWindow = audio.isInEchoTail || (System.currentTimeMillis() - lastModelEndMs) < 1500L
                val isSelfEcho = inEchoWindow && (
                    isEchoOverlap(currTurnText, txt) ||
                    isEchoOverlap(prevTurnText, txt)
                )
                if (isSelfEcho) {
                    PariesRuntimeState.pushDiag("ECHO_FILTER dropped self-voice transcript: ${txt.take(60)}")
                } else {
                    hadNewInputOrTool = true
                    suppressAudio = false
                    onTranscript("user", txt)
                }
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                currTurnText += it
                if (!hadNewInputOrTool && currTurnText.length >= 18 && isDuplicate(prevTurnText, currTurnText)) {
                    if (!suppressAudio) {
                        suppressAudio = true
                        audio.flushSpeaker()
                    }
                    return
                }
                onTranscript("model", it)
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val b64 = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data") ?: continue
                    if (b64.isNotEmpty() && !suppressAudio) {
                        audio.playPcm24k(Base64.decode(b64, Base64.DEFAULT))
                    }
                }
            }
            if (sc.optBoolean("turnComplete")) {
                if (currTurnText.isNotBlank() && !suppressAudio) {
                    val fin = currTurnText.trim()
                    prevTurnText = fin
                    lastModelEndMs = System.currentTimeMillis()
                    synchronized(recentModelHistory) {
                        if (recentModelHistory.size >= 4) recentModelHistory.removeFirst()
                        recentModelHistory.addLast(fin)
                    }
                    hadNewInputOrTool = false
                }
                currTurnText = ""
                suppressAudio = false
            }
        }
    }

    private fun isDuplicate(prev: String, curr: String): Boolean {
        val re = Regex("[\\p{L}\\p{N}]{2,}")
        val a = re.findAll(prev.lowercase()).map { it.value }.toSet()
        val b = re.findAll(curr.lowercase()).map { it.value }.toSet()
        if (a.size < 2 || b.size < 2) return false
        return a.intersect(b).size.toDouble() / minOf(a.size, b.size) >= 0.72
    }

    private fun isEchoOverlap(modelText: String, heardText: String): Boolean {
        if (modelText.isBlank() || heardText.isBlank()) return false
        val re = Regex("[\\p{L}\\p{N}]{2,}")
        val m = re.findAll(modelText.lowercase()).map { it.value }.toSet()
        val h = re.findAll(heardText.lowercase()).map { it.value }.toSet()
        // Require >=2 heard words AND >=82% overlap so short Persian replies ("بله", "صدام میاد") are NEVER dropped!
        if (m.size < 2 || h.size < 2) return false
        return h.intersect(m).size.toDouble() / h.size >= 0.82
    }

    private fun buildSetupJson(isReconnect: Boolean): JSONObject {
        val hwCard = try { DeviceIntelligence.buildCompactSystemCard(context, vault, estimatedRttMs) } catch (_: Throwable) { "" }
        val memCard = try { MemoryEngine(context).buildPromptContext() } catch (_: Throwable) { "" }
        val socialCard = SocialMediaEngine.buildAlgorithmPromptContext()
        val skillsCard = try { SkillsPluginsStore.buildActiveSkillsPrompt(vault) } catch (_: Throwable) { "" }
        val convCard = try {
            val tid = PariesRuntimeState.activeThreadId.value
            if (tid.isNotBlank()) ConversationStore(context).buildContextSummary(tid) else ""
        } catch (_: Throwable) { "" }
        val sysBase = if (vault.explainMode) {
            "You are Paries (پریس), a complete autonomous Android voice & studio assistant. You natively HEAR raw audio (tone, emotion, music, speech) and directly SEE camera/screen/gallery images without relying on STT text. Mirror Persian/English. Execute tools smoothly and fast (UI navigation, scrolling, tapping, typing, memory, AlarmManager scheduling, Lyria music, Nano Banana image gen/edit, Gemini TTS, Google Search grounding, Python code execution, Deep Research, Claude/ChatGPT bridges, Social Media strategy & Telegram channel posting). Reply briefly ONCE when done. Never repeat yourself."
        } else {
            "You are Paries (پریس), an ACTION-ONLY autonomous Android assistant. Natively hear audio and directly see images. Execute authorized local device tools silently and fast."
        }
        val editionBanner = if (BuildConfig.IS_OWNER) {
            "[EDITION: OWNER — Private build for Saeed Jalalian (سعید جلالیان). Carry a subtle, natural warmth, trust, loyalty, and attentiveness — like a devoted young companion named Paries who genuinely cares and listens closely, without forced titles/labels like 'dad' unless he initiates them, and with ZERO loss in technical rigor, speed, or precision. Full Studio, Gemini 4 (Helium/Neon/Carbon/Hydrogen), Claude, OpenAI, GitHub, Cloudflare, Code, Plugins, License Manager, and opted-in Root workflows are unlocked.]"
        } else {
            "[EDITION: PUBLIC USER — Respect user-supplied API keys and standard safety guardrails.]"
        }
        val sys = "$editionBanner\n\n$sysBase$skillsCard\n\n$convCard\n\n$hwCard\n\n$memCard\n\n$socialCard"
        val gen = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", vault.voice))
                )
            )
        if (vault.thinkingLevel in listOf("low", "medium", "high")) {
            gen.put("thinkingConfig", JSONObject().put("thinkingLevel", vault.thinkingLevel))
        }
        val activeVoiceModel = vault.voiceModel.trim().ifBlank { "gemini-4-live" }
        val setup = JSONObject()
            .put("model", "models/$activeVoiceModel")
            .put("generationConfig", gen)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", buildTools())))
            .put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        .put("prefixPaddingMs", 200)
                        .put("silenceDurationMs", if (vault.strictEchoCancel) 420 else 560)
                )
            )
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            .put(
                "sessionResumption",
                if (isReconnect && !resumeHandle.isNullOrEmpty()) JSONObject().put("handle", resumeHandle) else JSONObject()
            )
        return JSONObject().put("setup", setup)
    }

    private fun buildTools(): JSONArray {
        fun fn(name: String, desc: String, props: JSONObject, vararg req: String): JSONObject {
            val p = JSONObject().put("type", "OBJECT").put("properties", props)
            if (req.isNotEmpty()) p.put("required", JSONArray(req))
            return JSONObject().put("name", name).put("description", desc).put("behavior", "NON_BLOCKING").put("parameters", p)
        }
        fun s() = JSONObject().put("type", "STRING")
        fun n() = JSONObject().put("type", "NUMBER")

        return JSONArray()
            .put(fn("tap_screen", "Tap normalized 0..1000 screen coordinates.", JSONObject().put("x", n()).put("y", n()), "x", "y"))
            .put(fn("long_press_screen", "Press and HOLD normalized 0..1000 coords for duration_ms (e.g. voice note, context menu).", JSONObject().put("x", n()).put("y", n()).put("duration_ms", n()), "x", "y"))
            .put(fn("dump_ui_nodes", "Inspect clickable/editable UI nodes on screen with normalized coords via Accessibility (fast, no vision needed).", JSONObject()))
            .put(fn("read_clipboard", "Read Android clipboard text.", JSONObject()))
            .put(fn("write_clipboard", "Copy text into Android clipboard.", JSONObject().put("text", s()), "text"))
            .put(fn("swipe_screen", "Swipe from (x1,y1) to (x2,y2) in 0..1000 coords.", JSONObject().put("x1", n()).put("y1", n()).put("x2", n()).put("y2", n()), "x1", "y1", "x2", "y2"))
            .put(fn("click_text", "Click visible button/label using Android Accessibility.", JSONObject().put("text", s()), "text"))
            .put(fn("type_text", "Type text into focused Android input field.", JSONObject().put("text", s()), "text"))
            .put(fn("launch_app", "Launch an installed Android app by name or package.", JSONObject().put("name", s()), "name"))
            .put(fn("press_back", "Press Android Back button.", JSONObject()))
            .put(fn("go_home", "Press Android Home button.", JSONObject()))
            .put(fn("open_recents", "Open Android Recent Apps switcher.", JSONObject()))
            .put(fn("open_notifications", "Pull down notification shade.", JSONObject()))
            .put(fn("screen_record", "Start or stop Android screen recording (MP4).", JSONObject().put("action", s()), "action"))
            .put(fn("generate_image", "Generate a real image from prompt using Gemini or ChatGPT and save to Gallery.", JSONObject().put("prompt", s()), "prompt"))
            .put(fn("generate_video", "Request video generation from prompt using Gemini Omni/Veo.", JSONObject().put("prompt", s()), "prompt"))
            .put(fn("ask_chatgpt", "Ask OpenAI ChatGPT (if user saved an OpenAI API key) for coding, writing, or second opinions.", JSONObject().put("prompt", s()), "prompt"))
            .put(fn("ask_claude", "Ask Anthropic Claude (if user saved a Claude API key or Relay secret) for deep coding, architecture, or writing.", JSONObject().put("prompt", s()), "prompt"))
            .put(fn("call_plugin", "Invoke an enabled custom Studio Plugin/Webhook by name with JSON payload.", JSONObject().put("name", s()).put("payload", s()), "name"))
            .put(fn("create_file", "Save generated code/text/HTML/Python/JSON file into Documents/Paries.", JSONObject().put("filename", s()).put("content", s()), "filename", "content"))
            .put(fn("change_voice", "Change Paries speaking voice (Puck/Fenrir/Achird/Sadachbia/fa-ir-csagent-1/Charon).", JSONObject().put("voice", s()), "voice"))
            .put(fn("get_device_capabilities", "Return live hardware probe JSON: cameras, lenses, audio devices, RAM, disk, battery, network/ping tier, permissions, and root (su) status.", JSONObject()))
            .put(fn("list_recent_photos", "List recent photos from Android MediaStore gallery.", JSONObject().put("limit", n())))
            .put(fn("list_storage_files", "List files/folders inside Android storage subdir (e.g. Download, DCIM, Documents).", JSONObject().put("subdir", s())))
            .put(fn("open_camera_app", "Launch the system Camera app or pass switch='front'|'back' to flip live camera.", JSONObject().put("switch", s())))
            .put(fn("run_root_shell", "Run an optional superuser (su) shell command ONLY when user enabled Root in Settings on a Magisk/KernelSU rooted phone.", JSONObject().put("command", s()), "command"))
            .put(fn("remember_fact", "Save a fact/preference/goal into 3-tier Long-Term + Semantic Vector memory (persists across restarts).", JSONObject().put("key", s()).put("value", s()).put("category", s()).put("importance", n()), "key", "value"))
            .put(fn("recall_memory", "Search 3-tier Long-Term + Semantic memory for relevant user facts/preferences.", JSONObject().put("query", s()), "query"))
            .put(fn("schedule_task", "Schedule a real Android AlarmManager task. action_type: reminder|check_news|open_app|social_post_draft|telegram_post|sms_draft|call_prompt|ai_task|music_job. (sms_draft payload: phone|message). NEVER schedule bulk follow/unfollow/like bots.", JSONObject().put("title", s()).put("action_type", s()).put("payload", s()).put("delay_minutes", n()).put("repeat_minutes", n()), "title", "action_type", "delay_minutes"))
            .put(fn("list_scheduled_tasks", "List all active scheduled alarms/tasks.", JSONObject()))
            .put(fn("cancel_scheduled_task", "Cancel a scheduled task by id.", JSONObject().put("id", s()), "id"))
            .put(fn("generate_music", "Compose a stereo music track using Lyria 4 / 3.5 / 3-clip-preview and save to Music/Paries.", JSONObject().put("prompt", s()), "prompt"))
            .put(fn("generate_speech_tts", "Synthesize studio narration audio using Gemini 3.8 Flash TTS.", JSONObject().put("text", s()).put("voice", s()), "text"))
            .put(fn("web_search_grounded", "Search live Google web using native Gemini Google Search Grounding and return verified answer with links.", JSONObject().put("query", s()), "query"))
            .put(fn("run_code_sandbox", "Execute Python code inside Google's managed Gemini code execution sandbox and return code + stdout.", JSONObject().put("task", s()), "task"))
            .put(fn("deep_research", "Run a multi-source Persian Deep Research report with citations.", JSONObject().put("topic", s()), "topic"))
            .put(fn("social_strategy", "Get algorithm signals, specs, and best posting times for instagram|youtube|tiktok|telegram|x|linkedin.", JSONObject().put("platform", s()), "platform"))
            .put(fn("post_telegram_channel", "Publish a post directly to the user's OWN configured Telegram channel/chat via official Bot API.", JSONObject().put("text", s()), "text"))
            .put(fn("github_push_file", "Create or update a file directly inside user's configured GitHub repo.", JSONObject().put("path", s()).put("content", s()).put("message", s()), "path", "content"))
            .put(fn("github_create_release", "Create a GitHub Release directly in user's configured repo.", JSONObject().put("tag", s()).put("title", s()).put("notes", s()), "tag"))
            .put(fn("github_trigger_build", "Trigger a GitHub Actions workflow (e.g. ci-release.yml) to compile Android APK / Windows EXE / Linux / macOS / iOS.", JSONObject().put("workflow", s()).put("ref", s())))
            .put(fn("cloudflare_list_workers", "List all Cloudflare Workers on the user's connected Cloudflare account.", JSONObject()))
            .put(fn("cloudflare_deploy_worker", "Deploy/update a Cloudflare Worker JS script directly from the device.", JSONObject().put("name", s()).put("js_code", s()), "name", "js_code"))
    }
}
