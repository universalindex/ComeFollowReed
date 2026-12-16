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
 *  - A citation whose verses could not be fetched (offline, bad parse) still
 *    gets its announcement clip so the listener knows a reference was skipped.
 *
 * The builder is pure: verse text arrives via the injected fetchVerses lambda,
 * so unit tests run against fixtures with no network.
 */
object ScriptBuilder {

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
     */
    const val BUILDER_VERSION = "v4"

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

            // Whole-chapter citations held back until the end of the section.
            val deferredCitations = mutableListOf<Citation>()

            // Strip quote-attached parentheticals BEFORE parsing, then parse the
            // cleaned text so citation indices line up with what is sliced.
            // Stripping afterwards ran on the fragments BETWEEN citations, which
            // have unbalanced parens.
            val body = stripParentheticalCitations(section.bodyText)

            // Parentheticals left in the prose are read as ordinary text. A
            // citation inside one must not be spliced out, or the prose is cut at
            // the paren and leaves "... testified (" and ") of ..." as fragments.
            val keptParentheticals = findParentheticalSpans(body)

            var cursor = 0
            for (citation in CitationParser.findCitations(body)) {
                if (citation.startIndex < cursor || citation.endIndex <= citation.startIndex) continue
                if (keptParentheticals.any { it.first <= citation.startIndex && citation.endIndex <= it.last }) {
                    continue
                }

                addProse(body.substring(cursor, citation.startIndex))
                cursor = citation.endIndex

                val chapterKey = "${citation.path}/${citation.chapter}"

                // A whole-chapter citation (no verse spec) is deferred to the end
                // of the section. One Section is one h3 heading, so the scripture
                // plays as a block just before the next heading rather than pulling
                // the listener out of the lesson mid-sentence.
                if (citation.verses == null) {
                    if (!playedChapters.contains(chapterKey)
                        && deferredCitations.none { "${it.path}/${it.chapter}" == chapterKey }
                    ) {
                        deferredCitations.add(citation)
                        // No announcement here. The flush at the end of the section
                        // announces each deferred chapter itself, so announcing here
                        // too read every whole-chapter reference twice: once bare,
                        // mid-prose, then again with its verses.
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
                add(announcementFor(citation), isScripture = true, citation = citation)
                for (verse in fetchVerses(citation)) {
                    add(verse, isScripture = true, citation = citation)
                }
            }
            addProse(body.substring(cursor))

            // Flush deferred whole-chapter citations at the end of this section.
            if (deferredCitations.isNotEmpty()) {
                add("Reading scripture referenced in this section.", isScripture = true)
                for (citation in deferredCitations) {
                    val chapterKey = "${citation.path}/${citation.chapter}"
                    add(announcementFor(citation), isScripture = true, citation = citation)
                    for (verse in fetchVerses(citation)) {
                        add(verse, isScripture = true, citation = citation)
                    }
                    playedChapters.add(chapterKey)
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
     * Inclusive [start, end] spans of every balanced parenthetical group in [text].
     * Used to avoid splicing a citation out of a parenthetical that was kept as
     * prose, which would cut the sentence in half.
     */
    private fun findParentheticalSpans(text: String): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        var i = 0
        while (i < text.length) {
            if (text[i] != '(') {
                i++
                continue
            }
            var depth = 1
            var j = i + 1
            while (j < text.length && depth > 0) {
                if (text[j] == '(') depth++
                if (text[j] == ')') depth--
                j++
            }
            if (depth > 0) break // unbalanced; nothing further is well-formed
            spans.add(i until j)
            i = j
        }
        return spans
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
                // or end-of-string, but NOT in abbreviations like "v." or decimals.
                val next = text.getOrNull(i + 1)
                if (next == null || next.isWhitespace()) {
                    val sentence = sb.toString().trim()
                    if (sentence.isNotEmpty()) sentences.add(sentence)
                    sb.clear()
                }
            }
            i++
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) sentences.add(tail)
        return sentences
    }
}