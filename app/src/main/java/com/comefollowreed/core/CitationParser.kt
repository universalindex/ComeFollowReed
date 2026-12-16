package com.comefollowreed.core

/**
 * Finds scripture citations in lesson text and expands them to URL paths + verse lists.
 *
 * Two-stage approach instead of one big regex: scan for a book name followed by
 * whitespace and a digit, then walk the chapter and verse grammar by hand.
 *
 * Grammar: book chapterClause (; chapterClause)*, where chapterClause = chapter (: verseSpec)?.
 * A bare chapter with no verse (the trailing 4 in "Isaiah 1:16-19, 25-27; 3:10; 4") is
 * read in full.
 *
 * Comma boundary rule: after a comma, if what follows is a book name, the citation ends;
 * otherwise the comma continues the verse list. This handles "Isaiah 4:10, 1 John 3:16".
 *
 * Because the scanner walks left to right with one cursor and always tries the numbered
 * entries too at each position, the "John" vs "1/2/3 John" collision that the Obsidian
 * linker needed a negative lookbehind for cannot happen here.
 *
 * Book table transcribed from the Obsidian scripture-auto-linker (all 84 entries),
 * plus Joseph Smith-Matthew and Articles of Faith (special-cased: fixed chapter "1",
 * the cited number is actually the VERSE).
 */
data class Citation(
    /**
     * The BOOK NAME only, as it appeared in the text - "Isaiah", "1 Nephi".
     * Does NOT include chapter or verses; use [fullReference] for display.
     */
    val displayName: String,
    val path: String,          // e.g. "bofm/1-ne"
    val chapter: Int,          // Articles of Faith: always 1
    val verses: String?,       // raw spec e.g. "11-14" or "3,7"; null = whole chapter, read in full
    /** Character offset in the source text where this citation starts (for splicing). */
    val startIndex: Int,
    /** Character offset just past the end of this citation. */
    val endIndex: Int,
    /**
     * Non-null when the reference selects a VERSION of a book rather than the
     * default text, e.g. "Joseph Smith Translation" -> "jst".
     *
     * The JS Translation is not a separate document path - it is pgp/js-m served
     * with ?version=jst. Without this field a JST reference would fetch the
     * JS-M History text and quietly read the wrong scripture.
     */
    val version: String? = null,
) {
    /**
     * The full reference as a reader would write it: "Isaiah 7:11-14",
     * "Isaiah 4" for a whole chapter, "1 Nephi 3:11-12".
     *
     * displayName holds only the book name, so anything showing a citation to
     * the user has to build the reference from chapter and verses. This is that
     * formatting, in one place, so the notification and the clip subtitle agree.
     */
    val fullReference: String
        get() = buildString {
            append(displayName.trim())
            append(' ')
            append(chapter)
            val spec = verses
            if (!spec.isNullOrBlank()) {
                append(':')
                // Normalize spaces around commas so "16-19, 25-27" reads as one
                // reference rather than a list of fragments.
                append(spec.split(",").joinToString(", ") { it.trim() })
            }
        }

    /** Expands "11-14" / "3,7" / "3,7-9" into the actual verse numbers. Null = whole chapter. */
    fun expandedVerses(): List<Int>? {
        val spec = verses ?: return null
        return spec.split(",").flatMap { piece ->
            val trimmed = piece.trim()
            val dash = trimmed.indexOfFirst { it == '-' || it == '\u2013' } // hyphen or en dash
            when {
                dash > 0 && dash < trimmed.length - 1 -> {
                    val first = trimmed.substring(0, dash).trim().toIntOrNull() ?: return@flatMap emptyList()
                    val last = trimmed.substring(dash + 1).trim().toIntOrNull() ?: return@flatMap emptyList()
                    (first..last).toList()
                }
                trimmed.isNotEmpty() && trimmed.all { it.isDigit() } -> listOf(trimmed.toInt())
                else -> emptyList() // garbage piece (trailing comma, stray word) - drop it
            }
        }
    }
}

private data class BookEntry(val pattern: String, val path: String)

// Your full 84-entry table, transcribed as-is, plus Joseph Smith-Matthew.
private val BOOK_TABLE = listOf(
    // Old Testament
    BookEntry("Genesis|Gen", "ot/gen"), BookEntry("Exodus|Ex(?:od)?", "ot/ex"),
    BookEntry("Leviticus|Lev", "ot/lev"), BookEntry("Numbers|Num", "ot/num"),
    BookEntry("Deuteronomy|Deut", "ot/deut"), BookEntry("Joshua|Josh", "ot/josh"),
    BookEntry("Judges|Judg", "ot/judg"), BookEntry("Ruth", "ot/ruth"),
    BookEntry("1\\s*Samuel|1\\s*Sam", "ot/1-sam"), BookEntry("2\\s*Samuel|2\\s*Sam", "ot/2-sam"),
    BookEntry("1\\s*Kings|1\\s*Kgs", "ot/1-kgs"), BookEntry("2\\s*Kings|2\\s*Kgs", "ot/2-kgs"),
    BookEntry("1\\s*Chronicles|1\\s*Chr", "ot/1-chr"), BookEntry("2\\s*Chronicles|2\\s*Chr", "ot/2-chr"),
    BookEntry("Ezra", "ot/ezra"), BookEntry("Nehemiah|Neh", "ot/neh"), BookEntry("Esther|Esth", "ot/esth"),
    BookEntry("Job", "ot/job"), BookEntry("Psalms?|Ps", "ot/ps"), BookEntry("Proverbs|Prov", "ot/prov"),
    BookEntry("Ecclesiastes|Eccl", "ot/eccl"), BookEntry("Song\\s*of\\s*Solomon|Song", "ot/song"),
    BookEntry("Isaiah|Isa", "ot/isa"), BookEntry("Jeremiah|Jer", "ot/jer"), BookEntry("Lamentations|Lam", "ot/lam"),
    BookEntry("Ezekiel|Ezek", "ot/ezek"), BookEntry("Daniel|Dan", "ot/dan"), BookEntry("Hosea", "ot/hosea"),
    BookEntry("Joel", "ot/joel"), BookEntry("Amos", "ot/amos"), BookEntry("Obadiah|Obad", "ot/obad"),
    BookEntry("Jonah", "ot/jonah"), BookEntry("Micah", "ot/micah"), BookEntry("Nahum", "ot/nahum"),
    BookEntry("Habakkuk|Hab", "ot/hab"), BookEntry("Zephaniah|Zeph", "ot/zeph"), BookEntry("Haggai|Hag", "ot/hag"),
    BookEntry("Zechariah|Zech", "ot/zech"), BookEntry("Malachi|Mal", "ot/mal"),
    // New Testament
    BookEntry("Matthew|Matt", "nt/matt"), BookEntry("Mark", "nt/mark"), BookEntry("Luke", "nt/luke"),
    BookEntry("John", "nt/john"), BookEntry("Acts", "nt/acts"), BookEntry("Romans|Rom", "nt/rom"),
    BookEntry("1\\s*Corinthians|1\\s*Cor", "nt/1-cor"), BookEntry("2\\s*Corinthians|2\\s*Cor", "nt/2-cor"),
    BookEntry("Galatians|Gal", "nt/gal"), BookEntry("Ephesians|Eph", "nt/eph"),
    BookEntry("Philippians|Philip", "nt/philip"), BookEntry("Colossians|Col", "nt/col"),
    BookEntry("1\\s*Thessalonians|1\\s*Thes", "nt/1-thes"), BookEntry("2\\s*Thessalonians|2\\s*Thes", "nt/2-thes"),
    BookEntry("1\\s*Timothy|1\\s*Tim", "nt/1-tim"), BookEntry("2\\s*Timothy|2\\s*Tim", "nt/2-tim"),
    BookEntry("Titus", "nt/titus"), BookEntry("Philemon|Philem", "nt/philem"), BookEntry("Hebrews|Heb", "nt/heb"),
    BookEntry("James", "nt/james"), BookEntry("1\\s*Peter|1\\s*Pet", "nt/1-pet"),
    BookEntry("2\\s*Peter|2\\s*Pet", "nt/2-pet"), BookEntry("1\\s*John|1\\s*Jn", "nt/1-jn"),
    BookEntry("2\\s*John|2\\s*Jn", "nt/2-jn"), BookEntry("3\\s*John|3\\s*Jn", "nt/3-jn"),
    BookEntry("Jude", "nt/jude"), BookEntry("Revelation|Rev", "nt/rev"),
    // Book of Mormon
    BookEntry("1\\s*Nephi|1\\s*Ne(?:phi)?", "bofm/1-ne"), BookEntry("2\\s*Nephi|2\\s*Ne(?:phi)?", "bofm/2-ne"),
    BookEntry("Jacob", "bofm/jacob"), BookEntry("Enos", "bofm/enos"), BookEntry("Jarom", "bofm/jarom"),
    BookEntry("Omni", "bofm/omni"), BookEntry("Words\\s*of\\s*Mormon|W\\s*of\\s*M", "bofm/w-of-m"),
    BookEntry("Mosiah", "bofm/mosiah"), BookEntry("Alma", "bofm/alma"), BookEntry("Helaman|Hel", "bofm/hel"),
    BookEntry("3\\s*Nephi|3\\s*Ne(?:phi)?", "bofm/3-ne"), BookEntry("4\\s*Nephi|4\\s*Ne(?:phi)?", "bofm/4-ne"),
    BookEntry("Mormon|Morm", "bofm/morm"), BookEntry("Ether", "bofm/ether"), BookEntry("Moroni|Moro", "bofm/moro"),
    // D&C
    BookEntry("Doctrine\\s*and\\s*Covenants|D\\s*&\\s*C|D&C", "dc-testament/dc"),
    // Pearl of Great Price
    BookEntry("Moses", "pgp/moses"), BookEntry("Abraham|Abr", "pgp/abr"),
    // JS-M and the JS Translation share the pgp/js-m document; the Translation is
    // picked with a version query parameter rather than a different path. See the
    // version handling in findCitations.
    //
    // The separator between "Smith" and the book is a dash, an em dash OR a plain
    // space. It used to be only [\u2014-], so "Joseph Smith Matthew 1:1" - the way
    // it is actually written in lesson text - did not match this entry. It then
    // fell through to "Matthew|Matt" and parsed as the GOSPEL OF MATTHEW, reading
    // the wrong book entirely. A space separator is the common case, not a variant.
    BookEntry(
        "Joseph\\s*Smith[\\s\\u2014-]Matthew|JS[\\s\\u2014-]M"
            // "Joseph Smith Translation" and its abbreviation. The Translation is
            // written with the same "Joseph Smith" prefix, so it needs its own
            // alternative rather than relying on the Matthew/History ones.
            + "|Joseph\\s+Smith\\s+Translation|Joseph\\s+Translation|J\\s*S\\s*T", "pgp/js-m",
    ),
    // Joseph Smith-History was missing from the table entirely, so "Joseph Smith
    // History 1:1" was never recognised as a citation at all. Its path is pgp/js-h.
    BookEntry("Joseph\\s*Smith[\\s\\u2014-]History|JS[\\s\\u2014-]H", "pgp/js-h"),
)

private const val ARTICLES_OF_FAITH_PATH = "pgp/a-of-f"

/**
 * Matches "Joseph Smith Translation" / "JST" - the version selector for the
 * JS-M document. "Translation" alone is enough to disambiguate, because the
 * book entry only ever matches "Matthew" or "History" after "Joseph Smith".
 */
private val TRANSLATION_PATTERN =
    Regex("Translation|J\\s*S\\s*T", RegexOption.IGNORE_CASE)

/**
 * Precompiled (entry, regex) pairs - rebuilt regexes on every matchBookAt call was a
 * known gap in the original design; this is compiled once at object init.
 *
 * Longer patterns first so "1 John" wins over "John" at the same position, and so
 * "Joseph Smith-Matthew" is tried before anything shorter that could partially match.
 */
private val ALL_ENTRIES: List<Pair<BookEntry, Regex>> =
    (BOOK_TABLE + BookEntry("Articles?\\s*of\\s*Faith|A\\s*of\\s*F", ARTICLES_OF_FAITH_PATH))
        .sortedByDescending { it.pattern.length }
        .map { entry ->
            // \b before the pattern: without it, a bare "A of F" alternative could match
            // the tail of "Articles of Faith" (regex alternation is left-to-right, first
            // alternative wins, but a partial match starting mid-word still succeeds).
            //
            // Case-SENSITIVE on purpose: with IGNORE_CASE, ordinary prose like
            // "he acts 2 times" or "mark 5 minutes" would parse as citations. Book names
            // are proper nouns and are capitalized in real lesson text, so a missed
            // lowercase citation is the correct, recoverable tradeoff - a false positive
            // would corrupt the read-aloud.
            entry to Regex("\\b(?:${entry.pattern})\\s+(?=\\d)")
        }

/**
 * True when [index] is at the start of a word (preceded by nothing, or by a
 * non-letter/non-digit character). Prevents "1, 4, and Joseph..." from treating
 * the "1" in "Joseph" as a book name, and keeps "Genesis" from matching inside
 * a longer word.
 */
private fun isWordStart(text: String, index: Int): Boolean =
    index == 0 || !(text[index - 1].isLetterOrDigit())

/**
 * If a citation starts exactly at [index], returns which book and the index of its
 * first chapter/verse digit.
 */
private fun matchBookAt(text: String, index: Int): Pair<BookEntry, Int>? {
    // Only match at a word boundary - "1, 4, and Joseph Smith-Matthew" must not
    // treat the "1" in "Joseph" as a book name, and "Genesis" must not match
    // inside a longer word.
    if (!isWordStart(text, index)) return null
    for ((entry, re) in ALL_ENTRIES) {
        val m = re.matchAt(text, index) ?: continue
        return entry to m.range.last + 1
    }
    return null
}

/**
 * True when [index] sits at the start of a NUMBERED book name ("1 John", "2 Nephi",
 * "3 Neph"). This is the lookahead used at comma boundaries inside a verse spec:
 * "Isaiah 4:10, 1 John 3:16" - the "1" after the comma is a verse number, not the
 * start of "1 John", so the comma must END the list there.
 *
 * Distinct from matchBookAt because it does NOT require a digit after the name -
 * it only checks the name itself, which is exactly the disambiguation needed.
 */
private fun matchNumberedBookAt(text: String, index: Int): Boolean {
    if (!isWordStart(text, index)) return false
    for ((entry, re) in ALL_ENTRIES) {
        if (!entry.pattern.first().isDigit()) continue
        if (re.matchAt(text, index) != null) return true
    }
    return false
}

object CitationParser {

    fun findCitations(text: String): List<Citation> {
        val citations = mutableListOf<Citation>()
        var i = 0
        while (i < text.length) {
            val match = matchBookAt(text, i)
            if (match == null) { i++; continue }
            val (entry, digitsStart) = match
            val displayName = text.substring(i, digitsStart).trim()

            // "Joseph Smith Translation" is the JS Translation: same document as
            // JS-M, different version. Checked before the JS-M entry matches, since
            // both start "Joseph Smith". Without this the Translation would fetch
            // and read the History text instead.
            val version = if (TRANSLATION_PATTERN.containsMatchIn(displayName)) "jst" else null

            if (entry.path == ARTICLES_OF_FAITH_PATH) {
                // Special shape: no chapter, no colon - the number itself is the verse.
                // Comma handling: a comma continues the list when a digit follows
                // ("1, 4"); it ends the list when a word follows (", and", ", then"),
                // but NOT when the word is another book ("4, 1 John" -> new citation).
                val (verses, next) = parseVerseSpec(text, digitsStart)
                if (verses.isNotEmpty()) {
                    citations.add(
                        Citation(
                            displayName, entry.path, chapter = 1, verses = verses,
                            startIndex = i, endIndex = next, version = version,
                        ),
                    )
                }
                i = next
                continue
            }

            // currentBook / currentChapter "memory" -> here it's just the loop walking
            // chapterClause(;chapterClause)* for this one book, same displayName/path reused.
            //
            // Each clause gets a TIGHT span covering only its own text - a splicer that
            // replaces text[startIndex..endIndex] per citation can walk the citations in
            // order and replace each one independently; overlapping group spans would
            // delete text the later clauses still need to splice into.
            // Clause 1's span starts at the BOOK NAME (so splicing replaces the whole
            // "Isaiah 1:16-19"); later clauses start at their own chapter digits, since
            // the book name was already consumed by clause 1's group.
            var j = digitsStart
            var clauseStart = i
            while (true) {
                val (chapter, verses, next) = parseChapterClause(text, j) ?: break
                // Guard against a clause whose span is empty or reversed (can happen
                // when whitespace/semicolons shift clauseStart past `next`). Such a
                // citation would crash downstream splicers, so skip it and advance.
                if (next > clauseStart) {
                    citations.add(
                        Citation(
                            displayName, entry.path, chapter, verses,
                            startIndex = clauseStart, endIndex = next, version = version,
                        ),
                    )
                }
                // Semicolons may carry whitespace before them ("3:10 ; 4").
                var k = next
                while (k < text.length && text[k].isWhitespace()) k++
                if (k < text.length && text[k] == ';') {
                    val newJ = skipWhitespace(text, k + 1)
                    // If there's no digit right after the semicolon, this isn't a real
                    // clause - stop rather than emitting a bogus empty citation.
                    if (newJ >= text.length || !text[newJ].isDigit()) break
                    j = newJ
                    clauseStart = newJ
                } else break
            }
            // Advance the outer scanner PAST everything this citation group consumed,
            // so a later matchBookAt cannot re-match inside an already-spent span.
            i = maxOf(j, citations.lastOrNull { it.startIndex >= i }?.endIndex ?: j)
        }
        return citations
    }

    private fun skipWhitespace(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    /** Parses "chapter" or "chapter:versespec" starting at [start]. Null if no chapter digits found. */
    private fun parseChapterClause(text: String, start: Int): Triple<Int, String?, Int>? {
        var i = start
        while (i < text.length && text[i].isDigit()) i++
        if (i == start) return null
        val chapter = text.substring(start, i).toInt()
        if (i < text.length && text[i] == ':') {
            val (verses, next) = parseVerseSpec(text, i + 1)
            return Triple(chapter, verses.ifEmpty { null }, next)
        }
        return Triple(chapter, null, i) // bare chapter - whole-chapter citation, read in full
    }

    /**
     * Consumes a verse list like "11-14" or "3,7". At each comma, peeks ahead:
     *  - if a new citation starts right after it (matchBookAt succeeds), the comma ENDS
     *    this list ("Isaiah 4:10, 1 John 3:16" boundary case);
     *  - if a non-digit word follows, the comma also ends the list ("Articles of Faith
     *    1, 4, and Joseph Smith-Matthew" - the "and" is not part of the citation);
     *  - otherwise (digit or dash follows) the comma continues the list.
     * The returned end index points just past the last consumed character, EXCLUDING any
     * trailing comma, so spliced text stays clean.
     */
    private fun parseVerseSpec(text: String, start: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start
        var end = start
        while (i < text.length) {
            val c = text[i]
            when {
                c.isDigit() || c == '-' || c == '\u2013' -> { sb.append(c); i++; end = i }
                c == ',' -> {
                    val afterComma = skipWhitespace(text, i + 1)
                    // Continue the verse list only when a number/dash follows AND that
                    // number is not the start of a NEW citation. "New citation" here means
                    // a numbered book name ("1 John", "2 Nephi") - a bare book name can
                    // never follow a comma inside one book's citation, because the outer
                    // scanner re-enters at the comma and matchBookAt would have caught it.
                    // This is what makes "Isaiah 4:10, 1 John 3:16" split correctly while
                    // "1:16-19, 25-27" and "Faith 1, 4, and" stay intact.
                    val continues = afterComma < text.length &&
                        (text[afterComma].isDigit() || text[afterComma] == '-' || text[afterComma] == '\u2013') &&
                        !matchNumberedBookAt(text, afterComma)
                    if (!continues) break
                    // Jump to afterComma (not i+1): the space between "," and the next
                    // number would otherwise land us in the else-branch and end the list.
                    sb.append(c); i = afterComma
                }
                else -> break
            }
        }
        return sb.toString() to end
    }
}
