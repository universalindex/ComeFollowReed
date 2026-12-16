package com.comefollowreed.core

/**
 * Encodes a week's [ScriptBuilder.Clip] list to a flat text blob for the disk
 * cache, and decodes it back.
 *
 * The previous inline implementation split on `|` with `limit = 4`, which only
 * worked by accident: the remainder landed in the last field, but any literal
 * `|`, tab, or newline in lesson prose would shift or corrupt the fields before
 * it. It also dropped [Citation] entirely on decode, so a cache hit produced
 * scripture clips with a null citation - blank citation banners and no way to
 * tell scripture from prose.
 *
 * Format (versioned so an old cache is discarded rather than mis-parsed):
 *
 *     cfmc-clips-v3
 *     {index}\t{isScripture}\t{citation}\t{text}\n
 *     ...
 *
 * The citation field is itself `~`-separated: displayName, path, chapter, verses.
 * Text fields escape `\`, tab, newline and carriage return.
 *
 * The version must be bumped whenever the clip list's ORDER or CONTENT changes,
 * not only when the encoding does: a cached script is replayed verbatim, so a
 * stale one keeps whatever ordering rules the previous build used.
 */
object ClipSerializer {

    /**
     * Bumped when the ORDER or CONTENT of the clip list changes, not just the
     * encoding - a cached script is replayed verbatim, so a stale one silently
     * keeps the old ordering rules.
     *
     * v3: verse-specific citations are now spliced inline instead of being
     * deferred to the end of the section. Only whole-chapter citations defer.
     *
     * v4: whole-chapter citations are no longer announced inline. The deferral
     * branch used to emit an announcement AND the end-of-section flush emitted
     * one, so every whole-chapter reference was read twice - once bare mid-prose
     * with no verses, then again with its verses at the end of the section.
     *
     * v4 was missed the first time this rule was applied and the double read
     * survived a rebuild, because reinstalling does not clear filesDir: the
     * cached v3 script was replayed verbatim. Bump this on EVERY clip-list
     * change, including removing a clip.
     */
    private const val FORMAT = "cfmc-clips-v4"

    /** Encode [clips], or null if nothing to store (avoids caching an empty script). */
    fun serialize(clips: List<ScriptBuilder.Clip>): String? {
        if (clips.isEmpty()) return null
        return buildString {
            append(FORMAT).append('\n')
            clips.forEachIndexed { position, clip ->
                if (position > 0) append('\n')
                append(clip.index)
                append('\t').append(clip.isScripture)
                append('\t').append(clip.citation?.let(::encodeCitation).orEmpty())
                append('\t').append(escape(clip.text))
            }
        }
    }

    /**
     * Decode a blob produced by [serialize]. Returns an empty list for anything
     * unrecognizable - a corrupt or stale cache should fall through to a fresh
     * fetch, not crash the lesson.
     */
    fun deserialize(blob: String): List<ScriptBuilder.Clip> {
        val lines = blob.lines()
        if (lines.firstOrNull() != FORMAT) return emptyList()

        return lines.drop(1).filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 4) return@mapNotNull null
            val index = parts[0].toIntOrNull() ?: return@mapNotNull null
            val isScripture = parts[1].toBoolean()
            val citation = parts[2].takeIf { it.isNotEmpty() }?.let(::decodeCitation)
            ScriptBuilder.Clip(index, unescape(parts[3]), isScripture, citation)
        }
    }

    /**
     * Citation fields, `~`-separated.
     *
     * [Citation.startIndex] / [Citation.endIndex] are deliberately not stored:
     * they are offsets into the source lesson text, which the cache has no
     * access to, and nothing downstream reads them back.
     */
    private fun encodeCitation(c: Citation): String = listOf(
        escape(c.displayName),
        escape(c.path),
        c.chapter.toString(),
        escape(c.verses.orEmpty()),
    ).joinToString("~")

    private fun decodeCitation(raw: String): Citation? {
        val p = raw.split('~')
        if (p.size < 4) return null
        val chapter = p[2].toIntOrNull() ?: return null
        return Citation(
            displayName = unescape(p[0]),
            path = unescape(p[1]),
            chapter = chapter,
            verses = unescape(p[3]).ifEmpty { null },
            startIndex = 0,
            endIndex = 0,
        )
    }

    private fun escape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    't' -> { append('\t'); i += 2 }
                    'n' -> { append('\n'); i += 2 }
                    'r' -> { append('\r'); i += 2 }
                    else -> { append(next); i += 2 }
                }
            } else {
                append(c); i++
            }
        }
    }
}
