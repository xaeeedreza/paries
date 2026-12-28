package com.paries.assistant

import android.content.Context
import android.content.Intent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class PlatformSpec(
    val id: String,
    val name: String,
    val pkgHint: String,
    val aspect: String,
    val bestDuration: String,
    val algorithmSignals: String,
    val bestTimesTehran: String
)

/**
 * Algorithm-Aware Social Media Strategy & Official API Hub.
 * Supports legitimate content creation, algorithm analysis, scheduling drafts/reminders, native share intents,
 * and direct posting to the user's OWN Telegram channel/chat via Bot API token.
 * Note: Does NOT automate bulk follow/unfollow/like/view inflation.
 */
object SocialMediaEngine {
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    val PLATFORMS = listOf(
        PlatformSpec("instagram", "Instagram Reels/Post", "com.instagram.android", "9:16 (1080×1920)", "15–45s", "Sends/DM Shares > Saves > Watch-Time/Rewatches > Comments > Likes; strong 1.5s visual hook + loop ending.", "12:30–14:00 و 20:30–23:00"),
        PlatformSpec("youtube", "YouTube Shorts/Video", "com.google.android.youtube", "9:16 / 16:9", "30–58s (Shorts) / 8–14m", "CTR × Average View Duration (AVD) + Session Time; pattern interrupt every 6–10s.", "16:00–19:00 و 21:00–23:30"),
        PlatformSpec("tiktok", "TikTok", "com.zhiliaoapp.musically", "9:16 (1080×1920)", "18–50s", "Completion rate % + first 3s hold + SEO keywords in spoken audio/caption.", "19:00–23:30"),
        PlatformSpec("telegram", "Telegram Channel", "org.telegram.messenger", "16:9 / 4:5 / متن", "مختصر + مدیا", "Forward rate, reaction speed, clean formatting, pinned index, consistent schedule.", "09:30–11:30 و 20:00–22:30"),
        PlatformSpec("x", "X / Twitter", "com.twitter.android", "16:9 / 1:1", "رشته‌توییت ۵–۷ تایی", "Reply depth + Bookmarks + dwell time; avoid external links in tweet #1.", "10:00–13:00 و 21:30–23:30"),
        PlatformSpec("linkedin", "LinkedIn", "com.linkedin.android", "4:5 / PDF Carousel", "۳۰۰–۸۰۰ کلمه یا اسلاید", "Dwell time + substantive comments in first 60m + saves.", "09:00–11:30 (شنبه تا چهارشنبه)")
    )

    fun buildAlgorithmPromptContext(): String {
        return "[SOCIAL MEDIA ALGORITHM KNOWLEDGE]\n" +
            PLATFORMS.joinToString("\n") { "- ${it.name} (${it.aspect}, ${it.bestDuration}): ${it.algorithmSignals} | Best time(IR): ${it.bestTimesTehran}" }
    }

    fun getStrategyCard(platformId: String): PlatformSpec =
        PLATFORMS.firstOrNull { it.id == platformId.lowercase() } ?: PLATFORMS.first()

    fun shareDraft(ctx: Context, platformId: String, text: String) {
        val spec = getStrategyCard(platformId)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (spec.pkgHint.isNotBlank()) setPackage(spec.pkgHint)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(i)
        } catch (_: Throwable) {
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }, "اشتراک‌گذاری در ${spec.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** Sends a real message to the user's OWN Telegram channel/chat via official Telegram Bot API. */
    fun postToTelegramChannelSync(botToken: String, chatId: String, text: String): Pair<Boolean, String> {
        val tok = botToken.trim()
        val cid = chatId.trim()
        if (tok.isBlank() || cid.isBlank()) {
            return false to "توکن ربات تلگرام (Bot Token) یا آیدی کانال (Chat ID) در تنظیمات وارد نشده است."
        }
        return try {
            val body = JSONObject().put("chat_id", cid).put("text", text)
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$tok/sendMessage")
                .post(body.toString().toRequestBody(jsonType))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) true to "پست با موفقیت در کانال تلگرام منتشر شد ✓"
                else false to "Telegram HTTP ${resp.code}: ${raw.take(180)}"
            }
        } catch (t: Throwable) {
            false to "خطای ارسال تلگرام: ${t.message}"
        }
    }
}
