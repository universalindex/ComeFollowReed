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
        // PLAYBACK_GAIN moved to PcmCodec alongside the conversion math it
        // belongs to. Kept here as a deprecated alias so any external reference
        // keeps compiling during the transition.
        @Deprecated("Use PcmCodec.PLAYBACK_GAIN", ReplaceWith("PcmCodec.PLAYBACK_GAIN"))
        const val PLAYBACK_GAIN = PcmCodec.PLAYBACK_GAIN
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
    /**
     * Bumped when the meaning of [sid] changes, so clips cached under the old
     * numbering are not replayed as if they were the new voice's.
     *
     * v2: MlKitTts used to index sid against a hardcoded 8-voice list and fall
     * back to the first available voice on a miss, so a given sid could name one
     * voice in the UI and play another. sid is now an index into the voices the
     * device actually reports, which is not the same numbering.
     */
    private fun weekDir(weekId: String, sid: Int = 0): File =
        File(root, "$weekId-${engineTag}-${sampleRate}hz-v$sid-s2").apply { mkdirs() }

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

        tmp.writeBytes(PcmCodec.floatToPcm16Bytes(samples))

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
        return PcmCodec.pcm16BytesToFloat(bytes)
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

    // The conversion math and PLAYBACK_GAIN live in PcmCodec so they can be
    // unit-tested without Android. AudioStore only owns the file layout.
}