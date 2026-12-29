package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchActivityBackfillTest {
    private val window = 1_800_000_000..1_800_021_600

    @Test
    fun aDenseWindowSplitsTowardTheNewestEndAndReadsAllPagesOfThatHalf() {
        val queries = mutableListOf<IntRange>()
        val pages = mutableListOf<Int>()
        val result = WatchActivityBackfill.read(window, { true }, {
            queries += it
            if (queries.size == 1) 28 else 2
        }, { page, _ ->
            pages += page
            listOf(sample(queries.last().first + page * 60))
        }, { _, _ -> })!!

        assertEquals(listOf(window, 1_800_010_800..window.last), queries)
        assertEquals(listOf(0, 1), pages)
        assertEquals(queries.last(), result.range)
        assertEquals(listOf(72, 72), result.rows.map { it.heartRate })
    }

    @Test
    fun ackEmptyPageOrOutOfRangePageCannotConfirmAnInterval() {
        val narrow = window.first..window.first + 900
        assertNull(WatchActivityBackfill.read(narrow, { true }, { null }, { _, _ ->
            error("ACK has no count")
        }, { _, _ -> }))
        for (badPage in listOf(emptyList(), listOf(sample(narrow.last + 60)))) {
            assertNull(WatchActivityBackfill.read(narrow, { true }, { 2 }, { page, _ ->
                if (page == 0) listOf(sample(narrow.first)) else badPage
            }, { _, _ -> }))
        }
        val confirmedEmpty = WatchActivityBackfill.read(narrow, { true }, { 0 }, { _, _ ->
            error("Explicit zero has no pages")
        }, { _, _ -> })!!
        assertEquals(narrow, confirmedEmpty.range)
        assertTrue(confirmedEmpty.rows.isEmpty())
    }

    private fun sample(second: Int) = WatchFitnessSample(second * 1000L, null, null, null, 72, null)
}
