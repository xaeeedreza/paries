package com.paries.assistant

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val vault: VaultStore,
    private val audio: AudioEngine,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onToolExecute: (String, JSONObject) -> JSONObject
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var userDisconnected = false
    @Volatile private var resumeHandle: String? = null
    @Volatile private var prevTurnText = ""
    @Volatile private var currTurnText = ""
    @Volatile private var hadNewInputOrTool = true
    @Volatile private var suppressAudio = false
    @Volatile private var reconnectAttempts = 0

    val isConnected: Boolean get() = ws != null

    fun connect(isReconnect: Boolean = false) {
        val key = vault.apiKey
        if (key.isBlank()) {
            onStatus("idle", "کلید API وارد نشده")
            return
        }
        userDisconnected = false
        if (!isReconnect) reconnectAttempts = 0
        onStatus("acting", if (isReconnect) "در حال اتصال مجدد..." else "در حال اتصال...")

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$key"
        val req = Request.Builder().url(url).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(buildSetupJson(isReconnect).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ws = null
                val stale = reason.contains("not found", true) || reason.contains("expired", true) || code == 1008
                if (stale) resumeHandle = null
                if (!userDisconnected && reconnectAttempts < 3) {
                    reconnectAttempts++
                    Thread {
                        Thread.sleep(700)
                        connect(isReconnect = !stale && !resumeHandle.isNullOrEmpty())
                    }.start()
                } else {
                    onStatus("idle", "قطع شد ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ws = null
                if (!userDisconnected && reconnectAttempts < 3) {
                    reconnectAttempts++
                    Thread {
                        Thread.sleep(1000)
                        connect(isReconnect = false)
                    }.start()
                } else {
                    onStatus("idle", "خطای اتصال: ${t.message}")
                }
            }
        })
    }

    fun disconnect() {
        userDisconnected = true
        ws?.close(1000, "user_close")
        ws = null
        audio.flushSpeaker()
        onStatus("idle", "آماده اتصال")
    }

    fun sendAudioPcm16k(pcm: ByteArray) {
        val sock = ws ?: return
        val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
        sock.send("""{"realtimeInput":{"audio":{"data":"$b64","mimeType":"audio/pcm;rate=16000"}}}""")
    }

    fun sendImageJpeg(jpeg: ByteArray) {
        val sock = ws ?: return
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        sock.send("""{"realtimeInput":{"video":{"data":"$b64","mimeType":"image/jpeg"}}}""")
    }

    fun sendText(text: String) {
        val sock = ws ?: return
        hadNewInputOrTool = true
        suppressAudio = false
        val body = JSONObject().put("realtimeInput", JSONObject().put("text", text))
        sock.send(body.toString())
        onTranscript("user", text)
    }

    private fun handleMessage(raw: String) {
        val msg = try { JSONObject(raw) } catch (_: Throwable) { return }
        if (msg.has("setupComplete")) {
            audio.start()
            onStatus("connected", if (vault.explainMode) "متصل · ${vault.voice}" else "متصل · فقط اجرا")
            return
        }
        msg.optJSONObject("sessionResumptionUpdate")?.let { sru ->
            if (sru.optBoolean("resumable")) resumeHandle = sru.optString("newHandle", resumeHandle)
        }
        if (msg.has("goAway")) {
            // Proactive rotation before server abruptly closes
            Thread {
                Thread.sleep(4000)
                if (!userDisconnected) {
                    ws?.close(1000, "proactive_rotate")
                }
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
                val res = onToolExecute(name, args)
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
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
                hadNewInputOrTool = true
                suppressAudio = false
                onTranscript("user", it)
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
                    prevTurnText = currTurnText.trim()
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

    private fun buildSetupJson(isReconnect: Boolean): JSONObject {
        val sys = if (vault.explainMode) {
            "You are Paries (پریس), a fast, friendly teenage-boy Android voice assistant. Mirror Persian/English. Execute tools completely before answering briefly ONCE. Never repeat yourself."
        } else {
            "You are Paries (پریس), an ACTION-ONLY Android voice assistant. Execute tools silently without narration."
        }
        val gen = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", vault.voice))
                )
            )
        val setup = JSONObject()
            .put("model", "models/gemini-4-live")
            .put("generationConfig", gen)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", buildTools())))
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
            .put(fn("swipe_screen", "Swipe from (x1,y1) to (x2,y2) in 0..1000 coords.", JSONObject().put("x1", n()).put("y1", n()).put("x2", n()).put("y2", n()), "x1", "y1", "x2", "y2"))
            .put(fn("click_text", "Click visible button/label using Android Accessibility.", JSONObject().put("text", s()), "text"))
            .put(fn("type_text", "Type text into focused Android input field.", JSONObject().put("text", s()), "text"))
            .put(fn("launch_app", "Launch an installed Android app by name or package.", JSONObject().put("name", s()), "name"))
            .put(fn("press_back", "Press Android Back button.", JSONObject()))
            .put(fn("go_home", "Press Android Home button.", JSONObject()))
            .put(fn("open_recents", "Open Android Recent Apps switcher.", JSONObject()))
            .put(fn("open_notifications", "Pull down notification shade.", JSONObject()))
            .put(fn("screen_record", "Start or stop Android screen recording (MP4).", JSONObject().put("action", s()), "action"))
            .put(fn("change_voice", "Change Paries speaking voice (Puck/Fenrir/Achird/Sadachbia/fa-ir-csagent-1/Charon).", JSONObject().put("voice", s()), "voice"))
    }
}
