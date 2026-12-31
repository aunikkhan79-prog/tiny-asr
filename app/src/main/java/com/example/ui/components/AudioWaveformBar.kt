package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Real-time Canvas audio meter reflecting exact 16 kHz microphone dBFS bars.
 * Keeps dead-silent frames flat & dim so muted/disconnected mics are immediately obvious,
 * while real speech bursts light up brightly.
 */
@Composable
fun AudioWaveformBar(
    bars: FloatArray,
    isRecording: Boolean,
    isSpeechActive: Boolean,
    modifier: Modifier = Modifier,
    contentDescriptionText: String
) {
    val activeSpeechColor = MaterialTheme.colorScheme.primary
    val lowSignalColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)
    val deadSignalColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .semantics { contentDescription = contentDescriptionText }
    ) {
        val count = bars.size.coerceAtLeast(1)
        val totalWidth = size.width
        val totalHeight = size.height
        val gap = 4.dp.toPx()
        val barWidth = ((totalWidth - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
        val corner = CornerRadius(barWidth / 2f, barWidth / 2f)

        for (i in 0 until count) {
            val raw = bars[i].coerceIn(0f, 1f)
            val displayAmp = if (isRecording) raw else 0f
            val barHeight = (displayAmp * totalHeight).coerceAtLeast(3.dp.toPx())
            val left = i * (barWidth + gap)
            val top = (totalHeight - barHeight) / 2f

            val color = when {
                !isRecording -> deadSignalColor
                raw < 0.05f -> deadSignalColor
                isSpeechActive || raw > 0.35f -> activeSpeechColor
                else -> lowSignalColor
            }

            drawRoundRect(
                color = color,
                topLeft = Offset(left, top),
                size = Size(barWidth, barHeight),
                cornerRadius = corner
            )
        }
    }
}
