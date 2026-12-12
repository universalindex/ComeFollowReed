package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CitationParserTest {

    @Test
    fun `simple citations`() {
        val c = CitationParser.findCitations(
            "Ask thee a sign, as in Isaiah 7:11-14, and consider 1 Nephi 3:7."
        )
        assertEquals(2, c.size)

        assertEquals("Isaiah", c[0].displayName)
        assertEquals("ot/isa", c[0].path)
        assertEquals(7, c[0].chapter)
        assertEquals(listOf(11, 12, 13, 14), c[0].expandedVerses())

        assertEquals("1 Nephi", c[1].displayName)
        assertEquals("bofm/1-ne", c[1].path)
        assertEquals(3, c[1].chapter)
        assertEquals(listOf(7), c[1].expandedVerses())
    }

    @Test
    fun `semicolon chapter clauses`() {
        val c = CitationParser.findCitations(
            "See Isaiah 1:16-19, 25-27; 3:10; 4 for context."
        )
        assertEquals(3, c.size)
        assertEquals(1, c[0].chapter)
        assertEquals(listOf(16, 17, 18, 19, 25, 26, 27), c[0].expandedVerses())
        assertEquals(3, c[1].chapter)
        assertEquals(listOf(10), c[1].expandedVerses())
        // bare chapter -> whole chapter read in full
        assertEquals(4, c[2].chapter)
        assertNull(c[2].verses)
        assertNull(c[2].expandedVerses())

        // Every clause has a TIGHT span covering only its own text - a splicer can
        // replace each citation independently without clobbering the others.
        val text = "See Isaiah 1:16-19, 25-27; 3:10; 4 for context."
        assertEquals("Isaiah 1:16-19, 25-27", text.substring(c[0].startIndex, c[0].endIndex))
        assertEquals("3:10", text.substring(c[1].startIndex, c[1].endIndex))
        assertEquals("4", text.substring(c[2].startIndex, c[2].endIndex))
    }

    @Test
    fun `comma boundary between books`() {
        val c = CitationParser.findCitations(
            "Compare Isaiah 4:10, 1 John 3:16 side by side."
        )
        assertEquals(2, c.size)
        assertEquals("Isaiah", c[0].displayName)
        assertEquals(listOf(10), c[0].expandedVerses())
        assertEquals("1 John", c[1].displayName)
        assertEquals("nt/1-jn", c[1].path)
        assertEquals(listOf(16), c[1].expandedVerses())
    }

    @Test
    fun `articles of faith is verse shaped`() {
        val c = CitationParser.findCitations(
            "As taught in Articles of Faith 1, 4, and Joseph Smith-Matthew 1:36."
        )
        assertEquals(2, c.size)
        assertEquals("pgp/a-of-f", c[0].path)
        assertEquals(1, c[0].chapter) // fixed
        // "1, 4," - the trailing comma ends the list because the word "and" follows.
        assertEquals(listOf(1, 4), c[0].expandedVerses())

        assertEquals("pgp/js-m", c[1].path)
        assertEquals(1, c[1].chapter)
        assertEquals(listOf(36), c[1].expandedVerses())
    }

    @Test
    fun `startIndex and endIndex allow splicing`() {
        val text = "Read Genesis 2 and then rest."
        val c = CitationParser.findCitations(text)
        assertEquals(1, c.size)
        assertEquals("Genesis 2", text.substring(c[0].startIndex, c[0].endIndex))
    }

    @Test
    fun `prose without citations yields nothing`() {
        val c = CitationParser.findCitations(
            "The Lord called Samuel again the third time. And he arose and went."
        )
        assertTrue(c.isEmpty())
    }

    @Test
    fun `lowercase prose is not a citation`() {
        // Book matching is case-sensitive: "acts 2" and "mark 5" are ordinary prose,
        // not Genesis 2 / Mark 5. A false positive would corrupt the read-aloud.
        val c = CitationParser.findCitations(
            "He acts 2 times and mark 5 minutes before class."
        )
        assertTrue(c.isEmpty())
    }
}
