package com.paries.assistant

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * High-ping resilient full-duplex audio engine:
 * - Dedicated speaker thread + jitter buffer (prevents WRITE_NON_BLOCKING dropped words on laggy links!)
 * - 96KB (~2s) AudioTrack ring buffer + adaptive pre-roll (1 chunk FAST, 3 chunks HIGH ping)
 * - Hardware AcousticEchoCanceler + NoiseSuppressor on mic input
 */
class AudioEngine(
    private val onMicChunk: (ByteArray) -> Unit,
    private val onLevel: (Float) -> Unit
) {
    @Volatile var micMuted: Boolean = false
    @Volatile var speakerMuted: Boolean = false
    @Volatile var highPingJitterMode: Boolean = false
    @Volatile private var running = false
    @Volatile private var lastPlayedMs = 0L

    private val spkQueue = LinkedBlockingQueue<ByteArray>(240)
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    val isEchoGuarded: Boolean
        get() = !speakerMuted && (System.currentTimeMillis() - lastPlayedMs) < 380L

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        spkQueue.clear()

        // 24 kHz mono PCM16 speaker output with large 96KB (~2s) buffer to absorb high-ping bursts
        val outMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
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
            .build()
        track?.play()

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
                        continue
                    }
                    if (!speakerMuted) writeBlocking(chunk)
                } catch (_: Throwable) {}
            }
        }

        // 16 kHz mono PCM16 mic with hardware AEC + NS
        val inMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(inMin * 2, 6144)
        )
        record = rec
        if (AcousticEchoCanceler.isAvailable()) {
            aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
        }
        rec.startRecording()

        thread(name = "PariesMicLoop", isDaemon = true) {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Throwable) {}
            val buf = ByteArray(1920) // ~60ms at 16kHz PCM16
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    val chunk = buf.copyOf(n)
                    val rms = computeRms(chunk)
                    if (!micMuted) onLevel(rms)
                    if (!micMuted && !isEchoGuarded) onMicChunk(chunk)
                }
            }
        }
    }

    private fun writeBlocking(pcm: ByteArray) {
        lastPlayedMs = System.currentTimeMillis()
        onLevel(computeRms(pcm))
        try {
            var off = 0
            while (off < pcm.size && running && !speakerMuted) {
                val w = track?.write(pcm, off, pcm.size - off, AudioTrack.WRITE_BLOCKING) ?: break
                if (w <= 0) break
                off += w
            }
        } catch (_: Throwable) {}
    }

    fun playPcm24k(pcm: ByteArray) {
        if (speakerMuted || !running || pcm.isEmpty()) return
        if (!spkQueue.offer(pcm)) {
            spkQueue.poll()
            spkQueue.offer(pcm)
        }
    }

    fun flushSpeaker() {
        spkQueue.clear()
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Throwable) {}
    }

    fun stop() {
        running = false
        spkQueue.clear()
        try { record?.stop(); record?.release() } catch (_: Throwable) {}
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        try { track?.stop(); track?.release() } catch (_: Throwable) {}
        record = null; track = null; aec = null; ns = null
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
}
