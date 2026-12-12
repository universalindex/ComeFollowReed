package com.comefollowreed.core

/**
 * Common interface for TTS engines (ML Kit GenAI, Kitten, etc.).
 *
 * Implementations must be safe to call from background threads only.
 * All methods are blocking; callers should use Dispatchers.IO.
 */
interface TtsEngine {
    /** Sample rate of synthesized audio in Hz. */
    val sampleRate: Int

    /**
     * Stable identifier for this engine, used to namespace cached audio.
     *
     * Two engines producing audio for the same text are not interchangeable -
     * different sample rates, timbre, and phonemization - so clips must never be
     * shared between them. Returning a constant here means the cache key can't
     * distinguish them and one engine will play back another's clips.
     *
     * Must be stable across app launches: changing it invalidates every cached
     * clip for that engine.
     */
    val cacheTag: String

    /** Number of available voices/speakers. */
    val numSpeakers: Int

    /** Human-readable name for a voice index. */
    fun voiceName(sid: Int): String

    /** List of available voice names for UI display. */
    val voiceNames: List<String>

    /** Synthesize [text] to mono PCM floats in [-1, 1]. */
    fun synthesize(text: String, sid: Int = 0, speed: Float = 1.0f): FloatArray

    /** Fast synthesis (may use lower quality for speed). */
    fun synthesizeFast(text: String, sid: Int = 0, speed: Float = 1.0f): FloatArray

    /** Release native resources. */
    fun release()
}