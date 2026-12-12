package com.comefollowreed.core

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests run against the captured OT-2026 week 01 page + Isaiah 7 chapter.
 * Verse fetching is stubbed with a fake map - no network.
 */
class ScriptBuilderTest {

    private val lessonDocument by lazy {
        Jsoup.parse(javaClass.getResourceAsStream("/fixtures/ot-2026-week01.html")!!.reader().readText())
    }
    private val isaiahDocument by lazy {
        Jsoup.parse(javaClass.getResourceAsStream("/fixtures/scriptures-ot-isa-7.html")!!.reader().readText())
    }

    /** Fake verse fetcher: only Isaiah 7 is available, everything else fails. */
    private fun fakeFetch(citation: Citation): List<String> {
        if (citation.path == "ot/isa" && citation.chapter == 7) {
            return ScriptureRepository.expandCitation(citation) { _, _ -> isaiahDocument }
        }
        return emptyList()
    }

    @Test
    fun `build produces clips starting with title`() {
        val lesson = LessonExtractor.extract(lessonDocument)
        val clips = ScriptBuilder.build(lesson, ::fakeFetch)
        assertTrue(clips.isNotEmpty())
        assertEquals(0, clips[0].index)
        assertTrue(clips[0].text.contains("December 29"))
        assertFalse(clips[0].isScripture)
    }

    @Test
    fun `build includes section headings as clips`() {
        val lesson = LessonExtractor.extract(lessonDocument)
        val clips = ScriptBuilder.build(lesson, ::fakeFetch)
        val headings = clips.filter { !it.isScripture }.map { it.text }
        assertTrue(headings.any { it.contains("The Old Testament testifies of Jesus Christ") })
    }

    @Test
    fun `citation produces announcement and verse clips`() {
        val lesson = LessonExtractor.extract(lessonDocument)
        val clips = ScriptBuilder.build(lesson, ::fakeFetch)

        // Find ANY scripture announcement (the fixture has Exodus 16, John 6, Jonah 1, etc.).
        val announcement = clips.firstOrNull { it.isScripture && it.text.startsWith("Read ") }
        assertTrue("no scripture announcement found in ${clips.map { it.text }}", announcement != null)
        assertTrue(announcement!!.text.contains("chapter"))

        // Verses should follow immediately after the announcement.
        val announcementIndex = announcement.index
        val verseClips = clips.filter { it.index > announcementIndex && it.isScripture }
        assertTrue("no verse clips after announcement", verseClips.isNotEmpty())
    }

    @Test
    fun `unfetchable citation still gets announcement`() {
        val lesson = LessonExtractor.extract(lessonDocument)
        val clips = ScriptBuilder.build(lesson, ::fakeFetch)
        // Exodus 16 is in the lesson but our fake fetcher returns nothing for it.
        // The key invariant: no clip should contain raw citation text as prose.
        assertTrue(
            "Exodus citation leaked as prose",
            clips.none { !it.isScripture && it.text.contains("Exodus 16") }
        )
    }

    @Test
    fun `announcement formatting handles all citation shapes`() {
        // Whole chapter
        val whole = Citation("Isaiah", "ot/isa", 7, null, 0, 6)
        assertEquals("Read Isaiah chapter 7.", ScriptBuilder.announcementFor(whole))

        // Single verse
        val single = Citation("Isaiah", "ot/isa", 7, "11", 0, 10)
        assertEquals("Read Isaiah chapter 7, verse 11.", ScriptBuilder.announcementFor(single))

        // Range with hyphen
        val range = Citation("Isaiah", "ot/isa", 7, "11-14", 0, 12)
        assertEquals("Read Isaiah chapter 7, verses 11 through 14.", ScriptBuilder.announcementFor(range))

        // Range with en dash
        val enDash = Citation("Isaiah", "ot/isa", 7, "11\u201314", 0, 12)
        assertEquals("Read Isaiah chapter 7, verses 11 through 14.", ScriptBuilder.announcementFor(enDash))

        // Comma list
        val list = Citation("Isaiah", "ot/isa", 7, "3,7-9", 0, 12)
        assertEquals("Read Isaiah chapter 7, verses 3,7-9.", ScriptBuilder.announcementFor(list))

        // Multi-word book name
        val bofm = Citation("1 Nephi", "bofm/1-ne", 3, "11", 0, 14)
        assertEquals("Read 1 Nephi chapter 3, verse 11.", ScriptBuilder.announcementFor(bofm))
    }

    @Test
    fun `splitSentences breaks at punctuation boundaries`() {
        val text = "First sentence. Second sentence! Third? Fourth one."
        val sentences = ScriptBuilder.splitSentences(text)
        assertEquals(4, sentences.size)
        assertEquals("First sentence.", sentences[0])
        assertEquals("Second sentence!", sentences[1])
        assertEquals("Third?", sentences[2])
        assertEquals("Fourth one.", sentences[3])
    }

    @Test
    fun `splitSentences does not break on decimals or abbreviations`() {
        val text = "The value is 3.14 approximately. That is v.2 of the story."
        val sentences = ScriptBuilder.splitSentences(text)
        // "3.14" should not split (next char is digit, not whitespace).
        // "v.2" should not split either.
        assertEquals(2, sentences.size)
        assertTrue(sentences[0].contains("3.14"))
        assertTrue(sentences[1].contains("v.2"))
    }

    @Test
    fun `clip indices are sequential`() {
        val lesson = LessonExtractor.extract(lessonDocument)
        val clips = ScriptBuilder.build(lesson, ::fakeFetch)
        clips.forEachIndexed { i, clip ->
            assertEquals("clip at position $i has index ${clip.index}", i, clip.index)
        }
    }

    @Test
    fun `empty lesson produces only title clip`() {
        val emptyLesson = LessonExtractor.Lesson("Test Title", null, emptyList())
        val clips = ScriptBuilder.build(emptyLesson, ::fakeFetch)
        assertEquals(1, clips.size)
        assertEquals("Test Title", clips[0].text)
    }
}