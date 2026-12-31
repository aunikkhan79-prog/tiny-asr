package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.OfflineBolt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.TextSnippet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.transcript.TranscriptSegment
import com.example.ui.MainViewModel
import com.example.ui.TranscriberUiState
import com.example.ui.UiEvent
import com.example.ui.components.AudioWaveformBar
import com.example.ui.components.ModelSetupCard
import com.example.ui.components.SettingsSheet
import com.example.ui.theme.BanglaScribeTheme
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BanglaScribeTheme {
                BanglaScribeScreen(viewModel = viewModel)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        viewModel.onStopLifecycle()
    }
}

@Composable
fun BanglaScribeScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()

    var showMicRationaleDialog by remember { mutableStateOf(false) }

    // Runtime permission: RECORD_AUDIO
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.startLiveTranscription()
        } else {
            viewModel.emitMessage(context.getString(R.string.perm_mic_denied))
        }
    }

    // Runtime permission: POST_NOTIFICATIONS (Android 13+ only when showing download progress)
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with download regardless of notification consent.
        viewModel.onNotificationPermissionResolved()
    }

    // Storage Access Framework launchers (zero storage permission required per Play policy)
    val exportTxtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val ok = writeTextToUri(context, uri, viewModel.getPlainTextExport())
        viewModel.emitMessage(
            context.getString(if (ok) R.string.msg_exported_txt else R.string.msg_export_failed)
        )
    }

    val exportSrtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val ok = writeTextToUri(context, uri, viewModel.getSrtExport())
        viewModel.emitMessage(
            context.getString(if (ok) R.string.msg_exported_srt else R.string.msg_export_failed)
        )
    }

    // Zero-permission SAF picker for offline .wav Bangla audio testing
    val importWavLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.transcribeWavFile(uri)
    }

    // One-shot ViewModel UI events
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is UiEvent.ShowMessage -> snackbarHostState.showSnackbar(event.text)
                UiEvent.RequestNotificationPermissionThenDownload -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        viewModel.onNotificationPermissionResolved()
                    }
                }
            }
        }
    }

    // Auto-scroll newest Bangla transcript caption into view
    LaunchedEffect(state.segments.size, state.segments.lastOrNull()?.text, state.settings.autoScrollTranscript) {
        if (state.settings.autoScrollTranscript && state.segments.isNotEmpty()) {
            listState.animateScrollToItem(state.segments.lastIndex)
        }
    }

    val requestStartWithPermission = {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.startLiveTranscription()
        } else {
            showMicRationaleDialog = true
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.background,
                            MaterialTheme.colorScheme.surfaceContainerLowest
                        )
                    )
                )
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
                    .align(Alignment.Center)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Top Header Bar
                TopStudioHeader(
                    onOpenSettings = { viewModel.openSettings() }
                )

                // Live Telemetry Status Chips: Model Loaded / Listening / Transcribing / Latency
                TelemetryStatusStrip(state = state)

                // In-App TinyASR Bangla Model Setup & Integrity Card
                ModelSetupCard(
                    modelState = state.modelState,
                    onStartDownload = { viewModel.requestStartDownload() },
                    onPauseDownload = { viewModel.pauseDownload() },
                    onResumeDownload = { viewModel.resumeDownload() },
                    onCancelDownload = { viewModel.cancelDownload() },
                    onRetryDownload = { viewModel.retryDownload() },
                    onDeleteModel = { viewModel.openDeleteConfirmation() }
                )

                // Honest diagnostic notice if native Rust .so hasn't been cross-compiled into jniLibs/
                AnimatedVisibility(visible = state.showNativeMissingBanner) {
                    NativeMissingNoticeCard()
                }

                // Clear diagnostic card when microphone sends pure silence/zeros (e.g. cloud browser emulator)
                AnimatedVisibility(visible = state.isListening && state.noMicSignalDetected) {
                    NoMicSignalCard(
                        onImportWav = { importWavLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*")) }
                    )
                }

                // Inline status error (e.g., AudioRecord init fault)
                AnimatedVisibility(visible = !state.statusErrorMessage.isNullOrBlank()) {
                    state.statusErrorMessage?.let { err ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }

                // Transcript Action Strip (.wav, Copy, Clear, .txt, .srt)
                TranscriptActionsBar(
                    hasTranscript = state.hasTranscript,
                    canImportWav = state.canStartTranscription && !state.isTranscribing,
                    onImportWav = { importWavLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*")) },
                    onCopy = {
                        val txt = viewModel.getPlainTextExport()
                        if (txt.isNotBlank()) {
                            copyToClipboard(context, txt)
                            viewModel.emitMessage(context.getString(R.string.msg_copied))
                        }
                    },
                    onClear = { viewModel.clearTranscript() },
                    onExportTxt = {
                        if (state.hasTranscript) {
                            exportTxtLauncher.launch("banglascribe_${fileTimestamp()}.txt")
                        } else {
                            viewModel.emitMessage(context.getString(R.string.msg_nothing_to_export))
                        }
                    },
                    onExportSrt = {
                        if (state.hasTranscript) {
                            exportSrtLauncher.launch("banglascribe_${fileTimestamp()}.srt")
                        } else {
                            viewModel.emitMessage(context.getString(R.string.msg_nothing_to_export))
                        }
                    }
                )

                // Main Scrolling Bangla Transcript Canvas
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("transcript_container"),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    if (state.segments.isEmpty()) {
                        EmptyTranscriptPlaceholder(
                            isModelReady = state.canStartTranscription,
                            isListening = state.isListening
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(
                                items = state.segments,
                                key = { it.id }
                            ) { segment ->
                                TranscriptSegmentRow(segment = segment)
                            }
                        }
                    }
                }

                // Bottom Pinned Control Dock: Waveform + Single Large Start/Stop Button
                BottomTranscribeDock(
                    state = state,
                    onStart = requestStartWithPermission,
                    onStop = { viewModel.stopLiveTranscription() }
                )
            }
        }
    }

    // Settings Bottom Sheet
    if (state.showSettingsSheet) {
        SettingsSheet(
            settings = state.settings,
            modelState = state.modelState,
            freeSpaceBytes = state.freeSpaceBytes,
            isNativeLibLoaded = state.isNativeLibLoaded,
            isCheckingUpdate = state.isCheckingUpdate,
            onDismiss = { viewModel.dismissSettings() },
            onSaveSettings = { viewModel.saveSettings(it) },
            onCheckForUpdate = { viewModel.checkForModelUpdate() },
            onRequestDeleteModel = { viewModel.openDeleteConfirmation() }
        )
    }

    // Delete Model Confirmation Dialog
    if (state.showDeleteConfirmDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissDeleteConfirmation() },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.model_delete_confirm_title)) },
            text = { Text(stringResource(R.string.model_delete_confirm_body)) },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmDeleteModel() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("confirm_delete_model_button")
                ) {
                    Text(stringResource(R.string.model_delete_cta))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissDeleteConfirmation() }) {
                    Text(stringResource(R.string.model_cancel_cta))
                }
            }
        )
    }

    // Metered Mobile Data Warning Dialog
    if (state.showMeteredWarningDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissMeteredWarning() },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.model_metered_warning_title)) },
            text = { Text(stringResource(R.string.model_metered_warning_body)) },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmMeteredDownload() },
                    modifier = Modifier.testTag("confirm_metered_download_button")
                ) {
                    Text(stringResource(R.string.action_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissMeteredWarning() }) {
                    Text(stringResource(R.string.model_cancel_cta))
                }
            }
        )
    }

    // Microphone Permission Rationale Dialog
    if (showMicRationaleDialog) {
        AlertDialog(
            onDismissRequest = { showMicRationaleDialog = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.perm_mic_rationale_title)) },
            text = { Text(stringResource(R.string.perm_mic_rationale_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        showMicRationaleDialog = false
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    modifier = Modifier.testTag("grant_mic_permission_button")
                ) {
                    Text(stringResource(R.string.action_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { showMicRationaleDialog = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
}

@Composable
private fun TopStudioHeader(onOpenSettings: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OfflineBolt,
                            contentDescription = stringResource(R.string.cd_offline_shield),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = "OFFLINE",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.tagline_offline),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        IconButton(
            onClick = onOpenSettings,
            modifier = Modifier.testTag("settings_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.Settings,
                contentDescription = stringResource(R.string.cd_settings),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun TelemetryStatusStrip(state: TranscriberUiState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        TelemetryBadge(
            label = when {
                state.isInitializingEngine -> stringResource(R.string.status_loading_model)
                state.isModelLoaded -> stringResource(R.string.status_model_loaded)
                !state.isNativeLibLoaded && state.canStartTranscription -> stringResource(R.string.status_native_missing)
                else -> stringResource(R.string.status_model_unloaded)
            },
            activeColor = when {
                state.isInitializingEngine -> MaterialTheme.colorScheme.secondary
                state.isModelLoaded -> MaterialTheme.colorScheme.primary
                !state.isNativeLibLoaded && state.canStartTranscription -> MaterialTheme.colorScheme.secondary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            isActive = state.isInitializingEngine || state.isModelLoaded || (!state.isNativeLibLoaded && state.canStartTranscription),
            modifier = Modifier.weight(1.1f)
        )

        TelemetryBadge(
            label = when {
                state.isTranscribing -> stringResource(R.string.status_transcribing)
                state.isListening && state.isSpeechActive -> stringResource(R.string.status_listening)
                state.isListening -> stringResource(R.string.status_silence_gated)
                else -> stringResource(R.string.status_idle)
            },
            activeColor = when {
                state.isTranscribing -> MaterialTheme.colorScheme.tertiary
                state.isListening && state.isSpeechActive -> MaterialTheme.colorScheme.primary
                state.isListening -> MaterialTheme.colorScheme.secondary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            isActive = state.isListening || state.isTranscribing,
            modifier = Modifier.weight(1f)
        )

        TelemetryBadge(
            label = state.lastLatencyMs?.let {
                stringResource(R.string.status_latency_format, it)
            } ?: stringResource(R.string.status_latency_placeholder),
            activeColor = MaterialTheme.colorScheme.primary,
            isActive = state.lastLatencyMs != null,
            modifier = Modifier.weight(0.75f)
        )
    }
}

@Composable
private fun TelemetryBadge(
    label: String,
    activeColor: Color,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val bg by animateColorAsState(
        targetValue = if (isActive) activeColor.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
        label = "badge_bg"
    )
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(
            width = 1.dp,
            color = if (isActive) activeColor.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outline
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (isActive) activeColor else MaterialTheme.colorScheme.outline)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (isActive) activeColor else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun NativeMissingNoticeCard() {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(18.dp).padding(top = 2.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.native_missing_banner_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                Text(
                    text = stringResource(R.string.native_missing_banner_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun NoMicSignalCard(onImportWav: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.MicOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.no_mic_signal_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            Text(
                text = stringResource(R.string.no_mic_signal_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(
                onClick = onImportWav,
                modifier = Modifier.testTag("banner_import_wav_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.AudioFile,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Test offline with .wav file")
            }
        }
    }
}

@Composable
private fun TranscriptActionsBar(
    hasTranscript: Boolean,
    canImportWav: Boolean,
    onImportWav: () -> Unit,
    onCopy: () -> Unit,
    onClear: () -> Unit,
    onExportTxt: () -> Unit,
    onExportSrt: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CompactActionChip(
            icon = Icons.Rounded.AudioFile,
            label = stringResource(R.string.action_import_wav),
            enabled = canImportWav,
            onClick = onImportWav,
            contentDesc = "Import WAV file for offline transcription",
            testTag = "import_wav_button",
            modifier = Modifier.weight(0.9f)
        )
        CompactActionChip(
            icon = Icons.Rounded.ContentCopy,
            label = stringResource(R.string.action_copy),
            enabled = hasTranscript,
            onClick = onCopy,
            contentDesc = stringResource(R.string.cd_copy),
            testTag = "copy_transcript_button",
            modifier = Modifier.weight(1f)
        )
        CompactActionChip(
            icon = Icons.Rounded.DeleteSweep,
            label = stringResource(R.string.action_clear),
            enabled = hasTranscript,
            onClick = onClear,
            contentDesc = stringResource(R.string.cd_clear),
            testTag = "clear_transcript_button",
            modifier = Modifier.weight(1f)
        )
        CompactActionChip(
            icon = Icons.Rounded.TextSnippet,
            label = ".txt",
            enabled = hasTranscript,
            onClick = onExportTxt,
            contentDesc = stringResource(R.string.cd_export_txt),
            testTag = "export_txt_button",
            modifier = Modifier.weight(0.85f)
        )
        CompactActionChip(
            icon = Icons.Rounded.Subtitles,
            label = ".srt",
            enabled = hasTranscript,
            onClick = onExportSrt,
            contentDesc = stringResource(R.string.cd_export_srt),
            testTag = "export_srt_button",
            modifier = Modifier.weight(0.85f)
        )
    }
}

@Composable
private fun CompactActionChip(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    contentDesc: String,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .height(48.dp)
            .testTag(testTag),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDesc,
                tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun EmptyTranscriptPlaceholder(
    isModelReady: Boolean,
    isListening: Boolean
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(
                    if (isListening) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.GraphicEq,
                contentDescription = null,
                tint = if (isListening) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(28.dp)
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.empty_transcript_title),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(
                if (isModelReady) R.string.empty_transcript_subtitle_ready
                else R.string.empty_transcript_subtitle_unready
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun TranscriptSegmentRow(segment: TranscriptSegment) {
    val accentColor = if (segment.isFinal) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.secondary
    }

    val pulseAlpha = if (!segment.isFinal) {
        val transition = rememberInfiniteTransition(label = "partial_pulse")
        val alpha by transition.animateFloat(
            initialValue = 0.55f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(700),
                repeatMode = RepeatMode.Reverse
            ),
            label = "partial_alpha"
        )
        alpha
    } else {
        1f
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (segment.isFinal) 1f else 0.88f)
    ) {
        // Left vertical accent rail distinguishes final vs live partial segments
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(48.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(accentColor.copy(alpha = if (segment.isFinal) 0.9f else pulseAlpha))
        )
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = segment.formattedRange,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            if (segment.isFinal) R.string.label_final else R.string.label_partial
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = accentColor
                    )
                }
                Text(
                    text = "${segment.latencyMs} ms",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = segment.text,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontStyle = if (segment.isFinal) FontStyle.Normal else FontStyle.Italic
                ),
                color = if (segment.isFinal) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun BottomTranscribeDock(
    state: TranscriberUiState,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AudioWaveformBar(
                    bars = state.waveformBars,
                    isRecording = state.isListening,
                    isSpeechActive = state.isSpeechActive,
                    contentDescriptionText = stringResource(R.string.cd_waveform),
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = when {
                        state.isListening && state.noMicSignalDetected -> "0 dB · No mic"
                        state.isListening -> String.format(Locale.US, "%.0f dBFS", state.micDbFs)
                        else -> "16 kHz PCM"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.isListening && state.noMicSignalDetected) {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }

        // One large Start / Stop Live Transcribe button (blocked until model is Ready)
        val isRecording = state.isListening
        val isLoading = state.isInitializingEngine
        Button(
            onClick = { if (isRecording) onStop() else onStart() },
            enabled = isRecording || (state.canStartTranscription && !isLoading),
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .testTag("start_stop_transcribe_button"),
            shape = RoundedCornerShape(18.dp),
            colors = if (isRecording) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                    contentColor = MaterialTheme.colorScheme.onTertiary
                )
            } else {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.5.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.status_loading_model),
                    style = MaterialTheme.typography.titleMedium
                )
            } else {
                Icon(
                    imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                    contentDescription = stringResource(R.string.cd_start_stop),
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(
                        if (isRecording) R.string.action_stop_transcribe
                        else R.string.action_start_transcribe
                    ),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        if (!state.canStartTranscription && !isRecording) {
            Text(
                text = stringResource(R.string.action_start_blocked_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("BanglaScribe Transcript", text))
}

private fun writeTextToUri(context: Context, uri: Uri, content: String): Boolean {
    return try {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: return false
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

private fun fileTimestamp(): String =
    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
