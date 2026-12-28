package com.paries.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Deterministic on-device hardware, camera, audio, network/ping, permission & optional root (su) engine.
 * Lets Paries itself know the exact device topology without guessing or wasting AI round-trips.
 */
object DeviceIntelligence {

    @Volatile private var cachedSuPresent: Boolean? = null

    fun pingTier(rttMs: Long): String = when {
        rttMs <= 0L -> "UNKNOWN"
        rttMs < 150L -> "FAST"
        rttMs < 400L -> "MEDIUM"
        else -> "HIGH"
    }

    fun isSuBinaryPresent(): Boolean {
        cachedSuPresent?.let { return it }
        val paths = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
            "/data/local/xbin/su", "/data/local/bin/su",
            "/su/bin/su", "/system/app/Superuser.apk", "/system/sd/xbin/su"
        )
        val found = paths.any { try { File(it).exists() } catch (_: Throwable) { false } }
        cachedSuPresent = found
        return found
    }

    fun hasMediaPermission(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

    fun probeCameras(ctx: Context): JSONArray {
        val arr = JSONArray()
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "unknown"
                }
                val orient = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
                val focals = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(",") { String.format("%.1f", it) }.orEmpty()
                val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                val maxSz = sizes?.maxByOrNull { it.width * it.height }
                arr.put(
                    JSONObject()
                        .put("id", id)
                        .put("facing", facing)
                        .put("orientation_deg", orient)
                        .put("flash", flash)
                        .put("focal_mm", focals)
                        .put("max_jpeg", if (maxSz != null) "${maxSz.width}x${maxSz.height}" else "unknown")
                )
            }
        } catch (_: Throwable) {}
        return arr
    }

    fun probeAudioDevices(ctx: Context): JSONArray {
        val arr = JSONArray()
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val devs = am.getDevices(AudioManager.GET_DEVICES_ALL)
            for (d in devs) {
                val typeName = when (d.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
                    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin_mic"
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
                    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_audio"
                    else -> "type_${d.type}"
                }
                if (typeName.startsWith("type_") && arr.length() > 10) continue
                arr.put(
                    JSONObject()
                        .put("name", d.productName?.toString().orEmpty())
                        .put("kind", typeName)
                        .put("is_sink", d.isSink)
                        .put("is_source", d.isSource)
                )
            }
        } catch (_: Throwable) {}
        return arr
    }

    fun probeNetwork(ctx: Context, rttMs: Long): JSONObject {
        val obj = JSONObject()
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            val transport = when {
                caps == null -> "offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
            val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false
            obj.put("transport", transport)
                .put("vpn_active", vpn)
                .put("internet_validated", validated)
                .put("estimated_rtt_ms", rttMs)
                .put("ping_tier", pingTier(rttMs))
        } catch (_: Throwable) {
            obj.put("transport", "unknown").put("ping_tier", pingTier(rttMs))
        }
        return obj
    }

    fun probePermissions(ctx: Context, vault: VaultStore): JSONObject {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
        return JSONObject()
            .put("mic", granted(Manifest.permission.RECORD_AUDIO))
            .put("camera", granted(Manifest.permission.CAMERA))
            .put("photos_media", hasMediaPermission(ctx))
            .put("all_files", hasAllFilesAccess())
            .put("location", granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION))
            .put("overlay", Settings.canDrawOverlays(ctx))
            .put("accessibility", PariesAccessibilityService.instance != null)
            .put("screen_vision", PariesRuntimeState.projectionReady.value)
            .put("battery_unrestricted", pm.isIgnoringBatteryOptimizations(ctx.packageName))
            .put("su_binary_present", isSuBinaryPresent())
            .put("root_toggle_enabled", vault.rootEnabled)
    }

    fun buildCapabilitiesJson(ctx: Context, vault: VaultStore, rttMs: Long = 0L): JSONObject {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val stat = StatFs(Environment.getDataDirectory().path)
        val freeGb = (stat.availableBytes / (1024.0 * 1024.0 * 1024.0))
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val bm = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val battPct = if (lvl >= 0 && scale > 0) (lvl * 100 / scale) else -1

        return JSONObject()
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            .put("cpu_cores", Runtime.getRuntime().availableProcessors())
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
            .put("ram_total_mb", mi.totalMem / (1024 * 1024))
            .put("ram_free_mb", mi.availMem / (1024 * 1024))
            .put("storage_free_gb", String.format("%.2f", freeGb).toDoubleOrNull() ?: freeGb)
            .put("screen", "${dm.widthPixels}x${dm.heightPixels}@${dm.densityDpi}dpi")
            .put("battery_pct", battPct)
            .put("cameras", probeCameras(ctx))
            .put("audio_devices", probeAudioDevices(ctx))
            .put("network", probeNetwork(ctx, rttMs))
            .put("permissions", probePermissions(ctx, vault))
    }

    fun buildCompactSystemCard(ctx: Context, vault: VaultStore, rttMs: Long = 0L): String {
        val j = buildCapabilitiesJson(ctx, vault, rttMs)
        val cams = j.optJSONArray("cameras") ?: JSONArray()
        val camStr = (0 until cams.length()).joinToString(", ") { i ->
            val c = cams.getJSONObject(i)
            "#${c.optString("id")}:${c.optString("facing")}(${c.optString("max_jpeg")})"
        }.ifBlank { "none" }
        val net = j.optJSONObject("network") ?: JSONObject()
        val perms = j.optJSONObject("permissions") ?: JSONObject()
        return buildString {
            append("[DEVICE INTELLIGENCE]\n")
            append("Device: ${j.optString("device")} | Android ${j.optString("android")} | ${j.optString("screen")} | RAM free ${j.optLong("ram_free_mb")}/${j.optLong("ram_total_mb")}MB | Disk free ${j.optDouble("storage_free_gb")}GB | Battery ${j.optInt("battery_pct")}%\n")
            append("Cameras(${cams.length()}): $camStr\n")
            append("Network: ${net.optString("transport")} vpn=${net.optBoolean("vpn_active")} rtt=${net.optLong("estimated_rtt_ms")}ms (${net.optString("ping_tier")})\n")
            append("Perms: mic=${perms.optBoolean("mic")} cam=${perms.optBoolean("camera")} media=${perms.optBoolean("photos_media")} allFiles=${perms.optBoolean("all_files")} overlay=${perms.optBoolean("overlay")} a11y=${perms.optBoolean("accessibility")} screenVision=${perms.optBoolean("screen_vision")} suPresent=${perms.optBoolean("su_binary_present")} rootEnabled=${perms.optBoolean("root_toggle_enabled")}")
        }
    }

    fun listRecentPhotos(ctx: Context, limit: Int = 12): JSONObject {
        if (!hasMediaPermission(ctx)) {
            return JSONObject().put("ok", false).put("error", "دسترسی عکس‌ها/رسانه فعال نیست.")
        }
        val items = JSONArray()
        return try {
            val cols = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.DATE_MODIFIED
            )
            ctx.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                cols,
                null,
                null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val cap = limit.coerceIn(1, 30)
                while (c.moveToNext() && items.length() < cap) {
                    val id = c.getLong(0)
                    items.put(
                        JSONObject()
                            .put("id", id)
                            .put("name", c.getString(1) ?: "")
                            .put("size_bytes", c.getLong(2))
                            .put("modified_sec", c.getLong(3))
                    )
                }
            }
            JSONObject().put("ok", true).put("count", items.length()).put("photos", items)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "query_failed")
        }
    }

    fun listStorageFiles(subdir: String): JSONObject {
        val clean = subdir.trim().trim('/').replace("..", "")
        val root = Environment.getExternalStorageDirectory()
        val target = if (clean.isEmpty()) root else File(root, clean)
        return try {
            val list = target.listFiles()?.take(50) ?: return JSONObject().put("ok", false).put("error", "عدم دسترسی یا پوشه ناموجود: $clean")
            val arr = JSONArray()
            for (f in list) {
                arr.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("dir", f.isDirectory)
                        .put("size", if (f.isFile) f.length() else 0L)
                )
            }
            JSONObject().put("ok", true).put("path", target.absolutePath).put("count", arr.length()).put("items", arr)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "io_error")
        }
    }

    /** Optional user-authorized Root (su) command runner (Magisk / KernelSU). Never exploits or bypasses OS. */
    fun runRootShell(command: String, enabledByUser: Boolean, timeoutSec: Long = 15L): JSONObject {
        if (!enabledByUser) {
            return JSONObject().put("ok", false).put("error", "حالت Root (su) در تنظیمات پریس خاموش است. اگر گوشی روت است، آن را روشن کنید.")
        }
        if (!isSuBinaryPresent()) {
            return JSONObject().put("ok", false).put("error", "این گوشی روت نیست (باینری su پیدا نشد). اندروید بدون روت اجازه دسترسی Root به هیچ اپلیکیشنی نمی‌دهد.")
        }
        return try {
            val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                return JSONObject().put("ok", false).put("error", "root command timeout (${timeoutSec}s)")
            }
            val out = p.inputStream.bufferedReader().readText().take(3500)
            JSONObject().put("ok", p.exitValue() == 0).put("exit_code", p.exitValue()).put("output", out)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", "خطای اجرای su (احتمالاً در Magisk/KernelSU رد شده): ${t.message}")
        }
    }

    fun openSystemCamera(ctx: Context): Boolean {
        return try {
            val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
