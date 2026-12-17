package com.comefollowreed.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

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
     * The state machine, extracted so its transitions can be unit tested without
     * an AudioTrack or a device. See [PlaybackMachine] for what moved and why.
     *
     * The flows below remain the public surface; [machine] is the authority.
     */
    private val machine = PlaybackMachine()

    /**
     * The generation of the loop that this controller has been retired FOR, or -1
     * when nothing is retired.
     *
     * The generation counter cannot do this job across controllers. Each
     * controller owns its own machine with an independent counter, so a loop in a
     * discarded controller still sees its own generation as current - and its
     * cancelled coroutine's finally block still runs, asynchronously, after the
     * replacement has started. Without a flag that block writes STOPPED over the
     * new controller's RENDERING, which is why skip and seek appeared to do
     * nothing: the audio moved, the UI did not.
     *
     * Keyed by generation rather than a plain boolean because a seek reuses this
     * controller: [start] runs on it while its previous loop is still alive. A
     * boolean had to be cleared for the new loop, which simultaneously released the
     * old one - the old loop's finally block then passed the guard and overwrote
     * the new loop's state. Naming WHICH loop is retired removes that coupling.
     *
     * [stop] retires the currently running loop.
     */
    @Volatile
    private var retiredGeneration: Int = -1

    /** True when [gen] has been retired and must not publish state. */
    private fun isRetired(gen: Int): Boolean = retiredGeneration == gen

    // The generation counter lives on [machine]. It replaced a separate `stopped`
    // boolean that was checked alongside it; the two overlapped completely, and the
    // boolean was the weaker signal - it could not distinguish "stopped" from
    // "restarted", so a fast stop-then-play could leave a stale loop reading a
    // fresh `false`. Kept on the machine so the fencing rule is testable, and read
    // through machine.isCurrent() rather than compared directly here.

    /** The clips to play (text + whether they're scripture). */
    private var clips: List<ScriptBuilder.Clip> = emptyList()

    /**
     * Seed the clip list without starting playback.
     *
     * A controller built for a seek has nothing to play yet, and [seekTo]
     * bounds-checks against [clips] - so before the first play() the list was
     * empty, every seek returned false, and skip/seek did nothing until play had
     * been pressed once. Seeding here lets a seek carry the script it is seeking
     * within instead of relying on a controller that already owns one.
     */
    fun setClips(newClips: List<ScriptBuilder.Clip>) {
        clips = newClips
        _totalClips.value = newClips.size
    }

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
        // Cancel the previous loop and RELEASE ITS TRACK before launching a
        // replacement.
        //
        // Cancelling alone is not enough, and this is why skip and seek did nothing.
        // The old loop is inside playSamples, which holds `mutex` for the whole clip
        // and sleeps in 30ms polls. cancel() does not stop it: it only takes effect
        // at a suspension point, and Thread.sleep is not one. So the old loop keeps
        // the lock while the new loop blocks on mutex.withLock - and because the new
        // loop is launched on the same scope, nothing ever releases it. The seek
        // appeared to be accepted (state went RENDERING, the UI moved) and then hung.
        //
        // Nulling audioTrack is what actually breaks the old loop: playSamples drains
        // with `while (audioTrack === track)`, so it exits its poll loop, returns
        // from playFrom, and its finally releases the mutex.
        val oldTrack = audioTrack
        audioTrack = null
        val oldJob = playbackJob
        oldJob?.cancel()
        if (oldTrack != null) {
            runCatching { oldTrack.stop() }
            runCatching { oldTrack.release() }
        }

        this.clips = clips

        // Do NOT clear a controller-wide retired flag here. It used to be cleared,
        // on the reasoning that a controller reused after stop() would otherwise run
        // a loop whose every state write was suppressed. That reasoning was right
        // about the reuse and wrong about the timing: a seek calls start() on the
        // SAME controller while its previous loop is still running, so clearing the
        // flag let the OUTGOING loop's finally block pass the guard and write
        // STOPPED over this start's RENDERING. Skip and seek went dead again.
        //
        // Retirement is now per-generation (see retiredGeneration), so un-retiring
        // one loop cannot release another. Nothing needs to be cleared here at all.

        // The machine owns the generation bump and the RENDERING transition. It
        // returns the generation this call's loop must run under; there used to be
        // a second increment above this one whose value was never read.
        //
        // A seek from PAUSED stays paused: repositioning is not a request to play.
        // The loop still runs so the clip is prepared and the UI shows the new
        // position; it waits at the top of its iteration.
        val keepPaused = machine.state == PlaybackMachine.State.PAUSED
        val gen = machine.start(clips.size, startIndex, keepPaused)
        _totalClips.value = clips.size
        _currentIndex.value = machine.currentIndex
        _state.value = if (keepPaused) State.PAUSED else State.RENDERING

        playbackJob = scope.launch(Dispatchers.IO) {
            // Wait for the outgoing loop to let go of the mutex before contending
            // for it. Without this the new loop queues behind a lock the old loop
            // only releases when its poll condition fails, which is the hang a seek
            // hit: cancelling does not stop a loop blocked in Thread.sleep.
            //
            // Bounded so a wedged loop cannot stall every later seek. On timeout we
            // proceed anyway and let withLock queue - the old loop is stale by
            // generation, so whatever it publishes is fenced off.
            if (oldJob != null && oldJob.isActive) {
                withTimeoutOrNull(OLD_LOOP_EXIT_MS.milliseconds) { oldJob.join() }
            }

            mutex.withLock {
                try {
                    playFrom(startIndex, synthesize, gen)
                } catch (_: InterruptedException) {
                    // stopped
                } finally {
                    releaseTrack()
                    // Only this loop may write a terminal state, and only while it
                    // still owns the machine and has not been retired.
                    //
                    // Cancellation does not stop this block from running: it runs
                    // asynchronously after the job is cancelled, so an unguarded
                    // write here lands AFTER a replacement has published RENDERING
                    // or PLAYING. That is what a skip did - the outgoing controller
                    // was stopped, the replacement started, then this superseded
                    // loop overwrote the state with STOPPED, leaving the UI showing
                    // a stopped player while audio played and the clip number
                    // appeared not to move.
                    //
                    // Both checks are needed. The generation fences loops within
                    // THIS controller; retired fences loops in a controller that
                    // another one has taken over from, which the generation cannot
                    // see because each controller counts independently.
                    if (!isRetired(gen) && machine.isCurrent(gen) && _state.value != State.PAUSED) {
                        _state.value = State.STOPPED
                    }
                }
            }
        }
    }

    private fun playFrom(startIndex: Int, synthesize: (String) -> FloatArray, gen: Int) {

        // Explicit index rather than `for (i in ...)`: a pause that arrives during
        // synthesis has to re-run the current clip once playback resumes, which a
        // for-loop variable cannot express.
        var i = startIndex
        while (i < clips.size) {
            // Bail if a newer seekTo/start has superseded this loop.
            if (machine.shouldAbort(gen)) return

            // Wait rather than starting the next clip while paused. Without this,
            // pausing near the end of a clip let the loop run on and set PLAYING
            // again, snapping the UI back to the pause button.
            while (machine.shouldWaitForResume(gen)) {
                Thread.sleep(PAUSE_POLL_MS)
            }
            if (machine.shouldAbort(gen)) return

            val clip = clips[i]
            // Re-check after the pause wait: a stop or a retire can land while
            // this loop was sleeping, and publishing an index afterwards would
            // move the UI to a clip that is no longer playing.
            if (machine.shouldAbort(gen) || isRetired(gen)) return
            _currentIndex.value = i

            // Get or render the clip's audio. Keyed by the clip TEXT, not by
            // index: a changed script shifts indices, and index-keyed audio then
            // replays the old script's words at the new positions.
            val samples = audioStore.readClip(weekId, clip.text, sid) ?: run {
                machine.beginRendering()
                _state.value = State.RENDERING
                val pcm = synthesize(clip.text)
                audioStore.writeClip(weekId, clip.text, pcm, sid)
                pcm
            }

            // Synthesis can take long enough for a newer start() or a retire to
            // land. Check again before touching state, or this loop publishes
            // RENDERING over the replacement's PLAYING.
            if (machine.shouldAbort(gen) || isRetired(gen)) return

            // A pause requested while this clip was synthesizing lands here. Do
            // not advance: the top of the loop waits for resume and then plays
            // this same clip. The second pass is cheap because the PCM was just
            // written to cache.
            if (machine.shouldReplayCurrentClip()) {
                Thread.sleep(PAUSE_POLL_MS)
                continue
            }

            if (samples.isEmpty()) {
                i++
                continue
            }

            machine.beginClip(i)
            _state.value = State.PLAYING
            playSamples(samples)

            onClipFinished?.invoke(i)
            i++
        }

        // Reached after a normal finish AND when the loop never ran at all (empty
        // script, or a startIndex past the end), so it needs the same guard as
        // every other state write. Without it a retired loop with no clips left
        // still publishes STOPPED over its replacement.
        if (isRetired(gen) || !machine.isCurrent(gen)) return
        machine.finishIfNotPaused()
        _state.value = State.STOPPED
    }

    private fun playSamples(samples: FloatArray) {
        val pcmBytes = floatToPcm16(samples)
        if (pcmBytes.isEmpty()) return

        // Use MODE_STATIC for whole-clip playback: the buffer is written once
        // and the hardware drains it without underrun, which eliminates the
        // crackling caused by MODE_STREAM + busy-wait polling.
        //
        // Every step below can fail, and the failure mode is a FATAL crash rather
        // than a skipped clip: an AudioTrack that was constructed but not
        // successfully initialised throws IllegalStateException from play()
        // ("play() called on uninitialized AudioTrack"). write() and
        // setPlaybackRate both leave the track half-initialised when they fail, so
        // the whole sequence is guarded and the track is released on any error.
        //
        // Observed after repeated seeking, which is exactly when the audio
        // resources are under the most pressure.
        val track = try {
            AudioTrack(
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
            ).also { audioTrack = it }
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack creation failed", e)
            return
        }

        try {
            track.write(pcmBytes, 0, pcmBytes.size)
            // Only set a rate when it differs. Setting the track's own sample rate
            // back onto itself is a no-op on most versions and throws on some, and
            // the throw lands here rather than being swallowed.
            if (audioStore.sampleRate != track.sampleRate) {
                runCatching { track.setPlaybackRate(audioStore.sampleRate) }
                    .onFailure { Log.w(TAG, "setPlaybackRate failed", it) }
            }
            track.play()
        } catch (e: Exception) {
            // A clip that cannot be played must not take the app down. Release the
            // half-initialised track and let the loop move to the next clip.
            Log.e(TAG, "AudioTrack start failed; skipping clip", e)
            if (audioTrack === track) audioTrack = null
            runCatching { track.release() }
            return
        }

        // Wait for the static buffer to drain, or until superseded.
        // stop()/start() null audioTrack (via releaseTrack), so the identity
        // check below is what breaks this loop - no separate stopped flag needed.
        //
        // While paused the head position stops advancing, so this loop must not
        // treat that as "drained": it used to spin out the full frame count and
        // fall through to the next clip, which set state back to PLAYING and
        // overwrote PAUSED. That made the pause button look dead - audio stopped
        // for a moment, then playback carried on and the button flipped back.
        val totalFrames = pcmBytes.size / 2
        while (audioTrack === track && track.playbackHeadPosition < totalFrames) {
            if (_state.value == State.PAUSED) {
                Thread.sleep(PAUSE_POLL_MS)
                continue
            }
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
        // The machine decides whether pausing is legal; the track is told only
        // when the state actually moved. Pausing a stopped controller used to
        // strand it in PAUSED with nothing to resume.
        val before = machine.state
        machine.pause()
        if (machine.state == before) return
        _state.value = State.PAUSED
        runCatching { audioTrack?.pause() }
    }

    fun resume(scope: CoroutineScope) {
        if (!machine.resume()) return
        runCatching { audioTrack?.play() }
        _state.value = State.PLAYING
    }

    /**
     * Retire the running loop: stop it and mark its generation superseded.
     *
     * Marking it retired matters beyond stopping the job. A cancelled coroutine's
     * finally block still runs, asynchronously, and without the mark it would
     * publish STOPPED after a replacement had already started.
     *
     * Retires the machine's CURRENT generation, read before machine.stop() bumps
     * it. That is the loop this call is stopping; naming it explicitly is what lets
     * a later start() on this same controller run unsuppressed.
     */
    fun stop() {
        retiredGeneration = machine.generation
        machine.stop()
        playbackJob?.cancel()
        releaseTrack()
        _state.value = State.STOPPED
    }

    /**
     * Jump to [index] and restart playback from there.
     *
     * Returns false when [index] is not in this controller's clip list, in which
     * case nothing was started. Callers must act on that: the ViewModel bounds
     * checks against its own _totalClips and optimistically updates the displayed
     * clip, so a silently rejected seek leaves the UI showing a clip that is not
     * playing and persists the wrong resume position.
     *
     * The two lists are the same object in the normal case, but not always - a
     * controller built for a previous script, or clips republished while the
     * controller survived, both leave them disagreeing.
     */
    fun seekTo(index: Int, synthesize: (String) -> FloatArray, scope: CoroutineScope): Boolean {
        if (index !in clips.indices) return false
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
        return true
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
        private const val TAG = "PlaybackController"

        /** How often to re-check the paused flag while the track is not advancing. */
        private const val PAUSE_POLL_MS = 100L

        /**
         * How long a new loop waits for the outgoing one to release the mutex.
         *
         * The outgoing loop polls in 30ms steps, so it should let go almost at
         * once. The bound is a backstop against a wedged loop stalling every later
         * seek, not an expected wait.
         */
        private const val OLD_LOOP_EXIT_MS = 2_000L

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