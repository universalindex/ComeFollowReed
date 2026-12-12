package com.comefollowreed.core

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests run against the captured OT-2026 week 01 page - no network in unit tests.
 * Fixture: app/src/test/resources/fixtures/ot-2026-week01.html
 */
class LessonExtractorTest {

    private val document by lazy {
        Jsoup.parse(javaClass.getResourceAsStream("/fixtures/ot-2026-week01.html")!!.reader().readText())
    }

    @Test
    fun `extracts title and date range`() {
        val lesson = LessonExtractor.extract(document)
        assertEquals(
            "December 29–January 4. The First Testament of Jesus Christ: Introduction to the Old Testament",
            lesson.title
        )
        assertEquals("December 29–January 4", lesson.dateRange)
    }

    @Test
    fun `extracts all h3 sections`() {
        val lesson = LessonExtractor.extract(document)
        // The fixture has 7 h3 sections (5 home/church + 2 teaching children + 1 more).
        assertTrue("expected at least 7 sections, got ${lesson.sections.size}", lesson.sections.size >= 7)
        assertTrue(lesson.sections.any { it.heading == "The Old Testament testifies of Jesus Christ." })
        assertTrue(lesson.sections.any { it.heading == "Heavenly Father wants to make covenants with me." })
    }

    @Test
    fun `extracts introduction from body-block on week 3 fixture`() {
        val introDoc = Jsoup.parse(
            javaClass.getResourceAsStream("/fixtures/ot-2026-week03-intro.html")!!.reader().readText()
        )
        val lesson = LessonExtractor.extract(introDoc)
        // The intro paragraph should be captured as an "Introduction" section.
        val intro = lesson.sections.find { it.heading == "Introduction" }
        assertTrue("Expected an Introduction section, got: ${lesson.sections.map { it.heading }}", intro != null)
        assertTrue(
            "Intro should contain the 'Because the world' text, got: ${intro?.bodyText?.take(80)}",
            intro!!.bodyText.contains("Because the world around us")
        )
        assertTrue(
            "Intro should contain the Bible Dictionary reference, got: ${intro.bodyText.takeLast(80)}",
            intro.bodyText.contains("Bible Dictionary")
        )
    }

    @Test
    fun `duplicate h3 titles are kept as distinct sections`() {
        val lesson = LessonExtractor.extract(document)
        val jehovah = lesson.sections.filter { it.heading == "Jesus Christ is Jehovah in the Old Testament." }
        assertEquals(2, jehovah.size)
        // They belong to different groups - group titles disambiguate them.
        assertEquals(2, jehovah.map { it.groupTitle }.distinct().size)
    }

    @Test
    fun `sections are bucketed under h2 groups`() {
        val lesson = LessonExtractor.extract(document)
        val groups = lesson.sections.mapNotNull { it.groupTitle }.distinct()
        assertTrue(groups.contains("Ideas for Learning at Home and Church"))
        assertTrue(groups.contains("Ideas for Teaching Children"))
    }

    @Test
    fun `citation text is preserved verbatim`() {
        val lesson = LessonExtractor.extract(document)
        val manna = lesson.sections.first { it.heading == "The Old Testament testifies of Jesus Christ." }
        // En-dash ranges and comma lists must survive for CitationParser downstream.
        assertTrue(manna.bodyText.contains("Exodus 16:4, 11–15"))
        assertTrue(manna.bodyText.contains("John 6:48"))
        assertTrue(manna.bodyText.contains("Jonah 1:4–17"))
    }

    @Test
    fun `bullet lists are flattened into prose`() {
        val lesson = LessonExtractor.extract(document)
        val section = lesson.sections.first { it.heading == "The Old Testament testifies of Jesus Christ." }
        // "Manna (...)" and "The sacrificial lamb (...)" were separate <li> items;
        // flattened they appear in one body string.
        assertTrue(section.bodyText.contains("Manna"))
        assertTrue(section.bodyText.contains("The sacrificial lamb"))
        assertTrue(section.bodyText.contains("Jonah"))
    }

    @Test
    fun `media duration labels are not spoken text`() {
        val lesson = LessonExtractor.extract(document)
        // "0:40" was an embedded-media duration label in the Jehovah section.
        val jehovah = lesson.sections.first { it.heading == "Jesus Christ is Jehovah in the Old Testament." }
        assertTrue(jehovah.bodyText.contains("The Teachings of Jesus Christ"))
        // The duration itself should not appear as body text.
        assertTrue("duration label leaked into body: ${jehovah.bodyText}", !jehovah.bodyText.contains("0:40"))
    }

    @Test
    fun `minimal html without groups still extracts`() {
        // Explicit en dash (U+2013) - the source file's encoding is not guaranteed
        // across checkouts, and the site itself uses U+2013 in date ranges.
        val html = """
            <html><head><title>Jan 5–11. Moses 1</title></head>
            <body><main>
              <section><header><h3>Moses 1 is God's love story.</h3></header>
                <p>Read Moses 1:39 and ponder it.</p>
              </section>
            </main></body></html>
        """.trimIndent()
        val lesson = LessonExtractor.extract(Jsoup.parse(html))
        assertEquals("Jan 5–11", lesson.dateRange)
        assertEquals(1, lesson.sections.size)
        assertNull(lesson.sections[0].groupTitle)
        assertEquals("Read Moses 1:39 and ponder it.", lesson.sections[0].bodyText)
    }
}
