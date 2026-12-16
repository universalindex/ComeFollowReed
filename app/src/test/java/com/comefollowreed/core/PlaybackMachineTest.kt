package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the playback state machine.
 *
 * These cover the transitions that broke repeatedly this session. Before the
 * machine was extracted, none of them were expressible: the logic was welded to
 * AudioTrack and Thread.sleep, so a two-controller bug and a latched state were
 * invisible to the suite.
 */
class PlaybackMachineTest {

    private fun machine() = PlaybackMachine()

    // --- generation fencing ---

    @Test
    fun `a start supersedes the previous loop`() {
        val m = machine()
        val first = m.start(total = 3, startIndex = 0)
        val second = m.start(total = 3, startIndex = 0)

        assertNotEquals("start must bump the generation", first, second)
        assertTrue("the old loop must abort", m.shouldAbort(first))
        assertFalse("the old generation is no longer current", m.isCurrent(first))
        assertTrue("the new loop is current", m.isCurrent(second))
    }

    @Test
    fun `stop supersedes the running loop`() {
        val m = machine()
        val gen = m.start(total = 3, startIndex = 0)

        m.stop()

        assertTrue("stop must fence the loop", m.shouldAbort(gen))
        assertEquals(PlaybackMachine.State.STOPPED, m.state)
    }

    @Test
    fun `a superseded loop must not write a terminal state`() {
        // The skip bug. stop() cancels the job, but the cancelled coroutine's
        // finally block still runs - asynchronously, after the replacement has
        // already started. Writing STOPPED unconditionally there overwrote the
        // new loop's RENDERING, so the UI showed a stopped player while audio
        // played and the clip number appeared not to move.
        //
        // The rule: a loop may only publish a terminal state while its generation
        // is still current.
        val m = machine()
        val superseded = m.start(total = 3, startIndex = 0)

        // The skip path: stop the old controller, then start the replacement.
        m.stop()
        val replacement = m.start(total = 3, startIndex = 2)

        assertFalse(
            "the superseded loop must not be allowed to publish a state",
            m.isCurrent(superseded),
        )
        assertTrue("the replacement is current", m.isCurrent(replacement))
    }

    @Test
    fun `two machines have independent generations`() {
        // This is the two-streams-at-once bug: a generation check in one controller
        // cannot fence a loop in another, so both loops ran in parallel.
        val a = machine()
        val b = machine()
        val genA = a.start(total = 3, startIndex = 0)

        b.start(total = 3, startIndex = 0)

        assertTrue("a's loop is unaffected by b starting", a.isCurrent(genA))
        assertTrue("b has its own current generation", b.isCurrent(b.generation))
    }

    // --- pause / resume ---

    @Test
    fun `pause from playing waits for resume instead of advancing`() {
        val m = machine()
        val gen = m.start(total = 3, startIndex = 0)
        m.beginClip(0)

        m.pause()

        assertTrue("the loop must wait", m.shouldWaitForResume(gen))
        assertFalse("and must not abort", m.shouldAbort(gen))
    }

    @Test
    fun `pause from stopped is ignored rather than stranding the machine`() {
        val m = machine()
        m.start(total = 3, startIndex = 0)
        m.stop()

        m.pause()

        assertEquals(
            "pausing a stopped controller must not strand it in PAUSED",
            PlaybackMachine.State.STOPPED,
            m.state,
        )
    }

    @Test
    fun `resume is a no-op unless paused`() {
        val m = machine()
        m.start(total = 3, startIndex = 0)
        m.beginClip(0)

        assertFalse("resuming while playing does nothing", m.resume())

        m.pause()
        assertTrue("resuming while paused takes effect", m.resume())
        assertFalse("and only once", m.resume())
    }

    @Test
    fun `a pause landing during synthesis replays the clip rather than advancing`() {
        val m = machine()
        m.start(total = 3, startIndex = 0)
        m.beginRendering()

        m.pause()

        assertTrue(
            "the loop must re-run the same clip after resume",
            m.shouldReplayCurrentClip(),
        )
    }

    @Test
    fun `resuming releases the wait`() {
        val m = machine()
        val gen = m.start(total = 3, startIndex = 0)
        m.beginClip(0)
        m.pause()
        assertTrue(m.shouldWaitForResume(gen))

        m.resume()

        assertFalse(m.shouldWaitForResume(gen))
    }

    // --- index and completion ---

    @Test
    fun `start clamps an out-of-range index`() {
        val m = machine()
        m.start(total = 3, startIndex = 99)
        assertEquals(2, m.currentIndex)

        m.start(total = 3, startIndex = -5)
        assertEquals(0, m.currentIndex)
    }

    @Test
    fun `an empty script clamps to zero`() {
        val m = machine()
        m.start(total = 0, startIndex = 0)
        assertEquals(0, m.currentIndex)
        assertEquals(0, m.totalClips)
    }

    @Test
    fun `finishing stops unless paused`() {
        val m = machine()
        m.start(total = 3, startIndex = 0)
        m.beginClip(2)

        m.finishIfNotPaused()
        assertEquals(PlaybackMachine.State.STOPPED, m.state)

        m.beginClip(2)
        m.pause()
        m.finishIfNotPaused()
        assertEquals(
            "a paused machine must not report STOPPED",
            PlaybackMachine.State.PAUSED,
            m.state,
        )
    }

    @Test
    fun `beginClip moves the index and marks playing`() {
        val m = machine()
        m.start(total = 5, startIndex = 0)

        m.beginClip(3)

        assertEquals(3, m.currentIndex)
        assertEquals(PlaybackMachine.State.PLAYING, m.state)
    }
}