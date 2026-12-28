package com.paries.assistant

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlin.concurrent.thread
import kotlin.math.sqrt

class AudioEngine(
    private val onMicChunk: (ByteArray) -> Unit,
    private val onLevel: (Float) -> Unit
) {
    @Volatile var micMuted: Boolean = false
    @Volatile var speakerMuted: Boolean = false
    @Volatile private var running = false
    @Volatile private var lastPlayedMs = 0L

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    val isEchoGuarded: Boolean
        get() = !speakerMuted && (System.currentTimeMillis() - lastPlayedMs) < 420L

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true

        // 24 kHz mono PCM16 speaker output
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
            .setBufferSizeInBytes(maxOf(outMin * 2, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track?.play()

        // 16 kHz mono PCM16 mic with hardware AEC + NS
        val inMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(inMin * 2, 4096)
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

    fun playPcm24k(pcm: ByteArray) {
        if (speakerMuted || !running) return
        lastPlayedMs = System.currentTimeMillis()
        onLevel(computeRms(pcm))
        try {
            track?.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
        } catch (_: Throwable) {}
    }

    fun flushSpeaker() {
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Throwable) {}
    }

    fun stop() {
        running = false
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
