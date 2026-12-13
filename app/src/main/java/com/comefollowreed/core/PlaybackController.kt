package com.comefollowreed.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Drives clip-by-clip playback through an [AudioTrack], with resume support.
 *
 * Design:
 *  - Clips are played sequentially from an in-memory list OR from disk (AudioStore).
 *  - [currentIndex] is exposed as a [StateFlow] so the UI can show progress and
 *    the resume position can be persisted across process death.
 *  - Playback runs on a dedicated thread (AudioTrack.write is blocking).
 *  - [pause]/[resume]/[stop] are safe to call from any thread.
 *  - Audio is pre-rendered to disk via [AudioStore] so re-runs work offline.
 */
class PlaybackController(
    private val audioStore: AudioStore,
    private val weekId: String,
    private val sid: Int = 0,
) {
    enum class State { IDLE, PLAYING, PAUSED, STOPPED, RENDERING }

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _totalClips = MutableStateFlow(0)
    val totalClips: StateFlow<Int> = _totalClips.asStateFlow()

    // No currentClipText flow: consumers resolve the clip via clipsAt(index)
    // from this controller's own list, so index and text cannot drift apart.
    // It used to be a separate flow written alongside _currentIndex, which let
    // an observer see one without the other.

    private var audioTrack: AudioTrack? = null
    private var playbackJob: Job? = null
    private val mutex = Mutex()

    /**
     * Monotonically increasing generation ID - the single source of truth for
     * "is this loop still current". start() and stop() increment it; playFrom()
     * and the audio drain loop capture it and bail the moment it changes.
     *
     * This replaces a separate `stopped` boolean that was checked alongside it.
     * The two overlapped completely, and the boolean was the weaker signal: it
     * could not distinguish "stopped" from "restarted", so a fast
     * stop-then-play could leave a stale loop reading a fresh `false`.
     */
    @Volatile
    private var generation = 0

    /** The clips to play (text + whether they're scripture). */
    private var clips: List<ScriptBuilder.Clip> = emptyList()

    /**
     * The clip at [index], or null if out of range.
     *
     * Lets observers resolve index -> clip from the same list the playback loop
     * is using, instead of keeping a second copy that can fall out of sync.
     */
    fun clipsAt(index: Int): ScriptBuilder.Clip? = clips.getOrNull(index)

    /** Callback invoked after each clip finishes playing, with the next index. */
    var onClipFinished: ((Int) -> Unit)? = null

    /**
     * Start playback from [startIndex]. If clips haven't been rendered to disk
     * yet, [synthesize] is called for each clip and the PCM is saved.
     */
    fun start(
        clips: List<ScriptBuilder.Clip>,
        startIndex: Int = 0,
        synthesize: (String) -> FloatArray,
        scope: CoroutineScope,
    ) {
        android.util.Log.w("PlaybackController", "start() called: startIndex=$startIndex clips=${clips.size} existingJob=${playbackJob?.isActive}")

        // Cancel any existing playback job and release its audio track BEFORE
        // starting fresh. Without this, the old coroutine may still hold the
        // mutex, causing the new coroutine to block forever.
        val oldTrack = audioTrack
        audioTrack = null
        playbackJob?.cancel()
        if (oldTrack != null) {
            runCatching { oldTrack.stop() }
            runCatching { oldTrack.release() }
        }

        this.clips = clips
        _totalClips.value = clips.size
        _currentIndex.value = startIndex
        // Single bump: invalidates any running playFrom loop and is the generation
        // this call's loop checks against. There used to be a second increment
        // above, immediately followed by this one, whose value was never read.
        val gen = ++generation
        _state.value = State.RENDERING

        playbackJob = scope.launch(Dispatchers.IO) {
            mutex.withLock {
                try {
                    playFrom(startIndex, synthesize, gen)
                } catch (_: InterruptedException) {
                    // stopped
                } finally {
                    releaseTrack()
                    if (_state.value != State.PAUSED) {
                        _state.value = State.STOPPED
                    }
                }
            }
        }
    }

    private fun playFrom(startIndex: Int, synthesize: (String) -> FloatArray, gen: Int) {
        android.util.Log.w("PlaybackController", "playFrom: startIndex=$startIndex gen=$gen clips.size=${clips.size}")
        for (i in startIndex until clips.size) {
            // Bail if a newer seekTo/start has superseded this loop.
            if (gen != generation) return

            val clip = clips[i]
            _currentIndex.value = i

            // Get or render the clip's audio (voice-keyed by sid).
            val samples = audioStore.readClip(weekId, i, sid) ?: run {
                _state.value = State.RENDERING
                val pcm = synthesize(clip.text)
                audioStore.writeClip(weekId, i, pcm, sid)
                pcm
            }

            if (samples.isEmpty()) continue

            _state.value = State.PLAYING
            playSamples(samples)

            onClipFinished?.invoke(i)
        }
        _state.value = State.STOPPED
    }

    private fun playSamples(samples: FloatArray) {
        android.util.Log.w("PlaybackController", "playSamples: ${samples.size} samples (${samples.size * 1000L / 24000}ms)")
        val pcmBytes = floatToPcm16(samples)

        // Use MODE_STATIC for whole-clip playback: the buffer is written once
        // and the hardware drains it without underrun, which eliminates the
        // crackling caused by MODE_STREAM + busy-wait polling.
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(audioStore.sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            pcmBytes.size,
            AudioTrack.MODE_STATIC,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        audioTrack = track

        track.write(pcmBytes, 0, pcmBytes.size)
        track.setPlaybackRate(audioStore.sampleRate)
        track.play()

        // Wait for the static buffer to drain, or until superseded.
        // stop()/start() null audioTrack (via releaseTrack), so the identity
        // check below is what breaks this loop - no separate stopped flag needed.
        val totalFrames = pcmBytes.size / 2
        while (audioTrack === track && track.playbackHeadPosition < totalFrames) {
            Thread.sleep(30)
        }
        // Let the last samples ring out before tearing down.
        Thread.sleep(50)
        runCatching {
            if (audioTrack === track) {
                track.stop()
                track.release()
            }
        }
        if (audioTrack === track) audioTrack = null
    }

    fun pause() {
        _state.value = State.PAUSED
        runCatching { audioTrack?.pause() }
    }

    fun resume(scope: CoroutineScope) {
        if (_state.value != State.PAUSED) return
        runCatching { audioTrack?.play() }
        _state.value = State.PLAYING
    }

    fun stop() {
        generation++
        playbackJob?.cancel()
        releaseTrack()
        _state.value = State.STOPPED
    }

    /**
     * Jump to [index] and (re)start playback from there. This is the only
     * correct way to skip: the playback loop runs on a coroutine holding a
     * local `i`, so merely setting _currentIndex does nothing. We cancel the
     * current job and relaunch from the requested index.
     */
    fun seekTo(index: Int, synthesize: (String) -> FloatArray, scope: CoroutineScope) {
        if (index !in clips.indices) return
        // start() already cancels the old job, releases the track, and bumps the
        // generation, so delegating is sufficient.
        //
        // This used to duplicate that teardown and then Thread.sleep(50) to let
        // the old drain loop observe audioTrack === null. The sleep ran on the
        // caller's thread - the main dispatcher - stalling the UI on every skip,
        // and was only papering over a race the generation counter already
        // closes: playSamples captures the track it is draining and bails the
        // moment audioTrack no longer === it, which start() has already nulled.
        start(clips, index, synthesize, scope)
    }

    private fun releaseTrack() {
        audioTrack?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        audioTrack = null
    }

    /**
     * Float [-1,1] -> 16-bit LE PCM for AudioTrack.
     *
     * No gain here: clips are ducked exactly once, at write time, by
     * [PcmCodec.PLAYBACK_GAIN]. Applying gain in both places made a clip's
     * loudness depend on whether it came from the disk cache or fresh synthesis.
     */
    private fun floatToPcm16(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].coerceIn(-1f, 1f)
            val v = (s * 32767f).toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    companion object {
        /**
         * Per-week resume positions, keyed as "resume_week_<weekId>".
         *
         * A single shared slot could only remember the last lesson touched, so
         * navigating away and back always restarted at clip 0. A per-week key
         * lets you leave a lesson mid-way, read another, and return to exactly
         * where you stopped.
         *
         * Replaced the old PREF_RESUME_INDEX / PREF_RESUME_WEEK pair. Any
         * position saved under those keys is simply ignored and re-learned on
         * the next play, which is an acceptable cost for dropping the code.
         */
        private const val PREF_RESUME_PREFIX = "resume_week_"

        fun resumeKeyFor(weekId: String): String = PREF_RESUME_PREFIX + weekId
    }
}