package com.translander.transcribe

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.translander.asr.AudioRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Decodes audio files (OPUS, AAC, OGG, M4A, MP3) to 16kHz mono PCM
 * using Android MediaCodec for use with speech recognition.
 */
class AudioDecoder(private val context: Context) {

    companion object {
        private const val TARGET_SAMPLE_RATE = AudioRecorder.SAMPLE_RATE // 16000
        private const val TIMEOUT_US = 10000L
    }

    sealed class DecodingState {
        data class Progress(val percent: Int) : DecodingState()
        data class Success(val audioData: ShortArray) : DecodingState()
        data class Error(val message: String) : DecodingState()
    }

    /**
     * Decodes audio from a content:// or file:// URI to 16kHz mono PCM.
     * Reports progress via the onProgress callback.
     */
    suspend fun decode(
        uri: Uri,
        onProgress: (Int) -> Unit = {}
    ): DecodingState = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()

        try {
            // Open the audio source
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
            } ?: return@withContext DecodingState.Error("Cannot open audio file")

            decodeWithExtractor(extractor, onProgress)
        } catch (e: Exception) {
            DecodingState.Error(e.message ?: "Unknown decoding error")
        } finally {
            extractor.release()
        }
    }

    /**
     * Decodes audio from a file path to 16kHz mono PCM.
     * Used for folder monitoring where we have direct file access.
     */
    suspend fun decode(
        filePath: String,
        onProgress: (Int) -> Unit = {}
    ): DecodingState = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()

        try {
            extractor.setDataSource(filePath)
            decodeWithExtractor(extractor, onProgress)
        } catch (e: Exception) {
            DecodingState.Error(e.message ?: "Unknown decoding error")
        } finally {
            extractor.release()
        }
    }

    private suspend fun decodeWithExtractor(
        extractor: MediaExtractor,
        onProgress: (Int) -> Unit
    ): DecodingState = withContext(Dispatchers.IO) {
        var codec: MediaCodec? = null

        try {
            // Find audio track
            val audioTrackIndex = findAudioTrack(extractor)
            if (audioTrackIndex < 0) {
                return@withContext DecodingState.Error("No audio track found")
            }

            extractor.selectTrack(audioTrackIndex)
            val format = extractor.getTrackFormat(audioTrackIndex)

            val mimeType = format.getString(MediaFormat.KEY_MIME)
                ?: return@withContext DecodingState.Error("Unknown audio format")

            val trackSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val trackChannelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = format.getLong(MediaFormat.KEY_DURATION)

            // Create and configure decoder
            codec = MediaCodec.createDecoderByType(mimeType)
            codec.configure(format, null, null, 0)
            codec.start()

            // Decode audio
            val rawPcm = decodeToRawPcm(
                extractor = extractor,
                codec = codec,
                durationUs = durationUs,
                onProgress = onProgress
            )

            if (!isActive) {
                return@withContext DecodingState.Error("Decoding cancelled")
            }

            // The codec's output format is authoritative: HE-AAC (SBR) decodes
            // to twice the sample rate in the container, mono may become stereo
            val outputFormat = runCatching { codec.outputFormat }.getOrNull()
            val sourceSampleRate = outputFormat?.takeIf { it.containsKey(MediaFormat.KEY_SAMPLE_RATE) }
                ?.getInteger(MediaFormat.KEY_SAMPLE_RATE) ?: trackSampleRate
            val channelCount = outputFormat?.takeIf { it.containsKey(MediaFormat.KEY_CHANNEL_COUNT) }
                ?.getInteger(MediaFormat.KEY_CHANNEL_COUNT) ?: trackChannelCount

            // Convert to mono if stereo
            val monoData = if (channelCount > 1) {
                stereoToMono(rawPcm, channelCount)
            } else {
                rawPcm
            }

            // Resample to target sample rate if needed
            val resampledData = if (sourceSampleRate != TARGET_SAMPLE_RATE) {
                resample(monoData, sourceSampleRate, TARGET_SAMPLE_RATE)
            } else {
                monoData
            }

            onProgress(100)
            DecodingState.Success(resampledData)

        } finally {
            codec?.stop()
            codec?.release()
            // Note: extractor is not released here - caller is responsible
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    private suspend fun decodeToRawPcm(
        extractor: MediaExtractor,
        codec: MediaCodec,
        durationUs: Long,
        onProgress: (Int) -> Unit
    ): ShortArray = withContext(Dispatchers.IO) {
        // Collect ShortArray chunks to avoid boxing overhead of MutableList<Short>
        val chunks = mutableListOf<ShortArray>()
        var totalSamples = 0
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false

        while (!outputDone && isActive) {
            // Feed input to decoder
            if (!inputDone) {
                val inputBufferIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inputBufferIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputBufferIndex) ?: continue
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)

                    if (sampleSize < 0) {
                        codec.queueInputBuffer(
                            inputBufferIndex,
                            0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    } else {
                        val presentationTimeUs = extractor.sampleTime
                        codec.queueInputBuffer(
                            inputBufferIndex,
                            0, sampleSize, presentationTimeUs, 0
                        )
                        extractor.advance()
                    }
                }
            }

            // Get decoded output
            val outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            if (outputBufferIndex >= 0) {
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    outputDone = true
                }

                val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                if (outputBuffer != null && bufferInfo.size > 0) {
                    outputBuffer.position(bufferInfo.offset)
                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                    // Read PCM samples (16-bit) directly into ShortArray
                    val shortBuffer = outputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val samples = ShortArray(shortBuffer.remaining())
                    shortBuffer.get(samples)
                    chunks.add(samples)
                    totalSamples += samples.size

                    // Report progress
                    if (durationUs > 0) {
                        val progress = ((bufferInfo.presentationTimeUs * 100) / durationUs).toInt()
                            .coerceIn(0, 99)
                        onProgress(progress)
                    }
                }
                codec.releaseOutputBuffer(outputBufferIndex, false)
            }
        }

        // Merge chunks into single ShortArray
        val result = ShortArray(totalSamples)
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, result, offset, chunk.size)
            offset += chunk.size
        }
        result
    }

    /**
     * Convert multi-channel audio to mono by averaging channels.
     */
    private fun stereoToMono(input: ShortArray, channels: Int): ShortArray {
        val monoLength = input.size / channels
        val output = ShortArray(monoLength)

        for (i in 0 until monoLength) {
            var sum = 0
            for (ch in 0 until channels) {
                sum += input[i * channels + ch]
            }
            output[i] = (sum / channels).toShort()
        }

        return output
    }

    /**
     * Band-limited resampling: windowed-sinc low-pass (Hann window, 6 zero
     * crossings, cutoff 0.99 * Nyquist of the lower rate), the method
     * sherpa-onnx / Kaldi use internally. Plain linear interpolation aliased
     * high frequencies into the speech band and cost accuracy on 22-48 kHz
     * voice messages (e.g. Spanish "qué" became "que").
     *
     * The rates are rational, so the filter taps repeat every [outUnit] output
     * samples and are precomputed once per phase.
     */
    private fun resample(input: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        if (input.isEmpty()) return input

        val g = gcd(fromRate, toRate)
        val inUnit = fromRate / g
        val outUnit = toRate / g
        val cutoff = 0.99 * 0.5 * minOf(fromRate, toRate)
        val numZeros = 6
        val windowWidth = numZeros / (2.0 * cutoff)

        val firstIndex = IntArray(outUnit)
        val weights = Array(outUnit) { phase ->
            val outT = phase.toDouble() / toRate
            val minIndex = ceil((outT - windowWidth) * fromRate).toInt()
            val maxIndex = floor((outT + windowWidth) * fromRate).toInt()
            firstIndex[phase] = minIndex
            FloatArray(maxIndex - minIndex + 1) { j ->
                val t = (minIndex + j).toDouble() / fromRate - outT
                (filter(t, cutoff, numZeros, windowWidth) / fromRate).toFloat()
            }
        }

        val outputLength = (input.size.toLong() * toRate / fromRate).toInt()
        val output = ShortArray(outputLength)
        for (o in 0 until outputLength) {
            val phase = o % outUnit
            val w = weights[phase]
            val start = firstIndex[phase] + (o / outUnit) * inUnit
            var acc = 0.0
            for (j in w.indices) {
                val idx = start + j
                if (idx >= 0 && idx < input.size) acc += w[j] * input[idx]
            }
            output[o] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return output
    }

    private fun filter(t: Double, cutoff: Double, numZeros: Int, windowWidth: Double): Double {
        if (abs(t) >= windowWidth) return 0.0
        val window = 0.5 * (1 + cos(2 * PI * cutoff / numZeros * t))
        val sinc = if (t == 0.0) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
        return window * sinc
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
