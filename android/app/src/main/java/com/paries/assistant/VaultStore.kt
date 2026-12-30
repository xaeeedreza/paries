package com.paries.assistant

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

data class VoiceOption(val id: String, val label: String)

object PariesVoices {
    val ALL = listOf(
        VoiceOption("Puck", "Puck · پسر پرانرژی"),
        VoiceOption("Fenrir", "Fenrir · پسر پرشور"),
        VoiceOption("Achird", "Achird · پسر صمیمی"),
        VoiceOption("Sadachbia", "Sadachbia · پسر سرزنده"),
        VoiceOption("fa-ir-csagent-1", "فارسی (اصفهان)"),
        VoiceOption("Charon", "Charon · مرد آرام"),
    )
}

class VaultStore(context: Context) {
    private val prefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "paries_vault_v4",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Throwable) {
        context.getSharedPreferences("paries_settings_fallback", Context.MODE_PRIVATE)
    }

    var apiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(v) { prefs.edit().putString("gemini_api_key", v.trim()).apply() }

    var openAiKey: String
        get() = prefs.getString("openai_api_key", "") ?: ""
        set(v) { prefs.edit().putString("openai_api_key", v.trim()).apply() }

    /** Anthropic Claude API key (encrypted in Android Keystore) — usable across Chat, Code Studio & Tools. */
    var claudeApiKey: String
        get() = prefs.getString("claude_api_key", "") ?: ""
        set(v) { prefs.edit().putString("claude_api_key", v.trim()).apply() }

    var claudeModel: String
        get() = prefs.getString("claude_model", "claude-sonnet-4-5") ?: "claude-sonnet-4-5"
        set(v) { prefs.edit().putString("claude_model", v.trim().ifBlank { "claude-sonnet-4-5" }).apply() }

    var aiProvider: String
        get() = prefs.getString("ai_provider", "auto") ?: "auto" // auto | gemini | openai | claude
        set(v) { prefs.edit().putString("ai_provider", v).apply() }

    var voiceEngine: String
        get() = prefs.getString("voice_engine", "dual") ?: "dual" // dual | gemini | openai
        set(v) { prefs.edit().putString("voice_engine", v).apply() }

    var useRelay: Boolean
        get() = prefs.getBoolean("use_relay", false)
        set(v) { prefs.edit().putBoolean("use_relay", v).apply() }

    var relayUrl: String
        get() = prefs.getString("relay_url", "") ?: ""
        set(v) { prefs.edit().putString("relay_url", v.trim().trimEnd('/')).apply() }

    var relayToken: String
        get() = prefs.getString("relay_token", "") ?: ""
        set(v) { prefs.edit().putString("relay_token", v.trim()).apply() }

    var voice: String
        get() = prefs.getString("voice", "Puck") ?: "Puck"
        set(v) { prefs.edit().putString("voice", v).apply() }

    /** Selectable Gemini reasoning/multimodal/code model (Helium, Neon, Carbon, Hydrogen, 3.8 Flash, 3.1 Pro). */
    var geminiModel: String
        get() = prefs.getString("gemini_model", "gemini-4-neon") ?: "gemini-4-neon"
        set(v) { prefs.edit().putString("gemini_model", v.trim().ifBlank { "gemini-4-neon" }).apply() }

    /** Selectable Live Bidirectional Voice model (Gemini 4 Live, 3.8 Extended Thinking, 3.8 Live, 2.5 Native Audio). */
    var voiceModel: String
        get() = prefs.getString("voice_model", "gemini-4-live") ?: "gemini-4-live"
        set(v) { prefs.edit().putString("voice_model", v.trim().ifBlank { "gemini-4-live" }).apply() }

    /** Voice thinking depth (minimal | low | medium | high) for Pro reasoning during live calls. */
    var thinkingLevel: String
        get() = prefs.getString("thinking_level", "minimal") ?: "minimal"
        set(v) { prefs.edit().putString("thinking_level", v).apply() }

    var explainMode: Boolean
        get() = prefs.getBoolean("explain_mode", true)
        set(v) { prefs.edit().putBoolean("explain_mode", v).apply() }

    var instantMode: Boolean
        get() = prefs.getBoolean("instant_mode", true)
        set(v) { prefs.edit().putBoolean("instant_mode", v).apply() }

    var speakerMuted: Boolean
        get() = prefs.getBoolean("speaker_muted", false)
        set(v) { prefs.edit().putBoolean("speaker_muted", v).apply() }

    /** Route call output to main loudspeaker instead of earpiece (fixes quiet volume in MODE_IN_COMMUNICATION). */
    var loudspeakerOn: Boolean
        get() = prefs.getBoolean("loudspeaker_on", true)
        set(v) { prefs.edit().putBoolean("loudspeaker_on", v).apply() }

    /** Soft-limited playback loudness boost (1.0x .. 2.2x). */
    var volumeGain: Float
        get() = prefs.getFloat("volume_gain", 1.35f).coerceIn(1.0f, 2.2f)
        set(v) { prefs.edit().putFloat("volume_gain", v.coerceIn(1.0f, 2.2f)).apply() }

    /** Local cached trial anchor for offline tamper-resistance (server UTC remains authoritative). */
    var trialFirstSeenLocalMs: Long
        get() = prefs.getLong("trial_first_seen_ms", 0L)
        set(v) { prefs.edit().putLong("trial_first_seen_ms", v).apply() }

    var trialApprovedCached: Boolean
        get() = prefs.getBoolean("trial_approved_cached", false)
        set(v) { prefs.edit().putBoolean("trial_approved_cached", v).apply() }

    var trialRevokedCached: Boolean
        get() = prefs.getBoolean("trial_revoked_cached", false)
        set(v) { prefs.edit().putBoolean("trial_revoked_cached", v).apply() }

    var lastServerCheckMs: Long
        get() = prefs.getLong("last_srv_check_ms", 0L)
        set(v) { prefs.edit().putLong("last_srv_check_ms", v).apply() }

    /** Custom Skills & Plugins JSON persisted safely. */
    var skillsJson: String
        get() = prefs.getString("skills_json", "") ?: ""
        set(v) { prefs.edit().putString("skills_json", v).apply() }

    var pluginsJson: String
        get() = prefs.getString("plugins_json", "") ?: ""
        set(v) { prefs.edit().putString("plugins_json", v).apply() }

    var keepAliveBackground: Boolean
        get() = prefs.getBoolean("keep_alive_bg", true)
        set(v) { prefs.edit().putBoolean("keep_alive_bg", v).apply() }

    var floatingOrbEnabled: Boolean
        get() = prefs.getBoolean("floating_orb_enabled", true)
        set(v) { prefs.edit().putBoolean("floating_orb_enabled", v).apply() }

    var orbOpacity: Float
        get() = prefs.getFloat("orb_opacity", 0.94f).coerceIn(0.45f, 1.0f)
        set(v) { prefs.edit().putFloat("orb_opacity", v.coerceIn(0.45f, 1.0f)).apply() }

    /** Optional user-authorized Root (su) command access for Magisk/KernelSU rooted devices. */
    var rootEnabled: Boolean
        get() = prefs.getBoolean("root_enabled", false)
        set(v) { prefs.edit().putBoolean("root_enabled", v).apply() }

    /** Optional official Telegram Bot API credentials for user's own channel/chat posting. */
    var telegramBotToken: String
        get() = prefs.getString("tg_bot_token", "") ?: ""
        set(v) { prefs.edit().putString("tg_bot_token", v.trim()).apply() }

    var telegramChatId: String
        get() = prefs.getString("tg_chat_id", "") ?: ""
        set(v) { prefs.edit().putString("tg_chat_id", v.trim()).apply() }

    /** Strict Acoustic Echo Lock: OFF by default for snappier response on Android 8.0 / high-ping links. */
    var strictEchoCancel: Boolean
        get() = prefs.getBoolean("strict_echo_cancel", false)
        set(v) { prefs.edit().putBoolean("strict_echo_cancel", v).apply() }

    /** Mic capture source: "auto" (VOICE_COMM with dead-HAL auto-fallback to MIC), "voice_comm", or "mic_raw". */
    var micSourceMode: String
        get() = prefs.getString("mic_source_mode", "auto") ?: "auto"
        set(v) { prefs.edit().putString("mic_source_mode", v).apply() }

    /** Encrypted GitHub + Cloudflare Developer Tokens (never committed to Git). */
    var githubToken: String
        get() = prefs.getString("github_pat", "") ?: ""
        set(v) { prefs.edit().putString("github_pat", v.trim()).apply() }

    var githubOwner: String
        get() = prefs.getString("github_owner", "") ?: ""
        set(v) { prefs.edit().putString("github_owner", v.trim()).apply() }

    var githubRepo: String
        get() = prefs.getString("github_repo", "") ?: ""
        set(v) { prefs.edit().putString("github_repo", v.trim()).apply() }

    var cloudflareToken: String
        get() = prefs.getString("cf_api_token", "") ?: ""
        set(v) { prefs.edit().putString("cf_api_token", v.trim()).apply() }

    var cloudflareAccountId: String
        get() = prefs.getString("cf_account_id", "") ?: ""
        set(v) { prefs.edit().putString("cf_account_id", v.trim()).apply() }

    fun cycleVoice(): String {
        val ids = PariesVoices.ALL.map { it.id }
        val next = ids[(ids.indexOf(voice) + 1) % ids.size]
        voice = next
        return next
    }
}
