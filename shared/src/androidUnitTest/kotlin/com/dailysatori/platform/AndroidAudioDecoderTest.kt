package com.dailysatori.platform

import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TranscriptionErrorCode
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidAudioDecoderTest {
    @Test
    fun stereo48kWaveIsMixedResampledTo16kMono() {
        val root = createTempDirectory().toFile()
        try {
            val file = File(root, "stereo.wav")
            file.writeBytes(wave48kStereo(1.0))
            val samples = mutableListOf<Float>()
            AndroidAudioDecoder.decode(file.absolutePath, { true }) { chunk, count ->
                for (index in 0 until count) samples += chunk[index]
            }
            assertTrue(samples.size in 15_900..16_100, "samples=${samples.size}")
            val peak = samples.maxOf { kotlin.math.abs(it) }
            assertTrue(peak in 0.3f..0.75f, "peak=$peak")
            val first = samples.take(100)
            val last = samples.takeLast(100)
            assertTrue(kotlin.math.abs(first.maxOf { kotlin.math.abs(it) } - last.maxOf { kotlin.math.abs(it) }) < 0.05f)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun emptyAndInvalidAudioFailSafely() {
        val root = createTempDirectory().toFile()
        try {
            val empty = File(root, "empty.wav").apply { writeBytes(ByteArray(0)) }
            val emptyFailure = assertFailsWith<SpeechTranscriptionException> {
                AndroidAudioDecoder.decode(empty.absolutePath, { true }) { _, _ -> }
            }
            assertEquals(TranscriptionErrorCode.AUDIO_EMPTY, emptyFailure.code)
            assertTrue(!emptyFailure.retryable)
            val invalid = File(root, "invalid.wav").apply { writeBytes("not audio".toByteArray()) }
            val invalidFailure = assertFailsWith<SpeechTranscriptionException> {
                AndroidAudioDecoder.decode(invalid.absolutePath, { true }) { _, _ -> }
            }
            assertEquals(TranscriptionErrorCode.AUDIO_DECODE_FAILED, invalidFailure.code)
            assertTrue(!invalidFailure.retryable)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun wave48kStereo(seconds: Double): ByteArray {
        val rate = 48_000
        val frames = (rate * seconds).toInt()
        val data = ByteArrayOutputStream()
        for (i in 0 until frames) {
            val value = (sin(2.0 * PI * 440.0 * i / rate) * 16_000).toInt().toShort()
            data.write(value.toInt() and 0xFF); data.write((value.toInt() shr 8) and 0xFF)
            data.write(value.toInt() and 0xFF); data.write((value.toInt() shr 8) and 0xFF)
        }
        val pcm = data.toByteArray()
        val out = ByteArrayOutputStream()
        fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        fun le32(v: Int) { le16(v and 0xFFFF); le16((v ushr 16) and 0xFFFF) }
        ascii("RIFF"); le32(36 + pcm.size); ascii("WAVE")
        ascii("fmt "); le32(16); le16(1); le16(2); le32(rate); le32(rate * 4); le16(4); le16(16)
        ascii("data"); le32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }
}
