package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Live 16 kHz, 16-bit PCM Mono microphone pipeline engineered for TinyASR v10:
 * - Continuously streams non-overlapping 320 ms float32 PCM chunks directly into
 *   TinyASR's built-in Silero VAD v5/v6 neural voice detector (`silero_vad.onnx`),
 *   so quiet speech and soft Bangla consonants are NEVER prematurely dropped by an
 *   aggressive Kotlin RMS gate.
 * - Uses a pre-allocated [FloatRingBuffer] for zero-churn buffering on 4 GB RAM devices.
 * - Tracks live RMS/dBFS and flags [AudioTelemetry.noSignalDetected] if the microphone
 *   delivers pure silence / zeros (common inside cloud browser emulators).
 * - Flushes remaining buffered audio on [stop] via [onFinalFlush] so trailing words finalize.
 */
class AudioRecorderManager : Closeable {

    data class AudioTelemetry(
        val isRecording: Boolean = false,
        val isSpeechActive: Boolean = false,
        val rmsLevel: Float = 0f,
        val rawRms: Float = 0f,
        val dbFs: Float = -96f,
        val noSignalDetected: Boolean = false,
        val waveformBars: FloatArray = FloatArray(WAVEFORM_BAR_COUNT),
        val capturedSeconds: Float = 0f,
        val streamedChunks: Long = 0L
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AudioTelemetry) return false
            return isRecording == other.isRecording &&
                isSpeechActive == other.isSpeechActive &&
                rmsLevel == other.rmsLevel &&
                rawRms == other.rawRms &&
                dbFs == other.dbFs &&
                noSignalDetected == other.noSignalDetected &&
                capturedSeconds == other.capturedSeconds &&
                streamedChunks == other.streamedChunks &&
                waveformBars.contentEquals(other.waveformBars)
        }

        override fun hashCode(): Int {
            var result = isRecording.hashCode()
            result = 31 * result + isSpeechActive.hashCode()
            result = 31 * result + rmsLevel.hashCode()
            result = 31 * result + rawRms.hashCode()
            result = 31 * result + dbFs.hashCode()
            result = 31 * result + noSignalDetected.hashCode()
            result = 31 * result + waveformBars.contentHashCode()
            result = 31 * result + capturedSeconds.hashCode()
            result = 31 * result + streamedChunks.hashCode()
            return result
        }
    }

    data class AudioChunk(
        val samples: FloatArray,
        val sampleCount: Int,
        val startTimeMs: Long,
        val endTimeMs: Long,
        val isFinalSegment: Boolean
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ringBuffer = FloatRingBuffer(capacity = SAMPLE_RATE_HZ * 4)

    private val pcmShortFrame = ShortArray(FRAME_SAMPLES)
    private val pcmFloatFrame = FloatArray(FRAME_SAMPLES)
    private val drainBuffer = FloatArray(STREAM_CHUNK_SAMPLES)
    private val waveformHistory = FloatArray(WAVEFORM_BAR_COUNT)

    private val _telemetry = MutableStateFlow(AudioTelemetry())
    val telemetry: StateFlow<AudioTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var vadThreshold: Float = 0.012f

    @Volatile
    private var activeRecorder: AudioRecord? = null

    @Volatile
    private var captureJob: Job? = null

    @Volatile
    private var currentChunkCallback: ((AudioChunk) -> Unit)? = null

    @Volatile
    private var sessionStartMs: Long = 0L

    fun setVadThreshold(threshold: Float) {
        vadThreshold = threshold.coerceIn(0.004f, 0.090f)
    }

    @SuppressLint("MissingPermission")
    fun start(
        sessionStartEpochMs: Long,
        onChunkReady: (AudioChunk) -> Unit
    ): String? {
        if (captureJob?.isActive == true) return null

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            return "AudioRecord does not support 16 kHz mono PCM on this device."
        }

        val targetBufferBytes = maxOf(minBufBytes * 2, FRAME_SAMPLES * 2 * 4)
        // Prefer MIC as primary fallback if VOICE_RECOGNITION isn't supported well in emulators.
        val recorder = openBestAudioRecord(targetBufferBytes)
            ?: return "Microphone hardware could not be initialized."

        ringBuffer.clear()
        waveformHistory.fill(0f)
        activeRecorder = recorder
        currentChunkCallback = onChunkReady
        sessionStartMs = sessionStartEpochMs

        try {
            recorder.startRecording()
        } catch (e: Exception) {
            recorder.release()
            activeRecorder = null
            currentChunkCallback = null
            return "Unable to start microphone capture: ${e.message}"
        }

        _telemetry.value = AudioTelemetry(isRecording = true)

        captureJob = scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            runCaptureLoop(
                recorder = recorder,
                sessionStartEpochMs = sessionStartEpochMs,
                onChunkReady = onChunkReady
            )
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun openBestAudioRecord(bufferBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (source in sources) {
            try {
                val rec = AudioRecord(
                    source,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "Opened AudioRecord with source=$source (buf=$bufferBytes)")
                    return rec
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord source $source failed: ${e.message}")
            }
        }
        return null
    }

    private suspend fun runCaptureLoop(
        recorder: AudioRecord,
        sessionStartEpochMs: Long,
        onChunkReady: (AudioChunk) -> Unit
    ) {
        var totalSamples = 0L
        var streamedChunks = 0L
        var consecutiveZeroSignalFrames = 0
        var hasEverHeardSignal = false
        var chunkStartOffsetMs = 0L

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val readCount = recorder.read(pcmShortFrame, 0, pcmShortFrame.size)
                if (readCount <= 0) {
                    if (readCount == AudioRecord.ERROR_INVALID_OPERATION || readCount == AudioRecord.ERROR_BAD_VALUE) {
                        Log.w(TAG, "AudioRecord read error: $readCount")
                        break
                    }
                    continue
                }

                var sumSquares = 0.0
                for (i in 0 until readCount) {
                    val sample = pcmShortFrame[i] / 32768.0f
                    pcmFloatFrame[i] = sample
                    sumSquares += sample * sample
                }
                val rms = sqrt(sumSquares / readCount).toFloat()
                val dbFs = if (rms > 1e-5f) (20.0 * log10(rms.toDouble())).toFloat().coerceIn(-96f, 0f) else -96f
                // Dynamic perceptual meter: silence near 0, speech bounces vividly.
                val normalizedLevel = ((dbFs + 60f) / 48f).coerceIn(0f, 1f)
                val nowOffsetMs = (System.currentTimeMillis() - sessionStartEpochMs).coerceAtLeast(0L)

                totalSamples += readCount
                val speechVisualActive = rms >= vadThreshold

                if (rms > DEAD_SIGNAL_RMS) {
                    hasEverHeardSignal = true
                    consecutiveZeroSignalFrames = 0
                } else {
                    consecutiveZeroSignalFrames++
                }

                val noSignal = !hasEverHeardSignal && consecutiveZeroSignalFrames >= DEAD_SIGNAL_FRAME_LIMIT

                // ALWAYS stream contiguous 320 ms chunks directly to TinyASR's native Silero VAD
                // so soft speech and trailing syllables are never cut off by an RMS threshold.
                ringBuffer.write(pcmFloatFrame, 0, readCount)
                if (ringBuffer.available() >= STREAM_CHUNK_SAMPLES) {
                    val drained = ringBuffer.drainInto(drainBuffer, STREAM_CHUNK_SAMPLES)
                    if (drained > 0) {
                        streamedChunks++
                        onChunkReady(
                            AudioChunk(
                                samples = drainBuffer.copyOf(drained),
                                sampleCount = drained,
                                startTimeMs = chunkStartOffsetMs,
                                endTimeMs = nowOffsetMs,
                                isFinalSegment = false
                            )
                        )
                        chunkStartOffsetMs = nowOffsetMs
                    }
                }

                System.arraycopy(waveformHistory, 1, waveformHistory, 0, WAVEFORM_BAR_COUNT - 1)
                waveformHistory[WAVEFORM_BAR_COUNT - 1] = normalizedLevel

                _telemetry.value = AudioTelemetry(
                    isRecording = true,
                    isSpeechActive = speechVisualActive,
                    rmsLevel = normalizedLevel,
                    rawRms = rms,
                    dbFs = dbFs,
                    noSignalDetected = noSignal,
                    waveformBars = waveformHistory.copyOf(),
                    capturedSeconds = totalSamples.toFloat() / SAMPLE_RATE_HZ.toFloat(),
                    streamedChunks = streamedChunks
                )
            }
        } catch (_: CancellationException) {
            // Normal stop requested.
        } catch (t: Throwable) {
            Log.e(TAG, "Audio capture loop fault", t)
        } finally {
            safeReleaseRecorder(recorder)
            if (activeRecorder === recorder) {
                activeRecorder = null
            }
            _telemetry.value = AudioTelemetry(isRecording = false)
        }
    }

    /**
     * Stops microphone capture and emits a final flush chunk (`isFinalSegment = true`)
     * containing any remaining buffered samples so TinyASR finishes the last Bangla words.
     */
    fun stop(emitFinalFlush: Boolean = true) {
        val job = captureJob
        captureJob = null
        job?.cancel()

        val recorder = activeRecorder
        activeRecorder = null
        if (recorder != null) {
            safeReleaseRecorder(recorder)
        }

        val callback = currentChunkCallback
        currentChunkCallback = null

        if (emitFinalFlush && callback != null) {
            val remaining = ringBuffer.available()
            val tail = if (remaining > 0) {
                val n = ringBuffer.drainInto(drainBuffer, minOf(remaining, drainBuffer.size))
                drainBuffer.copyOf(n)
            } else {
                FloatArray(0)
            }
            val nowOffsetMs = (System.currentTimeMillis() - sessionStartMs).coerceAtLeast(0L)
            callback(
                AudioChunk(
                    samples = tail,
                    sampleCount = tail.size,
                    startTimeMs = nowOffsetMs,
                    endTimeMs = nowOffsetMs,
                    isFinalSegment = true
                )
            )
        }

        ringBuffer.clear()
        waveformHistory.fill(0f)
        _telemetry.value = AudioTelemetry(isRecording = false)
    }

    private fun safeReleaseRecorder(recorder: AudioRecord) {
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioRecord stop ignored: ${e.message}")
        }
        try {
            recorder.release()
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord release warning: ${e.message}")
        }
    }

    override fun close() {
        stop(emitFinalFlush = false)
        scope.cancel()
    }

    companion object {
        private const val TAG = "AudioRecorderManager"
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_SAMPLES = 640             // 40 ms @ 16 kHz
        const val STREAM_CHUNK_SAMPLES = 5_120    // 320 ms contiguous streaming stride for TinyASR
        const val WAVEFORM_BAR_COUNT = 28
        private const val DEAD_SIGNAL_RMS = 0.0008f
        private const val DEAD_SIGNAL_FRAME_LIMIT = 65 // ~2.6 s of pure silence/zero input
    }
}
