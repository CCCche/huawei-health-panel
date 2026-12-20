package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
}
