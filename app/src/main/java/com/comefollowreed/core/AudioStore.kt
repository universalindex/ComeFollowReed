package com.comefollowreed.core

import org.json.JSONObject
import java.io.File

/**
 * Persists generated audio clips to disk so a week's script can be pre-rendered
 * once and replayed offline, and so resume position survives process death.
 *
 * Layout: {root}/{weekId}/clip_{index}.pcm  (raw 16-bit mono PCM at TTS sample rate)
 *         {root}/{weekId}/meta.json          (clip count, sample rate, total duration)
 *
 * PCM is chosen over WAV because the player (AudioTrack) consumes raw samples
 * directly; adding a WAV header would only complicate the read path.
 *
 * Clips are written to a `.tmp` file and then atomically renamed into place.
 * PrepareService and PlaybackController can render the same clip concurrently
 * (preparing ahead while playing), and a partially-written .pcm would otherwise
 * be read back as a valid - but truncated - clip forever.
 */
class AudioStore(private val root: File, val sampleRate: Int, private val engineTag: String = "kitten") {

    companion object {
        /**
         * Playback gain, applied exactly once - at write time.
         *
         * Kokoro/Kitten output can peak near ±1.0 and 16-bit playback has no
         * headroom above 0 dBFS, so clips are ducked ~3 dB before they hit disk.
         * Applying the gain here rather than at playback is what keeps a clip
         * sounding the same whether it was just synthesized in memory or read
         * back from the cache on a later launch.
         */
        const val PLAYBACK_GAIN = 0.7f
    }

    data class WeekMeta(
        val weekId: String,
        val clipCount: Int,
        val sampleRate: Int,
        val totalDurationMs: Long,
    )

    /**
     * Cache directory for a week+voice. The sample rate is part of the key so
     * that changing it (or switching to an engine with a different rate) cannot
     * replay stale clips at the wrong speed - AudioTrack would happily play
     * 16 kHz samples as if they were 24 kHz, sounding chipmunked.
     */
    private fun weekDir(weekId: String, sid: Int = 0): File =
        File(root, "$weekId-${engineTag}-${sampleRate}hz-v$sid").apply { mkdirs() }

    private fun clipFile(weekId: String, index: Int, sid: Int = 0): File =
        File(weekDir(weekId, sid), "clip_${index.toString().padStart(4, '0')}.pcm")

    /**
     * Meta file name. The version suffix means a file written by the old
     * hand-rolled format is simply not found (and rewritten) rather than
     * mis-parsed.
     */
    private fun metaFile(weekId: String, sid: Int = 0): File =
        File(weekDir(weekId, sid), "meta-v2.json")

    /**
     * Write one clip's PCM samples (float [-1,1] -> 16-bit LE), atomically.
     *
     * Bytes land in a sibling `.tmp` file first, then a rename swaps them into
     * place. A rename within one directory is atomic on every filesystem we
     * care about, so a reader never observes a half-written clip, and a crash
     * mid-write leaves the previous good clip (or nothing) rather than garbage.
     */
    fun writeClip(weekId: String, index: Int, samples: FloatArray, sid: Int = 0) {
        val dest = clipFile(weekId, index, sid)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")

        tmp.writeBytes(floatToPcm16Bytes(samples))

        if (!tmp.renameTo(dest)) {
            // renameTo can fail (cross-device, some filesystems). Fall back to a
            // copy so we never silently drop a rendered clip.
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    /** Read one clip back as float samples. Null if not yet rendered. */
    fun readClip(weekId: String, index: Int, sid: Int = 0): FloatArray? {
        val file = clipFile(weekId, index, sid)
        if (!file.isFile) return null
        val bytes = file.readBytes()
        return pcm16BytesToFloat(bytes)
    }

    fun hasClip(weekId: String, index: Int, sid: Int = 0): Boolean = clipFile(weekId, index, sid).isFile

    /**
     * Save metadata after all clips for a week are rendered.
     *
     * Written atomically for the same reason as clips: a half-written meta.json
     * would otherwise make loadMeta return null forever for that week.
     */
    fun saveMeta(meta: WeekMeta, sid: Int = 0) {
        val json = JSONObject()
            .put("weekId", meta.weekId)
            .put("clipCount", meta.clipCount)
            .put("sampleRate", meta.sampleRate)
            .put("totalDurationMs", meta.totalDurationMs)
            .toString()

        val dest = metaFile(meta.weekId, sid)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * Load metadata, or null if the week hasn't been rendered or the file is
     * unreadable. A corrupt meta file is treated as absent so the week re-renders
     * instead of failing to load.
     */
    fun loadMeta(weekId: String, sid: Int = 0): WeekMeta? {
        val file = metaFile(weekId, sid)
        if (!file.isFile) return null
        return runCatching {
            val json = JSONObject(file.readText())
            WeekMeta(
                weekId = weekId,
                clipCount = json.getInt("clipCount"),
                sampleRate = json.getInt("sampleRate"),
                totalDurationMs = json.getLong("totalDurationMs"),
            )
        }.getOrNull()
    }

    /** Total rendered clips for a week (0 if none). */
    fun renderedClipCount(weekId: String, sid: Int = 0): Int {
        val dir = weekDir(weekId, sid)
        return dir.listFiles()?.count { it.name.startsWith("clip_") && it.name.endsWith(".pcm") } ?: 0
    }

    /** Delete all audio for a specific week+voice combination. */
    fun clearWeek(weekId: String, sid: Int = 0) {
        weekDir(weekId, sid).deleteRecursively()
    }

    /** Delete ALL audio directories (all weeks, all voices). */
    fun clearAll() {
        root.listFiles()?.forEach { it.deleteRecursively() }
    }

    /**
     * Convert float [-1,1] to 16-bit little-endian PCM bytes, applying [PLAYBACK_GAIN].
     *
     * The gain is baked in here and nowhere else, so a clip sounds identical
     * whether it was just synthesized or read back from cache.
     */
    private fun floatToPcm16Bytes(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i] * PLAYBACK_GAIN).coerceIn(-1f, 1f)
            val v = (s * 32767f).toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    /** Convert 16-bit little-endian PCM bytes back to float [-1,1]. */
    private fun pcm16BytesToFloat(bytes: ByteArray): FloatArray {
        val count = bytes.size / 2
        val samples = FloatArray(count)
        for (i in 0 until count) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val v = (hi shl 8) or lo
            samples[i] = v / 32767f
        }
        return samples
    }
}