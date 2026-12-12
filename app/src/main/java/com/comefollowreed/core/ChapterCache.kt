package com.comefollowreed.core

import java.io.File

/**
 * Stores fetched chapter HTML on disk so a week's citations are fetched at most
 * once, and re-runs of the same week work offline.
 *
 * Storage is a plain directory of files named "{path-with-slashes-underscores}-{chapter}.html"
 * under a caller-provided root (filesDir/chapters in production; a temp dir in tests).
 *
 * The cache is deliberately dumb: it never evicts and never validates freshness.
 * Scripture chapters do not change, so a cached chapter is correct forever; if the
 * site ever restructures, clearing the directory is the escape hatch.
 */
class ChapterCache(private val root: File) {

    init {
        root.mkdirs()
    }

    private fun fileFor(path: String, chapter: Int): File =
        File(root, "${path.replace('/', '_')}-$chapter.html")

    fun get(path: String, chapter: Int): String? {
        val file = fileFor(path, chapter)
        return if (file.isFile) file.readText() else null
    }

    fun put(path: String, chapter: Int, html: String) {
        fileFor(path, chapter).writeText(html)
    }

    fun contains(path: String, chapter: Int): Boolean = fileFor(path, chapter).isFile

    /** Wipe everything - the escape hatch if the site's markup ever changes. */
    fun clear() {
        root.listFiles()?.forEach { it.delete() }
    }
}
