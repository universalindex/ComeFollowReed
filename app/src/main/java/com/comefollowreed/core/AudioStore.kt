package com.comefollowreed.core

import java.io.File
import java.security.MessageDigest

/**
 * Persists generated audio clips to disk so a week's script can be pre-rendered
 * once and replayed offline, and so resume position survives process death.
 *
 * Layout: {root}/{weekId}-{engine}-{rate}hz-v{sid}/{textHash}.pcm
 *
 * ## Why clips are keyed by text, not by index
 *
 * Clips used to be stored as clip_0000.pcm, clip_0001.pcm, ... - identified only
 * by their POSITION in the script. That is only safe if the script never changes,
 * and it does: citation splicing rules, sentence splitting and section handling
 * all affect how many clips a lesson produces and in what order.
 *
 * When the script changed, every index shifted, and audio rendered for the OLD
 * script was replayed at the NEW indices. The symptom was a lesson that read
 * correctly and then played stale clips from a previous build at the end.
 *
 * Keying by a hash of the clip TEXT makes that structurally impossible: a file
 * can only ever be the audio for the exact sentence it names. A changed or
 * reordered script simply misses the cache and re-renders, and unchanged clips -
 * the common case when editing one section - keep their audio.
 *
 * The hash is SHA-256 truncated to 16 hex chars. Collisions at that length are
 * not a practical concern for a few thousand clips, and a collision would mean
 * two identical sentences sharing one file, which is correct anyway.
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

    data class WeekMeta(
        val weekId: String,
        val clipCount: Int,
        val sampleRate: Int,
        val totalDurationMs: Long,
    )

    /**
     * Stable file key for one clip's text.
     *
     * Exposed so callers can reason about identity without touching the disk, and
     * so the hash cannot drift from the one used at write time.
     */
    companion object {
        fun clipKey(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(16)
        }
    }

    /**
     * Cache directory for a week+voice.
     *
     * The sample rate is part of the key so changing it (or switching to an engine
     * with a different rate) cannot replay clips at the wrong speed - AudioTrack
     * would happily play 16 kHz samples as if they were 24 kHz, sounding
     * chipmunked. The voice id is part of the key because the same sentence in two
     * voices is two different files.
     */
    /**
     * The cache directory for a week+voice, WITHOUT creating it. Exposed for
     * tests that need to inspect or plant files; callers should use the clip
     * methods instead.
     */
    fun directoryFor(weekId: String, sid: Int = 0): File =
        File(root, "$weekId-$engineTag-${sampleRate}hz-v$sid")

    /**
     * Cache directory, created on demand. Only for WRITE paths - read paths use
     * [weekDirOrNull] so a query never creates a directory as a side effect.
     */
    private fun weekDir(weekId: String, sid: Int = 0): File =
        File(root, "$weekId-${engineTag}-${sampleRate}hz-v$sid").apply { mkdirs() }

    /** Cache directory if it already exists, else null. Never creates anything. */
    private fun weekDirOrNull(weekId: String, sid: Int = 0): File? =
        File(root, "$weekId-${engineTag}-${sampleRate}hz-v$sid").takeIf { it.isDirectory }

    /**
     * The file holding the audio for [text].
     *
     * @param createDir pass true on write paths. Read paths leave it false so that
     *   querying cache state cannot create a directory as a side effect.
     */
    private fun clipFile(
        weekId: String,
        text: String,
        sid: Int = 0,
        createDir: Boolean = false,
    ): File {
        val dir = if (createDir) weekDir(weekId, sid) else weekDirOrNull(weekId, sid)
        return File(dir ?: File(root, "$weekId-$engineTag-${sampleRate}hz-v$sid"),
            "${clipKey(text)}.pcm")
    }

    /**
     * Write one clip's PCM samples (float [-1,1] -> 16-bit LE), atomically.
     *
     * Bytes land in a sibling `.tmp` file first, then a rename swaps them into
     * place. A rename within one directory is atomic on every filesystem we
     * care about, so a reader never observes a half-written clip, and a crash
     * mid-write leaves the previous good clip (or nothing) rather than garbage.
     */
    fun writeClip(weekId: String, text: String, samples: FloatArray, sid: Int = 0) {
        // createDir: writing is the one path that must create the cache directory.
        val dest = clipFile(weekId, text, sid, createDir = true)
        val tmp = File(dest.parentFile, "${dest.name}.tmp")

        tmp.writeBytes(PcmCodec.floatToPcm16Bytes(samples))

        if (!tmp.renameTo(dest)) {
            // renameTo can fail (cross-device, some filesystems). Fall back to a
            // copy so we never silently drop a rendered clip.
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * Read the audio for [text]. Null if that exact sentence has not been
     * rendered yet - including when a stale file from a different script exists,
     * because the key is derived from the text rather than from a position.
     */
    fun readClip(weekId: String, text: String, sid: Int = 0): FloatArray? {
        val file = clipFile(weekId, text, sid)
        if (!file.isFile) return null
        val bytes = file.readBytes()
        return PcmCodec.pcm16BytesToFloat(bytes)
    }

    /** True if the audio for this exact [text] is already on disk. */
    fun hasClip(weekId: String, text: String, sid: Int = 0): Boolean =
        clipFile(weekId, text, sid).isFile

    /**
     * Delete audio for clips that are no longer part of the script.
     *
     * Keying by text means an edited script leaves its old clips orphaned on
     * disk. Call this after a script is rebuilt so the cache does not grow
     * without bound; it is safe to call on every prepare.
     *
     * @param currentTexts every clip text in the new script.
     * @return the number of orphaned files removed.
     */
    fun pruneTo(weekId: String, currentTexts: Collection<String>, sid: Int = 0): Int {
        val keep = currentTexts.mapTo(mutableSetOf()) { "${clipKey(it)}.pcm" }
        val dir = weekDir(weekId, sid)
        val files = dir.listFiles() ?: return 0

        var removed = 0
        for (f in files) {
            // .pcm.tmp files are written by writeClip and renamed into place; one
            // left behind by a crash mid-write is never read again, so reclaim it
            // here rather than leaking it forever.
            val isClip = f.name.endsWith(".pcm")
            val isTempClip = f.name.endsWith(".pcm.tmp")
            if (!isClip && !isTempClip) continue
            // A temp file's base name is the clip key, so keep it if its clip is.
            val base = if (isTempClip) f.name.removeSuffix(".tmp") else f.name
            if (base in keep) continue
            if (f.delete()) removed++
        }
        return removed
    }

    /**
     * How much of a week's script is already rendered for [sid].
     *
     * Counted by matching each clip's text against the cache, so this reports the
     * clips the CURRENT script needs - not a raw file count, which would include
     * orphans from an older script and overstate readiness.
     */
    fun cachedClipCount(weekId: String, clipTexts: Collection<String>, sid: Int = 0): Int =
        clipTexts.count { hasClip(weekId, it, sid) }

    /** True if every clip in the script is already rendered for [sid]. */
    fun isFullyCached(weekId: String, clipTexts: Collection<String>, sid: Int = 0): Boolean =
        clipTexts.isNotEmpty() && cachedClipCount(weekId, clipTexts, sid) == clipTexts.size

    /**
     * Voice ids (sid) that have at least one clip cached for this week.
     *
     * Lets the UI show which voices are ready to play offline rather than only
     * discovering it when playback re-renders.
     */
    fun cachedVoiceIds(weekId: String): List<Int> {
        val dirs = root.listFiles() ?: return emptyList()
        val prefix = "$weekId-$engineTag-"
        return dirs.asSequence()
            .filter { it.isDirectory && it.name.startsWith(prefix) }
            .mapNotNull { dir ->
                // Directory names are {weekId}-{engineTag}-{rate}hz-v{sid}, so the
                // voice id is the token after the LAST "-v". That holds only because
                // engineTag and sampleRate never contain "-v"; if either ever does,
                // this parse silently picks the wrong token.
                val suffix = dir.name.removePrefix(prefix)
                val sid = suffix.substringAfterLast("-v", "").substringBefore('-').toIntOrNull()
                if (sid == null) null
                else if (dir.listFiles().orEmpty().any { it.name.endsWith(".pcm") }) sid else null
            }
            .distinct()
            .sorted()
            .toList()
    }

    /** Number of rendered clips for a week (0 if none). */
    fun renderedClipCount(weekId: String, sid: Int = 0): Int {
        val dir = weekDir(weekId, sid)
        return dir.listFiles()?.count { it.name.endsWith(".pcm") } ?: 0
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