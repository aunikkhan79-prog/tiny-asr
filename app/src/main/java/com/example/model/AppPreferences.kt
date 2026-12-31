package com.example.model

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.banglaScribeDataStore by preferencesDataStore(name = "bangla_scribe_prefs")

@Immutable
data class AppSettings(
    val modelUrl: String = DEFAULT_MODEL_URL,
    val expectedSha256: String = "",
    val warnOnMeteredData: Boolean = true,
    val showDownloadNotification: Boolean = true,
    val vadThreshold: Float = DEFAULT_VAD_THRESHOLD,
    val autoScrollTranscript: Boolean = true
) {
    companion object {
        /** Official Telegram TinyASR Bangla INT4 quantized runtime pack (~34 MB). */
        const val DEFAULT_MODEL_URL =
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn.tzf.gz"
        const val DEFAULT_VAD_THRESHOLD = 0.018f
        const val MIN_VAD_THRESHOLD = 0.004f
        const val MAX_VAD_THRESHOLD = 0.090f
    }
}

class AppPreferencesRepository(private val context: Context) {

    private object Keys {
        val MODEL_URL = stringPreferencesKey("model_url")
        val EXPECTED_SHA256 = stringPreferencesKey("expected_sha256")
        val WARN_METERED = booleanPreferencesKey("warn_on_metered_data")
        val SHOW_NOTIF = booleanPreferencesKey("show_download_notification")
        val VAD_THRESHOLD = floatPreferencesKey("vad_threshold")
        val AUTO_SCROLL = booleanPreferencesKey("auto_scroll_transcript")
    }

    val settingsFlow: Flow<AppSettings> = context.banglaScribeDataStore.data.map { prefs ->
        AppSettings(
            modelUrl = prefs[Keys.MODEL_URL]?.takeIf { it.isNotBlank() } ?: AppSettings.DEFAULT_MODEL_URL,
            expectedSha256 = prefs[Keys.EXPECTED_SHA256].orEmpty(),
            warnOnMeteredData = prefs[Keys.WARN_METERED] ?: true,
            showDownloadNotification = prefs[Keys.SHOW_NOTIF] ?: true,
            vadThreshold = (prefs[Keys.VAD_THRESHOLD] ?: AppSettings.DEFAULT_VAD_THRESHOLD)
                .coerceIn(AppSettings.MIN_VAD_THRESHOLD, AppSettings.MAX_VAD_THRESHOLD),
            autoScrollTranscript = prefs[Keys.AUTO_SCROLL] ?: true
        )
    }

    suspend fun saveSettings(settings: AppSettings) {
        context.banglaScribeDataStore.edit { prefs ->
            prefs[Keys.MODEL_URL] = settings.modelUrl.trim().ifBlank { AppSettings.DEFAULT_MODEL_URL }
            prefs[Keys.EXPECTED_SHA256] = settings.expectedSha256.trim().lowercase()
            prefs[Keys.WARN_METERED] = settings.warnOnMeteredData
            prefs[Keys.SHOW_NOTIF] = settings.showDownloadNotification
            prefs[Keys.VAD_THRESHOLD] = settings.vadThreshold.coerceIn(
                AppSettings.MIN_VAD_THRESHOLD,
                AppSettings.MAX_VAD_THRESHOLD
            )
            prefs[Keys.AUTO_SCROLL] = settings.autoScrollTranscript
        }
    }

    suspend fun setVadThreshold(value: Float) {
        context.banglaScribeDataStore.edit { prefs ->
            prefs[Keys.VAD_THRESHOLD] = value.coerceIn(
                AppSettings.MIN_VAD_THRESHOLD,
                AppSettings.MAX_VAD_THRESHOLD
            )
        }
    }

    suspend fun setWarnOnMeteredData(enabled: Boolean) {
        context.banglaScribeDataStore.edit { prefs ->
            prefs[Keys.WARN_METERED] = enabled
        }
    }

    suspend fun setShowDownloadNotification(enabled: Boolean) {
        context.banglaScribeDataStore.edit { prefs ->
            prefs[Keys.SHOW_NOTIF] = enabled
        }
    }

    suspend fun setAutoScroll(enabled: Boolean) {
        context.banglaScribeDataStore.edit { prefs ->
            prefs[Keys.AUTO_SCROLL] = enabled
        }
    }
}
