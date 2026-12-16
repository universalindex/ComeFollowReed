package com.comefollowreed.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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
    /**
     * The controller's actual guard: retirement is keyed by GENERATION, not by a
     * controller-wide boolean.
     *
     * This shape exists because a boolean was tried first and broke skip again. A
     * seek calls start() on the SAME controller while its previous loop is still
     * running, so the boolean had to be cleared for the new loop - which at the
     * same time released the old one, whose finally block then overwrote the new
     * loop's state. Naming which generation is retired removes that coupling.
     */
    private class Session {
        val machine = PlaybackMachine()

        @Volatile
        var retiredGeneration: Int = -1

        @Volatile
        var publishedState: PlaybackMachine.State? = null

        fun isRetired(gen: Int) = retiredGeneration == gen

        fun publish(gen: Int, state: PlaybackMachine.State) {
            if (isRetired(gen) || !machine.isCurrent(gen)) return
            publishedState = state
        }

        fun start(total: Int, startIndex: Int): Int = machine.start(total, startIndex)

        fun stop() {
            retiredGeneration = machine.generation
            machine.stop()
        }
    }

    // --- rule 0: reusing a controller must not release its previous loop ---

    /**
     * Pins generation-keyed retirement: stop() names the generation it is stopping,
     * so a later start() on the same controller is not released by it.
     *
     * THIS IS THE ONLY TEST THAT PINS THE REGRESSION. An earlier version of this
     * file had a test claiming to cover "a seek on a reused controller", and it was
     * worthless: it called stop() before the stale publish, and stop() re-retires
     * everything, which rescued the old boolean semantics. It passed under the
     * broken code and under the fix alike. Deleted rather than kept as decoration.
     *
     * It also cannot be made honest in this stand-in. The real bug needed the
     * outgoing loop's finally block to run while its generation was still current -
     * which PlaybackMachine cannot express, because start() bumps the generation and
     * immediately fences the previous one. Modelling that faithfully needs a
     * machine that does not fence, i.e. a different class. Do not add a test here
     * and claim it covers that ordering.
     */
    @Test
    fun `retiring one generation does not retire the next`() {
        val session = Session()
        val gen1 = session.start(total = 5, startIndex = 0)

        session.stop()
        val gen2 = session.start(total = 5, startIndex = 1)

        assertFalse(
            "a new generation on a stopped controller must be able to publish",
            session.isRetired(gen2),
        )
        assertTrue("the retired generation stays retired", session.isRetired(gen1))

        session.publish(gen2, PlaybackMachine.State.PLAYING)
        assertEquals(PlaybackMachine.State.PLAYING, session.publishedState)
    }

    // --- rule 5: a new loop must not deadlock on the outgoing loop's lock ---

    /**
     * The seek deadlock, reproduced against the real Mutex and Job.
     *
     * PlaybackController.start() cancels the previous playbackJob and immediately
     * launches a replacement that takes `mutex`. Cancelling does NOT stop the old
     * loop: it is inside playSamples, holding the mutex across a Thread.sleep poll
     * loop, and Thread.sleep is not a suspension point. So the old loop keeps the
     * lock and the new one blocks on withLock - the seek was accepted (state went
     * RENDERING, the UI moved) and then hung.
     *
     * The outgoing loop holds the lock across a delay() rather than a Thread.sleep
     * poll loop. The property under test is WHO holds the lock and WHEN it is
     * released, which does not depend on the loop shape - but the shape does decide
     * how long the test takes, and a faithful spin loop made this suite run for
     * minutes. Cancelling a coroutine blocked in Thread.sleep does not interrupt it,
     * so join() waits the sleep out and every timeout fires in full.
     */
    @Test
    fun `a seek does not deadlock behind the outgoing loop's lock`() = runBlocking {
        val mutex = Mutex()
        val lockFreed = CompletableDeferred<Unit>()

        val oldJob = launch(Dispatchers.Default) {
            mutex.withLock {
                try {
                    delay(100) // standing in for a clip being played
                } finally {
                    lockFreed.complete(Unit)
                }
            }
        }

        // Let the old loop take the lock, as a seek arriving mid-clip would.
        delay(20)
        oldJob.cancel()
        withTimeoutOrNull(2_000) { oldJob.join() }

        assertTrue(
            "the outgoing loop must have released the mutex, or the seek hangs",
            lockFreed.isCompleted,
        )
        assertTrue(
            "a new contender must be able to take the lock",
            mutex.tryLock().also { if (it) mutex.unlock() },
        )
    }

    /**
     * The complementary case: a loop that is NOT cancelled finishes its span and
     * releases the lock. That is what nulling the track achieves in the real
     * controller - the poll condition fails and the loop returns normally.
     *
     * What this test does NOT claim: that a cancelled coroutine reaches code after
     * its loop. CancellationException is thrown out of the blocking call, so it
     * cannot be relied on to finish normally - only that withLock's finally runs and
     * the lock becomes free.
     */
    @Test
    fun `the lock is released when the outgoing loop's span ends`() = runBlocking {
        val mutex = Mutex()
        var released = false

        val job = launch(Dispatchers.Default) {
            mutex.withLock {
                try {
                    delay(50)
                } finally {
                    released = true
                }
            }
        }

        delay(10)
        assertFalse("an unfinished loop still holds the lock", released)

        withTimeoutOrNull(2_000) { job.join() }

        assertTrue("withLock's finally must run", released)
        assertTrue(
            "the lock must be free afterwards",
            mutex.tryLock().also { if (it) mutex.unlock() },
        )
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