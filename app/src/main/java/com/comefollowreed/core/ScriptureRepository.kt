package com.comefollowreed.core

import org.jsoup.nodes.Document

/**
 * Turns a [Citation] into spoken verse text by fetching the chapter page from
 * churchofjesuschrist.org and reading `p.verse[data-eng-ref]` elements.
 *
 * Verse markup (verified against the Isaiah 7 fixture):
 *   <p class="verse" data-eng-ref="7:11" id="p11">
 *     <span class="verse-number">11 </span>Ask thee a sign ...
 *     <a class="study-note-ref" href="...#note12_a">tempt</a>  <- strip the anchor, keep text
 *   </p>
 *
 * The [fetchChapter] function is injected so unit tests can run against captured
 * fixtures with no network. Production wiring (OkHttp/HttpURLConnection + disk
 * cache) plugs in at the call site.
 */
object ScriptureRepository {

    const val BASE_URL = "https://www.churchofjesuschrist.org/study/scriptures"

    /** chapter:verse -> verse text, e.g. 11 -> "Ask thee a sign of the Lord..." */
    typealias ChapterVerses = Map<Int, String>

    fun chapterUrl(path: String, chapter: Int): String = "$BASE_URL/$path/$chapter?lang=eng"

    /**
     * Parses a chapter page into verse number -> text.
     * Strips verse-number spans, study-note anchors (keeps their text), and
     * footnote markers; collapses whitespace.
     */
    fun parseChapter(document: Document): ChapterVerses {
        val verses = mutableMapOf<Int, String>()
        for (p in document.select("p.verse[data-eng-ref]")) {
            val ref = p.attr("data-eng-ref") // "7:11"
            val verseNum = ref.substringAfter(':', "").toIntOrNull() ?: continue
            // Clone so we can mutate without touching the parsed document.
            val copy = p.clone()
            copy.select(".verse-number").remove()
            copy.select(".marker").remove()
            // study-note-ref: unwrap the anchor but keep its text content.
            copy.select("a.study-note-ref").unwrap()
            val text = copy.text().trim().replace(Regex("\\s+"), " ")
            if (text.isNotEmpty()) verses[verseNum] = text
        }
        return verses
    }

    /**
     * Expands a citation into the verse texts it refers to, in citation order.
     * [fetchChapter] returns the parsed chapter page for a path+chapter.
     * A null [Citation.verses] means "whole chapter" - every verse in order.
     * Missing verses are skipped (a bad fetch should not crash the read-aloud).
     */
    fun expandCitation(
        citation: Citation,
        fetchChapter: (path: String, chapter: Int) -> Document?,
    ): List<String> {
        val document = fetchChapter(citation.path, citation.chapter) ?: return emptyList()
        val verses = parseChapter(document)
        val wanted = citation.expandedVerses() ?: verses.keys.sorted()
        return wanted.mapNotNull { verses[it] }
    }
}
