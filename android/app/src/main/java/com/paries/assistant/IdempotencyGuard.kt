package com.paries.assistant

import org.json.JSONObject
import java.security.MessageDigest

/**
 * Ping-safe idempotency and semantic deduplication engine.
 * Prevents laggy/retransmitted WebSocket messages or jittery voice transcripts
 * from executing the same click/hotkey/app-launch/generation action multiple times.
 */
class IdempotencyGuard {
    private val lock = Any()
    private val callCache = LinkedHashMap<String, Pair<Long, JSONObject>>(128, 0.75f, true)
    private val semanticSeen = HashMap<String, Long>()

    private fun ttlForTool(tool: String): Long = when (tool) {
        "open_app", "launch_app", "create_file", "generate_image", "generate_video", "screen_record" -> 10_000L
        "press_back", "go_home", "open_recents", "tap_screen", "click_text", "type_text", "long_press_screen" -> 2_600L
        else -> 2_000L
    }

    private fun sha256(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** Returns cached result if exact callId was already executed within 5 min. */
    fun checkCallId(callId: String): JSONObject? {
        if (callId.isBlank()) return null
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val hit = callCache[callId] ?: return null
            if (now - hit.first <= 300_000L) return hit.second
            callCache.remove(callId)
            return null
        }
    }

    /** Returns true if this exact (tool + args) action already fired inside its jitter window. */
    fun isDuplicateSemantic(tool: String, args: JSONObject): Boolean {
        if (tool in setOf("dump_ui_nodes", "read_clipboard", "wait_ms")) return false
        val fp = sha256("$tool|${args.toString().lowercase().trim()}")
        val now = System.currentTimeMillis()
        val ttl = ttlForTool(tool)
        synchronized(lock) {
            semanticSeen.entries.removeAll { now - it.value > 15_000L }
            val last = semanticSeen[fp]
            if (last != null && now - last < ttl) return true
            semanticSeen[fp] = now
            return false
        }
    }

    fun record(callId: String, result: JSONObject) {
        if (callId.isBlank()) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            callCache[callId] = now to result
            while (callCache.size > 256) {
                val firstKey = callCache.entries.first().key
                callCache.remove(firstKey)
            }
        }
    }
}
