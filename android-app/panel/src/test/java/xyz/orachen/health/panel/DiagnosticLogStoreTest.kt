package xyz.orachen.health.panel

import java.nio.file.Files
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogStoreTest {
    @Test
    fun exportsOnlyKnownBoundedHealthRowCounts() {
        val record = DiagnosticLogCodec.sanitize(1000, "INFO", "sync", "health_import", mapOf(
            "emotion_status_rows" to 0, "exercise_intensity_rows" to 4,
            "heart_rate" to 70, "unknown_rows" to 3, "spo2_rows" to -1, "stress_rows" to 1798295555616L,
        ))
        assertEquals(mapOf("emotion_status_rows" to 0L, "exercise_intensity_rows" to 4L),
            DiagnosticLogCodec.decode(DiagnosticLogCodec.encode(record))!!.details)
    }

    @Test
    fun allowlistDropsFreeTextAndKeepsOnlySafeStatusFields() {
        val record = DiagnosticLogCodec.sanitize(
            timestampMs = 1_000L,
            level = "warn",
            module = "sync",
            event = "sync_failed",
            details = mapOf(
                "code" to "AUTH_REJECTED",
                "message" to "通知正文 银行验证码 123456",
                "notification_title" to "私人标题",
                "package_name" to "com.example.bank",
                "count" to 2,
                "success" to false,
                "address" to "AA:BB:CC:DD:EE:FF",
            ),
            errorType = "SocketTimeoutException",
        )
        val encoded = DiagnosticLogCodec.encode(record)
        assertEquals("WARN", record.level)
        assertEquals("AUTH_REJECTED", record.details["code"])
        assertEquals(2L, record.details["count"])
        assertEquals(false, record.details["success"])
        assertFalse(encoded.contains("123456"))
        assertFalse(encoded.contains("私人"))
        assertFalse(encoded.contains("com.example"))
        assertFalse(encoded.contains("AA:BB"))
        assertEquals(record, DiagnosticLogCodec.decode(encoded))
    }

    @Test
    fun exportsSessionTrafficDurationAndBoundedWatchBattery() {
        val record = DiagnosticLogCodec.sanitize(
            2_000L,
            "INFO",
            "sync",
            "watch_session",
            mapOf(
                "success" to true,
                "duration_ms" to 12_345L,
                "bytes_sent" to 8_192L,
                "bytes_received" to 64_512L,
                "battery_percent" to 73,
            ),
        )
        assertEquals(
            mapOf(
                "battery_percent" to 73L,
                "bytes_received" to 64_512L,
                "bytes_sent" to 8_192L,
                "duration_ms" to 12_345L,
                "success" to true,
            ),
            record.details,
        )

        val invalid = DiagnosticLogCodec.sanitize(
            2_000L,
            "INFO",
            "sync",
            "watch_session",
            mapOf(
                "duration_ms" to -1,
                "bytes_sent" to -2,
                "bytes_received" to 3,
                "battery_percent" to 101,
            ),
        )
        assertEquals(mapOf("bytes_received" to 3L), invalid.details)
    }

    @Test
    fun storedLogsExpireAfterSevenDays() {
        val directory = Files.createTempDirectory("hp-diag-retention").toFile()
        try {
            var now = 1_700_000_000_000L
            val store = DiagnosticLogStore(
                directory = directory,
                clock = { now },
                retentionMs = DiagnosticLogStore.RETENTION_MS,
            )
            store.append("INFO", "sync", "sync_started", mapOf("count" to 1))
            now += 8L * 24L * 60L * 60L * 1_000L
            store.append("INFO", "sync", "sync_started", mapOf("count" to 2))

            val records = store.exportRecords()
            assertEquals(1, records.size)
            assertEquals(2L, records.single().details["count"])
            assertTrue(store.summary().sizeBytes <= DiagnosticLogStore.MAX_FILE_BYTES)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun sizeLimitKeepsNewestRecordsAndNeverExceedsBudget() {
        val directory = Files.createTempDirectory("hp-diag-size").toFile()
        try {
            var now = 1_700_000_000_000L
            val store = DiagnosticLogStore(
                directory = directory,
                clock = { now },
                maxBytes = 2_048,
                retentionMs = DiagnosticLogStore.RETENTION_MS,
            )
            repeat(120) { index ->
                now += 1_000L
                store.append(
                    "INFO",
                    "sync",
                    "sync_finished",
                    mapOf("count" to index, "success" to true),
                )
            }
            val records = store.exportRecords()
            assertTrue(store.summary().sizeBytes <= 2_048)
            assertEquals(119L, records.last().details["count"])
            assertTrue(records.size < 120)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun corruptedOldLineCannotLeakForbiddenFieldsDuringExport() {
        val directory = Files.createTempDirectory("hp-diag-corrupt").toFile()
        try {
            val now = 1_700_000_000_000L
            directory.mkdirs()
            Files.writeString(
                directory.toPath().resolve("watch-diagnostics.jsonl"),
                """{"timestamp_ms":$now,"level":"INFO","module":"sync","event":"failed","message":"password=secret 13800000000","details":{"code":"AUTH_FAILED","notification_text":"private message","package_name":"com.bank.app","email":"person@example.com","count":3}}""" + "\n",
            )
            val store = DiagnosticLogStore(directory, clock = { now })
            val record = store.exportRecords().single()
            assertEquals("AUTH_FAILED", record.details["code"])
            assertEquals(3L, record.details["count"])
            assertFalse(record.details.keys.any { it in setOf("message", "package_name", "email") })
            assertFalse(record.toString().contains("secret"))
            assertFalse(record.toString().contains("13800000000"))
            assertFalse(record.toString().contains("com.bank"))
            assertFalse(record.toString().contains("person@example.com"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyEventsDiscardPackageNamesAndIdentifiers() {
        val notification = WatchDiagnosticLegacyMapper.map(
            "notification",
            "post-queued:com.private.bank:987654321",
        )
        val reminder = WatchDiagnosticLegacyMapper.map(
            "reminder",
            "queued:alarm:123456789",
        )
        assertEquals("notification_queued", notification.event)
        assertTrue(notification.details.isEmpty())
        assertEquals("reminder_queued", reminder.event)
        assertEquals("alarm", reminder.details["component"])
        assertFalse(notification.toString().contains("com.private"))
        assertFalse(reminder.toString().contains("123456789"))
    }

    @Test
    fun renderedExportAlsoHonoursTheByteLimit() {
        val records = (0 until 40).map { index ->
            DiagnosticRecord(
                timestampMs = 1_700_000_000_000L + index * 1_000L,
                level = "INFO",
                module = "sync",
                event = "sync_finished",
                details = mapOf("count" to index),
            )
        }
        val text = DiagnosticLogFormatter.render(
            headerLines = listOf("Health Panel"),
            records = records,
            timeZone = TimeZone.getTimeZone("UTC"),
            maxBytes = 512,
        )
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= 512)
        assertTrue(text.contains("count=39"))
        assertFalse(text.contains("count=0\n"))
    }
}
