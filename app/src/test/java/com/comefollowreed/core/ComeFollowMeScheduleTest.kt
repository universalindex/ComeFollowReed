package com.comefollowreed.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class ComeFollowMeScheduleTest {

    @Test
    fun `dec 29 2025 is week 01 of old testament 2026`() {
        assertEquals(
            "https://www.churchofjesuschrist.org/study/manual/" +
                "come-follow-me-for-home-and-church-old-testament-2026/01?lang=eng",
            ComeFollowMeSchedule.urlFor(LocalDate.of(2025, 12, 29))
        )
    }

    @Test
    fun `jan 5 2026 is week 02`() {
        assertEquals(
            "https://www.churchofjesuschrist.org/study/manual/" +
                "come-follow-me-for-home-and-church-old-testament-2026/02?lang=eng",
            ComeFollowMeSchedule.urlFor(LocalDate.of(2026, 1, 5))
        )
    }

    @Test
    fun `dec 21 2026 is week 52`() {
        val key = ComeFollowMeSchedule.weekKeyFor(LocalDate.of(2026, 12, 21))
        assertEquals(52, key.pageNumber)
        assertEquals("old-testament", key.bookSlug)
    }

    @Test
    fun `jan 4 2027 is week 02 of new testament - week 01 started dec 28 2026`() {
        // 2027's anchor Monday is Dec 28, 2026 (Monday on/before Jan 1, 2027),
        // so Jan 4, 2027 (a Sunday) lands in week 02. This matches the design notes'
        // own expectation and the anchor-Monday arithmetic.
        assertEquals(
            "https://www.churchofjesuschrist.org/study/manual/" +
                "come-follow-me-for-home-and-church-new-testament-2027/02?lang=eng",
            ComeFollowMeSchedule.urlFor(LocalDate.of(2027, 1, 4))
        )
        assertEquals(1, ComeFollowMeSchedule.weekKeyFor(LocalDate.of(2026, 12, 28)).pageNumber)
    }

    @Test
    fun `sunday belongs to the preceding monday week`() {
        // Sunday Jan 4, 2026 should be in the same week as Monday Dec 29, 2025.
        assertEquals(
            ComeFollowMeSchedule.weekKeyFor(LocalDate.of(2025, 12, 29)),
            ComeFollowMeSchedule.weekKeyFor(LocalDate.of(2026, 1, 4))
        )
    }

    @Test
    fun `book cycle repeats every four years`() {
        assertEquals("old-testament", ComeFollowMeSchedule.bookSlugForYear(2026))
        assertEquals("new-testament", ComeFollowMeSchedule.bookSlugForYear(2027))
        assertEquals("book-of-mormon", ComeFollowMeSchedule.bookSlugForYear(2028))
        assertEquals("doctrine-and-covenants", ComeFollowMeSchedule.bookSlugForYear(2029))
        assertEquals("old-testament", ComeFollowMeSchedule.bookSlugForYear(2030))
        assertEquals("new-testament", ComeFollowMeSchedule.bookSlugForYear(2023))
    }
}
