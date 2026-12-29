package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchFrameException
import xyz.orachen.health.panel.watch.WatchProtocolException
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException

class WatchSyncDiagnosticsTest {
    @Test
    fun manualAndBackgroundTelemetryRetainTheDeepestFailureWithNoPayloadOrMessage() {
        for (operation in WatchSyncOperation.entries) {
            val emitted = mutableListOf<Map<String, String>>()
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
        val emitted = mutableListOf<Map<String, String>>()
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
        val emitted = mutableListOf<Map<String, String>>()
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
        val emitted = mutableListOf<Map<String, String>>()
        val trace = WatchSyncDiagnostics(WatchSyncOperation.PULL, WatchTransportKind.BLE, emitted::add)
        runCatching {
            trace.at("raw_54321", WatchSyncStage.PAGE_DATA) {
                throw WatchTransportException("ble_private_12345", "payload-98765")
            }
        }
        assertEquals("health", emitted.single()["feature"])
        assertFalse("code" in emitted.single())
        assertTrue(emitted.single().values.none { it.contains("54321") || it.contains("98765") })
    }
}
