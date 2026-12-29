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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * Native OpenAI Realtime Voice WebSocket client (gpt-realtime-2.1-mini / gpt-realtime).
 * Supports both Direct OpenAI API and zero-VPN Cloudflare Worker Relay (/ws/openai).
 * Resamples 16kHz mic input -> 24kHz PCM16 expected by OpenAI Realtime.
 */
class OpenAiRealtimeClient(
    private val context: Context,
    private val vault: VaultStore,
    private val audio: AudioEngine,
    private val idempotency: IdempotencyGuard,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onToolExecute: (String, JSONObject) -> JSONObject,
    private val onFatalFailover: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingTexts = ConcurrentLinkedQueue<String>()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var userDisconnected = false
    @Volatile private var lastModelText = ""
    @Volatile private var lastModelEndMs = 0L

    val isConnected: Boolean get() = ws != null && ready
    val isConnecting: Boolean get() = ws != null && !ready

    private val watchdog = Runnable {
        if (!ready && ws != null && !userDisconnected) {
            val err = "زمان اتصال OpenAI Realtime تمام شد (15s) — VPN یا Cloudflare Relay را بررسی کنید."
            PariesRuntimeState.pushDiag("OAI-RT TIMEOUT")
            ws?.cancel(); ws = null
            onFatalFailover(err)
        }
    }

    fun connect() {
        val relay = vault.relayUrl.trim().trimEnd('/')
        val useRelay = vault.useRelay && relay.isNotEmpty()
        val key = vault.openAiKey.trim()
        if (!useRelay && key.isBlank()) {
            onFatalFailover("کلید OpenAI وارد نشده (یا Cloudflare Relay را فعال کنید).")
            return
        }
        userDisconnected = false
        ready = false
        PariesRuntimeState.lastError.value = ""
        onStatus("connecting", if (useRelay) "در حال اتصال ChatGPT (Relay)..." else "در حال اتصال ChatGPT...")
        PariesRuntimeState.pushDiag("OAI-RT connect useRelay=$useRelay")

        val model = "gpt-realtime-2.1-mini"
        val reqBuilder = Request.Builder()
        if (useRelay) {
            val wsBase = relay.replaceFirst(Regex("^https://"), "wss://").replaceFirst(Regex("^http://"), "ws://")
            val tok = URLEncoder.encode(vault.relayToken.trim(), "UTF-8")
            reqBuilder.url("$wsBase/ws/openai?model=$model&token=$tok")
        } else {
            reqBuilder.url("wss://api.openai.com/v1/realtime?model=$model")
            reqBuilder.addHeader("Authorization", "Bearer $key")
        }

        mainHandler.postDelayed(watchdog, 25_000L)
        val sock = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                PariesRuntimeState.pushDiag("OAI-RT open HTTP ${response.code}, sending session.update")
                val hwCard = try { DeviceIntelligence.buildCompactSystemCard(context, vault, 0L) } catch (_: Throwable) { "" }
                val editionTone = if (BuildConfig.IS_OWNER)
                    "Owner edition for Saeed Jalalian: subtle, natural warmth, trust, and attentiveness without forced labels like 'dad' and with zero loss in technical precision."
                else "Public user edition."
                val upd = JSONObject()
                    .put("type", "session.update")
                    .put("session", JSONObject()
                        .put("type", "realtime")
                        .put("instructions", "You are Paries (پریس), a fast friendly autonomous Android voice assistant. $editionTone Mirror Persian/English cleanly and never repeat yourself.\n\n$hwCard")
                        .put("output_modalities", JSONArray().put("audio"))
                        .put("audio", JSONObject()
                            .put("input", JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000)))
                            .put("output", JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000)).put("voice", "cedar"))
                        )
                    )
                webSocket.send(upd.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleEvent(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleEvent(bytes.utf8())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mainHandler.removeCallbacks(watchdog)
                if (ws === webSocket) ws = null
                ready = false
                PariesRuntimeState.pushDiag("OAI-RT closed code=$code reason=$reason")
                if (!userDisconnected) onStatus("idle", "تماس OpenAI قطع شد ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mainHandler.removeCallbacks(watchdog)
                if (ws === webSocket) ws = null
                ready = false
                val code = response?.code
                val body = try { response?.body?.string().orEmpty() } catch (_: Throwable) { "" }
                PariesRuntimeState.pushDiag("OAI-RT FAIL http=$code ${t.message} ${body.take(180)}")
                if (!userDisconnected) {
                    val hint = if (body.contains("credit_balance_exhausted", true) || body.contains("insufficient_quota", true))
                        "اعتبار حساب OpenAI تمام شده است (credit_balance_exhausted). از Gemini یا شارژ Billing استفاده کنید."
                    else "خطای OpenAI Realtime (${code ?: "net"}): ${t.message ?: body.take(120)}"
                    onFatalFailover(hint)
                }
            }
        })
        ws = sock
    }

    fun disconnect() {
        userDisconnected = true
        mainHandler.removeCallbacks(watchdog)
        pendingTexts.clear()
        ready = false
        try { ws?.close(1000, "user_close") } catch (_: Throwable) {}
        ws = null
        audio.flushSpeaker()
        audio.stop()
        onStatus("idle", "آماده اتصال")
    }

    fun sendAudioPcm16k(pcm16k: ByteArray) {
        if (!ready) return
        val sock = ws ?: return
        if (sock.queueSize() > 256_000L) return
        val pcm24k = upsample16to24(pcm16k)
        val b64 = Base64.encodeToString(pcm24k, Base64.NO_WRAP)
        sock.send("""{"type":"input_audio_buffer.append","audio":"$b64"}""")
    }

    fun sendText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        onTranscript("user", clean)
        if (!ready || ws == null) {
            pendingTexts.add(clean)
            if (ws == null) connect()
            return
        }
        sendTextImmediate(clean)
    }

    private fun sendTextImmediate(text: String) {
        val item = JSONObject()
            .put("type", "conversation.item.create")
            .put("item", JSONObject()
                .put("type", "message")
                .put("role", "user")
                .put("content", JSONArray().put(JSONObject().put("type", "input_text").put("text", text))))
        ws?.send(item.toString())
        ws?.send("""{"type":"response.create"}""")
    }

    private fun handleEvent(raw: String) {
        val m = try { JSONObject(raw) } catch (_: Throwable) { return }
        when (m.optString("type")) {
            "session.updated" -> {
                mainHandler.removeCallbacks(watchdog)
                ready = true
                PariesRuntimeState.lastError.value = ""
                try { audio.start() } catch (_: Throwable) {}
                onStatus("connected", "متصل · ChatGPT Realtime")
                PariesRuntimeState.pushDiag("OAI-RT session.updated READY")
                while (pendingTexts.isNotEmpty()) {
                    pendingTexts.poll()?.let { sendTextImmediate(it) }
                }
            }
            "response.output_audio.delta", "response.audio.delta" -> {
                val b64 = m.optString("delta")
                if (b64.isNotEmpty()) audio.playPcm24k(Base64.decode(b64, Base64.DEFAULT))
            }
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
                val d = m.optString("delta")
                if (d.isNotEmpty()) {
                    lastModelText = (lastModelText + d).takeLast(600)
                    lastModelEndMs = System.currentTimeMillis()
                    onTranscript("model", d)
                }
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val t = m.optString("transcript")
                val inEcho = audio.isInEchoTail || (System.currentTimeMillis() - lastModelEndMs) < 5500L
                if (inEcho && isEchoOverlap(lastModelText, t)) {
                    PariesRuntimeState.pushDiag("OAI ECHO_FILTER dropped: ${t.take(50)}")
                } else if (t.isNotBlank()) {
                    lastModelText = ""
                    onTranscript("user", t)
                }
            }
            "response.function_call_arguments.done" -> {
                val cid = m.optString("call_id")
                val name = m.optString("name")
                val args = try { JSONObject(m.optString("arguments", "{}")) } catch (_: Throwable) { JSONObject() }
                val cached = idempotency.checkCallId(cid)
                val res = cached ?: if (idempotency.isDuplicateSemantic(name, args)) {
                    JSONObject().put("ok", true).put("deduped", true)
                } else {
                    onToolExecute(name, args).also { idempotency.record(cid, it) }
                }
                val out = JSONObject()
                    .put("type", "conversation.item.create")
                    .put("item", JSONObject().put("type", "function_call_output").put("call_id", cid).put("output", res.toString()))
                ws?.send(out.toString())
                ws?.send("""{"type":"response.create"}""")
            }
            "error" -> {
                val err = m.optJSONObject("error")
                val code = err?.optString("code").orEmpty()
                val msg = err?.optString("message").orEmpty()
                PariesRuntimeState.pushDiag("OAI-RT ERR [$code]: $msg")
                if (code == "credit_balance_exhausted" || code == "insufficient_quota") {
                    val hint = "اعتبار OpenAI تمام شده است (credit_balance_exhausted). در تنظیمات یا حالت خودکار از Gemini استفاده کنید."
                    disconnect()
                    onFatalFailover(hint)
                } else {
                    PariesRuntimeState.lastError.value = "OpenAI: $msg"
                }
            }
        }
    }

    // Simple 2:3 linear upsampler from 16kHz mono PCM16 to 24kHz mono PCM16
    private fun upsample16to24(srcBytes: ByteArray): ByteArray {
        val inCount = srcBytes.size / 2
        if (inCount < 2) return srcBytes
        val outCount = (inCount * 3) / 2
        val inBuf = ByteBuffer.wrap(srcBytes).order(ByteOrder.LITTLE_ENDIAN)
        val samples = ShortArray(inCount) { inBuf.short }
        val outBuf = ByteBuffer.allocate(outCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outCount) {
            val pos = i * 2.0 / 3.0
            val idx = pos.toInt().coerceIn(0, inCount - 1)
            val frac = pos - idx
            val a = samples[idx].toDouble()
            val b = samples[(idx + 1).coerceAtMost(inCount - 1)].toDouble()
            outBuf.putShort((a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort())
        }
        return outBuf.array()
    }

    private fun isEchoOverlap(modelText: String, heardText: String): Boolean {
        if (modelText.isBlank() || heardText.isBlank()) return false
        val re = Regex("[\\p{L}\\p{N}]{2,}")
        val m = re.findAll(modelText.lowercase()).map { it.value }.toSet()
        val h = re.findAll(heardText.lowercase()).map { it.value }.toSet()
        if (m.isEmpty() || h.isEmpty()) return false
        return h.intersect(m).size.toDouble() / h.size >= 0.55
    }
}
