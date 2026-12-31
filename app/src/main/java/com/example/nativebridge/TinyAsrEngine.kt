package com.example.nativebridge

import android.content.Context
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.system.measureTimeMillis

/**
 * Thread-safe Kotlin wrapper over the compiled Rust/JNI bridge (`libtinyasr_jni.so`),
 * embedding Telegram's zero-dependency `tinyasr` v10 runtime directly for:
 * - `arm64-v8a` (NEON)
 * - `armeabi-v7a` (NEON)
 * - `x86_64` (Android emulator & ChromeOS)
 *
 * Strictly offline: loads the verified `bn.tzf` pack from `context.filesDir/models/bn/`
 * and extracts the compact Silero VAD helper (`silero_vad.onnx`, 2.2 MB) from APK assets
 * into `context.filesDir/models/silero_vad.onnx` on first use.
 */
class TinyAsrEngine : Closeable {

    sealed interface EngineInitResult {
        data class Ready(val modelPath: String, val version: String, val loadTimeMs: Long) : EngineInitResult
        data class NativeLibraryMissing(val detail: String) : EngineInitResult
        data class Error(val message: String) : EngineInitResult
    }

    sealed interface EngineEvent {
        data class Commit(val text: String, val startTimeMs: Long, val endTimeMs: Long) : EngineEvent
        data class Partial(val text: String, val startTimeMs: Long, val endTimeMs: Long) : EngineEvent
        data class EndOfTurn(val atMs: Long, val probability: Float) : EngineEvent
    }

    sealed interface TranscribeResult {
        data class Events(
            val events: List<EngineEvent>,
            val latencyMs: Long
        ) : TranscribeResult

        data object Empty : TranscribeResult
        data class Error(val message: String) : TranscribeResult
    }

    private val lock = ReentrantReadWriteLock()
    private val nativeHandle = AtomicLong(0L)
    private val isReleased = AtomicBoolean(false)

    @Volatile
    var loadedModelPath: String? = null
        private set

    val isLoaded: Boolean
        get() = !isReleased.get() && nativeHandle.get() != 0L

    val isNativeLibraryLoaded: Boolean
        get() = Companion.isNativeLibraryLoaded

    val nativeLoadError: String?
        get() = Companion.nativeLoadError

    /**
     * Ensures `silero_vad.onnx` (required by TinyASR `Models::load_file`) is unpacked from
     * APK assets into `context.filesDir/models/silero_vad.onnx` atomically.
     */
    fun ensureVadAssetReady(context: Context): Boolean {
        val modelsDir = File(context.filesDir, "models")
        modelsDir.mkdirs()
        val target = File(modelsDir, VAD_FILENAME)
        if (target.isFile && target.length() > 100_000L) {
            return true
        }
        val tmp = File(modelsDir, "$VAD_FILENAME.tmp")
        return try {
            context.assets.open(VAD_FILENAME).use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                    output.fd.sync()
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract $VAD_FILENAME from assets", e)
            tmp.delete()
            false
        }
    }

    /**
     * Initializes the native TinyASR runtime from the verified model directory
     * (e.g. `context.filesDir/models/bn/`). Releases any prior handle first.
     */
    fun initEngine(
        context: Context,
        modelDir: File,
        sampleRateHz: Int = SAMPLE_RATE_HZ,
        threads: Int = recommendedThreadCount()
    ): EngineInitResult = lock.write {
        if (!Companion.isNativeLibraryLoaded) {
            return EngineInitResult.NativeLibraryMissing(
                detail = Companion.nativeLoadError
                    ?: "libtinyasr_jni.so is not bundled in this APK build."
            )
        }

        if (!modelDir.exists() || !modelDir.isDirectory) {
            return EngineInitResult.Error("Model directory missing: ${modelDir.absolutePath}")
        }

        val checkpointFile = findCheckpointFile(modelDir)
            ?: return EngineInitResult.Error("No verified .tzf checkpoint inside ${modelDir.name}/")

        if (!ensureVadAssetReady(context)) {
            return EngineInitResult.Error("Could not unpack silero_vad.onnx from app assets")
        }

        releaseLocked()
        isReleased.set(false)

        var handle = 0L
        val elapsedMs = measureTimeMillis {
            handle = try {
                initEngine(modelDir.absolutePath, sampleRateHz, threads.coerceIn(1, 4))
            } catch (t: UnsatisfiedLinkError) {
                return EngineInitResult.NativeLibraryMissing("JNI symbol mismatch: ${t.message}")
            }
        }

        if (handle == 0L) {
            val err = safeGetLastError().ifBlank { "Native initEngine returned null handle" }
            Log.e(TAG, "TinyASR init failed: $err")
            return EngineInitResult.Error(err)
        }

        nativeHandle.set(handle)
        loadedModelPath = checkpointFile.absolutePath
        val version = safeGetVersion()
        Log.i(TAG, "TinyASR ready ($version) from ${checkpointFile.name} in ${elapsedMs}ms")
        EngineInitResult.Ready(
            modelPath = checkpointFile.absolutePath,
            version = version,
            loadTimeMs = elapsedMs
        )
    }

    /**
     * Streams contiguous 16 kHz mono float32 PCM audio (`[-1.0f, 1.0f]`) to the active
     * TinyASR session on a background thread.
     */
    fun transcribeChunk(
        pcmSamples: FloatArray,
        sampleCount: Int = pcmSamples.size,
        isFinalSegment: Boolean = false
    ): TranscribeResult = lock.read {
        val handle = nativeHandle.get()
        if (handle == 0L || isReleased.get()) {
            return TranscribeResult.Error("TinyASR engine is not loaded")
        }
        if (sampleCount <= 0 && !isFinalSegment) {
            return TranscribeResult.Empty
        }

        var rawPayload: String? = null
        val latencyMs = measureTimeMillis {
            rawPayload = try {
                transcribeChunk(
                    handle = handle,
                    pcmSamples = pcmSamples,
                    length = sampleCount.coerceIn(0, pcmSamples.size),
                    isFinalSegment = isFinalSegment
                )
            } catch (t: Throwable) {
                Log.e(TAG, "JNI transcribeChunk exception", t)
                return TranscribeResult.Error(t.message ?: "Native transcription fault")
            }
        }

        val payload = rawPayload
            ?: return TranscribeResult.Error(safeGetLastError().ifBlank { "Native inference returned error" })

        if (payload.isEmpty()) {
            return TranscribeResult.Empty
        }

        val events = parseEvents(payload)
        if (events.isEmpty()) {
            TranscribeResult.Empty
        } else {
            TranscribeResult.Events(events = events, latencyMs = latencyMs)
        }
    }

    private fun parseEvents(payload: String): List<EngineEvent> {
        val list = ArrayList<EngineEvent>(4)
        for (line in payload.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 4)
            when (parts.firstOrNull()) {
                "C" -> if (parts.size >= 4) {
                    val startMs = parts[1].toLongOrNull() ?: 0L
                    val endMs = parts[2].toLongOrNull() ?: startMs
                    val text = parts[3].trim()
                    if (text.isNotEmpty()) {
                        list.add(EngineEvent.Commit(text, startMs, endMs))
                    }
                }
                "P" -> if (parts.size >= 4) {
                    val startMs = parts[1].toLongOrNull() ?: 0L
                    val endMs = parts[2].toLongOrNull() ?: startMs
                    val text = parts[3].trim()
                    if (text.isNotEmpty()) {
                        list.add(EngineEvent.Partial(text, startMs, endMs))
                    }
                }
                "E" -> if (parts.size >= 3) {
                    val atMs = parts[1].toLongOrNull() ?: 0L
                    val prob = parts[2].toFloatOrNull() ?: 0f
                    list.add(EngineEvent.EndOfTurn(atMs, prob))
                }
            }
        }
        return list
    }

    fun release() = lock.write {
        releaseLocked()
    }

    override fun close() {
        release()
    }

    private fun releaseLocked() {
        isReleased.set(true)
        val handle = nativeHandle.getAndSet(0L)
        loadedModelPath = null
        if (handle != 0L && Companion.isNativeLibraryLoaded) {
            try {
                releaseEngine(handle)
                Log.i(TAG, "Released TinyASR native handle")
            } catch (t: Throwable) {
                Log.e(TAG, "Error releasing TinyASR native handle", t)
            }
        }
    }

    private fun findCheckpointFile(modelDir: File): File? {
        val primary = File(modelDir, PRIMARY_MODEL_FILENAME)
        if (primary.isFile && primary.length() > 0L) return primary
        return modelDir.listFiles()
            ?.firstOrNull { it.isFile && it.extension.equals("tzf", ignoreCase = true) && it.length() > 0L }
    }

    private fun safeGetLastError(): String = try {
        nativeGetLastError().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun safeGetVersion(): String = try {
        nativeGetVersion().orEmpty().ifBlank { "tinyasr-jni" }
    } catch (_: Throwable) {
        "tinyasr-jni"
    }

    private external fun initEngine(modelDir: String, sampleRate: Int, threads: Int): Long
    private external fun transcribeChunk(
        handle: Long,
        pcmSamples: FloatArray,
        length: Int,
        isFinalSegment: Boolean
    ): String?
    private external fun releaseEngine(handle: Long)
    private external fun nativeGetLastError(): String?
    private external fun nativeGetVersion(): String?

    companion object {
        private const val TAG = "TinyAsrEngine"
        const val SAMPLE_RATE_HZ = 16_000
        const val PRIMARY_MODEL_FILENAME = "bn.tzf"
        const val VAD_FILENAME = "silero_vad.onnx"
        private const val NATIVE_LIB_NAME = "tinyasr_jni"

        @Volatile
        var isNativeLibraryLoaded: Boolean = false
            private set

        @Volatile
        var nativeLoadError: String? = null
            private set

        init {
            try {
                System.loadLibrary(NATIVE_LIB_NAME)
                isNativeLibraryLoaded = true
                nativeLoadError = null
                Log.i(TAG, "Loaded native library lib$NATIVE_LIB_NAME.so")
            } catch (e: UnsatisfiedLinkError) {
                isNativeLibraryLoaded = false
                nativeLoadError = e.message ?: "lib$NATIVE_LIB_NAME.so not found for device ABI"
                Log.w(TAG, "Native library unavailable: $nativeLoadError")
            }
        }

        fun recommendedThreadCount(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            return when {
                cores >= 8 -> 4
                cores >= 6 -> 3
                cores >= 4 -> 2
                else -> 1
            }
        }
    }
}
