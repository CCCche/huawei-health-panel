package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class WatchHealthFileSyncTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val stress = WatchHealthFile.STRESS
    private val sleep = WatchHealthFile.TRUE_SLEEP

    @Test
    fun onlyConfirmedEmptyResponsesAreTreatedAsNoNewData() {
        for (code in WatchFileInitResult.EMPTY_CODES) {
            val reply = WatchFields().integer(127, code)
            assertEquals(WatchFileInitResult.REJECTED, WatchFileInitResult.classify(reply, emptySet()))
            assertEquals(WatchFileInitResult.EMPTY, WatchFileInitResult.classify(reply, WatchFileInitResult.EMPTY_CODES))
            reply.integer(4, 100)
            assertEquals(WatchFileInitResult.REJECTED, WatchFileInitResult.classify(reply, WatchFileInitResult.EMPTY_CODES))
        }
        for (code in listOf(100004, 999999)) {
            val reply = WatchFields().integer(127, code)
            assertEquals(WatchFileInitResult.REJECTED, WatchFileInitResult.classify(reply, WatchFileInitResult.EMPTY_CODES))
        }
        assertEquals(
            WatchFileInitResult.ACCEPTED,
            WatchFileInitResult.classify(WatchFields().integer(127, 100000), WatchFileInitResult.EMPTY_CODES),
        )
    }

    @Test
    fun onlyOptedInFileCommandsAccept144001AlongsideFileFields() {
        val reply = WatchFields().integer(127, 144001).put(1)
        val knownCodes = WatchFileInitResult.EMPTY_CODES
        assertEquals(WatchFileInitResult.REJECTED, WatchFileInitResult.classify(reply, knownCodes))
        assertEquals(WatchFileInitResult.EMPTY, WatchFileInitResult.classify(reply, knownCodes, true))
        for (otherCode in listOf(207, 100004)) {
            reply.integer(127, otherCode)
            assertEquals(WatchFileInitResult.REJECTED, WatchFileInitResult.classify(reply, knownCodes, true))
        }
    }

    @Test
    fun temperatureProbeAccepts144001WithAnExplicitEmptySizeButKeepsUnexpectedReplies() {
        fun classify(reply: WatchFields) =
            WatchFileInitResult.classify(
                reply, WatchFileInitResult.EMPTY_CODES, allow144001WithEmptySize = true,
            )

        val reply = WatchFields().integer(127, 144001).put(1)
        assertEquals(WatchFileInitResult.REJECTED, classify(reply))
        for (size in listOf(0, -1)) {
            reply.integer(4, size)
            assertEquals(WatchFileInitResult.EMPTY, classify(reply))
            assertEquals(
                WatchFileInitResult.REJECTED, WatchFileInitResult.classify(reply, WatchFileInitResult.EMPTY_CODES),
            )
        }
        assertEquals(WatchFileInitResult.REJECTED, classify(reply.integer(4, 1)))
        assertEquals(WatchFileInitResult.REJECTED, classify(reply.number(4, 0)))
        assertEquals(WatchFileInitResult.REJECTED, classify(reply.integer(127, 100004).integer(4, 0)))
        assertEquals(WatchFileInitResult.EMPTY, classify(WatchFields().integer(127, 207)))
    }

    @Test
    fun healthFilesOnlyAcceptExplicitEmptySizeMarkersWith144001() {
        fun classify(reply: WatchFields) =
            WatchFileInitResult.classify(reply, WatchFileInitResult.EMPTY_CODES, healthFile = true)

        for (size in listOf(0, -1)) {
            assertEquals(WatchFileInitResult.EMPTY, classify(WatchFields().integer(127, 144001).integer(4, size)))
        }
        for (size in listOf(1, -2, Int.MIN_VALUE)) {
            assertEquals(WatchFileInitResult.REJECTED, classify(WatchFields().integer(127, 144001).integer(4, size)))
        }
        for (code in listOf(207, 100004, 999999)) {
            assertEquals(WatchFileInitResult.REJECTED, classify(WatchFields().integer(127, code).integer(4, 0)))
        }
        assertEquals(WatchFileInitResult.REJECTED, classify(WatchFields().integer(127, 144001)))
        assertEquals(WatchFileInitResult.REJECTED, classify(WatchFields().integer(127, 144001).number(4, 0)))
        assertEquals(WatchFileInitResult.ACCEPTED, classify(WatchFields().integer(127, 100000).integer(4, 1)))
    }

    @Test
    fun failureKeepsThatFilesCursorAndBacksOffWithoutBlockingOtherFiles() {
        val cursor = now - 10 * minute
        val history = WatchHealthHistory(now, mapOf(stress.stream to cursor), lookbackMs = 0)
        val sync = WatchHealthFileSync(now, manual = false)
        assertNull(sync.read(stress, history, {}) { throw WatchFileInitRejected(100004) })
        // An authoritative empty result confirms the searched window.
        sync.read(sleep, history, {}) { emptyList<Unit>() }
        assertEquals(mapOf(sleep.stream to now), history.checkpoints())
        assertEquals(setOf(stress), sync.pending)
        val retry = sync.updates().getValue(stress)!!
        assertEquals(now + 30 * minute, retry.retryAtMs)

        val nextTime = now + 10 * minute
        val nextHistory = WatchHealthHistory(nextTime, mapOf(stress.stream to cursor), lookbackMs = 0)
        val next = WatchHealthFileSync(nextTime, manual = false, mapOf(stress to retry))
        assertNull(next.read(stress, nextHistory, { error("deferred") }) { error("should not request") })
        assertEquals(cursor, nextHistory.startMs(stress.stream))
        assertEquals(setOf(stress), next.pending)
        assertEquals(emptyMap<WatchHealthFile, WatchHealthFileRetry?>(), next.updates())

        val manual = WatchHealthFileSync(nextTime, manual = true, mapOf(stress to retry))
        manual.read(stress, nextHistory, { error("successful manual retry") }) {
            val emptyReply = WatchFields().integer(127, 144001).integer(4, -1)
            if (WatchFileInitResult.classify(emptyReply, emptySet(), healthFile = true) != WatchFileInitResult.EMPTY) {
                throw WatchFileInitRejected(144001)
            }
            emptyList<Unit>()
        }
        assertEquals(mapOf(stress.stream to nextTime), nextHistory.checkpoints())
        assertFalse(stress in manual.pending)
        assertEquals(mapOf(stress to null), manual.updates())
    }

    @Test
    fun retriesBackOffUpToFourHoursAndAreDueAtTheBoundary() {
        var at = now
        var previous = emptyMap<WatchHealthFile, WatchHealthFileRetry>()
        for (delayMinutes in listOf(30, 60, 120, 240, 240)) {
            val sync = WatchHealthFileSync(at, manual = false, previous)
            sync.read(stress, WatchHealthHistory(at), {}) { throw WatchFileInitRejected(100004) }
            val retry = sync.updates().getValue(stress)!!
            assertEquals(at + delayMinutes * minute, retry.retryAtMs)
            at = retry.retryAtMs
            previous = mapOf(stress to retry)
        }
    }
}
