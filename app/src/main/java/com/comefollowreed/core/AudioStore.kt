package com.comefollowreed.core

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
 */
class AudioStore(private val root: File, val sampleRate: Int, private val engineTag: String = "kitten") {

    data class WeekMeta(
        val weekId: String,
        val clipCount: Int,
        val sampleRate: Int,
        val totalDurationMs: Long,
    )

    private fun weekDir(weekId: String, sid: Int = 0): File =
        File(root, "$weekId-${engineTag}-v$sid").apply { mkdirs() }

    private fun clipFile(weekId: String, index: Int, sid: Int = 0): File =
        File(weekDir(weekId, sid), "clip_${index.toString().padStart(4, '0')}.pcm")

    private fun metaFile(weekId: String, sid: Int = 0): File =
        File(weekDir(weekId, sid), "meta.json")

    /** Write one clip's PCM samples (float [-1,1] -> 16-bit LE). */
    fun writeClip(weekId: String, index: Int, samples: FloatArray, sid: Int = 0) {
        val bytes = FloatArray24Bit(samples)
        clipFile(weekId, index, sid).writeBytes(bytes)
    }

    /** Read one clip back as float samples. Null if not yet rendered. */
    fun readClip(weekId: String, index: Int, sid: Int = 0): FloatArray? {
        val file = clipFile(weekId, index, sid)
        if (!file.isFile) return null
        val bytes = file.readBytes()
        return Pcm16ToFloat(bytes)
    }

    fun hasClip(weekId: String, index: Int, sid: Int = 0): Boolean = clipFile(weekId, index, sid).isFile

    /** Save metadata after all clips for a week are rendered. */
    fun saveMeta(meta: WeekMeta, sid: Int = 0) {
        val json = buildString {
            append("{")
            append("\"weekId\":\"${meta.weekId}\",")
            append("\"clipCount\":${meta.clipCount},")
            append("\"sampleRate\":${meta.sampleRate},")
            append("\"totalDurationMs\":${meta.totalDurationMs}")
            append("}")
        }
        metaFile(meta.weekId, sid).writeText(json)
    }

    /** Load metadata, or null if the week hasn't been rendered. */
    fun loadMeta(weekId: String, sid: Int = 0): WeekMeta? {
        val file = metaFile(weekId, sid)
        if (!file.isFile) return null
        val text = file.readText()
        val clipCount = Regex("\"clipCount\":(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val sr = Regex("\"sampleRate\":(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val dur = Regex("\"totalDurationMs\":(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
            ?: return null
        return WeekMeta(weekId, clipCount, sr, dur)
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

    /** Convert float [-1,1] to 16-bit LE PCM bytes. */
    private fun FloatArray24Bit(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].coerceIn(-1f, 1f)
            val v = (s * 32767f).toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    /** Convert 16-bit LE PCM bytes back to float [-1,1]. */
    private fun Pcm16ToFloat(bytes: ByteArray): FloatArray {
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