package xyz.orachen.health.panel.watch

import java.io.InputStream
import java.util.Arrays
import java.util.concurrent.TimeUnit

internal enum class WatchWifiReadStatus {
    OK,
    EMPTY,
    ROOT_DENIED,
    FILE_UNAVAILABLE,
    PARSE_ERROR,
    TIMEOUT,
}

internal class WatchWifiReadResult(
    val status: WatchWifiReadStatus,
    val networks: List<WatchWifiNetwork> = emptyList(),
)

/**
 * On-demand Root reader. Credentials stay in memory and are never written to HP preferences,
 * temporary files, diagnostics, or logs.
 */
internal object WatchWifiRootReader {
    private val paths = listOf(
        "/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml",
        "/data/misc/wifi/WifiConfigStore.xml",
    )
    private const val MAX_XML_BYTES = 4 * 1024 * 1024
    private const val MAX_DIAGNOSTIC_BYTES = 4096
    private const val TIMEOUT_SECONDS = 15L

    fun readSavedNetworks(): WatchWifiReadResult {
        var unavailable = false
        for (path in paths) {
            val processResult = readPath(path)
            when (processResult.status) {
                WatchWifiReadStatus.ROOT_DENIED,
                WatchWifiReadStatus.TIMEOUT,
                -> return WatchWifiReadResult(processResult.status)
                WatchWifiReadStatus.FILE_UNAVAILABLE -> {
                    unavailable = true
                    continue
                }
                WatchWifiReadStatus.OK -> {
                    val parsed = try {
                        Result.success(WatchWifiConfigParser.parse(processResult.xml))
                    } catch (error: Exception) {
                        Result.failure(error)
                    } finally {
                        Arrays.fill(processResult.xml, 0)
                    }
                    val networks = parsed.getOrElse {
                        return WatchWifiReadResult(WatchWifiReadStatus.PARSE_ERROR)
                    }
                    return if (networks.isEmpty()) {
                        WatchWifiReadResult(WatchWifiReadStatus.EMPTY)
                    } else {
                        WatchWifiReadResult(WatchWifiReadStatus.OK, networks)
                    }
                }
                WatchWifiReadStatus.EMPTY,
                WatchWifiReadStatus.PARSE_ERROR,
                -> return WatchWifiReadResult(processResult.status)
            }
        }
        return WatchWifiReadResult(
            if (unavailable) WatchWifiReadStatus.FILE_UNAVAILABLE else WatchWifiReadStatus.EMPTY,
        )
    }

    private data class ProcessRead(
        val status: WatchWifiReadStatus,
        val xml: ByteArray = ByteArray(0),
    )

    private fun readPath(path: String): ProcessRead {
        val command = "cat -- " + shellQuote(path)
        val process = try {
            ProcessBuilder("su", "-M", "-c", command).start()
        } catch (_: Exception) {
            return ProcessRead(WatchWifiReadStatus.ROOT_DENIED)
        }
        val output = BoundedCapture(MAX_XML_BYTES)
        val error = BoundedCapture(MAX_DIAGNOSTIC_BYTES)
        val outThread = captureThread(process.inputStream, output, "hp-wifi-config-out")
        val errThread = captureThread(process.errorStream, error, "hp-wifi-config-err")
        return try {
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                output.wipe()
                ProcessRead(WatchWifiReadStatus.TIMEOUT)
            } else {
                outThread.join(1_000L)
                errThread.join(1_000L)
                val diagnostics = error.text().lowercase()
                when {
                    process.exitValue() != 0 &&
                        (diagnostics.contains("no such file") ||
                            diagnostics.contains("not found")) ->
                        ProcessRead(WatchWifiReadStatus.FILE_UNAVAILABLE)
                    process.exitValue() != 0 ->
                        ProcessRead(WatchWifiReadStatus.ROOT_DENIED)
                    output.overflowed ->
                        ProcessRead(WatchWifiReadStatus.PARSE_ERROR)
                    output.size == 0 ->
                        ProcessRead(WatchWifiReadStatus.FILE_UNAVAILABLE)
                    else -> {
                        val bytes = output.bytes()
                        output.wipe()
                        ProcessRead(WatchWifiReadStatus.OK, bytes)
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            ProcessRead(WatchWifiReadStatus.TIMEOUT)
        } finally {
            output.wipe()
            error.wipe()
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    private fun captureThread(
        stream: InputStream,
        target: BoundedCapture,
        name: String,
    ): Thread = Thread({
        runCatching { target.capture(stream) }
    }, name).apply {
        isDaemon = true
        start()
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    private class BoundedCapture(private val limit: Int) {
        private val data = ByteArray(limit)
        var overflowed: Boolean = false
            private set
        var size: Int = 0
            private set

        fun capture(input: InputStream) {
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val keep = minOf(count, limit - size)
                    if (keep > 0) {
                        System.arraycopy(buffer, 0, data, size, keep)
                        size += keep
                    }
                    if (keep < count) overflowed = true
                }
            } finally {
                Arrays.fill(buffer, 0)
            }
        }

        fun bytes(): ByteArray = data.copyOf(size)

        fun text(): String = String(data, 0, size, Charsets.UTF_8)

        fun wipe() {
            Arrays.fill(data, 0)
            size = 0
        }
    }
}
