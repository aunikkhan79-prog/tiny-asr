package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.AppSettings
import com.example.model.ModelUiState
import com.example.model.formatBytes
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: AppSettings,
    modelState: ModelUiState,
    freeSpaceBytes: Long,
    isNativeLibLoaded: Boolean,
    isCheckingUpdate: Boolean,
    onDismiss: () -> Unit,
    onSaveSettings: (AppSettings) -> Unit,
    onCheckForUpdate: () -> Unit,
    onRequestDeleteModel: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var modelUrl by remember(settings.modelUrl) { mutableStateOf(settings.modelUrl) }
    var expectedSha by remember(settings.expectedSha256) { mutableStateOf(settings.expectedSha256) }
    var warnMetered by remember(settings.warnOnMeteredData) { mutableStateOf(settings.warnOnMeteredData) }
    var showNotif by remember(settings.showDownloadNotification) { mutableStateOf(settings.showDownloadNotification) }
    var vadThreshold by remember(settings.vadThreshold) { mutableFloatStateOf(settings.vadThreshold) }
    var autoScroll by remember(settings.autoScrollTranscript) { mutableStateOf(settings.autoScrollTranscript) }

    val canDeleteModel = modelState is ModelUiState.Ready || modelState is ModelUiState.UpdateAvailable

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            // Diagnostics summary strip
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = stringResource(R.string.settings_storage_label).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${formatBytes(freeSpaceBytes)} free",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = stringResource(R.string.settings_runtime_label).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (isNativeLibLoaded) "TinyASR JNI Ready" else "libtinyasr_jni missing",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isNativeLibLoaded) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            }
                        )
                    }
                }
            }

            // Section 1: Model source & integrity
            SectionHeader(stringResource(R.string.settings_section_model))

            OutlinedTextField(
                value = modelUrl,
                onValueChange = { modelUrl = it },
                label = { Text(stringResource(R.string.settings_url_label)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_url_input"),
                textStyle = MaterialTheme.typography.labelMedium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline
                )
            )

            OutlinedTextField(
                value = expectedSha,
                onValueChange = { expectedSha = it },
                label = { Text(stringResource(R.string.settings_sha256_label)) },
                placeholder = { Text(stringResource(R.string.settings_sha256_hint)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_sha_input"),
                textStyle = MaterialTheme.typography.labelMedium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline
                )
            )

            OutlinedButton(
                onClick = onCheckForUpdate,
                enabled = canDeleteModel && !isCheckingUpdate,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("settings_check_update_button"),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdateAlt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isCheckingUpdate) "Checking…" else stringResource(R.string.settings_check_update)
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            // Section 2: Download & Notifications
            SectionHeader(stringResource(R.string.settings_section_network))

            SettingsSwitchRow(
                title = stringResource(R.string.settings_metered_toggle),
                subtitle = stringResource(R.string.settings_metered_desc),
                checked = warnMetered,
                onCheckedChange = { warnMetered = it },
                testTag = "settings_metered_switch"
            )

            SettingsSwitchRow(
                title = stringResource(R.string.settings_notif_toggle),
                subtitle = stringResource(R.string.settings_notif_desc),
                checked = showNotif,
                onCheckedChange = { showNotif = it },
                testTag = "settings_notif_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            // Section 3: Audio Pipeline & VAD
            SectionHeader(stringResource(R.string.settings_section_audio))

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.settings_vad_label),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = String.format(Locale.US, "%.3f RMS", vadThreshold),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = vadThreshold,
                    onValueChange = { vadThreshold = it },
                    valueRange = AppSettings.MIN_VAD_THRESHOLD..AppSettings.MAX_VAD_THRESHOLD,
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    modifier = Modifier.testTag("settings_vad_slider")
                )
            }

            SettingsSwitchRow(
                title = stringResource(R.string.settings_autoscroll_toggle),
                subtitle = "Keep newest Bangla captions pinned in view",
                checked = autoScroll,
                onCheckedChange = { autoScroll = it },
                testTag = "settings_autoscroll_switch"
            )

            // Danger Zone: Delete Model
            if (canDeleteModel) {
                OutlinedButton(
                    onClick = onRequestDeleteModel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_delete_model_button"),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.model_delete_cta))
                }
            }

            Spacer(Modifier.height(4.dp))

            // Primary Save action
            Button(
                onClick = {
                    onSaveSettings(
                        AppSettings(
                            modelUrl = modelUrl.trim().ifBlank { AppSettings.DEFAULT_MODEL_URL },
                            expectedSha256 = expectedSha.trim().lowercase(),
                            warnOnMeteredData = warnMetered,
                            showDownloadNotification = showNotif,
                            vadThreshold = vadThreshold,
                            autoScrollTranscript = autoScroll
                        )
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("settings_save_button"),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(stringResource(R.string.action_save))
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
