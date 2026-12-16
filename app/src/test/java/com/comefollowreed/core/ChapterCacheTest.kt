package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChapterCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `miss returns null`() {
        val cache = ChapterCache(tempFolder.newFolder("chapters"))
        assertNull(cache.get("ot/isa", 7))
        assertFalse(cache.contains("ot/isa", 7))
    }

    @Test
    fun `round trip stores and retrieves html`() {
        val cache = ChapterCache(tempFolder.newFolder("chapters"))
        cache.put("ot/isa", 7, "<html>Isaiah 7</html>")
        assertTrue(cache.contains("ot/isa", 7))
        assertEquals("<html>Isaiah 7</html>", cache.get("ot/isa", 7))
    }

    @Test
    fun `different books and chapters do not collide`() {
        val cache = ChapterCache(tempFolder.newFolder("chapters"))
        cache.put("ot/isa", 7, "isaiah")
        cache.put("nt/jn", 3, "john")
        cache.put("ot/isa", 8, "isaiah8")
        assertEquals("isaiah", cache.get("ot/isa", 7))
        assertEquals("john", cache.get("nt/jn", 3))
        assertEquals("isaiah8", cache.get("ot/isa", 8))
    }

    @Test
    fun `clear wipes everything`() {
        val cache = ChapterCache(tempFolder.newFolder("chapters"))
        cache.put("ot/isa", 7, "a")
        cache.put("nt/jn", 3, "b")
        cache.clear()
        assertNull(cache.get("ot/isa", 7))
        assertNull(cache.get("nt/jn", 3))
    }

    @Test
    fun `two caches in different roots do not see each other`() {
        // The script cache is versioned by directory, so an older version's
        // scripts live in a sibling directory and must not be readable from the
        // current one. This is what makes a builder-version bump invalidate
        // wholesale without deleting other weeks.
        val scriptsRoot = tempFolder.newFolder("scripts")
        val v4 = ChapterCache(java.io.File(scriptsRoot, "v4"))

        v4.put("2026-12-13", 0, "current")

        val v3 = ChapterCache(java.io.File(scriptsRoot, "v3"))
        assertNull("the older version directory is not visible", v3.get("2026-12-13", 0))
        assertNotNull("and the current one is", v4.get("2026-12-13", 0))
    }
}
