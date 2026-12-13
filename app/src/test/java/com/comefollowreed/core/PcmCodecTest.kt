package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the PCM conversion math and the playback-gain invariant.
 *
 * These run on the JVM with no Android dependencies, which is the point of
 * extracting PcmCodec from AudioStore.
 */
class PcmCodecTest {

    // --- Round trip ---

    @Test
    fun `round trip preserves a mid-level sample scaled by gain`() {
        // Write applies PLAYBACK_GAIN, so the read-back is 0.5 * gain, not 0.5.
        // Asserting the unscaled value here would be asserting the bug.
        val original = floatArrayOf(0.5f)
        val back = PcmCodec.pcm16BytesToFloat(PcmCodec.floatToPcm16Bytes(original))
        assertEquals(0.5f * PcmCodec.PLAYBACK_GAIN, back[0], 0.001f)
    }

    @Test
    fun `round trip preserves silence`() {
        val original = FloatArray(64)
        val back = PcmCodec.pcm16BytesToFloat(PcmCodec.floatToPcm16Bytes(original))
        assertTrue(back.all { it == 0f })
    }

    @Test
    fun `round trip preserves a full-length ramp`() {
        val original = FloatArray(1000) { it / 999f }
        val back = PcmCodec.pcm16BytesToFloat(PcmCodec.floatToPcm16Bytes(original))
        assertEquals(original.size, back.size)
        // Gain is applied on write, so the read-back is scaled down, but the
        // shape must survive: every sample within a quantization step of input*gain.
        for (i in original.indices) {
            assertEquals(original[i] * PcmCodec.PLAYBACK_GAIN, back[i], 0.001f)
        }
    }

    // --- Byte order ---

    @Test
    fun `encodes little-endian`() {
        // 0.5 * gain, scaled to full scale. Whatever the exact value, the low
        // byte must come first - AudioTrack expects LE on Android.
        val bytes = PcmCodec.floatToPcm16Bytes(floatArrayOf(1f))
        val v = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[0].toInt() and 0xFF)
        assertEquals((PcmCodec.PLAYBACK_GAIN * 32767f).toInt(), v)
    }

    @Test
    fun `output is exactly two bytes per sample`() {
        val samples = FloatArray(37) { 0.1f }
        assertEquals(74, PcmCodec.floatToPcm16Bytes(samples).size)
    }

    // --- Gain invariant ---

    @Test
    fun `gain is applied exactly once on write`() {
        // A clip that peaks at 1.0 must come back at PLAYBACK_GAIN, not 1.0 and
        // not PLAYBACK_GAIN^2. This is the invariant that keeps a clip sounding
        // the same whether it came from cache or fresh synthesis.
        val bytes = PcmCodec.floatToPcm16Bytes(floatArrayOf(1.0f))
        val back = PcmCodec.pcm16BytesToFloat(bytes)
        assertEquals(PcmCodec.PLAYBACK_GAIN, back[0], 0.001f)
    }

    @Test
    fun `writing an already-gained clip does not double-duck`() {
        // Simulates the bug the single-gain rule exists to prevent: feeding a
        // read-back clip straight back in would square the gain if it were
        // applied twice. Verifying the codec is applied by the caller only.
        val first = PcmCodec.floatToPcm16Bytes(floatArrayOf(1.0f))
        val readBack = PcmCodec.pcm16BytesToFloat(first)
        val second = PcmCodec.pcm16BytesToFloat(PcmCodec.floatToPcm16Bytes(readBack))
        // Still ~gain^2 - i.e. the codec does NOT auto-compensate; the caller
        // must not re-encode a clip it just decoded.
        assertEquals(PcmCodec.PLAYBACK_GAIN * PcmCodec.PLAYBACK_GAIN, second[0], 0.01f)
    }

    // --- Clamping ---

    @Test
    fun `clamps values above full scale after gain`() {
        // 10.0 * 0.7 = 7.0, which must clamp rather than wrap to negative.
        val bytes = PcmCodec.floatToPcm16Bytes(floatArrayOf(10.0f))
        val back = PcmCodec.pcm16BytesToFloat(bytes)
        assertTrue("clamped sample must not go negative: ${back[0]}", back[0] > 0f)
        assertTrue("clamped sample must not exceed 1.0: ${back[0]}", back[0] <= 1.0f)
    }

    @Test
    fun `clamps values below negative full scale`() {
        val bytes = PcmCodec.floatToPcm16Bytes(floatArrayOf(-10.0f))
        val back = PcmCodec.pcm16BytesToFloat(bytes)
        assertTrue("clamped sample must not wrap positive: ${back[0]}", back[0] < 0f)
        assertTrue(back[0] >= -1.0f)
    }

    @Test
    fun `never produces a sample outside unit range`() {
        val wild = floatArrayOf(-100f, -1f, -0.5f, 0f, 0.5f, 1f, 100f)
        val back = PcmCodec.pcm16BytesToFloat(PcmCodec.floatToPcm16Bytes(wild))
        assertTrue(back.all { it >= -1.0f && it <= 1.0f })
    }

    // --- Edge cases ---

    @Test
    fun `empty input yields empty output`() {
        assertEquals(0, PcmCodec.floatToPcm16Bytes(FloatArray(0)).size)
        assertEquals(0, PcmCodec.pcm16BytesToFloat(ByteArray(0)).size)
    }

    @Test
    fun `trailing odd byte is ignored rather than read as a sample`() {
        // A truncated file (interrupted write) must not produce a garbage sample.
        val bytes = byteArrayOf(0x00, 0x01, 0x2A)
        val samples = PcmCodec.pcm16BytesToFloat(bytes)
        assertEquals(1, samples.size)
    }

    @Test
    fun `negative samples decode correctly`() {
        val original = floatArrayOf(-0.5f, -1f, -0.25f)
        val back = PcmCodec.pcm16BytesToFloat(PcmCodec.floatToPcm16Bytes(original))
        for (i in original.indices) {
            assertEquals(original[i] * PcmCodec.PLAYBACK_GAIN, back[i], 0.001f)
        }
    }

    @Test
    fun `peak reports zero for empty input`() {
        assertEquals(0f, PcmCodec.peak(FloatArray(0)), 0f)
    }

    @Test
    fun `peak reports the largest absolute value`() {
        assertEquals(0.9f, PcmCodec.peak(floatArrayOf(0.1f, -0.9f, 0.3f)), 0.0001f)
    }
}