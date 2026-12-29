package com.paries.assistant

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class PariesSkill(
    val id: String,
    val name: String,
    val prompt: String,
    val enabled: Boolean = true
)

data class PariesPlugin(
    val id: String,
    val name: String,
    val url: String,
    val method: String = "POST",
    val headerAuth: String = "",
    val description: String = "",
    val enabled: Boolean = true
)

/**
 * Antigravity / Claude-inspired extensible Skills & Plugins store for Paries Studio v5.1.1.
 * Active Skills are injected automatically into Gemini, Claude, and OpenAI prompts!
 * Plugins let users attach custom HTTP/Webhook/MCP tools cleanly inside Studio.
 */
object SkillsPluginsStore {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val defaultSkills = listOf(
        PariesSkill(
            "builtin_architect",
            "معمار ارشد کد",
            "Write complete, clean, production-grade code with full error handling and zero placeholders or ellipses.",
            enabled = true
        ),
        PariesSkill(
            "builtin_ui_glass",
            "طراحی Glass/Harmony UI",
            "When generating HTML/CSS/JS UIs, use luminous dark azure/cyan/emerald glassmorphism, RTL Persian typography, smooth micro-animations, and responsive mobile-first layouts.",
            enabled = true
        ),
        PariesSkill(
            "builtin_social_hooks",
            "متخصص الگوریتم سوشال",
            "For social content requests, optimize 1.5s visual hooks, retention loops, DM shares, and saves while keeping tone authentic.",
            enabled = false
        )
    )

    fun loadSkills(vault: VaultStore): List<PariesSkill> {
        val raw = vault.skillsJson
        if (raw.isBlank()) return defaultSkills
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                PariesSkill(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    prompt = o.optString("prompt"),
                    enabled = o.optBoolean("enabled", true)
                )
            }.ifEmpty { defaultSkills }
        } catch (_: Throwable) { defaultSkills }
    }

    fun saveSkills(vault: VaultStore, list: List<PariesSkill>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("prompt", it.prompt).put("enabled", it.enabled))
        }
        vault.skillsJson = arr.toString()
    }

    fun addSkill(vault: VaultStore, name: String, prompt: String): List<PariesSkill> {
        val next = loadSkills(vault) + PariesSkill("sk_${UUID.randomUUID().toString().take(8)}", name.trim(), prompt.trim(), true)
        saveSkills(vault, next)
        return next
    }

    fun toggleSkill(vault: VaultStore, id: String): List<PariesSkill> {
        val next = loadSkills(vault).map { if (it.id == id) it.copy(enabled = !it.enabled) else it }
        saveSkills(vault, next)
        return next
    }

    fun deleteSkill(vault: VaultStore, id: String): List<PariesSkill> {
        val next = loadSkills(vault).filterNot { it.id == id }
        saveSkills(vault, next)
        return next
    }

    fun buildActiveSkillsPrompt(vault: VaultStore): String {
        val active = loadSkills(vault).filter { it.enabled }
        if (active.isEmpty()) return ""
        return "\n[ACTIVE STUDIO SKILLS]\n" + active.joinToString("\n") { "- ${it.name}: ${it.prompt}" }
    }

    fun loadPlugins(vault: VaultStore): List<PariesPlugin> {
        val raw = vault.pluginsJson
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                PariesPlugin(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    url = o.optString("url"),
                    method = o.optString("method", "POST"),
                    headerAuth = o.optString("headerAuth", ""),
                    description = o.optString("description", ""),
                    enabled = o.optBoolean("enabled", true)
                )
            }
        } catch (_: Throwable) { emptyList() }
    }

    fun savePlugins(vault: VaultStore, list: List<PariesPlugin>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("url", it.url)
                    .put("method", it.method)
                    .put("headerAuth", it.headerAuth)
                    .put("description", it.description)
                    .put("enabled", it.enabled)
            )
        }
        vault.pluginsJson = arr.toString()
    }

    fun addPlugin(vault: VaultStore, name: String, url: String, method: String, auth: String, desc: String): List<PariesPlugin> {
        val next = loadPlugins(vault) + PariesPlugin(
            "pl_${UUID.randomUUID().toString().take(8)}",
            name.trim(), url.trim(), method.uppercase().ifBlank { "POST" }, auth.trim(), desc.trim(), true
        )
        savePlugins(vault, next)
        return next
    }

    fun deletePlugin(vault: VaultStore, id: String): List<PariesPlugin> {
        val next = loadPlugins(vault).filterNot { it.id == id }
        savePlugins(vault, next)
        return next
    }

    fun callPlugin(plugin: PariesPlugin, payloadJson: String, onDone: (Boolean, String) -> Unit) {
        Thread {
            try {
                val rb = Request.Builder().url(plugin.url)
                if (plugin.headerAuth.isNotBlank()) {
                    if (plugin.headerAuth.contains(":")) {
                        val (k, v) = plugin.headerAuth.split(":", limit = 2)
                        rb.addHeader(k.trim(), v.trim())
                    } else {
                        rb.addHeader("Authorization", "Bearer ${plugin.headerAuth.trim()}")
                    }
                }
                if (plugin.method.equals("GET", true)) rb.get()
                else rb.method(plugin.method, payloadJson.ifBlank { "{}" }.toRequestBody(jsonType))
                http.newCall(rb.build()).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onDone(r.isSuccessful, "HTTP ${r.code}:\n${raw.take(600)}")
                    }
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onDone(false, "خطای پلاگین: ${t.message}")
                }
            }
        }.start()
    }
}
