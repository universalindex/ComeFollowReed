package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
     * Was a characterization test recording that splitSentences DID break after
     * an abbreviation, contradicting its own comment. Fixed now: "v." is in the
     * abbreviation set, so the reference stays in one clip. The decimal case
     * passes because no space follows the period.
     */
    @Test
    fun `splitSentences does not break after an abbreviation period`() {
        val out = ScriptBuilder.splitSentences("See Isaiah v. 7:11 for details.")
        assertEquals(1, out.size)
        assertTrue(out[0].contains("v. 7:11"))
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

        // The chapter is announced ONCE, and that announcement is the inline cue -
        // it sits in the prose where the reference appears, so the listener knows a
        // scripture is coming. The flush block emits VERSES only; announcing there
        // too is what made the pre-refactor build read every chapter twice.
        val announcements = texts.filter { it.contains("Read Isaiah") }
        assertEquals(
            "the chapter should be announced exactly once, got $announcements",
            1,
            announcements.size,
        )
        assertTrue(
            "the announcement should be the inline cue, before the flush, got $texts",
            texts.indexOfFirst { it.contains("Read Isaiah") } < flushAt,
        )

        // The verse text must land in the flush block, after the marker.
        val verseAt = texts.indexOfFirst { it.contains("Blessed are the poor.") }
        assertTrue("verses should follow the flush marker", flushAt < verseAt)

        // And the prose around the reference survives intact.
        val prose = clips.filter { !it.isScripture }.map { it.text }
        assertTrue("prose before the reference, got $prose", prose.any { it.contains("Consider") })
        assertTrue("prose after the reference, got $prose", prose.any { it.contains("this week") })
    }

    @Test
    fun `a bare parenthetical reference is spliced and its verses read`() {
        // Changed behaviour on request: parenthetical references are now read
        // everywhere except the Introduction, not left as literal prose. The old
        // behaviour read "(Isaiah 7:14)" as spoken words, which is not what a
        // listener wants.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "The prophets testified (Isaiah 7:14) of these things."),
        ) { listOf("Verse text.") }

        val texts = clips.map { it.text }

        assertTrue(
            "the reference should be announced, got $texts",
            texts.any { it.contains("Read Isaiah chapter 7") },
        )
        assertTrue(
            "its verses should be read, got $texts",
            texts.contains("Verse text."),
        )

        // The prose survives around it, and the wrapping parens are not read
        // aloud. This is the part the old skip-it-entirely guard was protecting:
        // splicing without cleaning leaves "The prophets testified (" behind.
        val prose = clips.filter { !it.isScripture }.map { it.text }
        assertTrue(
            "no clip should end in a bare open paren, got $prose",
            prose.none { it.trimEnd().endsWith("(") },
        )
        assertTrue(
            "no clip should start with an orphan close paren, got $prose",
            prose.none { it.trimStart().startsWith(")") },
        )
        assertTrue(
            "the parenthetical text itself should not be read as prose, got $prose",
            prose.none { it.contains("(Isaiah") },
        )
    }

    @Test
    fun `the introduction suppresses every parenthetical reference`() {
        // The intro is framing, not scripture study: quoted or not, references
        // are dropped there.
        val clips = ScriptBuilder.build(
            lesson(
                "Introduction" to "This week we read (Isaiah 7:14) and \"behold\" (Genesis 1:2).",
            ),
        ) { listOf("Verse text.") }

        val texts = clips.map { it.text }
        assertTrue(
            "no scripture should be spliced into the intro, got $texts",
            texts.none { it.contains("Read Isaiah") || it.contains("Read Genesis") },
        )
        assertTrue(
            "the prose should survive without parens, got $texts",
            texts.any { it.contains("This week we read") && !it.contains("(") },
        )
    }

    @Test
    fun `a whole-chapter reference is announced once, with its verses`() {
        // The deferral path used to announce the chapter inline AND again in the
        // end-of-section flush, so every whole-chapter reference was read twice:
        // once bare mid-prose, then again with its verses.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 7 this week, and Isaiah 8 too."),
        ) { listOf("Verse text.") }

        val announcements = clips.map { it.text }.filter { it.startsWith("Read Isaiah") }
        assertEquals(
            "each chapter should be announced exactly once, got $announcements",
            listOf("Read Isaiah chapter 7.", "Read Isaiah chapter 8."),
            announcements,
        )

        // And each announcement is actually followed by its verses.
        val verseCount = clips.count { it.text == "Verse text." }
        assertEquals("both chapters should be read", 2, verseCount)
    }

    @Test
    fun `a parenthetical citation after a quote is stripped`() {
        // Here the reference is a source note attached to the quote, not part of
        // the sentence, so reading it aloud interrupts the passage.
        assertEquals(
            "\"I will give a sign\" is the promise.",
            ScriptBuilder.stripParentheticalCitations(
                "\"I will give a sign\" (Isaiah 7:14) is the promise.",
            ),
        )
    }

    @Test
    fun `a non citation paren after a quote is kept`() {
        assertEquals(
            "\"Amazing\" (meaning wonderful) describes it.",
            ScriptBuilder.stripParentheticalCitations(
                "\"Amazing\" (meaning wonderful) describes it.",
            ),
        )
    }

    @Test
    fun `a parenthetical citation after a typographic quote is stripped`() {
        assertEquals(
            "\u201CA sign will come\u201D foretold this.",
            ScriptBuilder.stripParentheticalCitations(
                "\u201CA sign will come\u201D (Isaiah 7:14) foretold this.",
            ),
        )
    }

    @Test
    fun `two verse citations in the same chapter both read their own verses`() {
        // fetchVerses returns only the verses a citation names, so "Isaiah 7:11"
        // and "Isaiah 7:12" are DIFFERENT verses and both must be read. Deduping
        // on chapter here would silently drop verse 12.
        var calls = 0
        val clips = ScriptBuilder.build(
            lesson(
                "Sunday" to "Consider Isaiah 7:11. Also Isaiah 7:12 is worth noting.",
            ),
        ) {
            calls++
            listOf(if (calls == 1) "Verse 11." else "Verse 12.")
        }

        val texts = clips.map { it.text }
        assertTrue("verse 11 should be read, got $texts", texts.contains("Verse 11."))
        assertTrue("verse 12 should be read, got $texts", texts.contains("Verse 12."))
        assertEquals("both citations should fetch", 2, calls)
    }

    @Test
    fun `a repeated whole chapter citation is deferred and read once`() {
        // Whole-chapter citations (no verse spec) DO repeat, so those are the ones
        // worth deduping - and they defer to the end of the section.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "Consider Isaiah 7. Later, Isaiah 7 again."),
        ) { listOf("Chapter text.") }

        val texts = clips.map { it.text }
        val flushAt = texts.indexOfFirst { it.startsWith("Reading scripture") }
        assertTrue("expected a flush block, got $texts", flushAt >= 0)

        val chapterReads = texts.count { it == "Chapter text." }
        assertEquals("whole chapter should be read once", 1, chapterReads)
    }

    @Test
    fun `a whole chapter cited in two sections is read in both`() {
        // Regression test. playedChapters used to span the whole lesson, so the
        // second section's whole-chapter citation was dropped entirely - no
        // announcement, no verses. The reference never reached the script, so it
        // was not merely deferred, it was lost.
        //
        // Deduping is meant to stop the SAME section repeating a chapter, not to
        // stop a later section from citing it again. Each section is a separate
        // h3 in the lesson and the listener has no way to know it was skipped.
        val clips = ScriptBuilder.build(
            lesson(
                "Monday" to "Consider Isaiah 7 this week.",
                "Tuesday" to "Also consider Isaiah 7 again.",
            ),
        ) { listOf("Chapter text.") }

        val texts = clips.map { it.text }
        val announcements = texts.count { it == "Read Isaiah chapter 7." }
        assertEquals(
            "each section citing the chapter should announce it, got $texts",
            2,
            announcements,
        )

        val chapterReads = texts.count { it == "Chapter text." }
        assertEquals(
            "each section citing the chapter should read it, got $texts",
            2,
            chapterReads,
        )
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
    fun `an unfetchable citation fails the build`() {
        // Changed behaviour. This used to emit an announcement with no verses, so
        // the listener heard "Read Isaiah chapter 7, verses 11 through 14" and then
        // nothing - a reference announced and never read. A script that reads less
        // than it should, without saying so, is worse than one that refuses to
        // build. The caller retries the fetch before this is reached; getting here
        // means the scripture genuinely could not be retrieved.
        val error = assertThrows(ScriptBuilder.ScriptureBuildException::class.java) {
            ScriptBuilder.build(
                lesson("Sunday" to "Consider Isaiah 7:11-14 closely."),
            ) { emptyList() }
        }

        assertTrue(
            "the error should name the reference, got '${error.message}'",
            error.message!!.contains("Isaiah 7:11-14"),
        )
    }

    @Test
    fun `an initial does not split a name into two clips`() {
        // Real defect from the Malachi lesson: "Elder Neil L. Andersen's message"
        // was split at the initial into "... search Elder Neil L." and
        // "Andersen's message ...", reading a name as two sentences.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "For more help, you could search Elder Neil L. Andersen's message."),
        ) { emptyList() }

        val prose = clips.filter { !it.isScripture }.map { it.text }
        assertTrue(
            "the name must stay in one clip, got $prose",
            prose.none { it.trimEnd().endsWith("Neil L.") },
        )
        assertTrue(
            "Andersen must not start a clip of its own, got $prose",
            prose.none { it.startsWith("Andersen") },
        )
    }

    @Test
    fun `a month abbreviation does not split a citation`() {
        // "(Liahona, Nov. 2023, 32-35)" was split into "... Nov." and
        // "2023, 32-35), looking for ...".
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "See the message (Liahona, Nov. 2023, 32-35) for more."),
        ) { emptyList() }

        val prose = clips.filter { !it.isScripture }.map { it.text }
        assertTrue(
            "the date must not split after Nov., got $prose",
            prose.none { it.trimEnd().endsWith("Nov.") },
        )
    }

    @Test
    fun `a newline ends a clip rather than being read as part of one`() {
        // LessonExtractor joins bullets with "\n". Without splitting on it the
        // whole list became a single clip with literal newlines in it.
        val clips = ScriptBuilder.build(
            lesson("Sunday" to "First point.\nSecond point.\nThird point."),
        ) { emptyList() }

        // 3 bullets plus the title and the "Sunday" heading, which the builder
        // emits as clips of their own.
        val prose = clips.filter { !it.isScripture }.map { it.text }
        assertEquals(
            "each bullet should be its own clip, got $prose",
            5,
            prose.size,
        )
        assertTrue(
            "no clip may contain a newline, got $prose",
            prose.none { it.contains('\n') || it.contains("\\n") },
        )
        assertTrue(
            "all three bullets should be present, got $prose",
            prose.containsAll(listOf("First point.", "Second point.", "Third point.")),
        )
    }

    @Test
    fun `an unfetchable whole chapter fails the build`() {
        // Same rule for the deferred path: the inline cue must not promise a
        // chapter that the flush then fails to deliver.
        assertThrows(ScriptBuilder.ScriptureBuildException::class.java) {
            ScriptBuilder.build(
                lesson("Sunday" to "Consider Isaiah 4 this week."),
            ) { emptyList() }
        }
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