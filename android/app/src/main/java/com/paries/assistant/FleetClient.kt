package com.paries.assistant

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class FleetDevice(
    val deviceId: String,
    val name: String,
    val platform: String,
    val edition: String,
    val version: String,
    val status: String,
    val activeAction: String,
    val batteryPct: Int,
    val rttMs: Long,
    val lastSeenMs: Long,
    val cfColo: String
)

/**
 * Cross-Device Fleet Monitor backed by Cloudflare Worker KV (`PARIES_FLEET`).
 * Zero secrets leave the device — sends compact status telemetry only.
 */
object FleetClient {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun getDeviceId(ctx: Context): String {
        val raw = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "${Build.MODEL}_and"
        return "and_${raw.take(12)}"
    }

    fun sendHeartbeat(ctx: Context, vault: VaultStore, status: String, activeAction: String, rttMs: Long) {
        val base = vault.relayUrl.trim().trimEnd('/')
        val tok = vault.relayToken.trim()
        if (!vault.useRelay || base.isBlank() || tok.isBlank()) return
        Thread {
            try {
                val bm = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val lvl = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val batt = if (lvl >= 0 && scale > 0) (lvl * 100 / scale) else -1
                val body = JSONObject()
                    .put("deviceId", getDeviceId(ctx))
                    .put("name", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("platform", "Android ${Build.VERSION.RELEASE}")
                    .put("edition", if (BuildConfig.IS_OWNER) "owner" else "user")
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("status", status)
                    .put("activeAction", activeAction.take(100))
                    .put("batteryPct", batt)
                    .put("rttMs", rttMs)
                val req = Request.Builder()
                    .url("$base/fleet/heartbeat")
                    .addHeader("X-Paries-Token", tok)
                    .post(body.toString().toRequestBody(jsonType))
                    .build()
                http.newCall(req).execute().close()
            } catch (_: Throwable) {}
        }.start()
    }

    fun fetchDevices(vault: VaultStore, onDone: (Boolean, String, List<FleetDevice>) -> Unit) {
        val base = vault.relayUrl.trim().trimEnd('/')
        val tok = vault.relayToken.trim()
        if (base.isBlank() || tok.isBlank()) {
            onDone(false, "برای داشبورد دستگاه‌ها، آدرس و توکن Cloudflare Relay لازم است.", emptyList())
            return
        }
        Thread {
            try {
                val req = Request.Builder()
                    .url("$base/fleet/devices")
                    .addHeader("X-Paries-Token", tok)
                    .get().build()
                http.newCall(req).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    if (!r.isSuccessful) {
                        onDone(false, "Fleet HTTP ${r.code}: ${raw.take(140)}", emptyList())
                        return@Thread
                    }
                    val j = JSONObject(raw)
                    val arr = j.optJSONArray("devices") ?: JSONArray()
                    val list = (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        FleetDevice(
                            deviceId = o.optString("deviceId"),
                            name = o.optString("name"),
                            platform = o.optString("platform"),
                            edition = o.optString("edition", "user"),
                            version = o.optString("version"),
                            status = o.optString("status"),
                            activeAction = o.optString("activeAction"),
                            batteryPct = o.optInt("batteryPct", -1),
                            rttMs = o.optLong("rttMs", 0L),
                            lastSeenMs = o.optLong("lastSeenMs", 0L),
                            cfColo = o.optString("cfColo", "?")
                        )
                    }
                    onDone(true, "${list.size} دستگاه ثبت شده", list)
                }
            } catch (t: Throwable) {
                onDone(false, "خطای دریافت لیست دستگاه‌ها: ${t.message}", emptyList())
            }
        }.start()
    }
}
