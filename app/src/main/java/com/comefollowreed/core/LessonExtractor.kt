package com.comefollowreed.core

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Extracts the spoken-ready lesson text from a Come, Follow Me weekly page.
 *
 * Page structure (verified against the OT-2026 week 01 fixture):
 *   main
 *     section                      <- one per h3 section
 *       header > h3                <- section heading (may contain an icon img)
 *       p / ul.bullet              <- body blocks; ul > li > p for bullets
 *   h2s ("Ideas for Learning at Home and Church", "Ideas for Teaching Children")
 *   appear inside section headers and mark the group a section belongs to.
 *
 * Deliberate choices:
 *  - Bullet lists are flattened into prose with ". " separators: the TTS reads
 *    them linearly, and keeping list structure would only complicate splicing.
 *  - Images, media duration labels ("0:40"), figure captions, and the "Open PDF"
 *    trailer are stripped - they are visual affordances, not reading material.
 *  - Citation text is preserved VERBATIM (en-dash ranges, comma lists) because
 *    CitationParser consumes it downstream.
 */
object LessonExtractor {

    data class Section(
        val groupTitle: String?,
        val heading: String,
        val bodyText: String,
    )

    data class Lesson(
        val title: String,
        val dateRange: String?,
        val sections: List<Section>,
    )

    fun extract(document: Document): Lesson {
        val title = document.title().trim()
        val dateRange = DATE_RANGE.find(title)?.value

        val sections = mutableListOf<Section>()
        var currentGroup: String? = null

        // Elements the header walk below will claim as sections. The intro pass
        // must not touch these, or the same prose is emitted twice.
        val claimedBySection = mutableSetOf<Element>()
        for (header in document.select("header")) {
            if (header.selectFirst("h3") == null) continue
            header.parent()?.let { parent ->
                parent.children().forEach { child ->
                    if (child.tagName() != "header") claimedBySection.add(child)
                }
            }
        }

        // Capture any body text that appears BEFORE the first <h3> section header.
        // On Come Follow Me pages, the introductory paragraph sits in a
        // <div class="body-block"> right after the <header>, before any <section>.
        // We target these body-block divs and their <p> children explicitly.
        val mainContent = document.selectFirst("#main") ?: document
        val firstH3 = mainContent.selectFirst("h3")
        if (firstH3 != null) {
            val introParts = mutableListOf<String>()

            // Find all <div class="body-block"> elements that appear before the first <h3>.
            // These contain the introductory prose paragraphs.
            val bodyBlocks = mainContent.select("div.body-block")
            for (block in bodyBlocks) {
                if (block.contains(firstH3)) break
                // Skip anything the header walk will claim. The intro used to take
                // every body-block before the first <h3>, and the header walk then
                // took the same blocks again via header.parent() - so the opening
                // prose was emitted twice: once bare as "Introduction", once with
                // its citations spliced. That is the doubled lesson.
                if (block in claimedBySection) continue
                // Get text from each <p> inside the body-block.
                val paragraphs = block.select("p")
                for (p in paragraphs) {
                    if (p.hasClass("reference") || p.hasClass("short-reference")
                        || p.hasClass("title-number")
                    ) continue
                    val text = p.text().trim()
                    if (text.isNotEmpty()) {
                        introParts.add(text)
                    }
                }
                // If no <p> children, use the block's own text.
                if (paragraphs.isEmpty()) {
                    val text = block.text().trim()
                    if (text.isNotEmpty() && !block.hasClass("reference")) {
                        introParts.add(text)
                    }
                }
            }

            // Fallback: if no body-block found, try bare <p> elements before the first <h3>.
            if (introParts.isEmpty()) {
                val allParagraphs = mainContent.select("p")
                for (p in allParagraphs) {
                    if (p === firstH3 || p.contains(firstH3)) break
                    if (p.hasClass("reference") || p.hasClass("short-reference")
                        || p.hasClass("title-number")
                    ) continue
                    // Same guard as the body-block pass: never claim a paragraph
                    // that belongs to a section.
                    if (claimedBySection.any { it.contains(p) }) continue
                    val text = p.text().trim()
                    if (text.length > 40) {
                        introParts.add(text)
                    }
                }
            }

            val introBody = introParts.joinToString("\n").trim()
            if (introBody.isNotEmpty()) {
                sections.add(Section(null, "Introduction", introBody))
            }
        }

        // Walk headers in document order. Group markers are <header> blocks holding
        // an h2 (plus an icon); section headers are <header> blocks holding an h3.
        for (header in document.select("header")) {
            val h2 = header.selectFirst("h2")
            if (h2 != null) {
                currentGroup = h2.text().trim().ifEmpty { null }
                continue
            }
            val h3 = header.selectFirst("h3") ?: continue
            val heading = h3.text().trim().ifEmpty { continue }
            val section = header.parent() ?: continue
            val bodyBlocks = section.children().filter { it.tagName() != "header" }
            val body = bodyBlocks.joinToString("\n") { blockText(it) }
                .trim()
                .ifEmpty { continue }
            sections.add(Section(currentGroup, heading, body))
        }

        return Lesson(title, dateRange, sections)
    }

    /** Plain prose for one body block; bullets are joined into the same paragraph flow. */
    private fun blockText(block: Element): String = when (block.tagName()) {
        "ul", "ol" -> block.select("li").joinToString(" ") { it.text().trim() }
        else -> block.text().trim()
    }

    // The page title leads with the date range, e.g.
    // "December 29–January 4. The First Testament of Jesus Christ: ...".
    //
    // Two real shapes must match:
    //   "December 29–January 4"  (month repeated after the dash)
    //   "Jan 5–11"               (second month omitted - just the end day)
    // so the month after the dash is an optional group, and the separator class
    // covers en dash (U+2013, what the site uses), em dash, and hyphen.
    private val DATE_RANGE = Regex("""[A-Z][a-z]+\.? \d{1,2}\s*[\u2013\u2014-]\s*(?:[A-Z][a-z]+\.? )?\d{1,2}""")
}
