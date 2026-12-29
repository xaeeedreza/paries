package com.paries.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Direct Raw-Audio Voice Note Recorder (v5.2.0):
 * Records 16kHz mono PCM16 WAV bytes directly into RAM so voice notes are sent as
 * native `audio/wav` inlineData tokens to Gemini 4 Helium/Neon/Carbon/Hydrogen — ZERO STT downgrade!
 */
class VoiceNoteRecorder {
    @Volatile private var recording = false
    private var rec: AudioRecord? = null
    private var pcmOut = ByteArrayOutputStream()

    val isRecording: Boolean get() = recording

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (recording) return true
        return try {
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val ar = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 6400)
            )
            pcmOut = ByteArrayOutputStream()
            rec = ar
            recording = true
            ar.startRecording()
            thread(name = "PariesVoiceNote", isDaemon = true) {
                val buf = ByteArray(3200)
                while (recording) {
                    val n = ar.read(buf, 0, buf.size)
                    if (n > 0 && pcmOut.size() < 4_800_000) {
                        synchronized(pcmOut) { pcmOut.write(buf, 0, n) }
                    }
                }
            }
            true
        } catch (_: Throwable) {
            recording = false
            false
        }
    }

    fun stopAndBuildWav(): ByteArray? {
        recording = false
        try { rec?.stop(); rec?.release() } catch (_: Throwable) {}
        rec = null
        val pcm = synchronized(pcmOut) { pcmOut.toByteArray() }
        if (pcm.size < 1600) return null
        return wrapWav16kMono(pcm)
    }

    private fun wrapWav16kMono(pcm: ByteArray): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = 16000 * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1.toShort()) // PCM
        header.putShort(1.toShort()) // Mono
        header.putInt(16000)
        header.putInt(byteRate)
        header.putShort(2.toShort()) // block align
        header.putShort(16.toShort()) // bits/sample
        header.put("data".toByteArray())
        header.putInt(pcm.size)
        return header.array() + pcm
    }
}
