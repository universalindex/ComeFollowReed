package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for ScriptBuilder. The builder is pure - verse text arrives via an
 * injected lambda - so these run with no network and no Android.
 */
class ScriptBuilderTest {

    // Note on Citation.displayName: the parser sets it to the BOOK NAME only
    // ("Isaiah"), not the full "Isaiah 7:11-14" as the field's KDoc suggests.
    // ScriptBuilder.announcementFor() reads the chapter/verse from the numeric
    // fields, so the announcement is still correct - but anything that displays
    // displayName directly would show just the book. Pinned by the tests below.
    private fun citation(
        displayName: String = "Isaiah",
        verses: String? = "11-14",
        chapter: Int = 7,
        path: String = "ot/isa",
    ) = Citation(
        displayName = displayName,
        path = path,
        chapter = chapter,
        verses = verses,
        startIndex = 0,
        endIndex = 0,
    )

    private fun lesson(vararg sections: Pair<String, String>) = LessonExtractor.Lesson(
        title = "Isaiah: The Immanuel Prophecy",
        dateRange = "January 5-11",
        sections = sections.map { (heading, body) ->
            LessonExtractor.Section(groupTitle = null, heading = heading, bodyText = body)
        },
    )

    // --- The clip invariant ---

    @Test
    fun `clip indices are contiguous from zero`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Read Isaiah 7:11-14 for this week."),
        ) { listOf("Verse one.", "Verse two.") }

        assertEquals(clips.indices.toList(), clips.map { it.index })
    }

    @Test
    fun `no clip is empty or blank`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "First sentence. Second sentence! Third?"),
        ) { emptyList() }

        assertTrue(clips.isNotEmpty())
        assertTrue(clips.all { it.text.isNotBlank() })
    }

    @Test
    fun `no clip is pure punctuation`() {
        // Sentence splitting can leave lone "?" or "!" fragments; these must be
        // dropped rather than sent to TTS.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Hello. ? ! ... Okay."),
        ) { emptyList() }

        assertTrue(clips.all { clip -> clip.text.any { it.isLetterOrDigit() } })
    }

    // --- splitSentences ---

    @Test
    fun `splitSentences breaks on period space`() {
        val out = ScriptBuilder.splitSentences("One. Two. Three.")
        assertEquals(listOf("One.", "Two.", "Three."), out)
    }

    @Test
    fun `splitSentences keeps terminal punctuation`() {
        val out = ScriptBuilder.splitSentences("Yes! Really? No.")
        assertEquals(listOf("Yes!", "Really?", "No."), out)
    }

    @Test
    fun `splitSentences does not break on a decimal point`() {
        // "3.14" has no whitespace after the period, so it is not a boundary.
        val out = ScriptBuilder.splitSentences("About 3.14 in total.")
        assertEquals(1, out.size)
    }

    /**
     * Documents a real gap rather than asserting the intended behavior.
     *
     * The comment above splitSentences claims it does not break "in
     * abbreviations like 'v.' or decimals", but the implementation only checks
     * that a period is followed by whitespace or end-of-string. "v. 7:11" has a
     * space after the period, so it splits.
     *
     * The decimal case passes only incidentally (no space after "."). Left as a
     * characterization test: changing this would alter how scripture references
     * are spoken, which needs a listening check, not a green test.
     */
    @Test
    fun `splitSentences currently breaks after an abbreviation period`() {
        val out = ScriptBuilder.splitSentences("See Isaiah v. 7:11 for details.")
        assertEquals(2, out.size)
        assertTrue(out[0].endsWith("v."))
    }

    @Test
    fun `splitSentences handles text with no terminator`() {
        val out = ScriptBuilder.splitSentences("No ending here")
        assertEquals(listOf("No ending here"), out)
    }

    @Test
    fun `splitSentences on empty text yields nothing`() {
        assertTrue(ScriptBuilder.splitSentences("").isEmpty())
        assertTrue(ScriptBuilder.splitSentences("   ").isEmpty())
    }

    // --- Structure ---

    @Test
    fun `title and section headings become clips`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Some prose here."),
        ) { emptyList() }

        assertTrue(clips.any { it.text.contains("Immanuel") })
        assertTrue(clips.any { it.text.contains("Sunday") })
    }

    @Test
    fun `prose clips are not marked as scripture`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Just prose. Nothing scriptural."),
        ) { emptyList() }

        assertTrue(clips.none { it.isScripture })
    }

    // --- Scripture splicing ---

    @Test
    fun `a verse citation splices inline - announce then verses then prose`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 7:11-14 closely."),
        ) { listOf("Ask a sign.", "Ask a second sign.") }

        // Per the spec at the top of ScriptBuilder: a verse-specific citation is
        // announced, its verses are read, then the surrounding prose continues.
        // It is NOT deferred to the end of the section.
        val texts = clips.map { it.text }
        val announceAt = texts.indexOfFirst { it.contains("Read Isaiah") }
        val firstVerseAt = texts.indexOfFirst { it.contains("Ask a sign.") }
        val proseAfterAt = texts.indexOfFirst { it.contains("closely.") }

        assertTrue("expected an inline announcement, got $texts", announceAt >= 0)
        assertTrue("expected the verses to follow the announcement", firstVerseAt > announceAt)
        assertTrue(
            "expected prose to resume after the verses, got $texts",
            proseAfterAt > firstVerseAt,
        )

        // A verse citation must not be announced a second time in a flush block.
        val announcements = clips.count { it.isScripture && it.text.contains("Read Isaiah") }
        assertEquals("verse citation should be announced once", 1, announcements)
    }

    @Test
    fun `a whole chapter citation is deferred to the end of the section`() {
        // "Isaiah 4" with no verse spec parses to verses == null, which is what
        // marks a whole-chapter citation. A bare "chapter 4" is not a citation.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 4 this week."),
        ) { listOf("Blessed are the poor.") }

        val texts = clips.map { it.text }
        val flushAt = texts.indexOfFirst { it.startsWith("Reading scripture") }
        assertTrue("expected a flush block for a whole-chapter citation, got $texts", flushAt >= 0)

        val announceAt = texts.indexOfFirst { it.contains("Read Isaiah") }
        assertTrue("expected an inline announcement too, got $texts", announceAt >= 0)
        assertTrue(
            "the announcement should precede the flush block",
            announceAt < flushAt,
        )

        // The verse text must land in the flush block, after the marker.
        val verseAt = texts.indexOfFirst { it.contains("Blessed are the poor.") }
        assertTrue("verses should follow the flush marker", flushAt < verseAt)
    }

    @Test
    fun `a repeated chapter is read only once`() {
        val clips = ScriptBuilder.build(
            lesson(
                "Sunday" to "Consider Isaiah 7:11. Also Isaiah 7:12 is worth noting.",
            ),
        ) { listOf("Verse text.") }

        // The inline path marks the chapter played, so the second citation in the
        // same chapter does not re-read it.
        val verses = clips.count { it.text == "Verse text." }
        assertEquals("chapter should be read once", 1, verses)
    }

    @Test
    fun `verse clips carry a citation identifying the book`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 7:11-14 this week."),
        ) { listOf("A fetched verse.") }

        // Only clips that actually carry verse text are checked: the section-end
        // flush marker is a generic line with no citation attached by design.
        val verseClips = clips.filter { it.text == "A fetched verse." }
        assertTrue(
            "expected the fetched verse, got ${clips.map { it.text }}",
            verseClips.isNotEmpty(),
        )
        // displayName is the book name, not the full reference - see the note
        // above the citation() helper.
        assertTrue(verseClips.all { it.citation?.displayName == "Isaiah" })
        assertTrue(verseClips.all { it.citation?.chapter == 7 })
        assertTrue(verseClips.all { it.citation?.verses == "11-14" })
    }

    @Test
    fun `announcement spells out chapter and verses even though displayName is just the book`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 7:11-14 this week."),
        ) { listOf("A fetched verse.") }

        assertTrue(
            "announcement should read out chapter and verses, got ${clips.map { it.text }}",
            clips.any { it.text.contains("Read Isaiah chapter 7") && it.text.contains("verses 11 through 14") },
        )
    }

    @Test
    fun `an unfetchable citation still gets its announcement`() {
        // Offline or bad parse: the listener must still learn a reference was
        // skipped, so the announcement clip survives with no verse text.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 7:11-14 closely."),
        ) { emptyList() }

        assertTrue(
            "expected an announcement even with no verses, got ${clips.map { it.text }}",
            clips.any { it.isScripture && it.text.contains("Read") },
        )
    }

    @Test
    fun `prose clips have no citation`() {
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Plain prose only."),
        ) { emptyList() }

        assertTrue(clips.filter { !it.isScripture }.all { it.citation == null })
    }

    // --- Introduction suppression ---

    @Test
    fun `Introduction sections suppress citation splicing`() {
        val clips = ScriptBuilder.build(
            lesson("Introduction" to "Read Isaiah 7:11-14 in this section."),
        ) { listOf("Verse one.") }

        assertTrue(
            "Introduction should not splice scripture, got ${clips.map { it.text }}",
            clips.none { it.isScripture },
        )
    }

    @Test
    fun `Introduction strips parenthetical citations`() {
        val clips = ScriptBuilder.build(
            lesson("Introduction" to "Some prose (Genesis 1:2) right here."),
        ) { emptyList() }

        assertTrue(clips.none { it.text.contains("Genesis") })
    }
}