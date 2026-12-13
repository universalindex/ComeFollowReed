package com.comefollowreed.core

import kotlin.math.abs

/**
 * 16-bit little-endian PCM <-> float [-1, 1] conversion, and the single place
 * playback gain is applied.
 *
 * Extracted from AudioStore so the math is testable without Android: the gain
 * is baked into [floatToPcm16Bytes] and nowhere else, which is what makes a
 * clip sound identical whether it was just synthesized or read back from the
 * disk cache. That invariant is easy to break by accident and impossible to
 * verify by eye, so it is worth pinning down in a unit test.
 *
 * Byte order is little-endian throughout, matching AudioTrack's
 * ENCODING_PCM_16BIT on Android.
 */
object PcmCodec {

    /**
     * Linear gain applied on the way to disk, ~3 dB down.
     *
     * Kitten and ML Kit output can peak near +/-1.0 and 16-bit playback has no
     * headroom above 0 dBFS, so clips are ducked before they hit disk rather
     * than clamped at playback time.
     */
    const val PLAYBACK_GAIN = 0.7f

    /** Full-scale reference for 16-bit signed samples. */
    private const val FULL_SCALE = 32767f

    /**
     * Convert float [-1, 1] to 16-bit little-endian PCM, applying [PLAYBACK_GAIN].
     *
     * Values outside [-1, 1] are clamped after the gain is applied, so a hot
     * input cannot wrap around to the opposite polarity.
     */
    fun floatToPcm16Bytes(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i] * PLAYBACK_GAIN).coerceIn(-1f, 1f)
            val v = (s * FULL_SCALE).toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    /**
     * Convert 16-bit little-endian PCM bytes back to float [-1, 1].
     *
     * A trailing odd byte is ignored rather than read as a partial sample.
     */
    fun pcm16BytesToFloat(bytes: ByteArray): FloatArray {
        val count = bytes.size / 2
        val samples = FloatArray(count)
        for (i in 0 until count) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            // Sign-extend: (hi shl 8) leaves the sign bit in position 15, so a
            // negative sample needs the arithmetic shift back down.
            val v = (hi shl 8) or lo
            samples[i] = v / FULL_SCALE
        }
        return samples
    }

    /**
     * Peak absolute amplitude, for tests and diagnostics.
     * Returns 0 for empty input.
     */
    fun peak(samples: FloatArray): Float =
        if (samples.isEmpty()) 0f else samples.maxOf { abs(it) }
}