package com.example.audio

/**
 * Thread-safe, fixed-capacity circular buffer for 16 kHz mono float32 PCM samples.
 *
 * Designed for low-to-mid-range Android devices (4 GB RAM):
 * - Single backing [FloatArray] allocated once at construction (e.g. 6 s * 16 kHz = ~384 KB).
 * - Zero heap allocations on [write], [drainInto], or [copyLatestInto].
 * - On overflow, oldest samples are overwritten deterministically and [droppedSampleCount]
 *   is incremented so the pipeline never stalls or triggers OOM.
 */
class FloatRingBuffer(val capacity: Int) {
    init {
        require(capacity > 0) { "Ring buffer capacity must be > 0" }
    }

    private val lock = Any()
    private val data = FloatArray(capacity)
    private var readIndex = 0
    private var writeIndex = 0
    private var count = 0

    @Volatile
    var droppedSampleCount: Long = 0L
        private set

    fun available(): Int = synchronized(lock) { count }

    fun write(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset): Int {
        if (length <= 0) return 0
        synchronized(lock) {
            var srcPos = offset
            var remaining = length

            // If caller writes more than capacity, keep only the most recent `capacity` samples.
            if (remaining >= capacity) {
                val skip = remaining - capacity
                srcPos += skip
                remaining = capacity
                droppedSampleCount += count + skip
                readIndex = 0
                writeIndex = 0
                count = 0
            }

            // Advance read cursor if incoming data overwrites unread tail.
            val overflow = (count + remaining) - capacity
            if (overflow > 0) {
                readIndex = (readIndex + overflow) % capacity
                count -= overflow
                droppedSampleCount += overflow
            }

            val firstChunk = minOf(remaining, capacity - writeIndex)
            System.arraycopy(samples, srcPos, data, writeIndex, firstChunk)
            val secondChunk = remaining - firstChunk
            if (secondChunk > 0) {
                System.arraycopy(samples, srcPos + firstChunk, data, 0, secondChunk)
            }

            writeIndex = (writeIndex + remaining) % capacity
            count += remaining
            return remaining
        }
    }

    /**
     * Copies up to [maxSamples] of the oldest buffered samples into [destination]
     * and removes them from the buffer.
     */
    fun drainInto(destination: FloatArray, maxSamples: Int = destination.size): Int {
        if (maxSamples <= 0) return 0
        synchronized(lock) {
            val toRead = minOf(count, maxSamples, destination.size)
            if (toRead == 0) return 0

            val firstChunk = minOf(toRead, capacity - readIndex)
            System.arraycopy(data, readIndex, destination, 0, firstChunk)
            val secondChunk = toRead - firstChunk
            if (secondChunk > 0) {
                System.arraycopy(data, 0, destination, firstChunk, secondChunk)
            }

            readIndex = (readIndex + toRead) % capacity
            count -= toRead
            return toRead
        }
    }

    /**
     * Copies up to [windowSize] most recent samples into [destination] WITHOUT removing them,
     * ideal for 2-3 second sliding-window partial transcription.
     */
    fun copyLatestInto(destination: FloatArray, windowSize: Int = destination.size): Int {
        if (windowSize <= 0) return 0
        synchronized(lock) {
            val toCopy = minOf(count, windowSize, destination.size)
            if (toCopy == 0) return 0

            val start = (writeIndex - toCopy + capacity) % capacity
            val firstChunk = minOf(toCopy, capacity - start)
            System.arraycopy(data, start, destination, 0, firstChunk)
            val secondChunk = toCopy - firstChunk
            if (secondChunk > 0) {
                System.arraycopy(data, 0, destination, firstChunk, secondChunk)
            }
            return toCopy
        }
    }

    fun clear() {
        synchronized(lock) {
            readIndex = 0
            writeIndex = 0
            count = 0
        }
    }
}
