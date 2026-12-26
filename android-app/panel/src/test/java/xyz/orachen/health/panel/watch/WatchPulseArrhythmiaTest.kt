package xyz.orachen.health.panel.watch

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WatchPulseArrhythmiaTest {
    @Test
    fun parsesRriBeatClassesAndPpgAmplitudesFromDictionary700004() {
        val records = WatchPulseArrhythmiaProtocol.parse(file())

        val record = records.single()
        assertEquals(1_797_200_000_000L, record.startMs)
        assertEquals(1_797_200_000_000L, record.watchStartMs)
        assertArrayEquals(
            intArrayOf(800, 760, 820, 780, 800, 740, 800, 780, 760, 800),
            record.intervalsMs.toIntArray(),
        )
        assertArrayEquals(
            intArrayOf(6, 1, 1, 2, 8, 1, 1, 1, 1, 1),
            record.waveClasses.toIntArray(),
        )
        assertEquals(1, record.firstValley)
        assertEquals(10, record.amplitudes.size)
        assertTrue(record.amplitudes.all { it != null && it > 0 })
    }

    @Test
    fun usesTheEntryHeaderWhenPpgDetailContainsLocalClockTime() {
        val headerStartSeconds = 1_797_789_037L
        val records = WatchPulseArrhythmiaProtocol.parse(
            file(
                headerStartSeconds = headerStartSeconds,
                detailStartMs = (headerStartSeconds + 8 * 3_600L) * 1000L + 688L,
            ),
        )

        val record = records.single()
        assertEquals(headerStartSeconds * 1000L, record.startMs)
        assertEquals(headerStartSeconds * 1000L, record.watchStartMs)
    }

    @Test
    fun rejectsTruncatedOrMismatchedDictionaryFiles() {
        val valid = file()
        assertThrows(WatchProtocolException::class.java) {
            WatchPulseArrhythmiaProtocol.parse(valid.copyOf(valid.size - 1))
        }
        val wrongDictionary = valid.copyOf()
        ByteBuffer.wrap(wrongDictionary, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(700021)
        assertThrows(WatchProtocolException::class.java) {
            WatchPulseArrhythmiaProtocol.parse(wrongDictionary)
        }
    }

    @Test
    fun payloadCarriesCapabilityWithoutClaimingAnOfficialHuaweiResult() {
        val capability = WatchPulseArrhythmiaCapability.unsupported(207)
        val data = WatchFitnessData(
            samples = emptyList(),
            sleepSegments = emptyList(),
            dailyTotals = null,
            pulseArrhythmiaCapability = capability,
            pulseArrhythmiaProgress = WatchPulseArrhythmiaProgress(
                mode = WatchPulseArrhythmiaSyncHint.HISTORY,
                floorMs = 1_700_000_000_000L,
                resumeEndMs = 1_700_100_000_000L,
                historyComplete = false,
            ),
        )

        val json = org.json.JSONObject(data.toPayloadJson(1_800_000_000_000L))
        assertEquals("unsupported", json.getJSONObject("pulse_arrhythmia_capability").getString("state"))
        assertEquals("watch_result_207", json.getJSONObject("pulse_arrhythmia_capability").getString("reason_code"))
        assertEquals(0, json.getJSONArray("pulse_arrhythmia_records").length())
        assertEquals(
            false,
            json.getJSONObject("pulse_arrhythmia_progress").getBoolean("history_complete"),
        )
        assertTrue(capability.message.contains("207"))
        assertNotNull(json.getJSONArray("pulse_arrhythmia_records"))
    }

    @Test
    fun largePulseWindowIsSplitForIndependentSessionBudget() {
        assertTrue(
            WatchPulseArrhythmiaProtocol.requiresWindowSplit(130 * 1024),
        )
        assertFalse(WatchPulseArrhythmiaProtocol.requiresWindowSplit(100 * 1024))
        assertTrue(WatchPulseArrhythmiaProtocol.requiresWindowSplit(100 * 1024, backfill = true))
        assertFalse(WatchPulseArrhythmiaProtocol.requiresWindowSplit(20 * 1024, backfill = true))
    }

    private fun file(
        dictionary: Int = WatchPulseArrhythmiaProtocol.DICTIONARY_CLASS,
        headerStartSeconds: Long = 1_797_200_000L,
        detailStartMs: Long = headerStartSeconds * 1000L,
    ): ByteArray {
        val intervals = intArrayOf(800, 760, 820, 780, 800, 740, 800, 780, 760, 800)
        val rri = ByteArray(480)
        intervals.forEachIndexed { index, value ->
            rri[index * 2] = (value and 0xff).toByte()
            rri[index * 2 + 1] = (value ushr 8).toByte()
        }
        val classes = ByteArray(240)
        byteArrayOf(6, 1, 1, 2, 8, 1, 1, 1, 1, 1).copyInto(classes)
        val summaryRecords = ByteArrayOutputStream().also { output ->
            listOf(
                property(700004095, 7, classes),
                property(700004616, 7, rri),
                property(700004347, 1, byteArrayOf(intervals.size.toByte())),
                property(700004809, 1, byteArrayOf(1)),
            ).forEach(output::write)
        }.toByteArray()
        val summary = WatchFields().put(0x81, summaryRecords).encode()
        val detail = ppgDetail(detailStartMs)
        val entry = ByteBuffer.allocate(32)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(headerStartSeconds.toInt())
            .putInt(headerStartSeconds.toInt())
            .put(1)
            .put(2)
            .putShort(summary.size.toShort())
            .putInt(detail.size)
            .put(ByteArray(16))
            .array()
        val totalSize = 32 + entry.size + summary.size + detail.size
        val header = ByteBuffer.allocate(32)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(totalSize)
            .putInt(dictionary)
            .putShort(1)
            .putShort(1)
            .put(ByteArray(20))
            .array()
        return header + entry + summary + detail
    }

    private fun property(id: Int, valueType: Int, body: ByteArray): ByteArray {
        val fields = WatchFields()
            .integer(3, id)
            .number(4, valueType)
            .put(5, body)
            .encode()
        return byteArrayOf(0x82.toByte()) + varint(fields.size) + fields
    }

    private fun varint(value: Int): ByteArray {
        val output = ByteArrayOutputStream()
        if (value >= 0x4000) output.write(0x80 or (value ushr 14))
        if (value >= 0x80) output.write(0x80 or ((value ushr 7) and 0x7f))
        output.write(value and 0x7f)
        return output.toByteArray()
    }

    private fun ppgDetail(startMs: Long): ByteArray {
        val output = ByteArrayOutputStream()
        repeat(50) { packet ->
            val bytes = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            bytes.putLong(startMs + packet * 200L)
            repeat(5) { channel ->
                bytes.putInt(50_000 + packet * 20 + channel * 15 + (packet % 4) * 9)
            }
            output.write(bytes.array())
        }
        return output.toByteArray()
    }
}
