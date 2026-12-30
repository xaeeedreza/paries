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
 * Bulletproof Full-Duplex Audio Engine (v5.2.1 — Zero-Deafness, Continuous VAD & Anti-Echo):
 *
 * Root causes fixed from v5.2.0 field testing on Samsung SM-A720F (Android 8.0.0, Exynos 7880):
 * 1) Single-count playout clock: fixed the 2x lockout bug where BOTH playPcm24k() and writeBlocking()
 *    added chunk duration to estimatedPlayoutEndMs (causing ~2.7s mic deafness after every 1s reply).
 * 2) Continuous PCM streaming to server VAD: removed the hard `micRms >= 0.0018f` drop gate and
 *    replaced echo-suppression drops with zero-filled silence frames so Gemini Live's server-side
 *    automaticActivityDetection ALWAYS gets an unbroken 16kHz clock (onset/speech/offset).
 * 3) Dead-HAL Auto-Fallback: if VOICE_COMMUNICATION returns near-zero PCM (~1.8s) or fails to init
 *    (common on Android 8.0 Samsung Exynos), automatically hot-swaps to MediaRecorder.AudioSource.MIC.
 * 4) No broken AudioTrack.setSessionId(rec.sessionId) forcing on Android < 10 (prevents OEM HAL muting).
 * 5) Adaptive Software Mic Preamp + Soft-Knee Limiter (boosts quiet phone mics cleanly without clipping).
 * 6) Removed ZCR filter (`zcr in 0.02..0.38`) which dropped Persian sibilants (س/ش/ص/ف/خ/چ).
 * 7) Headset bypass: wired/BT headsets stream 100% open full-duplex with zero echo gating.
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
    @Volatile var strictEchoCancel: Boolean = false
    @Volatile var micSourceMode: String = "auto" // auto | voice_comm | mic_raw
    @Volatile var micFramesSent: Long = 0L
    @Volatile var micFramesEchoSuppressed: Long = 0L
    @Volatile var activeMicSource: String = "—"
    @Volatile private var running = false

    // Single-source-of-truth playout tracking (ONLY updated in writeBlocking()!)
    @Volatile private var estimatedPlayoutEndMs: Long = 0L
    @Volatile private var lastPlayoutActiveMs: Long = 0L
    @Volatile private var recentSpkRms: Float = 0f
    @Volatile private var consecutiveBargeFrames: Int = 0
    @Volatile private var adaptiveMicGain: Float = 1.6f
    @Volatile private var prevAudioMode: Int = AudioManager.MODE_NORMAL
    @Volatile private var prevSpeakerphoneOn: Boolean = false
    @Volatile private var audioFocusChangedMode: Boolean = false
    @Volatile private var activeOutputRoute: String = "default"
    @Volatile private var lastUiEmitMs: Long = 0L
    @Volatile private var lastDiagEmitMs: Long = 0L

    private val spkQueue = LinkedBlockingQueue<ByteArray>(240)
    private var audioManager: AudioManager? = null
    @Volatile private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    /** True while speaker queue has audio OR the real written audio window is actively playing. */
    val isSpeakerActivelyEmitting: Boolean
        get() {
            if (speakerMuted || !running) return false
            return spkQueue.isNotEmpty() || System.currentTimeMillis() < estimatedPlayoutEndMs
        }

    /** True during speaker playback + a short, realistic room-reverb tail (140ms normal / 260ms strict). */
    val isInEchoTail: Boolean
        get() {
            if (speakerMuted || activeOutputRoute == "headset") return false
            val now = System.currentTimeMillis()
            if (isSpeakerActivelyEmitting) {
                lastPlayoutActiveMs = now
                return true
            }
            val tailMs = if (strictEchoCancel) 260L else 140L
            return (now - lastPlayoutActiveMs) < tailMs
        }

    val isEchoGuarded: Boolean get() = isInEchoTail

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        spkQueue.clear()
        estimatedPlayoutEndMs = 0L
        lastPlayoutActiveMs = 0L
        recentSpkRms = 0f
        consecutiveBargeFrames = 0
        micFramesSent = 0L
        micFramesEchoSuppressed = 0L
        adaptiveMicGain = 1.6f
        lastUiEmitMs = 0L
        lastDiagEmitMs = 0L

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager = am
        val useCommMode = (micSourceMode != "mic_raw")
        try {
            prevAudioMode = am.mode
            @Suppress("DEPRECATION")
            prevSpeakerphoneOn = am.isSpeakerphoneOn
            if (useCommMode && am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                audioFocusChangedMode = true
            }
            applyOutputRoute()
        } catch (_: Throwable) {}

        // Speaker output (24kHz mono PCM16).
        // Do NOT force AudioTrack.setSessionId(rec.sessionId) on Android < 10 — Exynos/OEM HALs
        // frequently mute either mic or speaker when forced across mismatched sample rates (16k/24k).
        val outMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val usage = if (useCommMode) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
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
            .setBufferSizeInBytes(maxOf(outMin * 4, 65_536))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track?.play()

        // Start initial mic capture
        val initialSource = if (micSourceMode == "mic_raw") {
            MediaRecorder.AudioSource.MIC
        } else {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        val startedRec = openRecorder(initialSource, attachDsp = (initialSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION))
        if (startedRec == null && initialSource != MediaRecorder.AudioSource.MIC) {
            openRecorder(MediaRecorder.AudioSource.MIC, attachDsp = false)
        }
        PariesRuntimeState.micSourceActive.value = activeMicSource
        PariesRuntimeState.pushDiag(
            "AUDIO v5.2.1 START: mode=$micSourceMode src=$activeMicSource route=$activeOutputRoute " +
                "gain=${"%.2f".format(volumeGain)} aec=${aec?.enabled == true} ns=${ns?.enabled == true} strict=$strictEchoCancel"
        )

        // Dedicated speaker playback loop
        thread(name = "PariesSpkLoop", isDaemon = true) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
            var preRolled = false
            while (running) {
                try {
                    val targetPreRoll = if (highPingJitterMode) 2 else 1
                    if (!preRolled && spkQueue.size < targetPreRoll) {
                        val first = spkQueue.poll(60, TimeUnit.MILLISECONDS) ?: continue
                        if (speakerMuted) continue
                        if (targetPreRoll > 1 && spkQueue.size < targetPreRoll - 1) {
                            Thread.sleep(30)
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

        // Dedicated continuous mic capture loop (40ms = 1280 bytes at 16kHz mono PCM16)
        thread(name = "PariesMicLoop", isDaemon = true) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Throwable) {}
            val chunkBytes = 1280 // 40ms
            val buf = ByteArray(chunkBytes)
            val silence = ByteArray(chunkBytes)
            var consecutiveDeadReads = 0
            var readErrors = 0
            var fallbackStage = if (initialSource == MediaRecorder.AudioSource.MIC) 1 else 0
            var windowMaxRms = 0f

            while (running) {
                val rec = record
                if (rec == null) {
                    Thread.sleep(40)
                    continue
                }
                val n = try {
                    rec.read(buf, 0, buf.size)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) {
                    readErrors++
                    if (fallbackStage == 0 && micSourceMode == "auto" && readErrors >= 6) {
                        fallbackStage = 1
                        switchToFallbackMic("read_err=$n", resetModeNormal = false)
                        readErrors = 0
                    } else if (fallbackStage == 1 && micSourceMode == "auto" && readErrors >= 8) {
                        fallbackStage = 2
                        switchToFallbackMic("read_err_stage2=$n", resetModeNormal = true)
                        readErrors = 0
                    } else {
                        Thread.sleep(20)
                    }
                    continue
                }
                readErrors = 0

                val rawChunk = buf.copyOf(n)
                val (rawRms, rawPeak) = computeRmsAndPeak(rawChunk)

                // Two-stage Dead-HAL Auto-Fallback:
                // Stage 1 (~1.8s dead zeros on VOICE_COMM) -> raw MIC
                // Stage 2 (~1.8s dead zeros on MIC in IN_COMM) -> release MODE_IN_COMMUNICATION -> MODE_NORMAL + MIC
                if (fallbackStage < 2 && micSourceMode == "auto" && !micMuted && !isSpeakerActivelyEmitting) {
                    if (rawPeak <= 18) consecutiveDeadReads++ else consecutiveDeadReads = 0
                    if (consecutiveDeadReads >= 45) {
                        consecutiveDeadReads = 0
                        if (fallbackStage == 0) {
                            fallbackStage = 1
                            switchToFallbackMic("dead_hal_peak=$rawPeak", resetModeNormal = false)
                        } else {
                            fallbackStage = 2
                            switchToFallbackMic("dead_in_comm_peak=$rawPeak", resetModeNormal = true)
                        }
                        continue
                    }
                } else {
                    consecutiveDeadReads = 0
                }

                // Soft adaptive mic preamp so quiet phone mics (e.g. Samsung Exynos 7880) reach healthy speech RMS
                if (!isInEchoTail && rawRms > 0.002f) {
                    val targetGain = when {
                        rawRms < 0.015f -> 3.0f
                        rawRms < 0.045f -> 2.1f
                        rawRms < 0.10f -> 1.4f
                        else -> 1.0f
                    }
                    adaptiveMicGain = adaptiveMicGain * 0.90f + targetGain * 0.10f
                }
                val gainToApply = adaptiveMicGain.coerceIn(1.0f, 3.2f)
                val procChunk = if (!isInEchoTail && gainToApply > 1.08f) applySoftGain(rawChunk, gainToApply) else rawChunk
                val procRms = if (procChunk === rawChunk) rawRms else (rawRms * gainToApply).coerceAtMost(1.0f)
                windowMaxRms = max(windowMaxRms, procRms)

                // Emit live mic meter (~8Hz, zero Compose jank)
                val now = System.currentTimeMillis()
                if (now - lastUiEmitMs >= 120L) {
                    lastUiEmitMs = now
                    val shown = if (micMuted) 0f else procRms
                    onLevel(shown)
                    PariesRuntimeState.micLevel.value = shown
                    PariesRuntimeState.micSentCount.value = micFramesSent
                    PariesRuntimeState.micEchoBlockedCount.value = micFramesEchoSuppressed
                }
                if (now - lastDiagEmitMs >= 5000L) {
                    lastDiagEmitMs = now
                    PariesRuntimeState.pushDiag(
                        "MIC 5s: src=$activeMicSource maxRms=${"%.3f".format(windowMaxRms)} " +
                            "gain=${"%.1f".format(gainToApply)}x sent=$micFramesSent ecoBlk=$micFramesEchoSuppressed " +
                            "spk=${if (isSpeakerActivelyEmitting) "ON" else "off"}"
                    )
                    windowMaxRms = 0f
                }

                if (micMuted) continue

                if (isInEchoTail) {
                    // Speaker is actively emitting (or within 140-260ms tail) on LOUDSPEAKER.
                    // Realistic barge-in thresholds measured on raw signal; NO ZCR drop (preserves Persian س/ش/ص!).
                    val threshold = if (strictEchoCancel) max(0.068f, recentSpkRms * 0.85f)
                    else max(0.032f, recentSpkRms * 0.42f)
                    val neededFrames = if (strictEchoCancel) 3 else 2
                    if (rawRms >= threshold || procRms >= threshold * 1.15f) {
                        consecutiveBargeFrames++
                        if (consecutiveBargeFrames >= neededFrames) {
                            micFramesSent++
                            onMicChunk(procChunk)
                        } else {
                            // Keep VAD stream unbroken while confirming onset!
                            micFramesEchoSuppressed++
                            onMicChunk(if (n == silence.size) silence else ByteArray(n))
                        }
                    } else {
                        consecutiveBargeFrames = 0
                        micFramesEchoSuppressed++
                        // Send silence frame instead of dropping packet -> keeps Gemini VAD clock alive!
                        onMicChunk(if (n == silence.size) silence else ByteArray(n))
                    }
                } else {
                    consecutiveBargeFrames = 0
                    recentSpkRms *= 0.72f
                    // ALWAYS stream continuous frames when speaker is quiet — ZERO hard noise-gate drops!
                    micFramesSent++
                    onMicChunk(procChunk)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecorder(source: Int, attachDsp: Boolean): AudioRecord? {
        releaseRecorderOnly()
        return try {
            val inMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(
                source,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(inMin * 2, 5120)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            val sid = rec.audioSessionId
            if (attachDsp) {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = try { AcousticEchoCanceler.create(sid)?.apply { enabled = true } } catch (_: Throwable) { null }
                }
                // OEM NoiseSuppressor on Android 8.0 (API 26-27) often eats Persian words; enable only on API 28+!
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && NoiseSuppressor.isAvailable()) {
                    ns = try { NoiseSuppressor.create(sid)?.apply { enabled = true } } catch (_: Throwable) { null }
                }
                if (AutomaticGainControl.isAvailable()) {
                    agc = try { AutomaticGainControl.create(sid)?.apply { enabled = !strictEchoCancel } } catch (_: Throwable) { null }
                }
            }
            rec.startRecording()
            record = rec
            activeMicSource = if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) "VOICE_COMM" else "MIC"
            PariesRuntimeState.micSourceActive.value = activeMicSource
            rec
        } catch (t: Throwable) {
            PariesRuntimeState.pushDiag("openRecorder($source) FAIL: ${t.message}")
            null
        }
    }

    private fun switchToFallbackMic(reason: String, resetModeNormal: Boolean) {
        if (!running) return
        PariesRuntimeState.pushDiag("AUDIO FALLBACK: -> MIC (normal=$resetModeNormal, $reason)")
        if (resetModeNormal) {
            try {
                audioManager?.mode = AudioManager.MODE_NORMAL
                audioFocusChangedMode = false
            } catch (_: Throwable) {}
        }
        val r = openRecorder(MediaRecorder.AudioSource.MIC, attachDsp = false)
        if (r != null) {
            activeMicSource = if (resetModeNormal) "MIC (normal)" else "MIC (auto)"
            PariesRuntimeState.micSourceActive.value = activeMicSource
            adaptiveMicGain = 2.0f
        }
    }

    private fun releaseRecorderOnly() {
        try { record?.stop() } catch (_: Throwable) {}
        try { record?.release() } catch (_: Throwable) {}
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        try { agc?.release() } catch (_: Throwable) {}
        record = null; aec = null; ns = null; agc = null
    }

    private fun writeBlocking(pcm: ByteArray) {
        val g = volumeGain.coerceIn(1.0f, 2.2f)
        val outPcm = if (g > 1.02f) applySoftGain(pcm, g) else pcm
        val now = System.currentTimeMillis()
        val durationMs = (outPcm.size * 1000L) / 48_000L // 24kHz * 2 bytes
        // Single-count playout end clock — NEVER double-counted in playPcm24k()!
        estimatedPlayoutEndMs = minOf(max(now, estimatedPlayoutEndMs) + durationMs, now + 1200L)
        lastPlayoutActiveMs = estimatedPlayoutEndMs
        val (rms, _) = computeRmsAndPeak(outPcm)
        recentSpkRms = max(rms, recentSpkRms * 0.85f)
        try {
            var off = 0
            while (off < outPcm.size && running && !speakerMuted) {
                val w = track?.write(outPcm, off, outPcm.size - off, AudioTrack.WRITE_BLOCKING) ?: break
                if (w <= 0) break
                off += w
            }
        } catch (_: Throwable) {}
    }

    /** Routes call audio cleanly to BT/wired headset if connected, otherwise main Loudspeaker. */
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

    /** Soft-knee limiter boost for both speaker loudness and adaptive mic preamp without harsh clipping. */
    private fun applySoftGain(pcm: ByteArray, gain: Float): ByteArray {
        val out = ByteArray(pcm.size)
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toFloat() / 32768f
            val x = s * gain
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
        // Do NOT advance estimatedPlayoutEndMs here — writeBlocking() is the single source of truth!
        if (!spkQueue.offer(pcm)) {
            spkQueue.poll()
            spkQueue.offer(pcm)
        }
    }

    fun flushSpeaker() {
        spkQueue.clear()
        estimatedPlayoutEndMs = 0L
        lastPlayoutActiveMs = 0L
        recentSpkRms = 0f
        consecutiveBargeFrames = 0
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Throwable) {}
    }

    fun stop() {
        running = false
        spkQueue.clear()
        estimatedPlayoutEndMs = 0L
        lastPlayoutActiveMs = 0L
        recentSpkRms = 0f
        releaseRecorderOnly()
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
        track = null
        activeMicSource = "—"
        PariesRuntimeState.micSourceActive.value = "—"
        PariesRuntimeState.micLevel.value = 0f
    }

    private fun computeRmsAndPeak(pcm: ByteArray): Pair<Float, Int> {
        var sum = 0.0
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            val a = abs(s)
            if (a > peak) peak = a
            sum += s.toDouble() * s.toDouble()
            i += 2
        }
        val samples = maxOf(1, pcm.size / 2)
        return (sqrt(sum / samples) / 32768.0).toFloat() to peak
    }
}
