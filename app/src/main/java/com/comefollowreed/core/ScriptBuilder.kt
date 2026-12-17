package com.comefollowreed.core

/**
 * Turns a [LessonExtractor.Lesson] into the ordered list of clips to speak.
 *
 * Rules (from the app spec):
 *  - Lesson prose is read as-is, split at sentence boundaries so each clip is
 *    a reasonable TTS unit (Kokoro is configured with maxNumSentences = 1).
 *  - A citation naming specific VERSES is announced and read INLINE, where it
 *    appears in the prose.
 *  - A citation naming a WHOLE CHAPTER (no verse spec) is DEFERRED to the end of
 *    its section - one Section is one h3 heading - and announced once, in the
 *    flush. Reading a whole chapter mid-sentence pulls the listener out of the
 *    lesson.
 *  - A citation whose verses cannot be fetched FAILS THE BUILD. It is not
 *    announced-then-skipped, and it is not silently dropped: a lesson that reads
 *    less than it should, without saying so, is worse than one that refuses to
 *    build. [fetchVerses] is retried by the caller before this is reached, so
 *    reaching the throw means the scripture genuinely could not be retrieved.
 *
 * The builder is pure: verse text arrives via the injected fetchVerses lambda,
 * so unit tests run against fixtures with no network.
 */
object ScriptBuilder {

    /**
     * A scripture reference in the lesson could not be read.
     *
     * Thrown rather than logged-and-skipped so the caller can show a build
     * failure and refuse to publish a half-built script.
     */
    class ScriptureBuildException(message: String) : Exception(message)

    /**
     * Identifies this builder's OUTPUT RULES. Bump it whenever [build] changes
     * what it emits - ordering, wording, which clips are produced.
     *
     * It lives here rather than in the serializer because this is the code whose
     * output it governs: the person changing these rules is reading this file.
     *
     * The script cache is keyed on this, and a cached script is replayed
     * verbatim. Forgetting to bump it serves the previous build's script - which
     * is how a duplicate whole-chapter announcement survived a rebuild until the
     * user cleared storage.
     *
     *  - v3: verse-specific citations spliced inline; only whole chapters defer.
     *  - v4: whole-chapter citations no longer announced inline. The deferral
     *    branch announced AND the end-of-section flush announced, so every
     *    whole-chapter reference was read twice.
     *  - v5: parenthetical references outside the Introduction are spliced and
     *    read instead of being left as literal prose, and the wrapping parens are
     *    trimmed from the prose around them. Changes which clips are produced, so
     *    a cached v4 script would keep replaying the old output.
     *  - v6: a whole-chapter citation is announced inline where it appears, and its
     *    verses are still read only once, in the end-of-section flush. v4 removed
     *    the inline announcement along with the inline verses, which left the prose
     *    running past the reference with no cue at all. Changes which clips are
     *    produced, so the cache key has to move again.
     *  - v7: a citation whose verses cannot be fetched fails the build instead of
     *    being announced with nothing after it. Also, a whole chapter's verses are
     *    fetched when the citation is seen rather than at the flush, so the inline
     *    cue and the verses cannot disagree. Changes which clips are produced.
     */
    const val BUILDER_VERSION = "v7"

    /** One speakable unit. [index] is its position in the final script. */
    data class Clip(
        val index: Int,
        val text: String,
        /** True for citation announcements and verse readings, false for lesson prose. */
        val isScripture: Boolean,
        /** For scripture clips: the citation display name, e.g. "Isaiah 7:11-14". */
        val citation: Citation?,
    )

    /**
     * Builds the clip list for [lesson].
     *
     * [fetchVerses] maps a citation to its verse texts in order; empty list =
     * fetch failed or no verses matched.
     */
    fun build(
        lesson: LessonExtractor.Lesson,
        fetchVerses: (Citation) -> List<String>,
    ): List<Clip> {
        val clips = mutableListOf<Clip>()
        var index = 0

        fun add(text: String, isScripture: Boolean, citation: Citation? = null) {
            val trimmed = text.trim()
            // Discard chunks with no meaningful content (lone "?", "!", stray
            // punctuation left over from sentence splitting).
            if (trimmed.any { it.isLetterOrDigit() }) {
                clips.add(Clip(index++, trimmed, isScripture, citation))
            }
        }

        // Prose is split into sentences so each clip is a natural TTS unit and
        // the progress bar advances per-sentence rather than per-paragraph.
        //
        // Callers pass already-cleaned text: parenthetical references are stripped
        // from the whole section body before citation parsing, not here. Stripping
        // per-fragment broke on unbalanced parens left by the citation split.
        fun addProse(text: String) {
            for (sentence in splitSentences(text)) {
                add(sentence, isScripture = false)
            }
        }

        // Opening: title + date range gives the listener context.
        add(lesson.title, isScripture = false)

        // Track full-chapter citations already played WITHIN THE CURRENT SECTION.
        //
        // Reset per section on purpose. This used to span the whole lesson, so a
        // chapter cited in two sections was read only the first time - the second
        // section produced no announcement and no verses at all. That is the
        // "citations are missing entirely" symptom: the reference never reached the
        // script, so it was not merely deferred to the end.
        //
        // Deduping exists to stop one section reading the same chapter twice, which
        // is all deferredCitations already does. A later section citing it again is
        // a new reference in a new h3 and must be read.
        // Process each section individually. ONLY WHOLE-CHAPTER citations defer to
        // the end of each <h3> section - one Section is one heading, so this is
        // "just before the next heading". Citations naming specific verses are
        // spliced inline instead.
        for (section in lesson.sections) {
            // Per section: see the note at the declaration of playedChapters.
            val playedChapters = mutableSetOf<String>()

            add(section.heading, isScripture = false)

            // Introduction sections: read prose only. Every parenthetical
            // reference is dropped here - quoted or not - because the intro is
            // framing, not scripture study.
            if (section.heading == "Introduction") {
                addProse(stripParentheticalCitations(section.bodyText, onlyAfterQuote = false))
                continue
            }

            // Whole-chapter citations held back until the end of the section, each
            // paired with the verses already fetched for it. Carrying the verses here
            // rather than a bare Citation means the flush cannot fail independently
            // of the inline announcement.
            val deferredCitations = mutableListOf<Pair<Citation, List<String>>>()

            // Strip quote-attached parentheticals BEFORE parsing, then parse the
            // cleaned text so citation indices line up with what is sliced.
            // Stripping afterwards ran on the fragments BETWEEN citations, which
            // have unbalanced parens.
            val body = stripParentheticalCitations(section.bodyText)

            // Parenthetical citations are SPLICED like any other. They used to be
            // left in the prose and skipped here, so "(Isaiah 7:14)" was read as
            // literal words - "open parenthesis Isaiah seven" - instead of being
            // announced with its verses. The Introduction is the exception, and it
            // is handled above by stripping every parenthetical before this point.
            var cursor = 0
            for (citation in CitationParser.findCitations(body)) {
                if (citation.startIndex < cursor || citation.endIndex <= citation.startIndex) continue

                // Drop the parens that wrapped this citation before slicing the
                // prose. Without this the sentence is cut at the citation and the
                // fragment ends in a bare "(": "The prophets testified (" followed
                // by ") of these things.". That is what the skip-it-entirely guard
                // was avoiding, and deleting the guard without this split the prose
                // in a new way.
                val proseEnd = stripTrailingOpenParen(body, citation.startIndex)
                addProse(body.substring(cursor, proseEnd))
                cursor = skipClosingParen(body, citation.endIndex)

                val chapterKey = "${citation.path}/${citation.chapter}"

                // A whole-chapter citation (no verse spec) DEFERS its verses to the
                // end of the section - one Section is one h3 heading, so the
                // scripture plays as a block just before the next heading rather
                // than pulling the listener out of the lesson mid-sentence.
                //
                // But it is ANNOUNCED here, inline. Without that cue the prose runs
                // straight past the reference with no indication that one exists, and
                // the verses turn up later in a block the listener cannot connect to
                // anything. The announcement is a signpost, not a duplicate: the
                // verses are still only read once, in the flush.
                //
                // This is the one thing the pre-refactor code got right and v4 threw
                // away with the rest of the duplicate. v4 removed BOTH the inline
                // announcement and the inline verses; only the verses were the
                // problem.
                if (citation.verses == null) {
                    if (!playedChapters.contains(chapterKey)
                        && deferredCitations.none { "${it.first.path}/${it.first.chapter}" == chapterKey }
                    ) {
                        // Fetch NOW rather than at the flush. The announcement goes
                        // out inline but the verses play at the end of the section, so
                        // deferring the fetch meant a second, independent network call
                        // whose failure would leave the cue promising a chapter that
                        // never arrived. Fetching once here keeps the cue and the
                        // verses tied to the same outcome.
                        val chapterVerses = fetchVerses(citation)
                        if (chapterVerses.isEmpty()) {
                            throw ScriptureBuildException(
                                "Could not fetch ${citation.fullReference}. " +
                                    "Check the connection and build again.",
                            )
                        }
                        deferredCitations.add(citation to chapterVerses)
                        add(announcementFor(citation), isScripture = true, citation = citation)
                    }
                    continue
                }

                // A verse-specific citation splices inline: announce it, read its
                // verses, then carry on with the prose. Deferring these too read
                // every scripture at the end of the section, which is not wanted.
                //
                // No dedup here on purpose. fetchVerses returns only the verses
                // this citation names (ScriptureRepository.expandCitation honours
                // Citation.verses), so "Isaiah 7:11" and "Isaiah 7:12" are different
                // verses and both must be read. playedChapters guards whole-chapter
                // reads, which do repeat - see the branch above.
                //
                // A failed fetch is a BUILD FAILURE, not a silent skip. Announcing
                // unconditionally meant a failed fetch produced "Read Isaiah chapter
                // 7, verses 6 through 14" followed by NOTHING, and deferring the
                // announcement meant the opposite - prose that ran past a reference
                // with no cue. Both are wrong, and both hid the real problem: the
                // scripture was not there. Throwing surfaces it as a build error the
                // user can act on instead of a lesson that quietly reads less.
                val verses = fetchVerses(citation)
                if (verses.isEmpty()) {
                    throw ScriptureBuildException(
                        "Could not fetch ${citation.fullReference}. " +
                            "Check the connection and build again.",
                    )
                }
                add(announcementFor(citation), isScripture = true, citation = citation)
                for (verse in verses) {
                    add(verse, isScripture = true, citation = citation)
                }
            }
            addProse(body.substring(cursor))

            // Flush deferred whole-chapter citations at the end of this section.
            //
            // NO announcement here - the reference was already announced inline where
            // it appeared, and announcing again would read every chapter twice. The
            // verses are the only thing this block emits.
            if (deferredCitations.isNotEmpty()) {
                add("Reading scripture referenced in this section.", isScripture = true)
                for (deferred in deferredCitations) {
                    val citation = deferred.first
                    val verses = deferred.second
                    for (verse in verses) {
                        add(verse, isScripture = true, citation = citation)
                    }
                    playedChapters.add("${citation.path}/${citation.chapter}")
                }
            }
        }

        return clips
    }

    /**
     * "Isaiah 7:11-14" -> "Read Isaiah chapter 7, verses 11 through 14."
     * Whole chapter -> "Read Isaiah chapter 7."
     * Single verse  -> "Read Isaiah chapter 7, verse 11."
     *
     * The book name is everything before the chapter number. displayName holds
     * only the book name as it appeared in the text - "Isaiah", or "1 Nephi"
     * with its leading numeral - NOT the full "Isaiah 7:11-14". The chapter and
     * verses come from Citation.chapter / Citation.verses, so stripping from the
     * last space followed by a digit is a no-op for a bare book name but keeps
     * "1 Nephi" intact if a fuller form is ever passed in.
     */
    fun announcementFor(citation: Citation): String {
        val display = citation.displayName
        // Find the last space that is followed (anywhere later) by a digit.
        // This handles "1 Nephi 3:11" (keep "1 Nephi") vs "Isaiah 7:11" (keep "Isaiah").
        var bookEnd = -1
        for (i in display.indices) {
            if (display[i] == ' ' && display.indexOfNextDigit(i + 1) >= 0) {
                bookEnd = i
            }
        }
        val book = if (bookEnd > 0) display.substring(0, bookEnd).trim() else display.trim()
        val chapter = citation.chapter
        val verses = citation.verses
        return when {
            verses == null -> "Read $book chapter $chapter."
            verses.contains(',') -> "Read $book chapter $chapter, verses $verses."
            verses.contains('-') || verses.contains('\u2013') -> {
                val parts = verses.split('-', '\u2013')
                val first = parts.getOrNull(0)?.trim()
                val last = parts.getOrNull(1)?.trim()
                if (first != null && last != null) {
                    "Read $book chapter $chapter, verses $first through $last."
                } else {
                    "Read $book chapter $chapter, verse $verses."
                }
            }
            else -> "Read $book chapter $chapter, verse $verses."
        }
    }

    /**
     * Trims whitespace and a trailing "(" from the prose that precedes a spliced
     * citation.
     *
     * "The prophets testified (Isaiah 7:14) of these things." - splicing at the
     * citation would leave "The prophets testified (" as a clip. The bare paren is
     * not something to read aloud.
     */
    private fun stripTrailingOpenParen(text: String, citationStart: Int): Int {
        var end = citationStart
        while (end > 0 && text[end - 1].isWhitespace()) end--
        if (end > 0 && text[end - 1] == '(') end--
        return end
    }

    /**
     * Skips a ")" immediately after a spliced citation, so the prose that follows
     * does not begin with the orphaned close of a parenthetical.
     */
    private fun skipClosingParen(text: String, citationEnd: Int): Int {
        var i = citationEnd
        while (i < text.length && text[i].isWhitespace()) i++
        if (i < text.length && text[i] == ')') i++
        // Also drop whitespace left behind before the next word.
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    /** Returns the index of the first digit at or after [from], or -1. */
    private fun String.indexOfNextDigit(from: Int): Int {
        for (i in from until length) {
            if (this[i].isDigit()) return i
        }
        return -1
    }

    /**
     * Strips a parenthetical citation ONLY when it follows a quotation mark, as
     * in: "...the promised seed" (Isaiah 7:14).
     *
     * A bare parenthetical - The prophets testified (Isaiah 7:14) of these things.
     * - is left alone, because the parser reads that reference inline and dropping
     * it here would lose the scripture entirely.
     *
     * The quoted case is different: the reference is a source note attached to the
     * quote, not part of the sentence, so reading it aloud interrupts the passage.
     *
     * Handles " ' and the typographic close quotes U+201D / U+2019.
     */
    /**
     * @param onlyAfterQuote when true (default), only a parenthetical that follows
     *   a closing quote is removed. When false, EVERY parenthetical citation is
     *   removed - used for the Introduction, which suppresses references entirely.
     */
    fun stripParentheticalCitations(text: String, onlyAfterQuote: Boolean = true): String {
        val result = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '(') {
                // Find the matching closing paren.
                var depth = 1
                var j = i + 1
                while (j < text.length && depth > 0) {
                    if (text[j] == '(') depth++
                    if (text[j] == ')') depth--
                    j++
                }
                // If no closing paren found, treat the rest as non-citation.
                if (depth > 0) {
                    result.append(text[i])
                    i++
                    continue
                }
                val inner = text.substring(i + 1, j - 1)
                // By default only strip when a quote closes just before this paren,
                // allowing whitespace between them; elsewhere the reference is
                // inline prose the parser should handle. The Introduction passes
                // onlyAfterQuote = false to drop every reference.
                val strip = looksLikeScriptureCitation(inner) &&
                    (!onlyAfterQuote || followsQuote(text, i))
                if (strip) {
                    // Skip the entire parenthetical, but keep surrounding punctuation clean.
                    // If there's a space before the paren and the next char is punctuation or
                    // end, don't leave a dangling space.
                    if (result.isNotEmpty() && result.last() == ' ') {
                        result.deleteCharAt(result.length - 1)
                    }
                    i = j
                    continue
                } else {
                    // Not a citation — keep it.
                    result.append(text, i, j)
                    i = j
                    continue
                }
            }
            result.append(text[i])
            i++
        }
        return result.toString().replace(Regex("  +"), " ").trim()
    }

    /**
     * True if a closing quotation mark appears immediately before the paren at
     * [openIndex], ignoring whitespace. Covers straight and typographic quotes.
     */
    private fun followsQuote(text: String, openIndex: Int): Boolean {
        var k = openIndex - 1
        while (k >= 0 && text[k].isWhitespace()) k--
        return k >= 0 && text[k] in charArrayOf('"', '\'', '\u201D', '\u2019')
    }

    /** Returns true if [text] looks like a scripture citation or reference list. */
    private fun looksLikeScriptureCitation(text: String): Boolean {
        val trimmed = text.trim()
        // Must contain at least one digit (chapter/verse numbers).
        if (!trimmed.any { it.isDigit() }) return false
        // Remove common prefixes like "see", "see also", "e.g.", "cf."
        val stripped = trimmed.replace(Regex("^(see also|see|cf\\.|e\\.g\\.)\\s*"), "")
        // Check if any known book name appears followed by a digit.
        // Use a simplified check: look for capitalized word(s) followed by space + digit.
        return Regex("[A-Z][a-z]+\\s+\\d").containsMatchIn(stripped)
            || Regex("[A-Z]&[A-Z]\\s+\\d").containsMatchIn(stripped) // D&C
            || Regex("^(?:Old |New )?Testament").containsMatchIn(stripped)
    }

    /**
     * Splits prose into sentence-sized clips. Kokoro handles one sentence well;
     * long paragraphs are split at . ! ? boundaries (keeping the punctuation).
     */
    fun splitSentences(text: String): List<String> {
        val sentences = mutableListOf<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            sb.append(c)
            if (c == '.' || c == '!' || c == '?') {
                // Look ahead: sentence ends at punctuation followed by whitespace
                // or end-of-string, but NOT in abbreviations or initials.
                val next = text.getOrNull(i + 1)
                if (next == null || next.isWhitespace() && !endsAbbreviation(text, i)) {
                    val sentence = sb.toString().trim()
                    if (sentence.isNotEmpty()) sentences.add(sentence)
                    sb.clear()
                }
            } else if (c == '\n' || c == '\r') {
                // A newline also ends a clip. LessonExtractor joins bullet items
                // and list entries with "\n", and without this the whole list
                // became ONE clip containing literal newlines - which TTS reads as
                // a run-on and which made a bulleted list indistinguishable from
                // prose. Splitting here keeps each bullet its own clip.
                val sentence = sb.toString().trim()
                if (sentence.isNotEmpty()) sentences.add(sentence)
                sb.clear()
            }
            i++
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) sentences.add(tail)
        return sentences
    }

    /**
     * True when the '.' at [dot] does NOT end a sentence.
     *
     * Two cases, both of which occur in Come Follow Me prose and both of which
     * used to split a name in half:
     *
     *  - An initial: "Elder Neil L. Andersen's message" became the clips
     *    "For more help, you could search Elder Neil L." and "Andersen's message".
     *    A single letter before the dot is an initial, not a full stop.
     *  - A known abbreviation: "v.", "vs.", "No.", "etc.", "pp.", "Jan.",
     *    "Nov.", "vs" and friends. "(Liahona, Nov." + "2023, 32-35)" was one of
     *    these.
     *
     * Deliberately conservative: a false negative (missing a real sentence end)
     * only produces a slightly long clip, which TTS handles fine. A false
     * positive splits a name and reads it as two sentences.
     */
    private fun endsAbbreviation(text: String, dot: Int): Boolean {
        // Initial: preceded by whitespace and a single letter.
        if (dot >= 1 && text[dot - 1].isLetter() && dot >= 2 && text[dot - 2].isWhitespace()) {
            return true
        }
        // Abbreviation: collect the token immediately before the dot.
        var start = dot
        while (start > 0 && text[start - 1].isLetter()) start--
        if (start == dot) return false
        val word = text.substring(start, dot)
        return word.lowercase(java.util.Locale.ROOT) in ABBREVIATIONS
    }

    private val ABBREVIATIONS = setOf(
        "v", "vs", "vv", "pp", "p", "no", "nos", "etc", "al",
        "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
        "mr", "mrs", "ms", "dr", "jr", "sr", "st", "prof",
        "gen", "ex", "vsr", "sec", "art", "col",
    )
}