package xyz.orachen.health.panel

import xyz.orachen.health.panel.watch.WatchAuthenticationException
import xyz.orachen.health.panel.watch.WatchFileInitRejected
import xyz.orachen.health.panel.watch.WatchFrameException
import xyz.orachen.health.panel.watch.WatchHealthStream
import xyz.orachen.health.panel.watch.WatchProtocolException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.IdentityHashMap

internal enum class WatchSyncOperation(val code: String) {
    MANUAL("manual"), PULL("pull"), REBIND("rebind"), BACKGROUND("background"),
}

internal enum class WatchSyncStage(val code: String) {
    LINK("link"), SESSION("session"), AUTH("authenticate"), CAPABILITIES("capabilities"),
    CURSOR("read_cursor"), SYNC("sync"), QUERY("query"),
    PAGE_COUNT("page_count"), PAGE_DATA("page_data"), FILE_INIT("file_init"),
    FILE_INFO("file_info"), FILE_BLOCK("file_block"), FILE_COMPLETE("file_complete"),
    IMPORT("import"), INTERACTION("interaction"),
}

internal enum class WatchSyncPhase(val code: String) {
    SEND("send"), RECEIVE("receive"), DECODE("decode"), PARSE("parse"),
}

/** Failure-only tracing, with bounded, fixed-code output. The session worker owns the scopes. */
internal class WatchSyncDiagnostics(
    private val operation: WatchSyncOperation,
    private val transport: WatchTransportKind,
    private val emit: (Map<String, Any>) -> Unit,
    private val emitFileResult: (Map<String, Any>) -> Unit = {},
) {
    val operationCode: String get() = operation.code
    private data class Location(
        val feature: String,
        val stage: WatchSyncStage,
        val phase: WatchSyncPhase? = null,
    )

    private val owner = Thread.currentThread()
    private var current = Location("session", WatchSyncStage.SESSION)
    private val reported = IdentityHashMap<Throwable, Unit>()
    private val emitted = HashSet<Pair<Location, String>>()

    fun <T> at(
        feature: String? = null,
        stage: WatchSyncStage? = null,
        phase: WatchSyncPhase? = null,
        work: () -> T,
    ): T {
        if (Thread.currentThread() !== owner) return work()
        val previous = current
        current = Location(
            feature = feature?.let { if (it in supportedFeatures) it else "health" } ?: previous.feature,
            stage = stage ?: previous.stage,
            phase = phase ?: if (feature == null && stage == null) previous.phase else null,
        )
        try {
            return work()
        } catch (error: Exception) {
            record(error)
            throw error
        } finally {
            current = previous
        }
    }

    fun record(error: Exception) {
        if (Thread.currentThread() !== owner || reported.size >= 96 || chain(error).any(reported::containsKey)) return
        reported[error] = Unit
        val result = classify(error, current.stage, current.phase)
        // User cancellation and deliberate link rotation are not sync failures.
        if (result == "cancelled" || !emitted.add(current to result)) return
        val rejection = chain(error).filterIsInstance<WatchFileInitRejected>().firstOrNull()
        runCatching { emit(details(current, result, transportCode(error), rejection?.deviceCode)) }
    }

    fun fileEmpty(deviceCode: Int? = null) = fileInitResult("no_new_data", deviceCode)

    fun noDownloadableFile() = fileInitResult("no_downloadable_file")

    fun fileOffered() = fileInitResult("file_offered")

    private fun fileInitResult(result: String, deviceCode: Int? = null) {
        if (Thread.currentThread() !== owner) return
        val location = current.copy(stage = WatchSyncStage.FILE_INIT, phase = null)
        if (!emitted.add(location to result)) return
        runCatching {
            emitFileResult(details(location, result, deviceCode = deviceCode))
        }
    }

    private fun details(
        location: Location,
        result: String,
        code: String? = null,
        deviceCode: Int? = null,
    ): Map<String, Any> = buildMap {
        put("operation", operation.code)
        put("transport", transport.code)
        put("feature", location.feature)
        put("stage", location.stage.code)
        location.phase?.let { put("phase", it.code) }
        put("result", result)
        code?.let { put("code", it) }
        if (location.stage == WatchSyncStage.FILE_INIT) {
            deviceCode?.takeIf { it >= 0 }?.let { put("device_code", it) }
        }
    }

    companion object {
        private val supportedFeatures = WatchHealthStream.entries.mapTo(mutableSetOf()) { it.key }.apply {
            addAll(listOf("session", "health", "binding", "battery", "activity_backfill", "daily_totals", "dictionary",
                "workout_gps", "workout_heart_rate", "workout_pace", "pulse", "notifications", "weather"))
        }
        private val gattStatusPattern = Regex("""ble_(?:gatt|disconnected)_\d{1,5}""")
        private val transportCodes = setOf(
            "ble_closed", "link_closed", "session_timeout", "rfcomm_open_timeout", "ble_open_timeout",
            "ble_connect_timeout", "ble_connect_rejected", "ble_disconnected",
            "ble_mtu_timeout", "ble_discovery_timeout", "ble_discovery_failed", "ble_service_missing",
            "ble_descriptor_missing", "ble_notify_missing", "ble_notify_unsupported",
            "ble_subscribe_timeout", "ble_subscribe_failed", "ble_not_ready",
            "ble_write_timeout", "ble_write_failed", "ble_write_rejected", "ble_write_missing",
            "ble_write_unsupported", "ble_receive_error", "ble_rx_overflow", "ble_frame_too_large",
        )

        private fun chain(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(8)

        private fun transportCode(error: Throwable): String? = chain(error)
            .filterIsInstance<WatchTransportException>()
            .map { it.code }
            .firstOrNull { it in transportCodes || gattStatusPattern.matches(it) }

        fun classify(error: Throwable, stage: WatchSyncStage, phase: WatchSyncPhase?): String {
            val causes = chain(error).toList()
            val code = transportCode(error)
            return when {
                code in setOf("ble_closed", "link_closed") -> "cancelled"
                code?.endsWith("_timeout") == true || causes.any { it is SocketTimeoutException } -> "timeout"
                code?.startsWith("ble_disconnected") == true || causes.any { it is EOFException } -> "disconnected"
                causes.any { it is InterruptedException || it is InterruptedIOException } -> "interrupted"
                causes.any { it is SecurityException } -> "permission_denied"
                causes.any { it is WatchAuthenticationException } -> "authentication_rejected"
                stage == WatchSyncStage.IMPORT -> "import_failed"
                stage == WatchSyncStage.CURSOR -> "cursor_failed"
                causes.any { it is WatchFrameException } ||
                    phase == WatchSyncPhase.PARSE || phase == WatchSyncPhase.DECODE -> "parse_failed"
                code != null -> "transport_error"
                causes.any { it is WatchProtocolException } -> "protocol_error"
                causes.any { it is IOException } -> "io_error"
                else -> "unexpected_error"
            }
        }
    }
}
