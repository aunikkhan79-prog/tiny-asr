package com.example.audio

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure Kotlin zero-dependency WAV decoder converting PCM (8/16-bit) or IEEE Float (32-bit)
 * mono/multi-channel `.wav` files into 16 kHz mono float32 (`[-1.0f, 1.0f]`) for TinyASR.
 */
object WavAudioDecoder {

    private const val TARGET_SAMPLE_RATE = 16_000
    private const val MAX_AUDIO_BYTES = 64 * 1024 * 1024 // 64 MB safety cap for 4 GB RAM devices

    sealed interface DecodeResult {
        data class Success(val pcm16k: FloatArray, val durationSeconds: Float) : DecodeResult
        data class Error(val message: String) : DecodeResult
    }

    fun decodeUriTo16kMono(context: Context, uri: Uri): DecodeResult {
        val rawBytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_AUDIO_BYTES) {
                        return DecodeResult.Error("Audio file is too large (max 64 MB .wav supported)")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            } ?: return DecodeResult.Error("Could not open selected audio file")
        } catch (e: IOException) {
            return DecodeResult.Error("Failed to read audio file: ${e.message}")
        } catch (e: SecurityException) {
            return DecodeResult.Error("Permission denied while reading audio file")
        }

        return decodeBytes(rawBytes)
    }

    fun decodeBytes(bytes: ByteArray): DecodeResult {
        if (bytes.size < 44) {
            return DecodeResult.Error("Invalid or truncated WAV file (too small)")
        }

        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = String(bytes, 0, 4, Charsets.US_ASCII)
        val wave = String(bytes, 8, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || wave != "WAVE") {
            return DecodeResult.Error("Unsupported format. Please select a standard PCM .wav file.")
        }

        var audioFormat = 0
        var numChannels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = header.getInt(pos + 4)
            if (chunkSize < 0) break
            val payloadStart = pos + 8

            when (chunkId) {
                "fmt " -> {
                    if (chunkSize < 16 || payloadStart + 16 > bytes.size) {
                        return DecodeResult.Error("Corrupted WAV fmt header")
                    }
                    audioFormat = header.getShort(payloadStart).toInt() and 0xFFFF
                    numChannels = header.getShort(payloadStart + 2).toInt() and 0xFFFF
                    sampleRate = header.getInt(payloadStart + 4)
                    bitsPerSample = header.getShort(payloadStart + 14).toInt() and 0xFFFF
                }
                "data" -> {
                    dataOffset = payloadStart
                    dataSize = minOf(chunkSize, bytes.size - payloadStart)
                    break
                }
            }

            // RIFF chunks are padded to even byte boundaries.
            pos = payloadStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0 || numChannels <= 0 || sampleRate <= 0) {
            return DecodeResult.Error("WAV file contains no playable PCM audio data")
        }

        val bytesPerSample = bitsPerSample / 8
        if (bytesPerSample <= 0) {
            return DecodeResult.Error("Unsupported WAV bit depth: $bitsPerSample")
        }

        val frameSize = numChannels * bytesPerSample
        val frameCount = dataSize / frameSize
        if (frameCount <= 0) {
            return DecodeResult.Error("WAV file contains zero audio frames")
        }

        val mono = FloatArray(frameCount)
        val dataBuf = ByteBuffer.wrap(bytes, dataOffset, frameCount * frameSize).order(ByteOrder.LITTLE_ENDIAN)

        when {
            audioFormat == 1 && bitsPerSample == 16 -> {
                for (i in 0 until frameCount) {
                    var sum = 0f
                    for (ch in 0 until numChannels) {
                        sum += dataBuf.short / 32768.0f
                    }
                    mono[i] = (sum / numChannels).coerceIn(-1f, 1f)
                }
            }
            audioFormat == 1 && bitsPerSample == 8 -> {
                for (i in 0 until frameCount) {
                    var sum = 0f
                    for (ch in 0 until numChannels) {
                        val u = dataBuf.get().toInt() and 0xFF
                        sum += (u - 128) / 128.0f
                    }
                    mono[i] = (sum / numChannels).coerceIn(-1f, 1f)
                }
            }
            audioFormat == 3 && bitsPerSample == 32 -> {
                for (i in 0 until frameCount) {
                    var sum = 0f
                    for (ch in 0 until numChannels) {
                        val f = dataBuf.float
                        sum += if (f.isFinite()) f else 0f
                    }
                    mono[i] = (sum / numChannels).coerceIn(-1f, 1f)
                }
            }
            else -> {
                return DecodeResult.Error("Unsupported WAV encoding (format=$audioFormat, ${bitsPerSample}-bit). Use 16-bit PCM or 32-bit float.")
            }
        }

        val resampled = if (sampleRate == TARGET_SAMPLE_RATE) {
            mono
        } else {
            resampleLinear(mono, sampleRate, TARGET_SAMPLE_RATE)
        }

        return DecodeResult.Success(
            pcm16k = resampled,
            durationSeconds = resampled.size.toFloat() / TARGET_SAMPLE_RATE.toFloat()
        )
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (input.isEmpty() || srcRate <= 0) return FloatArray(0)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = (input.size / ratio).roundToInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val a = input[idx.coerceIn(0, input.lastIndex)]
            val b = input[(idx + 1).coerceIn(0, input.lastIndex)]
            out[i] = a + (b - a) * frac
        }
        return out
    }
}
