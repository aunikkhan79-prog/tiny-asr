package com.example.model

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.nativebridge.TinyAsrEngine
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
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * In-app offline model downloader, SHA-256 verifier, atomic installer, and lifecycle manager
 * for Telegram's TinyASR Bangla (`bn`) quantized checkpoint (~34 MB).
 *
 * Disk layout:
 * - Staging download file: `context.filesDir/models/.tmp/tinyasr-bn.part`
 * - Staging extraction dir: `context.filesDir/models/.tmp/extract/`
 * - Final verified directory: `context.filesDir/models/bn/`
 *   - `bn.tzf` (uncompressed TinyASR runtime pack)
 *   - `manifest.properties` (size, sha256, installed timestamp, source URL, remote ETag)
 */
class ModelDownloadManager(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val modelsRootDir = File(context.filesDir, "models")
    private val tmpDir = File(modelsRootDir, ".tmp")
    private val partialFile = File(tmpDir, "tinyasr-bn.part")
    private val extractStagingDir = File(tmpDir, "extract")
    private val backupDir = File(tmpDir, "bn_backup")
    val bnModelDir = File(modelsRootDir, "bn")
    private val manifestFile = File(bnModelDir, "manifest.properties")

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private val _state = MutableStateFlow<ModelUiState>(ModelUiState.NotInstalled())
    val state: StateFlow<ModelUiState> = _state.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    @Volatile
    private var pausedBytesOnDisk: Long = 0L

    @Volatile
    private var lastKnownTotalBytes: Long = 0L

    @Volatile
    private var activeUrl: String = AppSettings.DEFAULT_MODEL_URL

    @Volatile
    private var activeExpectedSha256: String = ""

    @Volatile
    private var activeShowNotification: Boolean = true

    init {
        ensureNotificationChannel()
        inspectInstalledModel()
    }

    /** Returns free usable bytes in internal app storage (`context.filesDir`). */
    fun getAvailableDiskBytes(): Long = try {
        val stat = StatFs(context.filesDir.absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read StatFs", e)
        0L
    }

    /** Checks whether the active network connection is metered (e.g. cellular or hotspot). */
    fun isMeteredNetwork(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return !isUnmetered
    }

    /**
     * Scans `filesDir/models/bn/` for a verified checkpoint and cleans up any abandoned
     * `.tmp` artifacts left from an interrupted process kill so `initEngine()` never sees
     * a partial or corrupted model.
     */
    fun inspectInstalledModel(): ModelUiState {
        // Only clean .tmp when no download/pause session is active.
        if (downloadJob?.isActive != true && _state.value !is ModelUiState.Downloading) {
            cleanupTmpDirectory()
        }

        val ready = readInstalledReadyState()
        val next = ready ?: ModelUiState.NotInstalled(
            freeSpaceBytes = getAvailableDiskBytes(),
            isMeteredNetwork = isMeteredNetwork()
        )
        _state.value = next
        return next
    }

    /**
     * Starts or resumes downloading the TinyASR `bn` checkpoint into `tinyasr-bn.part`.
     */
    fun startOrResumeDownload(
        url: String,
        expectedSha256: String = "",
        showNotification: Boolean = true,
        resumeFromPause: Boolean = false
    ) {
        val normalizedUrl = url.trim()
        if (!normalizedUrl.startsWith("https://") && !normalizedUrl.startsWith("http://")) {
            _state.value = ModelUiState.Error(
                message = "Model URL must start with https:// or http://",
                failedStage = ModelUiState.Error.Stage.NETWORK,
                retryable = false
            )
            return
        }

        if (downloadJob?.isActive == true) {
            return
        }

        activeUrl = normalizedUrl
        activeExpectedSha256 = expectedSha256.trim().lowercase()
        activeShowNotification = showNotification

        // Enforce 150 MB free disk space requirement before starting a fresh download.
        val availableBytes = getAvailableDiskBytes()
        if (availableBytes < MIN_REQUIRED_FREE_BYTES) {
            cleanupTmpDirectory()
            _state.value = ModelUiState.Error(
                message = "Insufficient storage: ${formatBytes(availableBytes)} free. At least 150 MB is required to safely download and unpack TinyASR Bangla.",
                failedStage = ModelUiState.Error.Stage.DISK_SPACE,
                retryable = true
            )
            return
        }

        if (!resumeFromPause) {
            cleanupTmpDirectory()
            pausedBytesOnDisk = 0L
            lastKnownTotalBytes = 0L
        }

        downloadJob = scope.launch {
            executeDownloadPipeline(
                url = activeUrl,
                expectedSha256 = activeExpectedSha256,
                showNotification = activeShowNotification,
                allowResumeOffset = resumeFromPause
            )
        }
    }

    /** Pauses the current stream while preserving `tinyasr-bn.part` for Range-header resumption. */
    fun pauseDownload() {
        val current = _state.value
        if (current !is ModelUiState.Downloading || current.isPaused) return
        pausedBytesOnDisk = partialFile.takeIf { it.exists() }?.length() ?: current.bytesDownloaded
        lastKnownTotalBytes = current.totalBytes
        downloadJob?.cancel()
        downloadJob = null
        _state.value = current.copy(
            bytesDownloaded = pausedBytesOnDisk,
            speedBytesPerSec = 0L,
            isPaused = true
        )
        cancelNotification()
    }

    /** Cancels download immediately and wipes all partial/corrupted `.part` files. */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        pausedBytesOnDisk = 0L
        lastKnownTotalBytes = 0L
        cleanupTmpDirectory()
        cancelNotification()
        val installed = readInstalledReadyState()
        _state.value = installed ?: ModelUiState.NotInstalled(
            freeSpaceBytes = getAvailableDiskBytes(),
            isMeteredNetwork = isMeteredNetwork()
        )
    }

    /** Deletes the installed `bn` model directory and clears staging artifacts. */
    suspend fun deleteModel(): Unit = withContext(Dispatchers.IO) {
        downloadJob?.cancel()
        downloadJob = null
        pausedBytesOnDisk = 0L
        lastKnownTotalBytes = 0L
        cancelNotification()
        cleanupTmpDirectory()
        deleteRecursively(bnModelDir)
        _state.value = ModelUiState.NotInstalled(
            freeSpaceBytes = getAvailableDiskBytes(),
            isMeteredNetwork = isMeteredNetwork()
        )
    }

    /**
     * Checks the remote server with an HTTP HEAD request to detect updated ETag/Content-Length.
     * Returns `true` if an update is available, `false` if up to date, or `null` if unreachable.
     */
    suspend fun checkForUpdate(url: String): Boolean? = withContext(Dispatchers.IO) {
        val currentReady = when (val s = _state.value) {
            is ModelUiState.Ready -> s
            is ModelUiState.UpdateAvailable -> s.current
            else -> readInstalledReadyState() ?: return@withContext null
        }

        val request = try {
            Request.Builder()
                .url(url.trim())
                .head()
                .header("Accept-Encoding", "identity")
                .build()
        } catch (e: IllegalArgumentException) {
            return@withContext null
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val remoteEtag = response.header("ETag").orEmpty().trim('"')
                val remoteSize = response.header("Content-Length")?.toLongOrNull() ?: 0L
                val remoteModified = response.header("Last-Modified").orEmpty()
                val remoteTag = remoteEtag.ifBlank { remoteModified }.ifBlank { "latest" }

                val hasChanged = when {
                    remoteEtag.isNotBlank() && currentReady.remoteEtag.isNotBlank() ->
                        remoteEtag != currentReady.remoteEtag
                    remoteModified.isNotBlank() && currentReady.remoteEtag.isNotBlank() ->
                        remoteModified != currentReady.remoteEtag
                    else -> false
                }

                if (hasChanged) {
                    _state.value = ModelUiState.UpdateAvailable(
                        current = currentReady,
                        remoteSizeBytes = remoteSize,
                        remoteTag = remoteTag
                    )
                    true
                } else {
                    _state.value = currentReady
                    false
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Update check failed: ${e.message}")
            null
        }
    }

    private suspend fun executeDownloadPipeline(
        url: String,
        expectedSha256: String,
        showNotification: Boolean,
        allowResumeOffset: Boolean
    ) {
        try {
            tmpDir.mkdirs()
            val resumeOffset = if (allowResumeOffset && partialFile.exists()) {
                partialFile.length()
            } else {
                0L
            }

            _state.value = ModelUiState.Downloading(
                progress = if (lastKnownTotalBytes > 0L) resumeOffset.toFloat() / lastKnownTotalBytes else 0f,
                bytesDownloaded = resumeOffset,
                totalBytes = lastKnownTotalBytes,
                speedBytesPerSec = 0L,
                isPaused = false
            )

            val requestBuilder = Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
            if (resumeOffset > 0L) {
                requestBuilder.header("Range", "bytes=$resumeOffset-")
            }

            var remoteEtag = ""
            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful && response.code != 206) {
                    throw IOException("Server returned HTTP ${response.code} ${response.message}")
                }

                remoteEtag = response.header("ETag").orEmpty().trim('"')
                    .ifBlank { response.header("Last-Modified").orEmpty() }

                val serverAcceptedResume = response.code == 206 && resumeOffset > 0L
                val startOffset = if (serverAcceptedResume) resumeOffset else 0L
                val contentLength = parseTotalLength(response, startOffset)
                lastKnownTotalBytes = contentLength

                val body = response.body ?: throw IOException("Empty response body from server")
                streamBodyToPartFile(
                    responseStream = body.byteStream(),
                    startOffset = startOffset,
                    totalBytes = contentLength,
                    showNotification = showNotification
                )
            }

            // Ensure coroutine was not cancelled right at EOF before verifying.
            currentCoroutineContext().ensureActive()

            _state.value = ModelUiState.Verifying("Computing SHA-256 checksum…")
            if (showNotification) {
                postIndeterminateNotification(context.getString(R.string.notif_download_verifying))
            }

            val computedSha256 = computeSha256(partialFile)
            if (expectedSha256.isNotEmpty() && !computedSha256.equals(expectedSha256, ignoreCase = true)) {
                cleanupTmpDirectory()
                val msg = "SHA-256 mismatch! Expected ${expectedSha256.take(12)}…, got ${computedSha256.take(12)}…"
                if (showNotification) postTerminalNotification(context.getString(R.string.notif_download_failed), msg)
                _state.value = ModelUiState.Error(
                    message = msg,
                    failedStage = ModelUiState.Error.Stage.CHECKSUM,
                    retryable = true
                )
                return
            }

            _state.value = ModelUiState.Verifying("Unpacking checkpoint atomically…")
            val installedReady = installVerifiedAtomically(
                sourcePart = partialFile,
                sha256Hex = computedSha256,
                sourceUrl = url,
                remoteEtag = remoteEtag
            )

            cleanupTmpDirectory()
            pausedBytesOnDisk = 0L
            lastKnownTotalBytes = 0L
            _state.value = installedReady
            if (showNotification) {
                postTerminalNotification(
                    context.getString(R.string.notif_download_complete),
                    "Verified · ${installedReady.formattedSize} · SHA ${installedReady.shortChecksum}"
                )
            }
        } catch (ce: CancellationException) {
            // Keep .part when paused; cancelDownload() clears .tmp explicitly.
            throw ce
        } catch (e: ChecksumOrExtractException) {
            Log.e(TAG, "Model extraction failed", e)
            cleanupTmpDirectory()
            if (showNotification) {
                postTerminalNotification(context.getString(R.string.notif_download_failed), e.message ?: "Corrupt archive")
            }
            _state.value = ModelUiState.Error(
                message = e.message ?: "Failed to unpack TinyASR checkpoint",
                failedStage = ModelUiState.Error.Stage.EXTRACTION,
                retryable = true
            )
        } catch (e: Exception) {
            Log.e(TAG, "Model download failed", e)
            cleanupTmpDirectory()
            val detail = e.message?.takeIf { it.isNotBlank() } ?: "Connection interrupted"
            if (showNotification) {
                postTerminalNotification(context.getString(R.string.notif_download_failed), detail)
            }
            _state.value = ModelUiState.Error(
                message = detail,
                failedStage = ModelUiState.Error.Stage.NETWORK,
                retryable = true
            )
        }
    }

    private suspend fun streamBodyToPartFile(
        responseStream: java.io.InputStream,
        startOffset: Long,
        totalBytes: Long,
        showNotification: Boolean
    ) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var bytesWritten = startOffset
        var lastEmitMs = SystemClock.elapsedRealtime()
        var lastBytesSnapshot = bytesWritten
        var smoothedSpeed = 0L
        var lastNotifMs = 0L

        BufferedInputStream(responseStream, STREAM_BUFFER_BYTES).use { input ->
            RandomAccessFile(partialFile, "rw").use { raf ->
                if (startOffset == 0L) {
                    raf.setLength(0L)
                }
                raf.seek(startOffset)

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    raf.write(buffer, 0, read)
                    bytesWritten += read

                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsedMs = nowMs - lastEmitMs
                    if (elapsedMs >= PROGRESS_EMIT_INTERVAL_MS) {
                        val deltaBytes = (bytesWritten - lastBytesSnapshot).coerceAtLeast(0L)
                        val instantSpeed = (deltaBytes * 1000L) / elapsedMs.coerceAtLeast(1L)
                        smoothedSpeed = if (smoothedSpeed == 0L) {
                            instantSpeed
                        } else {
                            ((smoothedSpeed * 0.65f) + (instantSpeed * 0.35f)).toLong()
                        }

                        val progress = if (totalBytes > 0L) {
                            (bytesWritten.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }

                        _state.value = ModelUiState.Downloading(
                            progress = progress,
                            bytesDownloaded = bytesWritten,
                            totalBytes = totalBytes,
                            speedBytesPerSec = smoothedSpeed,
                            isPaused = false
                        )

                        if (showNotification && nowMs - lastNotifMs >= NOTIF_UPDATE_INTERVAL_MS) {
                            postProgressNotification(progress, bytesWritten, totalBytes, smoothedSpeed)
                            lastNotifMs = nowMs
                        }

                        lastEmitMs = nowMs
                        lastBytesSnapshot = bytesWritten
                    }
                }
                raf.fd.sync()
            }
        }

        if (bytesWritten == 0L) {
            throw IOException("Downloaded file is empty (0 bytes)")
        }

        // Emit final 100% snapshot before transitioning to Verifying.
        _state.value = ModelUiState.Downloading(
            progress = 1f,
            bytesDownloaded = bytesWritten,
            totalBytes = maxOf(totalBytes, bytesWritten),
            speedBytesPerSec = smoothedSpeed,
            isPaused = false
        )
    }

    private fun parseTotalLength(response: Response, startOffset: Long): Long {
        if (response.code == 206) {
            val contentRange = response.header("Content-Range")
            val totalFromRange = contentRange?.substringAfter('/')?.toLongOrNull()
            if (totalFromRange != null && totalFromRange > 0L) {
                return totalFromRange
            }
        }
        val contentLength = response.header("Content-Length")?.toLongOrNull() ?: -1L
        return if (contentLength > 0L) startOffset + contentLength else 0L
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun isGzipCompressed(file: File): Boolean {
        if (file.length() < 2L) return false
        return FileInputStream(file).use { fis ->
            val b0 = fis.read()
            val b1 = fis.read()
            b0 == 0x1F && b1 == 0x8B
        }
    }

    private fun installVerifiedAtomically(
        sourcePart: File,
        sha256Hex: String,
        sourceUrl: String,
        remoteEtag: String
    ): ModelUiState.Ready {
        deleteRecursively(extractStagingDir)
        if (!extractStagingDir.mkdirs()) {
            throw ChecksumOrExtractException("Could not create staging directory for unpacking")
        }

        val stagedCheckpoint = File(extractStagingDir, TinyAsrEngine.PRIMARY_MODEL_FILENAME)

        try {
            if (isGzipCompressed(sourcePart)) {
                GZIPInputStream(BufferedInputStream(FileInputStream(sourcePart), STREAM_BUFFER_BYTES)).use { gzis ->
                    BufferedOutputStream(FileOutputStream(stagedCheckpoint), STREAM_BUFFER_BYTES).use { out ->
                        gzis.copyTo(out, STREAM_BUFFER_BYTES)
                        out.flush()
                    }
                }
            } else {
                FileInputStream(sourcePart).use { input ->
                    BufferedOutputStream(FileOutputStream(stagedCheckpoint), STREAM_BUFFER_BYTES).use { out ->
                        input.copyTo(out, STREAM_BUFFER_BYTES)
                        out.flush()
                    }
                }
            }
        } catch (e: IOException) {
            throw ChecksumOrExtractException("Model archive appears corrupted: ${e.message}")
        }

        if (!stagedCheckpoint.exists() || stagedCheckpoint.length() == 0L) {
            throw ChecksumOrExtractException("Unpacked checkpoint file is empty")
        }

        val installedAt = System.currentTimeMillis()
        val stagedManifest = File(extractStagingDir, "manifest.properties")
        val props = Properties().apply {
            setProperty("size_bytes", stagedCheckpoint.length().toString())
            setProperty("installed_at", installedAt.toString())
            setProperty("sha256", sha256Hex)
            setProperty("source_url", sourceUrl)
            setProperty("remote_etag", remoteEtag)
            setProperty("filename", stagedCheckpoint.name)
        }
        FileOutputStream(stagedManifest).use { fos ->
            props.store(fos, "TinyASR Bangla model manifest")
        }

        // Atomic swap: move existing bn/ -> bn_backup/, move extract/ -> bn/, remove backup.
        deleteRecursively(backupDir)
        modelsRootDir.mkdirs()
        val hadPrevious = bnModelDir.exists()
        if (hadPrevious && !bnModelDir.renameTo(backupDir)) {
            throw ChecksumOrExtractException("Failed to rotate previous model directory")
        }

        val moved = extractStagingDir.renameTo(bnModelDir)
        if (!moved) {
            // Rollback previous valid model if swap failed.
            if (hadPrevious && backupDir.exists()) {
                backupDir.renameTo(bnModelDir)
            }
            throw ChecksumOrExtractException("Atomic model swap failed into ${bnModelDir.absolutePath}")
        }

        deleteRecursively(backupDir)

        val finalCheckpoint = File(bnModelDir, TinyAsrEngine.PRIMARY_MODEL_FILENAME)
        return ModelUiState.Ready(
            modelDir = bnModelDir,
            checkpointFile = finalCheckpoint,
            sizeBytes = finalCheckpoint.length(),
            installedAtEpochMs = installedAt,
            sha256Hex = sha256Hex,
            sourceUrl = sourceUrl,
            remoteEtag = remoteEtag
        )
    }

    private fun readInstalledReadyState(): ModelUiState.Ready? {
        if (!bnModelDir.exists() || !bnModelDir.isDirectory) return null
        val checkpoint = File(bnModelDir, TinyAsrEngine.PRIMARY_MODEL_FILENAME)
        if (!checkpoint.isFile || checkpoint.length() <= 0L) return null

        val props = Properties()
        if (manifestFile.isFile) {
            runCatching {
                FileInputStream(manifestFile).use { props.load(it) }
            }
        }

        val installedAt = props.getProperty("installed_at")?.toLongOrNull() ?: checkpoint.lastModified()
        val sha256 = props.getProperty("sha256").orEmpty()
        val sourceUrl = props.getProperty("source_url") ?: AppSettings.DEFAULT_MODEL_URL
        val remoteEtag = props.getProperty("remote_etag").orEmpty()

        return ModelUiState.Ready(
            modelDir = bnModelDir,
            checkpointFile = checkpoint,
            sizeBytes = checkpoint.length(),
            installedAtEpochMs = installedAt,
            sha256Hex = sha256,
            sourceUrl = sourceUrl,
            remoteEtag = remoteEtag
        )
    }

    private fun cleanupTmpDirectory() {
        runCatching { deleteRecursively(tmpDir) }
    }

    private fun deleteRecursively(target: File) {
        if (!target.exists()) return
        if (target.isDirectory) {
            target.listFiles()?.forEach { deleteRecursively(it) }
        }
        target.delete()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                context.getString(R.string.notif_channel_downloads_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_downloads_desc)
                setShowBadge(false)
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun canPostNotifications(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun postProgressNotification(progress: Float, downloaded: Long, total: Long, speed: Long) {
        if (!canPostNotifications()) return
        val content = if (total > 0L) {
            "${formatBytes(downloaded)} / ${formatBytes(total)} · ${formatSpeed(speed)}"
        } else {
            "${formatBytes(downloaded)} · ${formatSpeed(speed)}"
        }
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.notif_download_title))
            .setContentText(content)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, (progress * 100).toInt().coerceIn(0, 100), total <= 0L)
            .build()
        notificationManager?.notify(NOTIF_ID, notif)
    }

    private fun postIndeterminateNotification(text: String) {
        if (!canPostNotifications()) return
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.notif_download_title))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
        notificationManager?.notify(NOTIF_ID, notif)
    }

    private fun postTerminalNotification(title: String, detail: String) {
        if (!canPostNotifications()) return
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(detail)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
        notificationManager?.notify(NOTIF_ID, notif)
    }

    private fun cancelNotification() {
        notificationManager?.cancel(NOTIF_ID)
    }

    override fun close() {
        downloadJob?.cancel()
        scope.cancel()
    }

    private class ChecksumOrExtractException(message: String) : IOException(message)

    companion object {
        private const val TAG = "ModelDownloadManager"
        private const val NOTIF_CHANNEL_ID = "tinyasr_model_downloads"
        private const val NOTIF_ID = 4102
        const val MIN_REQUIRED_FREE_BYTES = 150L * 1024L * 1024L // 150 MB
        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val PROGRESS_EMIT_INTERVAL_MS = 180L
        private const val NOTIF_UPDATE_INTERVAL_MS = 500L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }
}
