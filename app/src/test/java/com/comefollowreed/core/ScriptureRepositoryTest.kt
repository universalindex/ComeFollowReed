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

    /**
     * Doctrine and Covenants 110, captured from the live site.
     *
     * Kept as a fixture because this page is the one that broke. It marks its
     * verses with id="pN" only - there is no data-eng-ref anywhere on it - so a
     * parser selecting on p.verse[data-eng-ref] found 0 verses on a page that
     * returned HTTP 200 with all 16 verses present.
     */
    private val dcDocument by lazy {
        Jsoup.parse(javaClass.getResourceAsStream("/fixtures/scriptures-dc-testament-dc-110.html")!!.reader().readText())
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
    fun `parses D&C verses that carry no data-eng-ref`() {
        // The regression. D&C 110 marks verses with id="pN" and has no
        // data-eng-ref at all, so selecting on p.verse[data-eng-ref] returned
        // nothing: a D&C citation was recognised - it got its popup and its
        // announcement - and then read no verses.
        val verses = ScriptureRepository.parseChapter(dcDocument)

        assertEquals("D&C 110 has 16 verses", 16, verses.size)
        assertTrue("verse 1 should be present", verses.containsKey(1))
        assertTrue("verse 13 should be present", verses.containsKey(13))
        assertTrue("verse 16 should be present", verses.containsKey(16))

        // And the text is real verse text, not markup or an empty string.
        val v1 = verses[1].orEmpty()
        assertTrue(
            "verse 1 should be readable text, got '$v1'",
            v1.contains("veil") || v1.contains("minds"),
        )
    }

    @Test
    fun `expanding a D&C citation yields its verses`() {
        // End to end through expandCitation, which is what the app calls.
        val citation = Citation(
            displayName = "Doctrine and Covenants",
            path = "dc-testament/dc",
            chapter = 110,
            verses = "13-16",
            startIndex = 0,
            endIndex = 0,
        )
        val verses = ScriptureRepository.expandCitation(citation) { _, _ -> dcDocument }

        assertEquals("D&C 110:13-16 is four verses", 4, verses.size)
        assertTrue(verses.none { it.isBlank() })
    }

    @Test
    fun `a JST citation selects the translation version`() {
        val citation = Citation(
            displayName = "Joseph Smith Translation",
            path = "pgp/js-m",
            chapter = 1,
            verses = "1-3",
            startIndex = 0,
            endIndex = 0,
            version = "jst",
        )
        assertEquals(
            "the version must reach the URL, or the wrong scripture is read",
            "https://www.churchofjesuschrist.org/study/scriptures/pgp/js-m/1?lang=eng&version=jst",
            ScriptureRepository.chapterUrl(citation),
        )
    }

    @Test
    fun `a citation with no version builds a plain url`() {
        val citation = Citation(
            displayName = "Isaiah", path = "ot/isa", chapter = 7,
            verses = "11", startIndex = 0, endIndex = 0,
        )
        assertEquals(
            "https://www.churchofjesuschrist.org/study/scriptures/ot/isa/7?lang=eng",
            ScriptureRepository.chapterUrl(citation),
        )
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
