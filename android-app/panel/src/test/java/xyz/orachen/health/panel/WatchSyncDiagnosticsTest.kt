package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchFileInitRejected
import xyz.orachen.health.panel.watch.WatchFrameException
import xyz.orachen.health.panel.watch.WatchProtocolException
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException

class WatchSyncDiagnosticsTest {
    @Test
    fun manualAndBackgroundTelemetryRetainTheDeepestFailureWithNoPayloadOrMessage() {
        for (operation in WatchSyncOperation.entries) {
            val emitted = mutableListOf<Map<String, Any>>()
            val trace = WatchSyncDiagnostics(operation, WatchTransportKind.BLE, emitted::add)
            val message = "private-packet-AB123 heartbeat=72"
            runCatching {
                trace.at("health", WatchSyncStage.SYNC) {
                    trace.at("basic_sleep", WatchSyncStage.PAGE_DATA) {
                        trace.at(phase = WatchSyncPhase.RECEIVE) { throw SocketTimeoutException(message) }
                    }
                }
            }
            val expected = mapOf(
                "operation" to operation.code, "transport" to "ble",
                "feature" to "basic_sleep", "stage" to "page_data",
                "phase" to "receive", "result" to "timeout",
            )
            assertEquals(listOf(expected), emitted)
            val row = DiagnosticLogCodec.sanitize(1, "WARN", "sync", "sync_stage_failed", emitted.single())
            assertEquals(expected, row.details)
            assertFalse(DiagnosticLogCodec.encode(row).contains(message))
        }
    }

    @Test
    fun aRecoveredOptionalStreamFailureIsStillLoggedAndTheNextStreamHasItsOwnContext() {
        val emitted = mutableListOf<Map<String, Any>>()
        val trace = WatchSyncDiagnostics(WatchSyncOperation.BACKGROUND, WatchTransportKind.BLE, emitted::add)
        trace.at("health", WatchSyncStage.SYNC) {
            runCatching {
                trace.at("true_sleep", WatchSyncStage.FILE_BLOCK, WatchSyncPhase.PARSE) {
                    throw WatchProtocolException("invalid sleep sample")
                }
            }.getOrNull()
            runCatching {
                trace.at("workout", WatchSyncStage.PAGE_DATA, WatchSyncPhase.RECEIVE) {
                    throw WatchTransportException("ble_disconnected_133", "private device details")
                }
            }.getOrNull()
        }
        assertEquals(listOf("true_sleep", "workout"), emitted.map { it["feature"] })
        assertEquals(listOf("parse_failed", "disconnected"), emitted.map { it["result"] })
        assertEquals("ble_disconnected_133", emitted.last()["code"])
    }

    @Test
    fun watchdogTimeoutIsNotReportedAsDisconnectAndDuplicateRetriesAreSuppressed() {
        val emitted = mutableListOf<Map<String, Any>>()
        val trace = WatchSyncDiagnostics(WatchSyncOperation.MANUAL, WatchTransportKind.BLE, emitted::add)
        repeat(3) {
            runCatching {
                trace.at("stress", WatchSyncStage.FILE_BLOCK, WatchSyncPhase.RECEIVE) {
                    throw WatchTransportException("session_timeout", "no data")
                }
            }
        }
        assertEquals("timeout", emitted.single()["result"])
        assertEquals("session_timeout", emitted.single()["code"])
    }

    @Test
    fun sendReceiveParseAndImportFailuresHaveDistinctCodes() {
        fun code(error: Exception, stage: WatchSyncStage, phase: WatchSyncPhase? = null) =
            WatchSyncDiagnostics.classify(error, stage, phase)
        assertEquals("timeout", code(WatchTransportException("ble_write_timeout", ""), WatchSyncStage.FILE_BLOCK, WatchSyncPhase.SEND))
        assertEquals("disconnected", code(EOFException(), WatchSyncStage.PAGE_DATA, WatchSyncPhase.RECEIVE))
        assertEquals("parse_failed", code(WatchFrameException("CRC"), WatchSyncStage.PAGE_DATA, WatchSyncPhase.RECEIVE))
        assertEquals("protocol_error", code(WatchProtocolException("NAK"), WatchSyncStage.FILE_INIT))
        assertEquals("import_failed", code(IOException("disk"), WatchSyncStage.IMPORT))
        assertEquals("cancelled", code(WatchTransportException("ble_closed", ""), WatchSyncStage.SYNC))
    }

    @Test
    fun arbitraryFeatureAndTransportCodesDoNotEnterTheExport() {
        val emitted = mutableListOf<Map<String, Any>>()
        val trace = WatchSyncDiagnostics(WatchSyncOperation.PULL, WatchTransportKind.BLE, emitted::add)
        runCatching {
            trace.at("raw_54321", WatchSyncStage.PAGE_DATA) {
                throw WatchTransportException("ble_private_12345", "payload-98765")
            }
        }
        assertEquals("health", emitted.single()["feature"])
        assertFalse("code" in emitted.single())
        assertTrue(emitted.single().values.none { "54321" in it.toString() || "98765" in it.toString() })
    }

    @Test
    fun healthFileInitExportsOnlyTheOutcomeAndOtherFilesKeepTypedStatusCodes() {
        val warnings = mutableListOf<Map<String, Any>>()
        val info = mutableListOf<Map<String, Any>>()
        val trace = WatchSyncDiagnostics(WatchSyncOperation.BACKGROUND, WatchTransportKind.RFCOMM, warnings::add, info::add)
        trace.at("stress", WatchSyncStage.SYNC) { trace.noDownloadableFile() }
        trace.at("ecg", WatchSyncStage.SYNC) { trace.fileEmpty(207) }
        runCatching {
            trace.at("true_sleep", WatchSyncStage.FILE_INIT) {
                throw WatchFileInitRejected(100004)
            }
        }
        val failure = warnings.single()
        assertEquals("protocol_error", failure["result"])
        fun sanitize(event: String, values: Map<String, Any>) =
            DiagnosticLogCodec.sanitize(1, "INFO", "sync", event, values).details
        val empty = sanitize("file_init_result", info.first())
        assertEquals("no_downloadable_file", empty["result"])
        assertFalse("device_code" in empty)
        for (feature in listOf("stress", "true_sleep", "rri")) {
            val clean = sanitize("sync_stage_failed", failure + mapOf(
                "feature" to feature, "has_file_fields" to true, "file_size" to -1, "raw_packet" to "payload",
            ))
            assertEquals(setOf("feature", "operation", "result", "stage", "transport"), clean.keys)
        }
        val ecg = info.last()
        assertEquals(207L, sanitize("file_init_result", ecg)["device_code"])
        assertFalse("device_code" in sanitize("file_init_result", ecg + ("stage" to "file_block")))
        assertFalse("device_code" in sanitize("file_init_result", ecg + ("device_code" to "raw-beef")))
        assertFalse("device_code" in sanitize("file_init_result", ecg + ("device_code" to -1)))
        assertFalse("device_code" in sanitize("health_import", ecg))
    }
}
