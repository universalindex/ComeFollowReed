package com.comefollowreed.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Maps a date to the current week's Come, Follow Me lesson URL.
 *
 * Verified against the live site (Sep 2026):
 *  - 2026 = Old Testament, 2027 = New Testament (official announcements).
 *    The cycle below is anchored so 2026->old-testament, 2027->new-testament.
 *    Beyond 2027 the cycle is an extrapolation ("good enough through 2028").
 *  - Weekly lesson pages are numbered 01..52 in their OWN sequence, separate
 *    from front-matter (001-conversion, 002-using...) and appendix pages.
 *  - "Sunday belongs to the previous week" falls out of the days/7 integer
 *    division for free (Mon=day 0 -> week 0, Sun=day 6 -> week 0).
 */
object ComeFollowMeSchedule {

    // Order + anchor confirmed against 2026 (Old Testament) and 2027 (New Testament).
    // index = (year - ANCHOR_YEAR) mod 4, wrapping with floorMod so it also
    // works correctly for years *before* the anchor.
    private val BOOK_CYCLE = listOf(
        "new-testament",
        "book-of-mormon",
        "doctrine-and-covenants",
        "old-testament",
    )
    private const val ANCHOR_YEAR = 2027 // this is the year at BOOK_CYCLE[0], "new-testament"

    fun bookSlugForYear(year: Int): String {
        val index = Math.floorMod(year - ANCHOR_YEAR, BOOK_CYCLE.size)
        return BOOK_CYCLE[index]
    }

    /** The Monday on/before Jan 1 of [year] - this is where week "01" of that year's manual begins. */
    private fun cfmAnchorMonday(year: Int): LocalDate {
        val jan1 = LocalDate.of(year, 1, 1)
        val offsetFromMonday = jan1.dayOfWeek.value - DayOfWeek.MONDAY.value // 0..6
        return jan1.minusDays(offsetFromMonday.toLong())
    }

    /**
     * Which calendar year's MANUAL a given date belongs to. Late-December dates
     * (like Dec 29) belong to the FOLLOWING year's manual, since that's where its
     * week 01 starts - this is what makes "Dec 29-Jan 4" show up as the first
     * week of the Old Testament 2026 manual.
     */
    fun curriculumYearFor(date: LocalDate): Int {
        val thisYearAnchor = cfmAnchorMonday(date.year)
        val nextYearAnchor = cfmAnchorMonday(date.year + 1)
        return when {
            date >= nextYearAnchor -> date.year + 1
            date < thisYearAnchor -> date.year - 1
            else -> date.year
        }
    }

    /**
     * A stable key for a week, used for audio storage: e.g. "old-testament-2026-01".
     * Also usable later for swipe-to-previous/next-week navigation.
     */
    data class WeekKey(val bookSlug: String, val curriculumYear: Int, val pageNumber: Int) {
        val id: String get() = "$bookSlug-$curriculumYear-${pageNumber.toString().padStart(2, '0')}"
    }

    /** Week key for whatever week [date] falls in. */
    fun weekKeyFor(date: LocalDate = LocalDate.now()): WeekKey {
        val curriculumYear = curriculumYearFor(date)
        val anchor = cfmAnchorMonday(curriculumYear)
        val weekIndex = ChronoUnit.DAYS.between(anchor, date) / 7 // 0-based
        return WeekKey(bookSlugForYear(curriculumYear), curriculumYear, (weekIndex + 1).toInt())
    }

    /** Full lesson URL for whatever week [date] falls in. Defaults to today. */
    fun urlFor(date: LocalDate = LocalDate.now()): String {
        val key = weekKeyFor(date)
        return "https://www.churchofjesuschrist.org/study/manual/" +
            "come-follow-me-for-home-and-church-${key.bookSlug}-${key.curriculumYear}/" +
            "${key.pageNumber.toString().padStart(2, '0')}?lang=eng"
    }

    /**
     * Parse a lesson URL back to the date it represents. Returns null if the
     * URL doesn't match a known Come, Follow Me lesson pattern.
     *
     * Expected pattern:
     *   .../come-follow-me-for-home-and-church-{bookSlug}-{year}/{NN}?lang=eng
     */
    fun dateFromUrl(url: String): LocalDate? {
        val regex = Regex(
            "come-follow-me-for-home-and-church-([a-z-]+)-(\\d{4})/(\\d{2})"
        )
        val match = regex.find(url) ?: return null
        val bookSlug = match.groupValues[1]
        val year = match.groupValues[2].toIntOrNull() ?: return null
        val pageNumber = match.groupValues[3].toIntOrNull() ?: return null

        // Verify the book slug matches what we'd generate for this year.
        if (bookSlug != bookSlugForYear(year)) return null

        // Compute the Monday of week [pageNumber] in that year's manual.
        val anchor = cfmAnchorMonday(year)
        val weekStart = anchor.plusWeeks((pageNumber - 1).toLong())
        return weekStart
    }
}
