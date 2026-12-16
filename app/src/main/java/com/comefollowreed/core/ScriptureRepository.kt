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

    /**
     * The chapter page for [citation].
     *
     * [Citation.version] becomes a query parameter: the Joseph Smith Translation
     * is the same pgp/js-m document served with ?version=jst, so without it a JST
     * reference would fetch and read the JS-M History text.
     */
    fun chapterUrl(citation: Citation): String =
        "$BASE_URL/${citation.path}/${citation.chapter}?lang=eng" +
            (citation.version?.let { "&version=$it" } ?: "")

    /** Kept for callers that only have a path and chapter. */
    fun chapterUrl(path: String, chapter: Int): String = "$BASE_URL/$path/$chapter?lang=eng"

    /**
     * The verse number for one <p>, from `data-eng-ref` or the `id="pN"` fallback.
     *
     * `data-eng-ref` is "7:11" - chapter then verse - so the part after the colon
     * is the verse. The id fallback is just the bare number. Both are tried
     * because the site emits one or the other depending on the book.
     */
    internal fun verseNumber(p: org.jsoup.nodes.Element): Int? {
        val ref = p.attr("data-eng-ref")
        if (ref.isNotEmpty()) {
            ref.substringAfter(':', "").trim().toIntOrNull()?.let { return it }
        }
        // id="p11" -> 11. Only accept a purely numeric suffix, so a stray id
        // like "p11-note" cannot be read as verse 11.
        val id = p.attr("id")
        if (!id.startsWith("p")) return null
        val digits = id.substring(1)
        return digits.toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * Parses a chapter page into verse number -> text.
     * Strips verse-number spans, study-note anchors (keeps their text), and
     * footnote markers; collapses whitespace.
     *
     * Verse number comes from `data-eng-ref` where present, falling back to the
     * `id="pN"` attribute. The fallback is not defensive padding - the site is
     * inconsistent about which it emits. Isaiah 7 carries both:
     *   <p class="verse" data-eng-ref="7:1" id="p1">
     * Doctrine and Covenants 110 carries only the id:
     *   <p class="verse" data-aid="128363687" id="p1">
     * Selecting on `p.verse[data-eng-ref]` therefore found D&C's 16 verses and
     * returned none, so a D&C citation was recognised - it got its popup and
     * announcement - and then read nothing.
     */
    fun parseChapter(document: Document): ChapterVerses {
        val verses = mutableMapOf<Int, String>()
        for (p in document.select("p.verse")) {
            val verseNum = verseNumber(p) ?: continue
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
