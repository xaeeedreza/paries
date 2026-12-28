package com.paries.assistant

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScheduledTask(
    val id: String,
    val title: String,
    val actionType: String, // reminder | check_news | open_app | social_post_draft | telegram_post | sms_draft | call_prompt | ai_task | music_job
    val payload: String,
    val triggerAtMs: Long,
    val repeatMinutes: Int = 0,
    val enabled: Boolean = true
)

/**
 * Real Android AlarmManager Scheduler + Reboot Recovery Receiver.
 * Supports one-shot ("10 دقیقه دیگه") and recurring tasks (daily news, post reminders, SMS/Call drafts, Telegram bot posts, AI prompts).
 * Safety guardrail: rejects automated bulk follow/unfollow/like/view inflation loops.
 */
object PariesScheduler {
    private const val PREF = "paries_scheduler_v5"
    private const val KEY = "tasks_json"
    private const val CH_ID = "paries_scheduler_channel"

    private val FORBIDDEN_SPAM_PATTERNS = listOf("auto_follow", "auto_unfollow", "follow_loop", "unfollow_loop", "auto_like", "like_bot", "fake_view", "فالو کن", "آنفالو کن")

    fun listTasks(ctx: Context): List<ScheduledTask> {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        val out = mutableListOf<ScheduledTask>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    ScheduledTask(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        actionType = o.optString("actionType", "reminder"),
                        payload = o.optString("payload"),
                        triggerAtMs = o.optLong("triggerAtMs"),
                        repeatMinutes = o.optInt("repeatMinutes", 0),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
        } catch (_: Throwable) {}
        return out.sortedBy { it.triggerAtMs }
    }

    private fun saveTasks(ctx: Context, list: List<ScheduledTask>) {
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("actionType", t.actionType)
                    .put("payload", t.payload)
                    .put("triggerAtMs", t.triggerAtMs)
                    .put("repeatMinutes", t.repeatMinutes)
                    .put("enabled", t.enabled)
            )
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    fun scheduleTask(
        ctx: Context,
        title: String,
        actionType: String,
        payload: String,
        delayMinutes: Double,
        repeatMinutes: Int = 0
    ): Pair<Boolean, String> {
        val checkStr = "${actionType.lowercase()} ${title.lowercase()} ${payload.lowercase()}"
        if (FORBIDDEN_SPAM_PATTERNS.any { checkStr.contains(it) }) {
            return false to "اتوماسیون گروهی فالو/آنفالو/لایک پشتیبانی نمی‌شود (هم خلاف قوانین پلتفرم است و هم خطر بن اکانت دارد). به‌جای آن می‌توانید یادآور پست، کپشن، آنالیز الگوریتم یا ارسال مجاز به کانال تلگرام خودتان را زمان‌بندی کنید."
        }
        val id = "t_${System.currentTimeMillis()}"
        val triggerMs = System.currentTimeMillis() + (delayMinutes.coerceAtLeast(0.5) * 60_000.0).toLong()
        val task = ScheduledTask(
            id = id,
            title = title.ifBlank { "وظیفه پریس" },
            actionType = actionType.ifBlank { "reminder" },
            payload = payload,
            triggerAtMs = triggerMs,
            repeatMinutes = if (repeatMinutes > 0) repeatMinutes.coerceAtLeast(15) else 0
        )
        val cur = listTasks(ctx).toMutableList()
        cur.add(task)
        saveTasks(ctx, cur)
        armAlarm(ctx, task)
        val fmt = SimpleDateFormat("HH:mm", Locale.US).format(Date(triggerMs))
        val rep = if (task.repeatMinutes > 0) " (تکرار هر ${task.repeatMinutes} دقیقه)" else ""
        return true to "زمان‌بندی شد: «${task.title}» ساعت $fmt$rep ✓"
    }

    fun cancelTask(ctx: Context, id: String): Boolean {
        val cur = listTasks(ctx)
        val next = cur.filterNot { it.id == id }
        if (next.size == cur.size) return false
        saveTasks(ctx, next)
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            ctx, id.hashCode(),
            Intent(ctx, PariesAlarmReceiver::class.java).putExtra("task_id", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
        return true
    }

    fun rearmAll(ctx: Context) {
        val now = System.currentTimeMillis()
        listTasks(ctx).filter { it.enabled }.forEach { t ->
            if (t.triggerAtMs > now) armAlarm(ctx, t)
        }
    }

    fun armAlarm(ctx: Context, task: ScheduledTask) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val i = Intent(ctx, PariesAlarmReceiver::class.java).apply {
            action = "com.paries.assistant.SCHEDULED_TASK"
            putExtra("task_id", task.id)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, task.id.hashCode(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMs, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMs, pi)
            }
        } catch (_: Throwable) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMs, pi)
        }
    }

    fun notify(ctx: Context, notifId: Int, title: String, text: String, contentIntent: PendingIntent? = null) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CH_ID, "Paries Scheduled Tasks", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val openApp = contentIntent ?: PendingIntent.getActivity(
            ctx, notifId, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, CH_ID)
            .setSmallIcon(R.drawable.paries_avatar)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openApp)
            .build()
        nm.notify(notifId, n)
    }
}

class PariesAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            PariesScheduler.rearmAll(ctx)
            return
        }
        val taskId = intent.getStringExtra("task_id") ?: return
        val all = PariesScheduler.listTasks(ctx).toMutableList()
        val task = all.firstOrNull { it.id == taskId } ?: return

        val vault = VaultStore(ctx)
        val nid = task.id.hashCode()
        val pending = goAsync()
        Thread {
            try {
                when (task.actionType) {
                    "check_news" -> {
                        val query = task.payload.ifBlank { "مهم‌ترین اخبار فناوری و هوش مصنوعی امروز" }
                        GeminiStudioClient.searchWebGroundedSync(vault, query).let { r ->
                            val txt = if (r.ok) r.text.take(600) else "خطا در بررسی اخبار: ${r.text}"
                            PariesRuntimeState.pushTranscript("model", "🗞️ [خبر زمان‌بندی‌شده]\n$txt")
                            PariesScheduler.notify(ctx, nid, "🗞️ ${task.title}", txt)
                        }
                    }
                    "ai_task" -> {
                        GeminiStudioClient.chatLatestSync(vault, task.payload).let { r ->
                            PariesRuntimeState.pushTranscript("model", "⏰ [${task.title}]\n${r.text}")
                            PariesScheduler.notify(ctx, nid, "🤖 ${task.title}", r.text.take(600))
                        }
                    }
                    "telegram_post" -> {
                        val r = SocialMediaEngine.postToTelegramChannelSync(vault.telegramBotToken, vault.telegramChatId, task.payload)
                        PariesScheduler.notify(ctx, nid, if (r.first) "✓ پست تلگرام ارسال شد" else "⚠️ خطای پست تلگرام", r.second)
                    }
                    "social_post_draft" -> {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, task.payload)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val pi = PendingIntent.getActivity(
                            ctx, nid, Intent.createChooser(shareIntent, "انتشار در شبکه اجتماعی"),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        PariesScheduler.notify(ctx, nid, "📲 زمان انتشار: ${task.title}", task.payload.take(400), pi)
                    }
                    "sms_draft" -> {
                        // payload format: phone|message
                        val parts = task.payload.split("|", limit = 2)
                        val phone = parts.getOrNull(0).orEmpty().trim()
                        val body = parts.getOrNull(1).orEmpty().trim()
                        val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phone")).apply {
                            putExtra("sms_body", body)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val pi = PendingIntent.getActivity(ctx, nid, smsIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                        PariesScheduler.notify(ctx, nid, "✉️ پیامک آماده: ${task.title}", "به $phone: $body", pi)
                    }
                    "call_prompt" -> {
                        val phone = task.payload.trim()
                        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val pi = PendingIntent.getActivity(ctx, nid, dialIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                        PariesScheduler.notify(ctx, nid, "📞 یادآور تماس: ${task.title}", "برای شماره‌گیری $phone بزنید", pi)
                    }
                    "open_app" -> {
                        PariesAccessibilityService.instance?.launchAppByName(task.payload)
                        PariesScheduler.notify(ctx, nid, "🚀 ${task.title}", "برنامه ${task.payload} فراخوانی شد.")
                    }
                    "music_job" -> {
                        val r = GeminiStudioClient.generateMusicSync(ctx, vault, task.payload)
                        PariesScheduler.notify(ctx, nid, if (r.ok) "🎵 آهنگ ساخته شد!" else "⚠️ خطای Lyria", r.text)
                    }
                    else -> {
                        PariesRuntimeState.pushTranscript("sys", "⏰ یادآور: ${task.title} — ${task.payload}")
                        PariesScheduler.notify(ctx, nid, "⏰ ${task.title}", task.payload.ifBlank { task.title })
                    }
                }
                // Re-arm if recurring, else remove
                if (task.repeatMinutes > 0) {
                    val next = task.copy(triggerAtMs = System.currentTimeMillis() + task.repeatMinutes * 60_000L)
                    val updated = PariesScheduler.listTasks(ctx).map { if (it.id == task.id) next else it }
                    ctx.getSharedPreferences("paries_scheduler_v5", Context.MODE_PRIVATE).edit().apply {
                        val arr = JSONArray()
                        updated.forEach { t ->
                            arr.put(JSONObject().put("id", t.id).put("title", t.title).put("actionType", t.actionType).put("payload", t.payload).put("triggerAtMs", t.triggerAtMs).put("repeatMinutes", t.repeatMinutes).put("enabled", t.enabled))
                        }
                        putString("tasks_json", arr.toString())
                    }.apply()
                    PariesScheduler.armAlarm(ctx, next)
                } else {
                    PariesScheduler.cancelTask(ctx, task.id)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}
