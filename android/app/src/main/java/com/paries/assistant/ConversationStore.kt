package com.paries.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class ChatMsg(val role: String, val text: String, val tsMs: Long = System.currentTimeMillis())

data class ConversationThread(
    val id: String,
    val title: String,
    val scope: String, // "home" | "studio"
    val messages: List<ChatMsg> = emptyList(),
    val code: String = "",
    val codeLang: String = "HTML/CSS/JS",
    val filename: String = "index.html",
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Multi-conversation thread store (v5.2.0) for BOTH Home and Studio.
 * Each thread keeps its own transcript, generated code, language, and timestamp
 * so users can run live voice calls & Studio actions inside ANY open conversation!
 */
class ConversationStore(private val context: Context) {
    private val file: File get() = File(context.filesDir, "paries_conversations_v52.json")

    @Synchronized
    fun loadAll(): List<ConversationThread> {
        return try {
            if (!file.exists()) return listOf(defaultThread("home"), defaultThread("studio"))
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val list = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val ma = o.optJSONArray("messages") ?: JSONArray()
                val msgs = (0 until ma.length()).map { j ->
                    val m = ma.getJSONObject(j)
                    ChatMsg(m.optString("r"), m.optString("t"), m.optLong("ts"))
                }
                ConversationThread(
                    id = o.optString("id"),
                    title = o.optString("title", "گفت‌وگو"),
                    scope = o.optString("scope", "home"),
                    messages = msgs,
                    code = o.optString("code", ""),
                    codeLang = o.optString("codeLang", "HTML/CSS/JS"),
                    filename = o.optString("filename", "index.html"),
                    updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis())
                )
            }
            list.ifEmpty { listOf(defaultThread("home"), defaultThread("studio")) }
        } catch (_: Throwable) {
            listOf(defaultThread("home"), defaultThread("studio"))
        }
    }

    @Synchronized
    fun saveAll(list: List<ConversationThread>) {
        try {
            val arr = JSONArray()
            list.take(60).forEach { t ->
                val ma = JSONArray()
                t.messages.takeLast(120).forEach { m ->
                    ma.put(JSONObject().put("r", m.role).put("t", m.text).put("ts", m.tsMs))
                }
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("title", t.title)
                        .put("scope", t.scope)
                        .put("messages", ma)
                        .put("code", t.code)
                        .put("codeLang", t.codeLang)
                        .put("filename", t.filename)
                        .put("updatedAtMs", t.updatedAtMs)
                )
            }
            file.writeText(arr.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {}
    }

    fun create(scope: String, title: String? = null): ConversationThread {
        val all = loadAll().toMutableList()
        val num = all.count { it.scope == scope } + 1
        val t = ConversationThread(
            id = "${scope}_${UUID.randomUUID().toString().take(8)}",
            title = title?.trim()?.ifBlank { null } ?: if (scope == "studio") "استودیو #$num" else "گفت‌وگو #$num",
            scope = scope
        )
        all.add(0, t)
        saveAll(all)
        return t
    }

    fun delete(id: String): List<ConversationThread> {
        val next = loadAll().filterNot { it.id == id }.toMutableList()
        if (next.none { it.scope == "home" }) next.add(defaultThread("home"))
        if (next.none { it.scope == "studio" }) next.add(defaultThread("studio"))
        saveAll(next)
        return next
    }

    fun appendMessage(threadId: String, role: String, text: String) {
        if (text.isBlank()) return
        val all = loadAll().toMutableList()
        val idx = all.indexOfFirst { it.id == threadId }
        if (idx < 0) return
        val cur = all[idx]
        val msgs = cur.messages.toMutableList()
        if (msgs.isNotEmpty() && msgs.last().role == role && role != "sys" && (System.currentTimeMillis() - msgs.last().tsMs) < 10_000L) {
            msgs[msgs.lastIndex] = msgs.last().copy(text = msgs.last().text + text, tsMs = System.currentTimeMillis())
        } else {
            msgs.add(ChatMsg(role, text))
        }
        val autoTitle = if (cur.messages.isEmpty() && role == "user") text.trim().take(24) else cur.title
        all[idx] = cur.copy(title = autoTitle, messages = msgs.takeLast(120), updatedAtMs = System.currentTimeMillis())
        saveAll(all)
    }

    fun updateCode(threadId: String, code: String, lang: String, filename: String) {
        val all = loadAll().toMutableList()
        val idx = all.indexOfFirst { it.id == threadId }
        if (idx < 0) return
        all[idx] = all[idx].copy(code = code, codeLang = lang, filename = filename, updatedAtMs = System.currentTimeMillis())
        saveAll(all)
    }

    fun buildContextSummary(threadId: String): String {
        val t = loadAll().firstOrNull { it.id == threadId } ?: return ""
        if (t.messages.isEmpty()) return ""
        return "[ACTIVE CONVERSATION: ${t.title}]\n" +
            t.messages.takeLast(12).joinToString("\n") { "${it.role}: ${it.text.take(260)}" }
    }

    private fun defaultThread(scope: String) = ConversationThread(
        id = "${scope}_default",
        title = if (scope == "studio") "استودیو اصلی" else "گفت‌وگوی اصلی",
        scope = scope
    )
}
