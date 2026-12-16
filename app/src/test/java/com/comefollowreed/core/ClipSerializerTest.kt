package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ClipSerializer round-trips the disk-cache blob. The regression this guards:
 * the previous inline format dropped Citation on decode, so a warm cache
 * produced scripture clips with a null citation.
 */
class ClipSerializerTest {

    @Test
    fun `citation survives a round trip`() {
        val citation = Citation(
            displayName = "Isaiah 7:11-14",
            path = "ot/isa",
            chapter = 7,
            verses = "11-14",
            startIndex = 42,
            endIndex = 99,
        )
        val clips = listOf(
            ScriptBuilder.Clip(0, "Read Isaiah chapter 7, verses 11 through 14.", true, citation),
            ScriptBuilder.Clip(1, "And behold, a virgin shall conceive.", true, citation),
        )

        val restored = ClipSerializer.deserialize(ClipSerializer.serialize(clips)!!)

        assertEquals(clips.size, restored.size)
        restored.forEachIndexed { i, clip ->
            assertEquals(clips[i].index, clip.index)
            assertEquals(clips[i].text, clip.text)
            assertEquals(clips[i].isScripture, clip.isScripture)
            // The bug: this used to come back null.
            assertEquals(clips[i].citation?.displayName, clip.citation?.displayName)
            assertEquals(clips[i].citation?.path, clip.citation?.path)
            assertEquals(clips[i].citation?.chapter, clip.citation?.chapter)
            assertEquals(clips[i].citation?.verses, clip.citation?.verses)
        }
    }

    @Test
    fun `whole chapter citation round trips with null verses`() {
        val citation = Citation("Isaiah", "ot/isa", 7, null, 0, 10)
        val clips = listOf(ScriptBuilder.Clip(0, "Read Isaiah chapter 7.", true, citation))

        val restored = ClipSerializer.deserialize(ClipSerializer.serialize(clips)!!)

        assertEquals(1, restored.size)
        assertNull(restored[0].citation?.verses)
        assertEquals("Isaiah", restored[0].citation?.displayName)
    }

    @Test
    fun `prose clip with no citation round trips`() {
        val clips = listOf(ScriptBuilder.Clip(0, "Just some lesson prose.", false, null))

        val restored = ClipSerializer.deserialize(ClipSerializer.serialize(clips)!!)

        assertEquals(1, restored.size)
        assertNull(restored[0].citation)
        assertEquals("Just some lesson prose.", restored[0].text)
    }

    @Test
    fun `delimiter characters in text survive a round trip`() {
        // The old `|`-delimited format corrupted on any of these.
        val tricky = "Quote with | pipe and\ttab, plus a\\backslash and ~tilde."
        val clips = listOf(
            ScriptBuilder.Clip(0, tricky, false, null),
            ScriptBuilder.Clip(1, "Second | line", true, Citation("a|b", "ot/isa", 3, "1|2", 0, 5)),
        )

        val restored = ClipSerializer.deserialize(ClipSerializer.serialize(clips)!!)

        assertEquals(2, restored.size)
        assertEquals(tricky, restored[0].text)
        assertEquals("Second | line", restored[1].text)
        assertEquals("a|b", restored[1].citation?.displayName)
        assertEquals("1|2", restored[1].citation?.verses)
    }

    @Test
    fun `multi line text survives a round trip`() {
        val clips = listOf(ScriptBuilder.Clip(0, "line one\nline two\r\nline three", false, null))

        val restored = ClipSerializer.deserialize(ClipSerializer.serialize(clips)!!)

        assertEquals(1, restored.size)
        assertEquals("line one\nline two\r\nline three", restored[0].text)
    }

    @Test
    fun `empty clip list serializes to null so nothing is cached`() {
        assertNull(ClipSerializer.serialize(emptyList()))
    }

    @Test
    fun `stale or corrupt blob decodes to empty rather than throwing`() {
        // Old unversioned format, and garbage.
        assertTrue(ClipSerializer.deserialize("0|true||some text").isEmpty())
        assertTrue(ClipSerializer.deserialize("cfmc-clips-v1\n0\ttrue\t\tx").isEmpty())
        assertTrue(ClipSerializer.deserialize("").isEmpty())
        assertTrue(ClipSerializer.deserialize("cfmc-clips-v2\nnot a valid line").isEmpty())
    }

    @Test
    fun `the blob header carries the builder version`() {
        // The version is the only thing standing between a changed script and a
        // stale cached one. It was left at v3 while the clip list changed, and the
        // old script was replayed verbatim until the user cleared storage.
        val blob = ClipSerializer.serialize(
            listOf(ScriptBuilder.Clip(0, "Just prose.", false, null)),
        )!!

        assertTrue(
            "header must carry BUILDER_VERSION so a bump invalidates old blobs",
            blob.startsWith("cfmc-clips-${ScriptBuilder.BUILDER_VERSION}"),
        )
    }
}
