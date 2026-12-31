package com.example.transcript

import androidx.compose.runtime.Immutable
import java.util.Locale

@Immutable
data class TranscriptSegment(
    val id: Long,
    val text: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val isFinal: Boolean,
    val latencyMs: Long
) {
    val formattedRange: String
        get() = "${formatShortTimestamp(startTimeMs)} – ${formatShortTimestamp(endTimeMs)}"
}

fun formatShortTimestamp(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

fun formatSrtTimestamp(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val hours = clamped / 3_600_000L
    val minutes = (clamped % 3_600_000L) / 60_000L
    val seconds = (clamped % 60_000L) / 1_000L
    val millis = clamped % 1_000L
    return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
}

object TranscriptExporter {

    fun toPlainText(segments: List<TranscriptSegment>): String {
        val visible = segments.filter { it.text.isNotBlank() }
        if (visible.isEmpty()) return ""
        return buildString {
            visible.forEachIndexed { index, segment ->
                val tag = if (segment.isFinal) "" else " [LIVE]"
                append("[${formatShortTimestamp(segment.startTimeMs)}]$tag ${segment.text.trim()}")
                if (index < visible.lastIndex) append('\n')
            }
        }
    }

    fun toSrt(segments: List<TranscriptSegment>): String {
        val visible = segments.filter { it.text.isNotBlank() }
        if (visible.isEmpty()) return ""
        return buildString {
            visible.forEachIndexed { index, segment ->
                val start = formatSrtTimestamp(segment.startTimeMs)
                val endMs = maxOf(segment.endTimeMs, segment.startTimeMs + 1_000L)
                val end = formatSrtTimestamp(endMs)
                append(index + 1)
                append('\n')
                append("$start --> $end")
                append('\n')
                append(segment.text.trim())
                if (index < visible.lastIndex) {
                    append("\n\n")
                } else {
                    append('\n')
                }
            }
        }
    }
}
