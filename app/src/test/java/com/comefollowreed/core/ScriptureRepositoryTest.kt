package com.comefollowreed.core

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests run against the captured Isaiah 7 chapter page - no network. */
class ScriptureRepositoryTest {

    private val document by lazy {
        Jsoup.parse(javaClass.getResourceAsStream("/fixtures/scriptures-ot-isa-7.html")!!.reader().readText())
    }

    @Test
    fun `chapter url is built from path and chapter`() {
        assertEquals(
            "https://www.churchofjesuschrist.org/study/scriptures/ot/isa/7?lang=eng",
            ScriptureRepository.chapterUrl("ot/isa", 7)
        )
    }

    @Test
    fun `parses all 25 verses of Isaiah 7`() {
        val verses = ScriptureRepository.parseChapter(document)
        assertEquals(25, verses.size)
        assertTrue(verses.containsKey(11))
        assertTrue(verses.containsKey(14))
    }

    @Test
    fun `verse text has no verse numbers or footnote markers`() {
        val verses = ScriptureRepository.parseChapter(document)
        val v11 = verses.getValue(11)
        // No leading "11" verse number, no footnote marker letters.
        assertTrue("verse 11 leaked markup: $v11", !v11.startsWith("11"))
        assertTrue(v11.contains("Ask thee a sign"))
        // Verse 12 contains a study-note anchor around "tempt" - text must survive,
        // the anchor and marker must not.
        val v12 = verses.getValue(12)
        assertTrue(v12.contains("tempt"))
        assertTrue("verse 12 leaked note marker: $v12", !v12.contains("note12"))
    }

    @Test
    fun `expandCitation returns verses in citation order`() {
        val citation = Citation(
            displayName = "Isaiah 7:11-14",
            path = "ot/isa",
            chapter = 7,
            verses = "11-14",
            startIndex = 0,
            endIndex = 12,
        )
        val texts = ScriptureRepository.expandCitation(citation) { _, _ -> document }
        assertEquals(4, texts.size)
        assertTrue(texts[0].contains("Ask thee a sign"))
        assertTrue(texts[3].contains("Immanuel") || texts[3].contains("virgin"))
    }

    @Test
    fun `expandCitation skips missing verses gracefully`() {
        val citation = Citation(
            displayName = "Isaiah 7:99",
            path = "ot/isa",
            chapter = 7,
            verses = "99",
            startIndex = 0,
            endIndex = 10,
        )
        val texts = ScriptureRepository.expandCitation(citation) { _, _ -> document }
        assertTrue(texts.isEmpty())
    }

    @Test
    fun `expandCitation handles whole-chapter citation`() {
        val citation = Citation(
            displayName = "Isaiah 7",
            path = "ot/isa",
            chapter = 7,
            verses = null, // whole chapter
            startIndex = 0,
            endIndex = 9,
        )
        val texts = ScriptureRepository.expandCitation(citation) { _, _ -> document }
        assertEquals(25, texts.size)
    }

    @Test
    fun `expandCitation returns empty when fetch fails`() {
        val citation = Citation(
            displayName = "Isaiah 7:11",
            path = "ot/isa",
            chapter = 7,
            verses = "11",
            startIndex = 0,
            endIndex = 10,
        )
        val texts = ScriptureRepository.expandCitation(citation) { _, _ -> null }
        assertTrue(texts.isEmpty())
    }
}
