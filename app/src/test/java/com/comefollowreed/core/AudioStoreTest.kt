package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store() = AudioStore(tmp.root, 24_000, "test")

    @Test
    fun `a clip is found by its own text`() {
        val s = store()
        s.writeClip("week1", "Hello world.", floatArrayOf(0.1f, 0.2f))

        assertTrue(s.hasClip("week1", "Hello world."))

        // The round trip scales by PLAYBACK_GAIN, so compare against that rather
        // than the raw input.
        val read = s.readClip("week1", "Hello world.")!!
        assertEquals(2, read.size)
        assertEquals(0.1f * PcmCodec.PLAYBACK_GAIN, read[0], 1e-4f)
        assertEquals(0.2f * PcmCodec.PLAYBACK_GAIN, read[1], 1e-4f)
    }

    @Test
    fun `audio for one text is never returned for a different text`() {
        // The regression this whole design exists for: clips used to be keyed by
        // INDEX, so a changed script replayed the old script's audio at the new
        // positions - the lesson read, then stale clips played at the end.
        val s = store()
        s.writeClip("week1", "First sentence.", floatArrayOf(0.5f))

        assertFalse(s.hasClip("week1", "Different sentence."))
        assertNull(s.readClip("week1", "Different sentence."))
    }

    @Test
    fun `the same text in a different week is not shared`() {
        val s = store()
        s.writeClip("week1", "Same text.", floatArrayOf(0.5f))

        assertFalse(s.hasClip("week2", "Same text."))
    }

    @Test
    fun `cachedClipCount counts only clips the current script needs`() {
        val s = store()
        s.writeClip("week1", "A.", floatArrayOf(0.1f))
        s.writeClip("week1", "B.", floatArrayOf(0.1f))

        // Script now has A and C: B is stale and must not be counted.
        assertEquals(1, s.cachedClipCount("week1", listOf("A.", "C.")))
        assertFalse(s.isFullyCached("week1", listOf("A.", "C.")))
    }

    @Test
    fun `pruneTo removes clips no longer in the script`() {
        val s = store()
        s.writeClip("week1", "Keep.", floatArrayOf(0.1f))
        s.writeClip("week1", "Drop.", floatArrayOf(0.1f))
        assertEquals(2, s.renderedClipCount("week1"))

        val removed = s.pruneTo("week1", listOf("Keep."))

        assertEquals(1, removed)
        assertEquals(1, s.renderedClipCount("week1"))
        assertTrue(s.hasClip("week1", "Keep."))
        assertFalse(s.hasClip("week1", "Drop."))
    }

    @Test
    fun `pruneTo reclaims temp files left by a crashed write`() {
        val s = store()
        s.writeClip("week1", "Keep.", floatArrayOf(0.1f))
        val dir = s.directoryFor("week1")
        dir.mkdirs()

        // Simulate a crash mid-write: .tmp siblings that never got renamed.
        java.io.File(dir, "${AudioStore.clipKey("Keep.")}.pcm.tmp").writeBytes(byteArrayOf(1))
        java.io.File(dir, "${AudioStore.clipKey("Drop.")}.pcm.tmp").writeBytes(byteArrayOf(1))

        s.pruneTo("week1", listOf("Keep."))

        // A temp file for a KEPT clip survives; one for a dropped clip is reclaimed.
        assertTrue(java.io.File(dir, "${AudioStore.clipKey("Keep.")}.pcm.tmp").exists())
        assertFalse(java.io.File(dir, "${AudioStore.clipKey("Drop.")}.pcm.tmp").exists())
    }

    @Test
    fun `querying cache state does not create directories`() {
        val s = store()
        s.cachedClipCount("never-prepared", listOf("A."))
        s.hasClip("never-prepared", "A.")
        s.readClip("never-prepared", "A.")

        assertFalse(
            "a read must not create the week directory",
            s.directoryFor("never-prepared").exists(),
        )
    }

    @Test
    fun `clipKey is stable and distinguishes different text`() {
        assertEquals(AudioStore.clipKey("Hello"), AudioStore.clipKey("Hello"))
        assertTrue(AudioStore.clipKey("Hello") != AudioStore.clipKey("hello"))
    }
}