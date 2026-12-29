package xyz.orachen.health.panel.watch

/** Reads one recent-to-old window within the existing activity page budget. */
internal object WatchActivityBackfill {
    const val PAGE_LIMIT = 14
    private const val MIN_WINDOW_SECONDS = 15 * 60

    data class Window(val range: IntRange, val rows: List<WatchFitnessSample>)

    fun read(
        requested: IntRange,
        canRead: () -> Boolean,
        countPages: (IntRange) -> Int?,
        readPage: (index: Int, total: Int) -> List<WatchFitnessSample>,
        report: (result: String, count: Int) -> Unit,
    ): Window? {
        var range = requested
        var remainingPages = PAGE_LIMIT
        while (canRead()) {
            val count = countPages(range) ?: run {
                report("count_unconfirmed", 0)
                return null
            }
            report("page_count", count)
            if (count == 0) return Window(range, emptyList())
            if (count <= remainingPages) {
                val rows = ArrayList<WatchFitnessSample>()
                for (page in 0 until count) {
                    if (!canRead()) {
                        report("budget_exhausted", page)
                        return null
                    }
                    remainingPages--
                    val batch = readPage(page, count)
                    if (batch.isEmpty()) {
                        report("empty_page", page + 1)
                        break
                    }
                    val inRange = batch.filter { it.startMs / 1000 in range }
                    if (inRange.isEmpty()) {
                        report("page_outside_window", page + 1)
                        break
                    }
                    rows += inRange
                    if (page == count - 1) return Window(range, rows)
                }
            } else {
                report("pages_capped", count)
            }
            if (range.last - range.first <= MIN_WINDOW_SECONDS || remainingPages == 0) return null
            val midpoint = ((range.first + (range.last - range.first) / 2) / 60) * 60
            range = midpoint..range.last
        }
        report("budget_exhausted", 0)
        return null
    }
}
