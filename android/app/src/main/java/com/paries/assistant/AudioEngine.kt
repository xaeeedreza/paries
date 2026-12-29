package com.paries.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Studio-grade full-duplex audio engine (v5.1.0 — Anti-Echo & High-Ping Resilient):
 * 1) Hardware DSP AEC: AudioManager.MODE_IN_COMMUNICATION + USAGE_VOICE_COMMUNICATION + shared audioSessionId
 * 2) Exact Playout-Head Tail Guard: tracks queued bytes + AudioTrack.playbackHeadPosition + 550ms room-reverb tail
 *    (fixes the critical bug where 96KB jitter buffer kept playing 1.5-2s AFTER write() returned!)
 * 3) Envelope-Adaptive Double-Talk / Barge-In Gate: suppresses speaker bleed & only opens for deliberate loud user speech
 * 4) High-Ping Jitter Buffer: dedicated urgent-audio thread with adaptive pre-roll
 */
class AudioEngine(
    private val context: Context,
    private val onMicChunk: (ByteArray) -> Unit,
    private val onLevel: (Float) -> Unit
) {
    @Volatile var micMuted: Boolean = false
    @Volatile var speakerMuted: Boolean = false
    @Volatile var loudspeakerOn: Boolean = true
    @Volatile var volumeGain: Float = 1.35f
    @Volatile var highPingJitterMode: Boolean = false
    @Volatile var strictEchoCancel: Boolean = true
    @Volatile private var running = false

    // Exact playout tracking (prevents self-hearing during jitter-buffered playback!)
    @Volatile private var totalFramesWritten: Long = 0L
    @Volatile private var estimatedPlayoutEndMs: Long = 0L
    @Volatile private var lastPlayoutActiveMs: Long = 0L
    @Volatile private var recentSpkRms: Float = 0f
    @Volatile private var consecutiveBargeFrames: Int = 0
    @Volatile private var prevAudioMode: Int = AudioManager.MODE_NORMAL
    @Volatile private var prevSpeakerphoneOn: Boolean = false
    @Volatile private var audioFocusChangedMode: Boolean = false
    @Volatile private var activeOutputRoute: String = "default"

    private val spkQueue = LinkedBlockingQueue<ByteArray>(240)
    private var audioManager: AudioManager? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    /** True while speaker hardware/queue still has unplayed audio OR within room-reverb tail window. */
    val isSpeakerActivelyEmitting: Boolean
        get() {
            if (speakerMuted || !running) return false
            val now = System.currentTimeMillis()
            if (spkQueue.isNotEmpty() || now < estimatedPlayoutEndMs) return true
            val head = try { track?.playbackHeadPosition?.toLong()?.and(0xFFFFFFFFL) ?: totalFramesWritten } catch (_: Throwable) { totalFramesWritten }
            val unplayedFrames = totalFramesWritten - head
            return unplayedFrames > 480L // >20ms still in AudioTrack hardware ring
        }

    val isInEchoTail: Boolean
        get() {
            if (speakerMuted) return false
            val now = System.currentTimeMillis()
            if (isSpeakerActivelyEmitting) {
                lastPlayoutActiveMs = now
                return true
            }
            val tailMs = if (strictEchoCancel) 650L else 420L
            return (now - lastPlayoutActiveMs) < tailMs
        }

    // Legacy compatibility alias
    val isEchoGuarded: Boolean get() = isInEchoTail

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        spkQueue.clear()
        totalFramesWritten = 0L
        estimatedPlayoutEndMs = 0L
        lastPlayoutActiveMs = 0L
        recentSpkRms = 0f
        consecutiveBargeFrames = 0

        // CRITICAL FIX: Switch Android AudioManager into MODE_IN_COMMUNICATION so hardware AEC
        // receives the speaker reference signal on Qualcomm/MediaTek/Exynos/Kirin devices!
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager = am
        try {
            prevAudioMode = am.mode
            @Suppress("DEPRECATION")
            prevSpeakerphoneOn = am.isSpeakerphoneOn
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                audioFocusChangedMode = true
            }
            applyOutputRoute()
        } catch (_: Throwable) {}

        // 16 kHz mono PCM16 mic with hardware AEC + NS (disable aggressive AGC so faint echo isn't amplified!)
        val inMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(inMin * 2, 6144)
        )
        record = rec
        val sharedSessionId = rec.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            aec = try { AcousticEchoCanceler.create(sharedSessionId)?.apply { enabled = true } } catch (_: Throwable) { null }
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = try { NoiseSuppressor.create(sharedSessionId)?.apply { enabled = true } } catch (_: Throwable) { null }
        }
        if (AutomaticGainControl.isAvailable()) {
            // Explicitly disable AGC to avoid boosting room speaker echo back into the mic!
            agc = try { AutomaticGainControl.create(sharedSessionId)?.apply { enabled = false } } catch (_: Throwable) { null }
        }

        // 24 kHz mono PCM16 speaker output using USAGE_VOICE_COMMUNICATION + shared audioSessionId
        val outMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(24000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(outMin * 4, 98_304))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setSessionId(sharedSessionId)
            .build()
        track?.play()
        rec.startRecording()

        PariesRuntimeState.pushDiag("AUDIO DSP v5.1.1: mode=IN_COMM route=$activeOutputRoute gain=${"%.2f".format(volumeGain)} aec=${aec?.enabled == true} ns=${ns?.enabled == true} strict=$strictEchoCancel")

        // Dedicated jitter-smoothed speaker playback thread (never stalls OkHttp WS thread!)
        thread(name = "PariesSpkLoop", isDaemon = true) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
            var preRolled = false
            while (running) {
                try {
                    val targetPreRoll = if (highPingJitterMode) 3 else 1
                    if (!preRolled && spkQueue.size < targetPreRoll) {
                        val first = spkQueue.poll(60, TimeUnit.MILLISECONDS) ?: continue
                        if (speakerMuted) continue
                        if (targetPreRoll > 1 && spkQueue.size < targetPreRoll - 1) {
                            Thread.sleep(45)
                        }
                        preRolled = true
                        writeBlocking(first)
                        continue
                    }
                    val chunk = spkQueue.poll(120, TimeUnit.MILLISECONDS)
                    if (chunk == null) {
                        preRolled = false
                        recentSpkRms *= 0.8f
                        continue
                    }
                    if (!speakerMuted) writeBlocking(chunk)
                } catch (_: Throwable) {}
            }
        }

        // Mic capture with Playout-Head + Envelope-Adaptive Double-Talk / Echo Gate
        thread(name = "PariesMicLoop", isDaemon = true) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Throwable) {}
            val buf = ByteArray(1920) // 60ms at 16kHz PCM16
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val chunk = buf.copyOf(n)
                val micRms = computeRms(chunk)
                val zcr = computeZeroCrossingRate(chunk)
                if (!micMuted) onLevel(micRms)
                if (micMuted) continue

                if (isInEchoTail) {
                    // Speaker is actively emitting OR inside room-reverb tail!
                    // Suppress ALL echo unless user deliberately performs strong close-mic barge-in.
                    val threshold = if (strictEchoCancel) max(0.22f, recentSpkRms * 1.15f)
                    else max(0.11f, recentSpkRms * 0.72f)
                    val looksLikeSpeech = zcr in 0.02f..0.38f
                    if (micRms >= threshold && looksLikeSpeech && !strictEchoCancel) {
                        consecutiveBargeFrames++
                        if (consecutiveBargeFrames >= 3) {
                            // Genuine human barge-in (~180ms sustained loud speech)
                            onMicChunk(chunk)
                        }
                    } else {
                        consecutiveBargeFrames = 0
                        // Drop echo frame completely (prevents Gemini hearing its own voice!)
                    }
                } else {
                    consecutiveBargeFrames = 0
                    recentSpkRms *= 0.7f
                    // Gentle noise floor cut to stop dead fan/hiss noise from triggering ghost turns
                    if (micRms >= 0.004f) onMicChunk(chunk)
                }
            }
        }
    }

    private fun writeBlocking(pcm: ByteArray) {
        val g = volumeGain.coerceIn(1.0f, 2.2f)
        val outPcm = if (g > 1.02f) applySoftGain(pcm, g) else pcm
        val now = System.currentTimeMillis()
        val durationMs = (outPcm.size * 1000L) / 48_000L // 24kHz * 2 bytes
        estimatedPlayoutEndMs = max(now, estimatedPlayoutEndMs) + durationMs
        lastPlayoutActiveMs = estimatedPlayoutEndMs
        val rms = computeRms(outPcm)
        recentSpkRms = max(rms, recentSpkRms * 0.85f)
        onLevel(rms)
        try {
            var off = 0
            while (off < outPcm.size && running && !speakerMuted) {
                val w = track?.write(outPcm, off, outPcm.size - off, AudioTrack.WRITE_BLOCKING) ?: break
                if (w <= 0) break
                totalFramesWritten += (w / 2L)
                off += w
            }
        } catch (_: Throwable) {}
    }

    /** Routes call audio cleanly to BT/wired headset if connected, otherwise main Loudspeaker (fixes quiet earpiece bug!). */
    fun applyOutputRoute() {
        val am = audioManager ?: (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager) ?: return
        audioManager = am
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devs = am.availableCommunicationDevices
                val headset = devs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                val speaker = devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                val earpiece = devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                val target = when {
                    headset != null -> headset
                    loudspeakerOn && speaker != null -> speaker
                    !loudspeakerOn && earpiece != null -> earpiece
                    else -> null
                }
                if (target != null) {
                    am.setCommunicationDevice(target)
                    activeOutputRoute = when (target.type) {
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "loudspeaker"
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
                        else -> "headset"
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val hasWiredOrBt = am.isBluetoothScoOn || am.isBluetoothA2dpOn || am.isWiredHeadsetOn
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = if (hasWiredOrBt) false else loudspeakerOn
                activeOutputRoute = when {
                    hasWiredOrBt -> "headset"
                    loudspeakerOn -> "loudspeaker"
                    else -> "earpiece"
                }
            }
        } catch (_: Throwable) {
            activeOutputRoute = "fallback"
        }
    }

    /** Soft-knee limiter boost so Paries voice stays loud & full without harsh clipping. */
    private fun applySoftGain(pcm: ByteArray, gain: Float): ByteArray {
        val out = ByteArray(pcm.size)
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toFloat() / 32768f
            val x = s * gain
            // Soft cubic/rational saturation above |x|>0.75 for crisp loudness without digital clip
            val y = when {
                x > 1.0f -> 1.0f
                x < -1.0f -> -1.0f
                abs(x) > 0.72f -> {
                    val sign = if (x >= 0f) 1f else -1f
                    val excess = abs(x) - 0.72f
                    sign * (0.72f + (excess / (1f + excess * 2.8f)) * 0.28f)
                }
                else -> x
            }
            val iv = (y * 32767f).toInt().coerceIn(-32768, 32767)
            out[i] = (iv and 0xFF).toByte()
            out[i + 1] = ((iv shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    fun playPcm24k(pcm: ByteArray) {
        if (speakerMuted || !running || pcm.isEmpty()) return
        val now = System.currentTimeMillis()
        val durationMs = (pcm.size * 1000L) / 48_000L
        estimatedPlayoutEndMs = max(now, estimatedPlayoutEndMs) + durationMs
        lastPlayoutActiveMs = estimatedPlayoutEndMs
        if (!spkQueue.offer(pcm)) {
            spkQueue.poll()
            spkQueue.offer(pcm)
        }
    }

    fun flushSpeaker() {
        spkQueue.clear()
        estimatedPlayoutEndMs = 0L
        recentSpkRms = 0f
        consecutiveBargeFrames = 0
        try {
            track?.pause()
            track?.flush()
            totalFramesWritten = track?.playbackHeadPosition?.toLong()?.and(0xFFFFFFFFL) ?: 0L
            track?.play()
        } catch (_: Throwable) {}
    }

    fun stop() {
        running = false
        spkQueue.clear()
        estimatedPlayoutEndMs = 0L
        recentSpkRms = 0f
        try { record?.stop(); record?.release() } catch (_: Throwable) {}
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        try { agc?.release() } catch (_: Throwable) {}
        try { track?.stop(); track?.release() } catch (_: Throwable) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager?.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager?.isSpeakerphoneOn = prevSpeakerphoneOn
            }
        } catch (_: Throwable) {}
        if (audioFocusChangedMode) {
            try { audioManager?.mode = prevAudioMode } catch (_: Throwable) {}
            audioFocusChangedMode = false
        }
        record = null; track = null; aec = null; ns = null; agc = null
    }

    private fun computeRms(pcm: ByteArray): Float {
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            sum += s * s
            i += 2
        }
        val samples = maxOf(1, pcm.size / 2)
        return (sqrt(sum / samples) / 32768.0).toFloat()
    }

    private fun computeZeroCrossingRate(pcm: ByteArray): Float {
        var crossings = 0
        var prev = 0
        var i = 0
        var samples = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            if (samples > 0 && ((s >= 0 && prev < 0) || (s < 0 && prev >= 0)) && abs(s - prev) > 120) {
                crossings++
            }
            prev = s
            samples++
            i += 2
        }
        return if (samples <= 1) 0f else crossings.toFloat() / samples
    }
}
