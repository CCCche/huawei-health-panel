package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchTemperatureProtocolTest {
    @Test
    fun enablesDirectCollectionWithTheWatchFirmwareFields() {
        val fields = WatchTemperatureProtocol.enableCollection()
        assertEquals(1, fields.intValue(1, -1))
        assertEquals(1, fields.unsigned(2, -1))
        assertEquals(0, fields.bytesOrEmpty(3).size)
    }

    @Test
    fun encodesTemperatureStudyAndAlertThreshold() {
        val study = WatchTemperatureProtocol.studyStatus()
        assertEquals(4, study.intValue(1, -1))
        assertEquals(0, study.unsigned(2, -1))

        val alert = WatchTemperatureProtocol.highTemperatureAlert()
        assertEquals(2, alert.intValue(1, -1))
        assertEquals(1, alert.unsigned(2, -1))
        assertArrayEquals(byteArrayOf(0x01, 0x74), alert.bytesOrEmpty(3))
    }

    @Test
    fun parsesTemperatureStudyStateWithoutChangingTheUserSetting() {
        val active = WatchTemperatureProtocol.parseStudy(
            WatchFields().integer(1, 4).number(2, 1).put(3, byteArrayOf(0, 7)),
        )
        assertTrue(active!!.active)
        assertEquals(7, active.detail)

        val inactive = WatchTemperatureProtocol.parseStudy(
            WatchFields().integer(1, 4).number(2, 0).put(3, byteArrayOf(0, 0)),
        )
        assertFalse(inactive!!.active)
        assertNull(WatchTemperatureProtocol.parseStudy(WatchFields().integer(1, 1).number(2, 1)))
        assertNull(WatchTemperatureProtocol.parseStudy(WatchFields().integer(1, 4).number(2, 2)))
    }
}
