package com.example.model

import androidx.compose.runtime.Immutable
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Strongly-typed lifecycle states for the offline TinyASR Bangla (`bn`) model pack.
 */
sealed interface ModelUiState {

    /** Model checkpoint is not present in app-internal storage. */
    @Immutable
    data class NotInstalled(
        val freeSpaceBytes: Long = 0L,
        val isMeteredNetwork: Boolean = false
    ) : ModelUiState

    /** Active or paused download streaming into `filesDir/models/.tmp/tinyasr-bn.part`. */
    @Immutable
    data class Downloading(
        val progress: Float,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val isPaused: Boolean = false
    ) : ModelUiState {
        val percent: Int get() = (progress.coerceIn(0f, 1f) * 100f).toInt()
    }

    /** Computing SHA-256 checksum and unpacking/moving atomically into `filesDir/models/bn/`. */
    @Immutable
    data class Verifying(
        val stageLabel: String = "Checking SHA-256 & unpacking…"
    ) : ModelUiState

    /** Verified model checkpoint is installed and safe for `TinyAsrEngine.initEngine()`. */
    @Immutable
    data class Ready(
        val modelDir: File,
        val checkpointFile: File,
        val sizeBytes: Long,
        val installedAtEpochMs: Long,
        val sha256Hex: String,
        val sourceUrl: String,
        val remoteEtag: String = ""
    ) : ModelUiState {
        val shortChecksum: String
            get() = if (sha256Hex.length >= 12) sha256Hex.take(12) else sha256Hex

        val formattedDate: String
            get() = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
                .format(Date(installedAtEpochMs))

        val formattedSize: String
            get() = formatBytes(sizeBytes)
    }

    /** Installed model is usable offline, while a newer ETag/version was detected remotely. */
    @Immutable
    data class UpdateAvailable(
        val current: Ready,
        val remoteSizeBytes: Long,
        val remoteTag: String
    ) : ModelUiState

    /** Download or integrity verification failed; partial `.part` file was cleaned up. */
    @Immutable
    data class Error(
        val message: String,
        val failedStage: Stage,
        val retryable: Boolean = true
    ) : ModelUiState {
        enum class Stage {
            DISK_SPACE,
            NETWORK,
            CHECKSUM,
            EXTRACTION,
            UNKNOWN
        }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
        else -> "$bytes B"
    }
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "—"
    return "${formatBytes(bytesPerSec)}/s"
}
