package com.paries.assistant

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class LicenseState(
    val locked: Boolean = false,
    val reason: String = "checking", // owner | trial_active | approved | trial_expired | revoked | policy_cutoff | offline_trial
    val remainingMs: Long = 14L * 3600_000L,
    val trialHours: Double = 14.0,
    val deviceId: String = "",
    val offline: Boolean = false
)

data class LicenseRecord(
    val deviceId: String,
    val name: String,
    val platform: String,
    val version: String,
    val locked: Boolean,
    val approved: Boolean,
    val revoked: Boolean,
    val reason: String,
    val remainingMs: Long,
    val lastSeenMs: Long,
    val note: String
)

data class SupportMessageItem(
    val id: String,
    val deviceId: String,
    val name: String,
    val contact: String,
    val platform: String,
    val version: String,
    val message: String,
    val sentAtMs: Long
)

/**
 * Server-backed 14-hour Trial License Engine & Owner Purchase Inbox (v5.1.1).
 * - OWNER builds (BuildConfig.IS_OWNER == true) ALWAYS bypass the trial lock and NEVER get locked.
 * - USER builds check server UTC epoch on Cloudflare Worker KV (`paries-relay /license/check`) so
 *   changing the phone clock cannot bypass the 14-hour trial, AND Owner can remotely revoke/approve!
 */
object LicenseManager {
    const val DEFAULT_LICENSE_SERVER = "https://paries-relay.saeedrezaaj.workers.dev"
    private const val TRIAL_MS = 14L * 3600_000L
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun serverBase(vault: VaultStore): String =
        vault.relayUrl.trim().trimEnd('/').ifBlank { DEFAULT_LICENSE_SERVER }

    fun formatRemaining(ms: Long): String {
        if (ms <= 0L) return "۰:۰۰ (منقضی‌شده)"
        val totalMin = ms / 60_000L
        val h = totalMin / 60L
        val m = totalMin % 60L
        return if (h > 240L) "نامحدود (تأییدشده ✓)" else "${h} ساعت و ${m} دقیقه"
    }

    fun checkSync(ctx: Context, vault: VaultStore): LicenseState {
        val devId = FleetClient.getDeviceId(ctx)
        if (BuildConfig.IS_OWNER) {
            return LicenseState(locked = false, reason = "owner", remainingMs = Long.MAX_VALUE / 4, deviceId = devId)
        }
        val nowLocal = System.currentTimeMillis()
        if (vault.trialFirstSeenLocalMs <= 0L) vault.trialFirstSeenLocalMs = nowLocal

        try {
            val body = JSONObject()
                .put("deviceId", devId)
                .put("name", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("platform", "Android ${Build.VERSION.RELEASE}")
                .put("version", BuildConfig.VERSION_NAME)
            val req = Request.Builder()
                .url("${serverBase(vault)}/license/check")
                .post(body.toString().toRequestBody(jsonType))
                .build()
            http.newCall(req).execute().use { r ->
                val raw = r.body?.string().orEmpty()
                if (r.isSuccessful) {
                    val j = JSONObject(raw)
                    val locked = j.optBoolean("locked", false)
                    val reason = j.optString("reason", "trial_active")
                    val rem = j.optLong("remainingMs", TRIAL_MS)
                    val approved = j.optBoolean("approved", false)
                    val revoked = j.optBoolean("revoked", false)
                    val firstSrv = j.optLong("firstSeenMs", vault.trialFirstSeenLocalMs)
                    vault.trialFirstSeenLocalMs = firstSrv
                    vault.trialApprovedCached = approved
                    vault.trialRevokedCached = revoked
                    vault.lastServerCheckMs = j.optLong("serverMs", nowLocal)
                    return LicenseState(
                        locked = locked,
                        reason = reason,
                        remainingMs = rem,
                        trialHours = j.optDouble("trialHours", 14.0),
                        deviceId = devId,
                        offline = false
                    )
                }
            }
        } catch (_: Throwable) {}

        // Offline fallback uses encrypted local anchor (prevents simple airplane-mode bypass!)
        if (vault.trialRevokedCached) {
            return LicenseState(locked = true, reason = "revoked", remainingMs = 0L, deviceId = devId, offline = true)
        }
        if (vault.trialApprovedCached) {
            return LicenseState(locked = false, reason = "approved", remainingMs = Long.MAX_VALUE / 4, deviceId = devId, offline = true)
        }
        val effectiveNow = maxOf(nowLocal, vault.lastServerCheckMs)
        val elapsed = (effectiveNow - vault.trialFirstSeenLocalMs).coerceAtLeast(0L)
        val rem = (TRIAL_MS - elapsed).coerceAtLeast(0L)
        return LicenseState(
            locked = rem <= 0L,
            reason = if (rem <= 0L) "trial_expired" else "offline_trial",
            remainingMs = rem,
            deviceId = devId,
            offline = true
        )
    }

    fun checkAsync(ctx: Context, vault: VaultStore, onDone: (LicenseState) -> Unit) {
        Thread {
            val st = checkSync(ctx, vault)
            android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(st) }
        }.start()
    }

    fun sendSupportMessage(
        ctx: Context,
        vault: VaultStore,
        name: String,
        contact: String,
        message: String,
        onDone: (Boolean, String) -> Unit
    ) {
        Thread {
            val body = JSONObject()
                .put("deviceId", FleetClient.getDeviceId(ctx))
                .put("name", name.trim())
                .put("contact", contact.trim())
                .put("message", message.trim())
                .put("platform", "Android ${Build.VERSION.RELEASE}")
                .put("version", BuildConfig.VERSION_NAME)
            try {
                val req = Request.Builder()
                    .url("${serverBase(vault)}/support/message")
                    .post(body.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    val res = if (r.isSuccessful) {
                        true to "✓ پیام شما برای مالک ارسال شد! به‌زودی بررسی و دستگاهتان فعال می‌شود."
                    } else {
                        val err = try { JSONObject(raw).optString("error") } catch (_: Throwable) { "" }
                        false to (err.ifBlank { "خطای ارسال پیام (HTTP ${r.code})" })
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(res.first, res.second) }
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onDone(false, "خطای شبکه: ${t.message}")
                }
            }
        }.start()
    }

    // ---------------- Owner-Only Endpoints (require RELAY_TOKEN) ----------------

    fun fetchLicenses(vault: VaultStore, onDone: (Boolean, String, List<LicenseRecord>) -> Unit) {
        val tok = vault.relayToken.trim()
        if (tok.isBlank()) {
            onDone(false, "برای مدیریت لایسنس‌ها، RELAY_TOKEN مالک در تنظیمات لازم است.", emptyList()); return
        }
        Thread {
            try {
                val req = Request.Builder()
                    .url("${serverBase(vault)}/license/list")
                    .addHeader("X-Paries-Token", tok)
                    .get().build()
                http.newCall(req).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    if (!r.isSuccessful) {
                        onDone(false, "HTTP ${r.code}: ${raw.take(120)}", emptyList()); return@Thread
                    }
                    val arr = JSONObject(raw).optJSONArray("licenses") ?: JSONArray()
                    val list = (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        LicenseRecord(
                            deviceId = o.optString("deviceId"),
                            name = o.optString("name"),
                            platform = o.optString("platform"),
                            version = o.optString("version"),
                            locked = o.optBoolean("locked"),
                            approved = o.optBoolean("approved"),
                            revoked = o.optBoolean("revoked"),
                            reason = o.optString("reason"),
                            remainingMs = o.optLong("remainingMs"),
                            lastSeenMs = o.optLong("lastSeenMs"),
                            note = o.optString("note")
                        )
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onDone(true, "${list.size} دستگاه ثبت شده", list)
                    }
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onDone(false, "خطا: ${t.message}", emptyList())
                }
            }
        }.start()
    }

    fun setLicenseAction(vault: VaultStore, deviceId: String, action: String, onDone: (Boolean, String) -> Unit) {
        val tok = vault.relayToken.trim()
        if (tok.isBlank()) { onDone(false, "RELAY_TOKEN لازم است."); return }
        Thread {
            try {
                val body = JSONObject().put("deviceId", deviceId).put("action", action)
                val req = Request.Builder()
                    .url("${serverBase(vault)}/license/set")
                    .addHeader("X-Paries-Token", tok)
                    .post(body.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { r ->
                    val ok = r.isSuccessful
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onDone(ok, if (ok) "✓ عملیات «$action» اعمال شد." else "HTTP ${r.code}")
                    }
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(false, "خطا: ${t.message}") }
            }
        }.start()
    }

    fun lockAllExistingUsers(vault: VaultStore, onDone: (Boolean, String) -> Unit) {
        val tok = vault.relayToken.trim()
        if (tok.isBlank()) { onDone(false, "RELAY_TOKEN لازم است."); return }
        Thread {
            try {
                val body = JSONObject().put("lockAllExisting", true).put("trialHours", 14)
                val req = Request.Builder()
                    .url("${serverBase(vault)}/license/policy")
                    .addHeader("X-Paries-Token", tok)
                    .post(body.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { r ->
                    val ok = r.isSuccessful
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onDone(ok, if (ok) "✓ همه کاربران تأییدنشده قبلی قفل شدند." else "HTTP ${r.code}")
                    }
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(false, "خطا: ${t.message}") }
            }
        }.start()
    }

    fun fetchInbox(vault: VaultStore, onDone: (Boolean, String, List<SupportMessageItem>) -> Unit) {
        val tok = vault.relayToken.trim()
        if (tok.isBlank()) { onDone(false, "RELAY_TOKEN لازم است.", emptyList()); return }
        Thread {
            try {
                val req = Request.Builder()
                    .url("${serverBase(vault)}/support/inbox")
                    .addHeader("X-Paries-Token", tok)
                    .get().build()
                http.newCall(req).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    if (!r.isSuccessful) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(false, "HTTP ${r.code}", emptyList()) }
                        return@Thread
                    }
                    val arr = JSONObject(raw).optJSONArray("messages") ?: JSONArray()
                    val list = (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        SupportMessageItem(
                            id = o.optString("id"),
                            deviceId = o.optString("deviceId"),
                            name = o.optString("name"),
                            contact = o.optString("contact"),
                            platform = o.optString("platform"),
                            version = o.optString("version"),
                            message = o.optString("message"),
                            sentAtMs = o.optLong("sentAtMs")
                        )
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onDone(true, "${list.size} پیام خرید/تمدید", list)
                    }
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(false, "خطا: ${t.message}", emptyList()) }
            }
        }.start()
    }

    fun deleteInbox(vault: VaultStore, id: String, onDone: (Boolean) -> Unit) {
        val tok = vault.relayToken.trim()
        if (tok.isBlank()) { onDone(false); return }
        Thread {
            try {
                val req = Request.Builder()
                    .url("${serverBase(vault)}/support/delete")
                    .addHeader("X-Paries-Token", tok)
                    .post(JSONObject().put("id", id).toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().use { r ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(r.isSuccessful) }
                }
            } catch (_: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(false) }
            }
        }.start()
    }
}
