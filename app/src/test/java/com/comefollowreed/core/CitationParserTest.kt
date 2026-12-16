package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for CitationParser.
 *
 * These pin down behavior that is easy to break and hard to see: citation
 * spans feed ScriptBuilder's splicing, so an off-by-one in startIndex/endIndex
 * silently corrupts the spoken lesson rather than throwing.
 *
 * Note on Citation.displayName: the parser sets it to the BOOK NAME only
 * ("Isaiah", "1 Nephi"), not the full "Isaiah 7:11-14". Chapter and verses
 * live in their own fields.
 */
class CitationParserTest {

    private fun citation(
        displayName: String = "Isaiah",
        path: String = "ot/isa",
        chapter: Int = 7,
        verses: String? = "11-14",
    ) = Citation(
        displayName = displayName,
        path = path,
        chapter = chapter,
        verses = verses,
        startIndex = 0,
        endIndex = 0,
    )

    // --- Basic single citation ---

    @Test
    fun `parses a simple book chapter and verse range`() {
        val found = CitationParser.findCitations("Consider Isaiah 7:11-14 this week.")
        assertEquals(1, found.size)
        val c = found[0]
        assertEquals("Isaiah", c.displayName)
        assertEquals("ot/isa", c.path)
        assertEquals(7, c.chapter)
        assertEquals("11-14", c.verses)
    }

    @Test
    fun `span covers exactly the citation text`() {
        val text = "Consider Isaiah 7:11-14 this week."
        val c = CitationParser.findCitations(text).single()
        assertEquals("Isaiah 7:11-14", text.substring(c.startIndex, c.endIndex))
    }

    @Test
    fun `a bare chapter has null verses meaning read in full`() {
        val c = CitationParser.findCitations("Read Isaiah 4 today.").single()
        assertEquals(4, c.chapter)
        assertNull("bare chapter should have null verses", c.verses)
    }

    // --- Multi-clause ---

    @Test
    fun `semicolon clauses become separate citations`() {
        val found = CitationParser.findCitations("Read Isaiah 1:16-19, 25-27; 3:10; 4 today.")
        assertEquals(3, found.size)
        assertEquals(listOf(1, 3, 4), found.map { it.chapter })
        assertEquals(listOf("16-19,25-27", "10", null), found.map { it.verses })
    }

    @Test
    fun `comma continues a verse list rather than starting a new citation`() {
        // "1:16-19, 25-27" is one citation with two verse ranges, not two.
        val found = CitationParser.findCitations("Read Isaiah 1:16-19, 25-27 today.")
        assertEquals(1, found.size)
        assertEquals("16-19,25-27", found[0].verses)
    }

    @Test
    fun `a comma followed by another book name ends the citation`() {
        val found = CitationParser.findCitations("See Isaiah 4:10, 1 John 3:16 for contrast.")
        assertEquals(2, found.size)
        assertEquals("Isaiah", found[0].displayName)
        assertEquals("1 John", found[1].displayName)
        assertEquals("nt/1-jn", found[1].path)
    }

    @Test
    fun `conjunction clause does not start a citation`() {
        val found = CitationParser.findCitations("Read 1 Nephi 3:11-12 and 2 Nephi 2:27.")
        assertEquals(2, found.size)
        assertEquals("1 Nephi", found[0].displayName)
        assertEquals("2 Nephi", found[1].displayName)
        assertEquals(listOf("11-12", "27"), found.map { it.verses })
    }

    // --- Spans ---

    @Test
    fun `every span is well ordered and inside the text`() {
        val text = "Read Isaiah 1:16-19, 25-27; 3:10; 4 today."
        val found = CitationParser.findCitations(text)
        assertTrue(found.isNotEmpty())
        for (c in found) {
            assertTrue("span must be non-empty", c.endIndex > c.startIndex)
            assertTrue("span must be inside the text", c.endIndex <= text.length)
            // The first clause starts at the book name; later clauses start at
            // their own chapter digits, since the book name was already
            // consumed by clause 1. So the start is a letter or a digit.
            assertTrue(
                "span must start at a letter or digit, got '${text[c.startIndex]}'",
                text[c.startIndex].isLetterOrDigit(),
            )
        }
    }

    @Test
    fun `the first clause span starts at the book name`() {
        val text = "Read Isaiah 1:16-19, 25-27; 3:10; 4 today."
        val first = CitationParser.findCitations(text).first()
        assertTrue(text.substring(first.startIndex, first.endIndex).startsWith("Isaiah"))
    }

    @Test
    fun `a later clause span starts at its chapter digits`() {
        val text = "Read Isaiah 1:16-19, 25-27; 3:10; 4 today."
        val second = CitationParser.findCitations(text)[1]
        assertEquals("3:10", text.substring(second.startIndex, second.endIndex))
    }

    @Test
    fun `spans do not overlap`() {
        // Overlapping spans would make ScriptBuilder's cursor logic skip or
        // double-read text, so this is worth pinning explicitly.
        val text = "Read Isaiah 1:16-19, 25-27; 3:10; 4 today."
        val found = CitationParser.findCitations(text).sortedBy { it.startIndex }
        for (i in 0 until found.size - 1) {
            assertTrue(
                "spans ${found[i]} and ${found[i + 1]} overlap",
                found[i].endIndex <= found[i + 1].startIndex,
            )
        }
    }

    @Test
    fun `spans are returned in ascending order`() {
        val found = CitationParser.findCitations("Read 1 Nephi 3:11-12 and 2 Nephi 2:27.")
        assertEquals(found.map { it.startIndex }, found.map { it.startIndex }.sorted())
    }

    // --- Book families ---

    @Test
    fun `Book of Nephi names keep their leading numeral`() {
        val found = CitationParser.findCitations("Read 1 Nephi 3:11-12 and 2 Nephi 2:27.")
        assertEquals(listOf("1 Nephi", "2 Nephi"), found.map { it.displayName })
        assertEquals(listOf("bofm/1-ne", "bofm/2-ne"), found.map { it.path })
    }

    @Test
    fun `Doctrine and Covenants parses`() {
        val c = CitationParser.findCitations("Consider D&C 101:32-34.").single()
        assertEquals("D&C", c.displayName)
        assertEquals("dc-testament/dc", c.path)
        assertEquals(101, c.chapter)
        assertEquals("32-34", c.verses)
    }

    @Test
    fun `Articles of Faith uses chapter 1 and collects the verse list`() {
        val c = CitationParser.findCitations("See Articles of Faith 1, 4, and 12.").single()
        assertEquals("Articles of Faith", c.displayName)
        assertEquals("pgp/a-of-f", c.path)
        assertEquals(1, c.chapter)
        assertEquals("1,4", c.verses)
    }

    @Test
    fun `Joseph Smith History is recognised`() {
        // JS-H was missing from the book table entirely, so "Joseph Smith History
        // 1:1" was never a citation at all - no popup, no verses.
        val c = CitationParser.findCitations("Read Joseph Smith History 1:68.").single()
        assertEquals("pgp/js-h", c.path)
        assertEquals(1, c.chapter)
        assertEquals("68", c.verses)
        assertNull("JS-H is the default version", c.version)
    }

    @Test
    fun `the JS History abbreviation parses`() {
        val c = CitationParser.findCitations("See JS-H 1:68.").single()
        assertEquals("pgp/js-h", c.path)
    }

    @Test
    fun `the JS Translation selects the jst version`() {
        // The Translation is the same pgp/js-m document served with ?version=jst.
        // Without the version it would fetch and read the History text.
        val c = CitationParser.findCitations("Read Joseph Smith Translation 1:38.").single()
        assertEquals("pgp/js-m", c.path)
        assertEquals(1, c.chapter)
        assertEquals("38", c.verses)
        assertEquals("jst", c.version)
    }

    @Test
    fun `JS-M is the History and carries no version`() {
        val c = CitationParser.findCitations("Read Joseph Smith Matthew 1:1.").single()
        assertEquals("pgp/js-m", c.path)
        assertNull("JS-M must not be confused with the Translation", c.version)
    }

    @Test
    fun `an ordinary citation carries no version`() {
        val c = CitationParser.findCitations("Consider Isaiah 7:11-14.").single()
        assertNull(c.version)
    }

    // --- fullReference ---

    @Test
    fun `fullReference includes chapter and verse range`() {
        val c = citation(displayName = "Isaiah", chapter = 7, verses = "11-14")
        assertEquals("Isaiah 7:11-14", c.fullReference)
    }

    @Test
    fun `fullReference omits verses for a whole chapter`() {
        val c = citation(displayName = "Isaiah", chapter = 4, verses = null)
        assertEquals("Isaiah 4", c.fullReference)
    }

    @Test
    fun `fullReference normalizes spaces in a comma separated verse list`() {
        val c = citation(displayName = "Isaiah", chapter = 1, verses = "16-19,25-27")
        assertEquals("Isaiah 1:16-19, 25-27", c.fullReference)
    }

    @Test
    fun `fullReference keeps the leading numeral on a Book of Mormon name`() {
        val c = citation(displayName = "1 Nephi", path = "bofm/1-ne", chapter = 3, verses = "11-12")
        assertEquals("1 Nephi 3:11-12", c.fullReference)
    }

    @Test
    fun `fullReference drops a blank verse spec`() {
        val c = citation(displayName = "Isaiah", chapter = 4, verses = "")
        assertEquals("Isaiah 4", c.fullReference)
    }

    @Test
    fun `fullReference differs from the bare book name`() {
        // The bug this fixes: displaying displayName alone showed just "Isaiah".
        val c = CitationParser.findCitations("Consider Isaiah 7:11-14 this week.").single()
        assertEquals("Isaiah", c.displayName)
        assertEquals("Isaiah 7:11-14", c.fullReference)
    }

    // --- Negative cases ---

    @Test
    fun `text with no citations yields nothing`() {
        assertTrue(CitationParser.findCitations("No citations here at all.").isEmpty())
    }

    @Test
    fun `empty input yields nothing`() {
        assertTrue(CitationParser.findCitations("").isEmpty())
    }

    @Test
    fun `a book name with no chapter is not a citation`() {
        // "Isaiah" alone must not be treated as a reference.
        assertTrue(CitationParser.findCitations("Isaiah was a prophet.").isEmpty())
    }

    @Test
    fun `a bare number is not a citation`() {
        assertTrue(CitationParser.findCitations("In the year 589 BC.").isEmpty())
    }
}