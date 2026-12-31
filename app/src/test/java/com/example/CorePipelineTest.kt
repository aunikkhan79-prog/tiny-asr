package com.example

import com.example.audio.FloatRingBuffer
import com.example.model.formatBytes
import com.example.model.formatSpeed
import com.example.transcript.TranscriptExporter
import com.example.transcript.TranscriptSegment
import com.example.transcript.formatSrtTimestamp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CorePipelineTest {

    @Test
    fun ringBuffer_wrapsAndPreservesLatestWindow() {
        val ring = FloatRingBuffer(capacity = 5)
        ring.write(floatArrayOf(1f, 2f, 3f, 4f))
        ring.write(floatArrayOf(5f, 6f, 7f))

        assertEquals(5, ring.available())
        assertEquals(2L, ring.droppedSampleCount)

        val latest = FloatArray(3)
        val copied = ring.copyLatestInto(latest, windowSize = 3)
        assertEquals(3, copied)
        assertArrayEquals(floatArrayOf(5f, 6f, 7f), latest, 0.0001f)

        val drained = FloatArray(5)
        val read = ring.drainInto(drained)
        assertEquals(5, read)
        assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f, 7f), drained, 0.0001f)
        assertEquals(0, ring.available())
    }

    @Test
    fun transcriptExporter_formatsTxtAndSrtCorrectly() {
        val segments = listOf(
            TranscriptSegment(
                id = 1L,
                text = "নমস্কার, কেমন আছেন?",
                startTimeMs = 1_250L,
                endTimeMs = 3_900L,
                isFinal = true,
                latencyMs = 48L
            ),
            TranscriptSegment(
                id = 2L,
                text = "আজ আবহাওয়া ভালো",
                startTimeMs = 4_200L,
                endTimeMs = 4_500L,
                isFinal = false,
                latencyMs = 36L
            )
        )

        val txt = TranscriptExporter.toPlainText(segments)
        assertTrue(txt.contains("[00:01] নমস্কার, কেমন আছেন?"))
        assertTrue(txt.contains("[00:04] [LIVE] আজ আবহাওয়া ভালো"))

        val srt = TranscriptExporter.toSrt(segments)
        assertTrue(srt.contains("1\n00:00:01,250 --> 00:00:03,900\nনমস্কার, কেমন আছেন?"))
        // End time padded to at least +1000ms for valid subtitle cue duration
        assertTrue(srt.contains("2\n00:00:04,200 --> 00:00:05,200\nআজ আবহাওয়া ভালো"))
    }

    @Test
    fun formattingHelpers_produceExpectedUnits() {
        assertEquals("00:00:00,000", formatSrtTimestamp(0L))
        assertEquals("01:02:03,045", formatSrtTimestamp(3_723_045L))
        assertEquals("34.0 MB", formatBytes(34L * 1024L * 1024L))
        assertEquals("2.5 MB/s", formatSpeed((2.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun wavAudioDecoder_decodes16BitPcmMono() {
        val sampleCount = 1600
        val dataBytes = sampleCount * 2
        val buf = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // Mono
        buf.putInt(16_000)
        buf.putInt(32_000)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes)
        for (i in 0 until sampleCount) {
            buf.putShort(if (i % 2 == 0) 16384 else -16384)
        }

        val res = com.example.audio.WavAudioDecoder.decodeBytes(buf.array())
        assertTrue(res is com.example.audio.WavAudioDecoder.DecodeResult.Success)
        val ok = res as com.example.audio.WavAudioDecoder.DecodeResult.Success
        assertEquals(sampleCount, ok.pcm16k.size)
        assertEquals(0.5f, ok.pcm16k[0], 0.01f)
        assertEquals(-0.5f, ok.pcm16k[1], 0.01f)
    }
}
