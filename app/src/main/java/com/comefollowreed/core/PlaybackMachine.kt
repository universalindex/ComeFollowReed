package com.comefollowreed.core

/**
 * The decision logic of [PlaybackController], with AudioTrack and sleeping
 * removed.
 *
 * This exists because the controller is the one component with real concurrency
 * and no tests. Every state bug found this session - a latched progress bar, a
 * seek that drove a controller nobody observed, two controllers playing at once -
 * was a state-transition bug, and none of them were catchable while the logic
 * was welded to AudioTrack.
 *
 * The split is deliberate and narrow:
 *
 *  - This class owns the STATE MACHINE: which generation is current, what state
 *    follows which call, whether the loop should advance or wait.
 *  - [PlaybackController] owns the SIDE EFFECTS: AudioTrack, synthesis, cache
 *    writes, sleeping.
 *
 * The generation counter lives here because it is the subtlest part of the
 * controller and the part most worth pinning down. Two rules matter:
 *
 *  - Only one generation is current at a time. A loop holding a superseded
 *    generation must stop, not merely pause.
 *  - Generations are per-controller. Two controllers each have their own, so a
 *    generation check in one cannot fence a loop in the other - which is exactly
 *    how two streams ended up playing at once.
 *
 * Kept deliberately dumb and synchronous so it can be driven from a unit test
 * without a coroutine scope, a dispatcher, or a device.
 */
class PlaybackMachine {

    enum class State { IDLE, PLAYING, PAUSED, STOPPED, RENDERING }

    /**
     * Monotonic token identifying the current playback loop. Bumped by [start]
     * and [stop]; a loop captures the value it was started with and calls
     * [isCurrent] to decide whether to keep going.
     */
    @Volatile
    var generation: Int = 0
        private set

    var state: State = State.IDLE
        private set

    /** Index of the clip the loop is on. Mirrors the controller's flow. */
    var currentIndex: Int = 0
        private set

    /** Number of clips in the current script. */
    var totalClips: Int = 0
        private set

    /** True when [gen] is still the generation a loop should be running under. */
    fun isCurrent(gen: Int): Boolean = gen == generation

    /**
     * Begin a new loop at [startIndex]. Any loop started by a previous call is
     * superseded: its generation no longer matches, so it will bail at its next
     * [isCurrent] check.
     *
     * Returns the generation the caller should run under.
     */
    fun start(total: Int, startIndex: Int): Int = start(total, startIndex, paused = false)

    /**
     * Begin a new loop, optionally already paused.
     *
     * [paused] exists for the seek case. Repositioning the slider while the
     * lesson is paused should not start reading - the user is choosing a place,
     * not asking to play. Without this the state was set to RENDERING
     * unconditionally and every seek resumed playback.
     *
     * The loop still runs, so the clip is prepared and the UI shows the new
     * position; it waits at the top of its iteration because
     * [shouldWaitForResume] is true for PAUSED.
     */
    fun start(total: Int, startIndex: Int, paused: Boolean): Int {
        totalClips = total
        currentIndex = startIndex.coerceIn(0, if (total == 0) 0 else total - 1)
        generation++
        state = if (paused) State.PAUSED else State.RENDERING
        return generation
    }

    /**
     * Pause. Allowed from PLAYING or RENDERING; ignored otherwise, because
     * pausing a stopped controller would strand it in PAUSED with nothing to
     * resume.
     */
    fun pause() {
        if (state != State.PLAYING && state != State.RENDERING) return
        state = State.PAUSED
    }

    /**
     * Resume, if and only if currently paused. Returns whether the call took
     * effect, so a caller can tell a no-op from a real transition.
     */
    fun resume(): Boolean {
        if (state != State.PAUSED) return false
        state = State.PLAYING
        return true
    }

    /** Stop everything. Supersedes the running loop and leaves state STOPPED. */
    fun stop() {
        generation++
        state = State.STOPPED
    }

    /**
     * Whether the loop should wait at the top of its iteration rather than
     * starting the next clip.
     */
    fun shouldWaitForResume(gen: Int): Boolean = isCurrent(gen) && state == State.PAUSED

    /**
     * Whether the loop should bail entirely. Checked at every point where a
     * blocking call could have let a stop or a newer start land.
     */
    fun shouldAbort(gen: Int): Boolean = !isCurrent(gen)

    /**
     * Whether a pause landed while the current clip was being prepared. When
     * true the loop must NOT advance - it re-runs the same clip after resume,
     * which is cheap because the PCM is already cached.
     */
    fun shouldReplayCurrentClip(): Boolean = state == State.PAUSED

    /** Mark the loop as rendering the current clip's audio. */
    fun beginRendering() {
        state = State.RENDERING
    }

    /** Advance to [index] and mark playback as running. */
    fun beginClip(index: Int) {
        currentIndex = index
        state = State.PLAYING
    }

    /** The script finished without being stopped. */
    fun finishIfNotPaused() {
        if (state != State.PAUSED) state = State.STOPPED
    }
}