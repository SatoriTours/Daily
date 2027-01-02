package com.dailysatori.platform

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TranscriptionErrorCode
import kotlinx.coroutines.CancellationException
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object AndroidAudioDecoder {
    private const val TARGET_RATE = 16_000
    private const val CHUNK_SAMPLES = 4096

    fun decode(path: String, isActive: () -> Boolean, onChunk: (FloatArray, Int) -> Unit) {
        val file = File(path)
        if (!file.isFile || file.length() == 0L) throw audioFailure(TranscriptionErrorCode.AUDIO_EMPTY, "Audio is empty")
        try {
            if (isWave(file)) decodeWave(file, isActive, onChunk)
            else decodeCompressed(file, isActive, onChunk)
        } catch (error: CancellationException) {
            throw error
        } catch (error: SpeechTranscriptionException) {
            throw error
        } catch (error: Exception) {
            throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Audio could not be decoded", error)
        }
    }

    private fun isWave(file: File): Boolean {
        if (file.length() < 12) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(12)
                raf.readFully(header)
                String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
            }
        }.getOrDefault(false)
    }

    private fun decodeWave(file: File, isActive: () -> Boolean, onChunk: (FloatArray, Int) -> Unit) {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(12)
            raf.readFully(header)
            if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" || String(header, 8, 4, Charsets.US_ASCII) != "WAVE") {
                throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Invalid wave header")
            }
            var formatCode = 0
            var channels = 0
            var sampleRate = 0
            var bits = 0
            var dataOffset = -1L
            var dataSize = 0L
            while (raf.filePointer + 8 <= raf.length()) {
                val chunkHeader = ByteArray(8)
                raf.readFully(chunkHeader)
                val id = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                val size = (chunkHeader[4].toLong() and 0xFF) or
                    ((chunkHeader[5].toLong() and 0xFF) shl 8) or
                    ((chunkHeader[6].toLong() and 0xFF) shl 16) or
                    ((chunkHeader[7].toLong() and 0xFF) shl 24)
                if (size < 0) throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Invalid wave chunk")
                if (id == "fmt ") {
                    if (size < 16 || size > 4096) throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Invalid wave format")
                    val fmt = ByteArray(size.toInt())
                    raf.readFully(fmt)
                    formatCode = (fmt[0].toInt() and 0xFF) or ((fmt[1].toInt() and 0xFF) shl 8)
                    channels = (fmt[2].toInt() and 0xFF) or ((fmt[3].toInt() and 0xFF) shl 8)
                    sampleRate = littleInt(fmt, 4)
                    bits = (fmt[14].toInt() and 0xFF) or ((fmt[15].toInt() and 0xFF) shl 8)
                    if (formatCode == 0xFFFE && fmt.size >= 26) {
                        formatCode = (fmt[24].toInt() and 0xFF) or ((fmt[25].toInt() and 0xFF) shl 8)
                    }
                    if (size % 2 == 1L) raf.seek(raf.filePointer + 1)
                } else if (id == "data") {
                    dataOffset = raf.filePointer
                    dataSize = minOf(size, raf.length() - dataOffset)
                    break
                } else {
                    val next = raf.filePointer + size + (size and 1L)
                    if (next < raf.filePointer || next > raf.length()) break
                    raf.seek(next)
                }
            }
            if (dataOffset < 0 || dataSize <= 0 || channels !in 1..16 || sampleRate <= 0 || bits !in setOf(8, 16, 24, 32)) {
                throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Unsupported wave format")
            }
            val bytesPerSample = bits / 8
            val frameBytes = bytesPerSample * channels
            if (frameBytes <= 0) throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Invalid wave format")
            val resampler = MonoResampler(sampleRate, onChunk)
            raf.seek(dataOffset)
            val framesPerChunk = maxOf(1, 64 * 1024 / frameBytes)
            val buffer = ByteArray(framesPerChunk * frameBytes)
            var remaining = dataSize
            var emitted = false
            while (remaining >= frameBytes) {
                if (!isActive()) throw CancellationException()
                val toRead = minOf(buffer.size.toLong(), remaining - remaining % frameBytes).toInt()
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) break
                val frames = read / frameBytes
                for (frame in 0 until frames) {
                    var sum = 0f
                    val base = frame * frameBytes
                    for (channel in 0 until channels) {
                        val offset = base + channel * bytesPerSample
                        sum += when (bits) {
                            8 -> ((buffer[offset].toInt() and 0xFF) - 128) / 128f
                            16 -> ((buffer[offset].toInt() and 0xFF) or (buffer[offset + 1].toInt() shl 8)).toShort() / 32768f
                            24 -> {
                                val value = (buffer[offset].toInt() and 0xFF) or
                                    ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
                                    (buffer[offset + 2].toInt() shl 16)
                                value / 8388608f
                            }
                            else -> {
                                val value = (buffer[offset].toInt() and 0xFF) or
                                    ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
                                    ((buffer[offset + 2].toInt() and 0xFF) shl 16) or
                                    (buffer[offset + 3].toInt() shl 24)
                                if (formatCode == 3) Float.fromBits(value) else value / 2147483648f
                            }
                        }
                    }
                    resampler.push((sum / channels).coerceIn(-1f, 1f))
                    emitted = true
                }
                remaining -= read
            }
            resampler.flush()
            if (!emitted) throw audioFailure(TranscriptionErrorCode.AUDIO_EMPTY, "Audio is empty")
        }
    }

    private fun decodeCompressed(file: File, isActive: () -> Boolean, onChunk: (FloatArray, Int) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = candidate
                    break
                }
            }
            if (trackIndex < 0 || format == null) throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "No audio track")
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var inputRate = format.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 0)
            var inputChannels = format.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 0)
            var resampler = MonoResampler(inputRate.takeIf { it > 0 } ?: 16_000, onChunk)
            var rateKnown = inputRate > 0
            var channelsKnown = inputChannels > 0
            var emitted = false
            var idleLoops = 0
            while (!outputDone) {
                if (!isActive()) throw CancellationException()
                var progressed = false
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inIndex)
                        if (inputBuffer != null) {
                            inputBuffer.clear()
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val timeUs = extractor.sampleTime
                                decoder.queueInputBuffer(inIndex, 0, sampleSize, timeUs, 0)
                                extractor.advance()
                            }
                            progressed = true
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFormat = decoder.outputFormat
                    val rate = outFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, inputRate)
                    val channels = outFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, inputChannels)
                    if (rate > 0 && channels > 0) {
                        if (!rateKnown || !channelsKnown || rate != inputRate || channels != inputChannels) {
                            resampler = MonoResampler(rate, onChunk)
                            inputRate = rate
                            inputChannels = channels
                            rateKnown = true
                            channelsKnown = true
                        }
                    }
                    progressed = true
                } else if (outIndex >= 0) {
                    val output = decoder.getOutputBuffer(outIndex)
                    val size = info.size
                    val offset = info.offset
                    if (output != null && size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        output.position(offset)
                        output.limit(offset + size)
                        val pcmEncoding = decoder.outputFormat.getIntegerOrDefault(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        val bytesPerSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                        val channels = inputChannels.coerceAtLeast(1)
                        val frameBytes = bytesPerSample * channels
                        output.order(ByteOrder.LITTLE_ENDIAN)
                        val frames = size / frameBytes
                        for (frame in 0 until frames) {
                            var sum = 0f
                            val frameStart = offset + frame * frameBytes
                            for (channel in 0 until channels) {
                                val pos = frameStart + channel * bytesPerSample
                                sum += if (bytesPerSample == 4) output.getFloat(pos) else output.getShort(pos) / 32768f
                            }
                            resampler.push((sum / channels).coerceIn(-1f, 1f))
                            emitted = true
                        }
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    decoder.releaseOutputBuffer(outIndex, false)
                    progressed = true
                }
                if (progressed) idleLoops = 0 else idleLoops++
                if (idleLoops > 500) throw audioFailure(TranscriptionErrorCode.AUDIO_DECODE_FAILED, "Audio decoder stalled")
            }
            resampler.flush()
            if (!emitted) throw audioFailure(TranscriptionErrorCode.AUDIO_EMPTY, "Audio is empty")
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private fun littleInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun audioFailure(code: String, message: String, cause: Throwable? = null) =
        SpeechTranscriptionException(code, retryable = false, message = message, cause = cause)

    private class MonoResampler(
        inputRate: Int,
        private val onChunk: (FloatArray, Int) -> Unit,
    ) {
        private val ratio = inputRate.toDouble() / TARGET_RATE
        private var last = 0f
        private var hasLast = false
        private var inputIndex = -1L
        private var nextOutput = 0L
        private val buffer = FloatArray(CHUNK_SAMPLES)
        private var count = 0

        fun push(sample: Float) {
            inputIndex++
            if (inputIndex == 0L) {
                emit(sample)
                nextOutput = 1L
                last = sample
                hasLast = true
                return
            }
            if (!hasLast) {
                last = sample
                hasLast = true
                return
            }
            while (nextOutput * ratio <= inputIndex) {
                val target = nextOutput * ratio
                val frac = (target - (inputIndex - 1)).toFloat().coerceIn(0f, 1f)
                emit(last + (sample - last) * frac)
                nextOutput++
            }
            last = sample
        }

        fun flush() {
            if (count > 0) {
                onChunk(buffer, count)
                count = 0
            }
        }

        private fun emit(value: Float) {
            buffer[count++] = value.coerceIn(-1f, 1f)
            if (count == buffer.size) {
                onChunk(buffer, count)
                count = 0
            }
        }
    }
}
