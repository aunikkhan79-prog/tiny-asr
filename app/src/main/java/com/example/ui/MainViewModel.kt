package com.example.ui

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AudioRecorderManager
import com.example.audio.WavAudioDecoder
import com.example.model.AppPreferencesRepository
import com.example.model.AppSettings
import com.example.model.ModelDownloadManager
import com.example.model.ModelUiState
import com.example.nativebridge.TinyAsrEngine
import com.example.transcript.TranscriptExporter
import com.example.transcript.TranscriptSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class TranscriberUiState(
    val settings: AppSettings = AppSettings(),
    val modelState: ModelUiState = ModelUiState.NotInstalled(),
    val freeSpaceBytes: Long = 0L,
    val isNativeLibLoaded: Boolean = false,
    val showNativeMissingBanner: Boolean = false,
    val isInitializingEngine: Boolean = false,
    val isModelLoaded: Boolean = false,
    val isListening: Boolean = false,
    val isTranscribing: Boolean = false,
    val isSpeechActive: Boolean = false,
    val micDbFs: Float = -96f,
    val noMicSignalDetected: Boolean = false,
    val waveformBars: FloatArray = FloatArray(AudioRecorderManager.WAVEFORM_BAR_COUNT),
    val lastLatencyMs: Long? = null,
    val streamedChunks: Long = 0L,
    val segments: List<TranscriptSegment> = emptyList(),
    val showSettingsSheet: Boolean = false,
    val showDeleteConfirmDialog: Boolean = false,
    val showMeteredWarningDialog: Boolean = false,
    val isCheckingUpdate: Boolean = false,
    val statusErrorMessage: String? = null
) {
    val canStartTranscription: Boolean
        get() = modelState is ModelUiState.Ready || modelState is ModelUiState.UpdateAvailable

    val hasTranscript: Boolean
        get() = segments.any { it.text.isNotBlank() }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TranscriberUiState) return false
        return settings == other.settings &&
            modelState == other.modelState &&
            freeSpaceBytes == other.freeSpaceBytes &&
            isNativeLibLoaded == other.isNativeLibLoaded &&
            showNativeMissingBanner == other.showNativeMissingBanner &&
            isInitializingEngine == other.isInitializingEngine &&
            isModelLoaded == other.isModelLoaded &&
            isListening == other.isListening &&
            isTranscribing == other.isTranscribing &&
            isSpeechActive == other.isSpeechActive &&
            micDbFs == other.micDbFs &&
            noMicSignalDetected == other.noMicSignalDetected &&
            waveformBars.contentEquals(other.waveformBars) &&
            lastLatencyMs == other.lastLatencyMs &&
            streamedChunks == other.streamedChunks &&
            segments == other.segments &&
            showSettingsSheet == other.showSettingsSheet &&
            showDeleteConfirmDialog == other.showDeleteConfirmDialog &&
            showMeteredWarningDialog == other.showMeteredWarningDialog &&
            isCheckingUpdate == other.isCheckingUpdate &&
            statusErrorMessage == other.statusErrorMessage
    }

    override fun hashCode(): Int {
        var result = settings.hashCode()
        result = 31 * result + modelState.hashCode()
        result = 31 * result + freeSpaceBytes.hashCode()
        result = 31 * result + isNativeLibLoaded.hashCode()
        result = 31 * result + showNativeMissingBanner.hashCode()
        result = 31 * result + isInitializingEngine.hashCode()
        result = 31 * result + isModelLoaded.hashCode()
        result = 31 * result + isListening.hashCode()
        result = 31 * result + isTranscribing.hashCode()
        result = 31 * result + isSpeechActive.hashCode()
        result = 31 * result + micDbFs.hashCode()
        result = 31 * result + noMicSignalDetected.hashCode()
        result = 31 * result + waveformBars.contentHashCode()
        result = 31 * result + (lastLatencyMs?.hashCode() ?: 0)
        result = 31 * result + streamedChunks.hashCode()
        result = 31 * result + segments.hashCode()
        result = 31 * result + showSettingsSheet.hashCode()
        result = 31 * result + showDeleteConfirmDialog.hashCode()
        result = 31 * result + showMeteredWarningDialog.hashCode()
        result = 31 * result + isCheckingUpdate.hashCode()
        result = 31 * result + (statusErrorMessage?.hashCode() ?: 0)
        return result
    }
}

sealed interface UiEvent {
    data class ShowMessage(val text: String) : UiEvent
    data object RequestNotificationPermissionThenDownload : UiEvent
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val prefsRepo = AppPreferencesRepository(application)
    private val modelManager = ModelDownloadManager(application)
    private val asrEngine = TinyAsrEngine()
    private val audioRecorder = AudioRecorderManager()

    private val _uiState = MutableStateFlow(
        TranscriberUiState(
            freeSpaceBytes = modelManager.getAvailableDiskBytes(),
            isNativeLibLoaded = asrEngine.isNativeLibraryLoaded
        )
    )
    val uiState: StateFlow<TranscriberUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val segmentIdGenerator = AtomicLong(1L)
    private var activePartialId: Long? = null
    private var sessionStartEpochMs: Long = 0L

    // Bounded channel preserves contiguous 320 ms streaming frames (~5 s headroom).
    private val chunkChannel = Channel<AudioRecorderManager.AudioChunk>(
        capacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var inferenceWorkerJob: Job? = null
    private var fileTranscribeJob: Job? = null
    private var pendingDownloadIsResume: Boolean = false

    init {
        observePreferences()
        observeModelState()
        observeAudioTelemetry()
    }

    private fun observePreferences() {
        viewModelScope.launch {
            prefsRepo.settingsFlow.collect { settings ->
                audioRecorder.setVadThreshold(settings.vadThreshold)
                _uiState.update { it.copy(settings = settings) }
            }
        }
    }

    private fun observeModelState() {
        viewModelScope.launch {
            modelManager.state.collect { state ->
                val freeSpace = modelManager.getAvailableDiskBytes()
                _uiState.update { current ->
                    val shouldDropLoaded = state !is ModelUiState.Ready && state !is ModelUiState.UpdateAvailable
                    if (shouldDropLoaded && current.isListening) {
                        stopTranscriptionInternal()
                    }
                    if (shouldDropLoaded && asrEngine.isLoaded) {
                        asrEngine.release()
                    }
                    current.copy(
                        modelState = state,
                        freeSpaceBytes = freeSpace,
                        isModelLoaded = if (shouldDropLoaded) false else current.isModelLoaded,
                        showNativeMissingBanner = if (shouldDropLoaded) false else current.showNativeMissingBanner
                    )
                }
            }
        }
    }

    private fun observeAudioTelemetry() {
        viewModelScope.launch {
            audioRecorder.telemetry.collect { telemetry ->
                _uiState.update { current ->
                    current.copy(
                        isListening = telemetry.isRecording,
                        isSpeechActive = telemetry.isSpeechActive,
                        micDbFs = telemetry.dbFs,
                        noMicSignalDetected = telemetry.noSignalDetected,
                        waveformBars = telemetry.waveformBars,
                        streamedChunks = telemetry.streamedChunks
                    )
                }
            }
        }
    }

    fun requestStartDownload(bypassMeteredCheck: Boolean = false) {
        val currentSettings = _uiState.value.settings
        if (!bypassMeteredCheck && currentSettings.warnOnMeteredData && modelManager.isMeteredNetwork()) {
            pendingDownloadIsResume = false
            _uiState.update { it.copy(showMeteredWarningDialog = true) }
            return
        }
        _uiState.update { it.copy(showMeteredWarningDialog = false) }
        pendingDownloadIsResume = false
        if (currentSettings.showDownloadNotification) {
            _events.tryEmit(UiEvent.RequestNotificationPermissionThenDownload)
        } else {
            executeModelDownload(resumeFromPause = false)
        }
    }

    fun confirmMeteredDownload() {
        _uiState.update { it.copy(showMeteredWarningDialog = false) }
        val resume = pendingDownloadIsResume
        if (_uiState.value.settings.showDownloadNotification) {
            _events.tryEmit(UiEvent.RequestNotificationPermissionThenDownload)
        } else {
            executeModelDownload(resumeFromPause = resume)
        }
    }

    fun dismissMeteredWarning() {
        _uiState.update { it.copy(showMeteredWarningDialog = false) }
    }

    fun onNotificationPermissionResolved() {
        executeModelDownload(resumeFromPause = pendingDownloadIsResume)
    }

    private fun executeModelDownload(resumeFromPause: Boolean) {
        val settings = _uiState.value.settings
        modelManager.startOrResumeDownload(
            url = settings.modelUrl,
            expectedSha256 = settings.expectedSha256,
            showNotification = settings.showDownloadNotification,
            resumeFromPause = resumeFromPause
        )
    }

    fun pauseDownload() = modelManager.pauseDownload()

    fun resumeDownload() {
        val currentSettings = _uiState.value.settings
        pendingDownloadIsResume = true
        if (currentSettings.showDownloadNotification) {
            _events.tryEmit(UiEvent.RequestNotificationPermissionThenDownload)
        } else {
            executeModelDownload(resumeFromPause = true)
        }
    }

    fun cancelDownload() {
        pendingDownloadIsResume = false
        modelManager.cancelDownload()
    }

    fun retryDownload() = requestStartDownload(bypassMeteredCheck = true)

    fun openDeleteConfirmation() {
        _uiState.update { it.copy(showDeleteConfirmDialog = true) }
    }

    fun dismissDeleteConfirmation() {
        _uiState.update { it.copy(showDeleteConfirmDialog = false) }
    }

    fun confirmDeleteModel() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    showDeleteConfirmDialog = false,
                    showSettingsSheet = false
                )
            }
            stopTranscriptionInternal()
            withContext(Dispatchers.IO) {
                asrEngine.release()
                modelManager.deleteModel()
            }
            _uiState.update {
                it.copy(
                    isModelLoaded = false,
                    showNativeMissingBanner = false,
                    freeSpaceBytes = modelManager.getAvailableDiskBytes()
                )
            }
            _events.tryEmit(UiEvent.ShowMessage("Bangla model deleted"))
        }
    }

    fun openSettings() {
        _uiState.update {
            it.copy(
                showSettingsSheet = true,
                freeSpaceBytes = modelManager.getAvailableDiskBytes()
            )
        }
    }

    fun dismissSettings() {
        _uiState.update { it.copy(showSettingsSheet = false) }
    }

    fun saveSettings(newSettings: AppSettings) {
        viewModelScope.launch {
            prefsRepo.saveSettings(newSettings)
            audioRecorder.setVadThreshold(newSettings.vadThreshold)
            _uiState.update { it.copy(settings = newSettings, showSettingsSheet = false) }
            _events.tryEmit(UiEvent.ShowMessage("Settings saved"))
        }
    }

    fun checkForModelUpdate() {
        if (_uiState.value.isCheckingUpdate) return
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingUpdate = true) }
            val result = modelManager.checkForUpdate(_uiState.value.settings.modelUrl)
            _uiState.update { it.copy(isCheckingUpdate = false) }
            val msg = when (result) {
                true -> "A newer TinyASR model version is available"
                false -> "Model is up to date"
                null -> "Could not reach model server to check updates"
            }
            _events.tryEmit(UiEvent.ShowMessage(msg))
        }
    }

    private fun getReadyModelOrNull(): ModelUiState.Ready? = when (val state = _uiState.value.modelState) {
        is ModelUiState.Ready -> state
        is ModelUiState.UpdateAvailable -> state.current
        else -> null
    }

    private suspend fun ensureEngineReady(readyModel: ModelUiState.Ready): TinyAsrEngine.EngineInitResult {
        return withContext(Dispatchers.IO) {
            if (asrEngine.isLoaded && asrEngine.loadedModelPath == readyModel.checkpointFile.absolutePath) {
                TinyAsrEngine.EngineInitResult.Ready(
                    modelPath = readyModel.checkpointFile.absolutePath,
                    version = "tinyasr-jni",
                    loadTimeMs = 0L
                )
            } else {
                asrEngine.initEngine(
                    context = getApplication(),
                    modelDir = readyModel.modelDir,
                    sampleRateHz = AudioRecorderManager.SAMPLE_RATE_HZ
                )
            }
        }
    }

    fun startLiveTranscription() {
        val readyModel = getReadyModelOrNull() ?: run {
            _events.tryEmit(UiEvent.ShowMessage("Download and verify the Bangla model first."))
            return
        }
        if (_uiState.value.isListening || _uiState.value.isInitializingEngine) return

        fileTranscribeJob?.cancel()

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    statusErrorMessage = null,
                    isInitializingEngine = true,
                    noMicSignalDetected = false
                )
            }

            val initResult = ensureEngineReady(readyModel)
            _uiState.update { it.copy(isInitializingEngine = false) }

            when (initResult) {
                is TinyAsrEngine.EngineInitResult.Ready -> {
                    _uiState.update {
                        it.copy(
                            isModelLoaded = true,
                            showNativeMissingBanner = false,
                            isNativeLibLoaded = true
                        )
                    }
                    startAudioAndWorker(decodeViaJni = true)
                }
                is TinyAsrEngine.EngineInitResult.NativeLibraryMissing -> {
                    Log.w(TAG, initResult.detail)
                    _uiState.update {
                        it.copy(
                            isModelLoaded = false,
                            isNativeLibLoaded = false,
                            showNativeMissingBanner = true
                        )
                    }
                    startAudioAndWorker(decodeViaJni = false)
                }
                is TinyAsrEngine.EngineInitResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isModelLoaded = false,
                            statusErrorMessage = initResult.message
                        )
                    }
                    _events.tryEmit(UiEvent.ShowMessage(initResult.message))
                }
            }
        }
    }

    /**
     * Offline `.wav` file transcription using the exact same native TinyASR engine — ideal for
     * verifying Bangla speech recognition inside emulators without microphone passthrough.
     */
    fun transcribeWavFile(uri: Uri) {
        val readyModel = getReadyModelOrNull() ?: run {
            _events.tryEmit(UiEvent.ShowMessage("Download and verify the Bangla model first."))
            return
        }

        stopTranscriptionInternal()
        fileTranscribeJob?.cancel()

        fileTranscribeJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    statusErrorMessage = null,
                    isInitializingEngine = true,
                    isTranscribing = true
                )
            }

            val decoded = withContext(Dispatchers.IO) {
                WavAudioDecoder.decodeUriTo16kMono(getApplication(), uri)
            }
            if (decoded is WavAudioDecoder.DecodeResult.Error) {
                _uiState.update {
                    it.copy(
                        isInitializingEngine = false,
                        isTranscribing = false,
                        statusErrorMessage = decoded.message
                    )
                }
                _events.tryEmit(UiEvent.ShowMessage(decoded.message))
                return@launch
            }

            val initResult = ensureEngineReady(readyModel)
            _uiState.update { it.copy(isInitializingEngine = false) }

            if (initResult !is TinyAsrEngine.EngineInitResult.Ready) {
                val msg = when (initResult) {
                    is TinyAsrEngine.EngineInitResult.NativeLibraryMissing -> initResult.detail
                    is TinyAsrEngine.EngineInitResult.Error -> initResult.message
                    else -> "Engine failed to initialize"
                }
                _uiState.update { it.copy(isTranscribing = false, statusErrorMessage = msg) }
                _events.tryEmit(UiEvent.ShowMessage(msg))
                return@launch
            }

            _uiState.update { it.copy(isModelLoaded = true, showNativeMissingBanner = false) }

            val pcm = (decoded as WavAudioDecoder.DecodeResult.Success).pcm16k
            activePartialId = null
            var pos = 0
            val chunkSize = AudioRecorderManager.STREAM_CHUNK_SAMPLES

            withContext(Dispatchers.Default) {
                while (pos < pcm.size) {
                    val end = minOf(pos + chunkSize, pcm.size)
                    val isLast = end >= pcm.size
                    val slice = pcm.copyOfRange(pos, end)
                    val res = asrEngine.transcribeChunk(slice, slice.size, isFinalSegment = isLast)
                    handleTranscribeResult(res, isFinalChunk = isLast)
                    pos = end
                }
            }

            _uiState.update { it.copy(isTranscribing = false) }
            _events.tryEmit(UiEvent.ShowMessage("Finished transcribing .wav audio"))
        }
    }

    private fun startAudioAndWorker(decodeViaJni: Boolean) {
        sessionStartEpochMs = System.currentTimeMillis()
        activePartialId = null

        inferenceWorkerJob?.cancel()
        if (decodeViaJni) {
            inferenceWorkerJob = viewModelScope.launch(Dispatchers.Default) {
                runInferenceLoop()
            }
        }

        val error = audioRecorder.start(sessionStartEpochMs = sessionStartEpochMs) { chunk ->
            if (decodeViaJni) {
                chunkChannel.trySend(chunk)
            }
        }

        if (error != null) {
            inferenceWorkerJob?.cancel()
            inferenceWorkerJob = null
            _uiState.update { it.copy(statusErrorMessage = error) }
            _events.tryEmit(UiEvent.ShowMessage(error))
        }
    }

    private suspend fun runInferenceLoop() {
        try {
            for (chunk in chunkChannel) {
                _uiState.update { it.copy(isTranscribing = true) }
                val result = asrEngine.transcribeChunk(
                    pcmSamples = chunk.samples,
                    sampleCount = chunk.sampleCount,
                    isFinalSegment = chunk.isFinalSegment
                )
                _uiState.update { it.copy(isTranscribing = false) }
                handleTranscribeResult(result, isFinalChunk = chunk.isFinalSegment)
            }
        } catch (_: CancellationException) {
            // Stopped cleanly.
        } finally {
            _uiState.update { it.copy(isTranscribing = false) }
        }
    }

    private fun handleTranscribeResult(
        result: TinyAsrEngine.TranscribeResult,
        isFinalChunk: Boolean
    ) {
        when (result) {
            is TinyAsrEngine.TranscribeResult.Events -> {
                for (event in result.events) {
                    when (event) {
                        is TinyAsrEngine.EngineEvent.Commit -> upsertTranscriptSegment(
                            text = event.text,
                            startTimeMs = event.startTimeMs,
                            endTimeMs = maxOf(event.endTimeMs, event.startTimeMs + 400L),
                            isFinal = true,
                            latencyMs = result.latencyMs
                        )
                        is TinyAsrEngine.EngineEvent.Partial -> upsertTranscriptSegment(
                            text = event.text,
                            startTimeMs = event.startTimeMs,
                            endTimeMs = maxOf(event.endTimeMs, event.startTimeMs + 300L),
                            isFinal = false,
                            latencyMs = result.latencyMs
                        )
                        is TinyAsrEngine.EngineEvent.EndOfTurn -> {
                            if (event.probability > 0.5f) {
                                promoteActivePartialToFinal()
                            }
                        }
                    }
                }
                if (isFinalChunk) {
                    promoteActivePartialToFinal()
                }
            }
            is TinyAsrEngine.TranscribeResult.Empty -> {
                if (isFinalChunk) {
                    promoteActivePartialToFinal()
                }
            }
            is TinyAsrEngine.TranscribeResult.Error -> {
                Log.w(TAG, "Decode chunk error: ${result.message}")
                _uiState.update { it.copy(statusErrorMessage = result.message) }
            }
        }
    }

    private fun upsertTranscriptSegment(
        text: String,
        startTimeMs: Long,
        endTimeMs: Long,
        isFinal: Boolean,
        latencyMs: Long
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        _uiState.update { state ->
            val updatedList = state.segments.toMutableList()
            val currentPartialId = activePartialId
            val existingIndex = if (currentPartialId != null) {
                updatedList.indexOfFirst { it.id == currentPartialId }
            } else {
                -1
            }

            val segment = TranscriptSegment(
                id = if (existingIndex >= 0) currentPartialId!! else segmentIdGenerator.getAndIncrement(),
                text = trimmed,
                startTimeMs = startTimeMs,
                endTimeMs = endTimeMs,
                isFinal = isFinal,
                latencyMs = latencyMs
            )

            if (existingIndex >= 0) {
                updatedList[existingIndex] = segment
            } else {
                updatedList.add(segment)
            }

            activePartialId = if (isFinal) null else segment.id

            state.copy(
                segments = updatedList,
                lastLatencyMs = latencyMs
            )
        }
    }

    private fun promoteActivePartialToFinal() {
        val partialId = activePartialId ?: return
        activePartialId = null
        _uiState.update { state ->
            val list = state.segments.map { seg ->
                if (seg.id == partialId) seg.copy(isFinal = true) else seg
            }
            state.copy(segments = list)
        }
    }

    fun stopLiveTranscription() {
        stopTranscriptionInternal()
    }

    private fun stopTranscriptionInternal() {
        audioRecorder.stop(emitFinalFlush = true)
        _uiState.update {
            it.copy(
                isListening = false,
                isSpeechActive = false,
                noMicSignalDetected = false
            )
        }
    }

    fun clearTranscript() {
        activePartialId = null
        _uiState.update {
            it.copy(
                segments = emptyList(),
                lastLatencyMs = null,
                statusErrorMessage = null
            )
        }
        _events.tryEmit(UiEvent.ShowMessage("Transcript cleared"))
    }

    fun getPlainTextExport(): String = TranscriptExporter.toPlainText(_uiState.value.segments)

    fun getSrtExport(): String = TranscriptExporter.toSrt(_uiState.value.segments)

    fun emitMessage(text: String) {
        _events.tryEmit(UiEvent.ShowMessage(text))
    }

    fun onStopLifecycle() {
        if (_uiState.value.isListening) {
            stopTranscriptionInternal()
        }
    }

    override fun onCleared() {
        super.onCleared()
        audioRecorder.stop(emitFinalFlush = false)
        inferenceWorkerJob?.cancel()
        fileTranscribeJob?.cancel()
        chunkChannel.close()
        audioRecorder.close()
        asrEngine.release()
        modelManager.close()
    }

    companion object {
        private const val TAG = "MainViewModel"
    }
}
