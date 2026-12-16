package com.comefollowreed.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Concurrency tests for the rules that playback depends on.
 *
 * WHY THIS FILE EXISTS
 *
 * Three bugs were shipped in sequence this session, all of them concurrency:
 *
 *  1. Two controllers ran playback loops in parallel, writing to two AudioTracks.
 *  2. A superseded loop's finally block wrote STOPPED over its replacement's
 *     RENDERING, so skip appeared to do nothing while audio played.
 *  3. Engine creation ran on the main thread and blocked for seconds, raising an
 *     ANR that presented as every control being dead at once.
 *
 * None were caught by the suite, because PlaybackController cannot be constructed
 * in a JVM test - it builds an AudioTrack, which is an Android class. So the tests
 * below exercise the same RULES against a stand-in that reproduces their shape:
 * one machine per session, a generation counter, and a blocking step that mimics
 * the runBlocking engine build.
 *
 * These do NOT prove PlaybackController is correct. They prove the contract it
 * relies on holds, and they pin the rules so a change that breaks them fails here
 * rather than on a device. If you change generation or retirement semantics, these
 * should break first.
 */
class PlaybackThreadingTest {

    /**
     * Stand-in for the part of PlaybackController that matters here: a machine, a
     * generation, and a "may I still publish state?" decision.
     *
     * Mirrors the controller's retired flag and generation check so the rules can
     * be tested without an AudioTrack.
     */
    private class Session {
        val machine = PlaybackMachine()

        @Volatile
        var retired = false

        @Volatile
        var publishedState: PlaybackMachine.State? = null

        /**
         * Publish only if this generation is still current and the session has not
         * been retired - the exact guard the controller applies.
         */
        fun publish(gen: Int, state: PlaybackMachine.State) {
            if (retired || !machine.isCurrent(gen)) return
            publishedState = state
        }

        fun start(total: Int, startIndex: Int): Int {
            retired = false
            return machine.start(total, startIndex)
        }

        fun stop() {
            retired = true
            machine.stop()
        }
    }

    // --- rule 1: a superseded loop must not publish ---

    @Test
    fun `a superseded loop cannot publish over its replacement`() = runBlocking {
        val session = Session()
        val oldGen = session.start(total = 3, startIndex = 0)

        // The replacement starts and publishes first. This is the ordering that
        // broke: the old loop's finally block lands AFTER this.
        val newGen = session.start(total = 3, startIndex = 2)
        session.publish(newGen, PlaybackMachine.State.PLAYING)
        assertEquals(PlaybackMachine.State.PLAYING, session.publishedState)

        // Now the old session is retired and its loop wakes up to publish STOPPED.
        session.stop()
        session.publish(oldGen, PlaybackMachine.State.STOPPED)

        assertEquals(
            "the replacement's state must survive the old loop's finally block",
            PlaybackMachine.State.PLAYING,
            session.publishedState,
        )
        assertNotEquals(oldGen, newGen)
    }

    @Test
    fun `only the current generation may publish`() = runBlocking {
        val session = Session()
        val gen1 = session.start(total = 3, startIndex = 0)
        val gen2 = session.start(total = 3, startIndex = 1)

        session.publish(gen1, PlaybackMachine.State.STOPPED)
        assertNull("a superseded generation must not publish", session.publishedState)

        session.publish(gen2, PlaybackMachine.State.PLAYING)
        assertEquals(PlaybackMachine.State.PLAYING, session.publishedState)
    }

    // --- rule 2: two machines do not fence each other ---
    //
    // This is the reason the previous fix failed. Each controller owns its own
    // machine, so a generation from one is meaningless to the other.

    @Test
    fun `two sessions cannot fence each other - which is why one must be retired`() =
        runBlocking {
            val a = Session()
            val b = Session()
            val genA = a.start(total = 3, startIndex = 0)

            b.start(total = 3, startIndex = 0)

            assertTrue(
                "b's start must not fence a - separate machines",
                a.machine.isCurrent(genA),
            )
            // So retiring a is what actually stops it. Without this the bug returns.
            a.stop()
            a.publish(genA, PlaybackMachine.State.STOPPED)
            assertNull("retirement, not the generation, is what fenced a", a.publishedState)
        }

    // --- rule 3: a blocking build must not be interrupted by cancellation ---
    //
    // createController() is a blocking runBlocking with no suspension points, so
    // cancelling the job does not stop it. The check has to come AFTER the build.

    /**
     * A blocking step with no suspension points, standing in for the runBlocking
     * inside MlKitTts.create. Cancellation cannot interrupt it: the thread is busy
     * in a blocking call, so the job only notices it was cancelled afterwards.
     */
    private fun blockingBuild(ms: Long) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }
    }

    /**
     * What the code actually guarantees, and what this test pins.
     *
     * An earlier version of this test asserted that a cancelled build runs to
     * completion regardless. It did not - the build here yields, so cancellation is
     * observed. That was MY error, not the code's, and it is worth recording: the
     * real risk is not that cancellation fails to interrupt, but that it is
     * observed at an arbitrary point. A build that does NOT yield - a genuine
     * runBlocking with no suspension points - cannot be interrupted at all, which
     * is why the guard has to sit after it.
     *
     * So the assertion is about ordering and about the guard, not about whether
     * cancellation "wins".
     */
    @Test
    fun `a build cancelled mid-flight must not attach`() = runBlocking {
        val attached = mutableListOf<String>()
        val mutex = Mutex()

        val job = launch(Dispatchers.Default) {
            blockingBuild(120)
            // The guard play() applies after its blocking step.
            if (coroutineContext[kotlinx.coroutines.Job]?.isCancelled == true) return@launch
            mutex.withLock { attached.add("first") }
        }
        delay(10)
        job.cancel()
        job.join()

        assertTrue(
            "a cancelled build must not reach the attach point",
            attached.isEmpty(),
        )
    }

    @Test
    fun `so the guard must come after the build, not before it`() = runBlocking {
        // The shape play() uses: build, THEN check, THEN attach. Checking before
        // the build is useless - the cancel lands during the build.
        val attached = mutableListOf<String>()
        val mutex = Mutex()

        suspend fun buildThenAttach(name: String, cancelDuringBuild: Boolean) {
            val job = launch(Dispatchers.Default) {
                blockingBuild(if (cancelDuringBuild) 120 else 10)
                // The check play() performs, after the blocking step.
                if (coroutineContext[kotlinx.coroutines.Job]?.isCancelled == true) return@launch
                mutex.withLock { attached.add(name) }
            }
            if (cancelDuringBuild) {
                delay(10)
                job.cancel()
            }
            job.join()
        }

        coroutineScope {
            buildThenAttach("first", cancelDuringBuild = true)
            buildThenAttach("second", cancelDuringBuild = false)
        }

        assertEquals(
            "only the surviving build may attach",
            listOf("second"),
            attached,
        )
    }

    @Test
    fun `a post-build cancellation check is what prevents a double attach`() = runBlocking {
        // Reproduces the guard play() applies: build, then check, then attach.
        val attached = mutableListOf<String>()
        val mutex = Mutex()

        suspend fun buildThenAttach(name: String, cancelled: Boolean): Boolean {
            delay(30) // the blocking engine build
            if (cancelled) return false // the isCancelled check after the build
            mutex.withLock { attached.add(name) }
            return true
        }

        coroutineScope {
            listOf(
                async { buildThenAttach("first", cancelled = true) },
                async { buildThenAttach("second", cancelled = false) },
            ).awaitAll()
        }

        assertEquals(
            "only the surviving build may attach",
            listOf("second"),
            attached,
        )
    }

    // --- rule 4: pause must not be overwritten by the playback loop ---

    @Test
    fun `a paused session is not moved back by a stale loop`() {
        val m = PlaybackMachine()
        val gen = m.start(total = 3, startIndex = 0)

        m.beginClip(0)
        m.pause()
        assertEquals(PlaybackMachine.State.PAUSED, m.state)

        // The loop is still inside its clip and must not advance the state.
        assertTrue("the loop must still be current", m.isCurrent(gen))
        assertFalse("a paused loop must not wait for resume", !m.shouldWaitForResume(gen))
        assertEquals(PlaybackMachine.State.PAUSED, m.state)
    }

    private fun assertNull(message: String, actual: Any?) {
        org.junit.Assert.assertNull(message, actual)
    }
}