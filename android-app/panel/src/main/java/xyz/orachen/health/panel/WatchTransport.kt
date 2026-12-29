package xyz.orachen.health.panel

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import androidx.annotation.RequiresPermission
import xyz.orachen.health.panel.watch.WatchProtocolConstants
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal enum class WatchTransportKind(val code: String, val label: String, val connectTimeoutMs: Long) {
    RFCOMM("rfcomm", "经典蓝牙", 15_000L),
    BLE("ble", "低功耗蓝牙", 25_000L),
}

internal fun watchTransportOrder(deviceType: Int, confirmed: WatchTransportKind?): List<WatchTransportKind> {
    val classic = WatchTransportKind.RFCOMM
    val ble = WatchTransportKind.BLE
    return when (confirmed) {
        // An authenticated session is stronger evidence than Android's cached device type.
        WatchTransportKind.RFCOMM ->
            if (deviceType == BluetoothDevice.DEVICE_TYPE_CLASSIC) listOf(classic) else listOf(classic, ble)
        WatchTransportKind.BLE ->
            if (deviceType == BluetoothDevice.DEVICE_TYPE_LE) listOf(ble) else listOf(ble, classic)
        null -> when (deviceType) {
            BluetoothDevice.DEVICE_TYPE_LE -> listOf(ble)
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> listOf(classic)
            else -> listOf(classic, ble)
        }
    }
}

internal class WatchTransportException(val code: String, message: String) : IOException(message)

/** One cancellable link. Protocol sessions above this interface use the same framing on both links. */
internal interface WatchTransport : Closeable {
    val kind: WatchTransportKind
    val connectTimeoutMs: Long get() = kind.connectTimeoutMs
    val inputStream: InputStream
    val outputStream: OutputStream
    val maxFrameBytes: Int get() = 65_535
    fun connect()
    fun abort(error: WatchTransportException) = close()
}

@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
internal fun createWatchTransport(
    context: Context,
    device: BluetoothDevice,
    operation: WatchSyncOperation = WatchSyncOperation.BACKGROUND,
): WatchTransport = WatchTransportRoute(
    watchTransportOrder(device.type, WatchDevicePreferences.confirmedTransport(context, device.address)),
    create = { kind ->
        when (kind) {
            WatchTransportKind.BLE -> WatchBleTransport(context.applicationContext, device)
            WatchTransportKind.RFCOMM -> RfcommWatchTransport(
                device.createRfcommSocketToServiceRecord(WatchProtocolConstants.HUAWEI_RFCOMM_UUID),
            )
        }
    },
    report = { kind, durationMs, error ->
        if (error == null) {
            WatchDiagnosticLog.info(
                context, "connect", "transport_opened",
                mapOf("transport" to kind.code, "duration_ms" to durationMs, "operation" to operation.code),
            )
        } else {
            WatchDiagnosticLog.warn(
                context, "connect", "transport_failed",
                mapOf("transport" to kind.code, "code" to error, "duration_ms" to durationMs,
                    "operation" to operation.code, "stage" to "link"),
            )
        }
    },
)

/** Try each eligible link once. Once opened, the session owns that link until it is closed. */
internal class WatchTransportRoute(
    private val order: List<WatchTransportKind>,
    private val create: (WatchTransportKind) -> WatchTransport,
    private val budget: (WatchTransportKind) -> Long = { it.connectTimeoutMs },
    private val report: (WatchTransportKind, Long, String?) -> Unit = { _, _, _ -> },
) : WatchTransport {
    private val lock = Any()
    private var closed = false
    private var opening: WatchTransport? = null
    private var established: WatchTransport? = null
    private var attemptedKind = order.first()
    override val kind: WatchTransportKind get() = synchronized(lock) { attemptedKind }
    override val connectTimeoutMs: Long get() = order.sumOf(budget) + 2_000L
    override val inputStream: InputStream get() = connectedLink().inputStream
    override val outputStream: OutputStream get() = connectedLink().outputStream
    override val maxFrameBytes: Int get() = connectedLink().maxFrameBytes

    override fun connect() {
        var lastFailure: IOException? = null
        for (candidate in order) {
            val started = System.nanoTime()
            val error = try {
                open(candidate)
                null
            } catch (error: IOException) {
                error
            }
            report(
                candidate,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                error?.let { (it as? WatchTransportException)?.code ?: "connect_io" },
            )
            if (error == null) return
            synchronized(lock) { requireOpen() }
            if (Thread.currentThread().isInterrupted) throw error
            lastFailure = error
        }
        throw checkNotNull(lastFailure)
    }

    private fun open(candidate: WatchTransportKind) {
        synchronized(lock) {
            requireOpen()
            attemptedKind = candidate
        }
        val link = create(candidate)
        var opened = false
        var expired = false
        try {
            synchronized(lock) {
                requireOpen()
                opening = link
            }
            val timeoutTask = timeouts.schedule({
                val shouldClose = synchronized(lock) {
                    (!closed && opening === link).also { expired = it }
                }
                if (shouldClose) runCatching { link.close() }
            }, budget(candidate), TimeUnit.MILLISECONDS)
            try {
                link.connect()
                synchronized(lock) {
                    requireOpen()
                    if (expired) throw timeout(candidate)
                    established = link
                    opening = null
                    opened = true
                }
            } catch (error: IOException) {
                throw synchronized(lock) {
                    requireOpen()
                    if (expired) timeout(candidate) else error
                }
            } finally {
                timeoutTask.cancel(false)
            }
        } finally {
            if (!opened) {
                synchronized(lock) {
                    if (opening === link) opening = null
                }
                runCatching { link.close() }
            }
        }
    }

    private fun connectedLink(): WatchTransport = synchronized(lock) {
        requireOpen()
        established ?: throw IOException("设备蓝牙通道尚未建立")
    }

    private fun requireOpen() {
        if (closed) throw WatchTransportException("link_closed", "设备蓝牙连接已关闭")
    }

    override fun close() = shutdown(null)

    override fun abort(error: WatchTransportException) = shutdown(error)

    private fun shutdown(error: WatchTransportException?) {
        val link = synchronized(lock) {
            closed = true
            (established ?: opening).also { established = null; opening = null }
        }
        if (error == null) link?.close() else link?.abort(error)
    }

    private companion object {
        val timeouts = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "HP-watch-link-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        fun timeout(kind: WatchTransportKind) =
            WatchTransportException("${kind.code}_open_timeout", "${kind.label}连接超时。")
    }
}

private class RfcommWatchTransport(private val socket: BluetoothSocket) : WatchTransport {
    override val kind = WatchTransportKind.RFCOMM
    override val inputStream: InputStream get() = socket.inputStream
    override val outputStream: OutputStream get() = socket.outputStream

    @android.annotation.SuppressLint("MissingPermission") // The callers verify BLUETOOTH_CONNECT.
    override fun connect() = socket.connect()

    override fun close() = socket.close()
}
