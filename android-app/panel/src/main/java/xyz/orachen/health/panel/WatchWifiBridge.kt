package xyz.orachen.health.panel

import android.content.Context
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Arrays
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import xyz.orachen.health.panel.watch.WatchSession
import xyz.orachen.health.panel.watch.WatchWifiNetwork
import xyz.orachen.health.panel.watch.WatchWifiReadResult
import xyz.orachen.health.panel.watch.WatchWifiReadStatus
import xyz.orachen.health.panel.watch.WatchWifiRootReader
import xyz.orachen.health.panel.watch.WatchWifiSupport

/**
 * In-memory catalog exposed to the settings WebView. Passwords never cross the JS boundary and
 * are discarded when the user clears the catalog or the HP process exits.
 */
internal object WatchWifiCatalog {
    private class Entry(
        val id: String,
        val network: WatchWifiNetwork,
    )

    private var generation = 0L
    private var entries = linkedMapOf<String, Entry>()

    @Synchronized
    fun replace(networks: List<WatchWifiNetwork>, scanGeneration: Long): Boolean {
        if (generation != scanGeneration) return false
        val next = linkedMapOf<String, Entry>()
        networks.forEachIndexed { index, network ->
            val id = "wifi-$scanGeneration-$index"
            next[id] = Entry(id, network)
        }
        entries = next
        return true
    }

    @Synchronized
    fun currentGeneration(): Long = generation

    @Synchronized
    fun nextGeneration(): Long {
        generation++
        entries.clear()
        return generation
    }

    @Synchronized
    fun clear() {
        generation++
        entries.clear()
    }

    @Synchronized
    fun selected(ids: List<String>): List<WatchWifiNetwork> =
        ids.distinct().mapNotNull { entries[it]?.network }

    @Synchronized
    fun safeJson(): JSONArray {
        val result = JSONArray()
        for (entry in entries.values) {
            val network = entry.network
            result.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("ssid", network.ssid)
                    .put("security", network.securityLabel)
                    .put("hidden", network.hidden)
                    .put("supported", network.supportedByProtocol)
                    .put("last_connected_ms", network.lastConnectedMs),
            )
        }
        return result
    }
}

/**
 * Queues user-selected or newly joined Wi-Fi networks without writing credentials to disk.
 * One authenticated watch session drains the queue so a bulk import uses a single connection.
 */
internal object WatchWifiSyncQueue {
    private val pending = linkedMapOf<String, WatchWifiNetwork>()
    private var status = "idle"
    private var resultMessage = ""
    private var lastSuccessCount = 0
    private var lastFailureCount = 0

    @Synchronized
    fun enqueueAll(networks: List<WatchWifiNetwork>): Int {
        var added = 0
        for (network in networks) {
            if (!network.supportedByProtocol) continue
            val key = fingerprint(network)
            if (pending.put(key, network) == null) added++
        }
        if (added > 0) {
            status = "queued"
            resultMessage = "已加入 $added 个 Wi-Fi 网络，等待连接手表"
        }
        return added
    }

    @Synchronized
    fun hasWork(): Boolean = pending.isNotEmpty()

    @Synchronized
    fun clear() {
        pending.clear()
        status = "idle"
        resultMessage = ""
        lastSuccessCount = 0
        lastFailureCount = 0
    }

    @Synchronized
    fun deliver(session: WatchSession): String {
        if (pending.isEmpty()) return ""
        status = "sending"
        resultMessage = "正在向手表发送保存的 Wi-Fi 网络"
        if (session.wifiSyncSupport() == WatchWifiSupport.UNSUPPORTED) {
            pending.clear()
            status = "unsupported"
            resultMessage = "当前手表或手环未声明支持 Wi-Fi 同步"
            lastSuccessCount = 0
            lastFailureCount = 0
            return resultMessage
        }

        var succeeded = 0
        var failed = 0
        var transportInterrupted = false
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val network = iterator.next().value
            val acknowledgement = try {
                session.sendWifiNetwork(network)
            } catch (_: Exception) {
                failed++
                iterator.remove()
                transportInterrupted = true
                break
            }
            iterator.remove()
            if (acknowledgement.valid && acknowledgement.success) {
                succeeded++
            } else {
                failed++
            }
        }
        lastSuccessCount = succeeded
        lastFailureCount = failed
        status = when {
            transportInterrupted -> "interrupted"
            failed == 0 -> "success"
            succeeded == 0 -> "failed"
            else -> "partial"
        }
        resultMessage = buildString {
            append("Wi-Fi 同步完成：成功 $succeeded 个")
            if (failed > 0) append("，未确认 $failed 个")
            if (transportInterrupted) append("；连接中断后已停止本次发送")
            append("。")
        }
        return resultMessage
    }

    @Synchronized
    fun stateJson(): JSONObject = JSONObject()
        .put("pending", pending.size)
        .put("status", status)
        .put("message", resultMessage)
        .put("success_count", lastSuccessCount)
        .put("failure_count", lastFailureCount)

    private fun fingerprint(network: WatchWifiNetwork): String {
        val material = buildString {
            append("HealthPanel/wifi/v1\u0000")
            append(network.ssid)
            append('\u0000')
            append(network.password)
            append('\u0000')
            append(network.encodeType)
        }.toByteArray(StandardCharsets.UTF_8)
        return try {
            MessageDigest.getInstance("SHA-256").digest(material)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } finally {
            Arrays.fill(material, 0)
        }
    }
}

internal object WatchWifiBridge {
    private enum class ScanPhase {
        IDLE,
        SCANNING,
        READY,
        ERROR,
    }

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hp-wifi-config").apply { isDaemon = true }
    }
    private var phase = ScanPhase.IDLE
    private var message = "尚未读取手机保存的 Wi-Fi 网络"

    @Synchronized
    fun beginScan(@Suppress("UNUSED_PARAMETER") context: Context): Boolean {
        if (phase == ScanPhase.SCANNING) return false
        val generation = WatchWifiCatalog.nextGeneration()
        phase = ScanPhase.SCANNING
        message = "正在请求 Root 并读取已保存网络；密码只保留在本次内存中"
        worker.execute {
            val result = WatchWifiRootReader.readSavedNetworks()
            finishScan(generation, result)
        }
        return true
    }

    private fun finishScan(generation: Long, result: WatchWifiReadResult) {
        synchronized(this) {
            if (WatchWifiCatalog.currentGeneration() != generation) return
            if (result.status == WatchWifiReadStatus.OK) {
                if (!WatchWifiCatalog.replace(result.networks, generation)) return
                phase = ScanPhase.READY
                val supported = result.networks.count { it.supportedByProtocol }
                message = "已读取 ${result.networks.size} 个保存的网络，其中 $supported 个可发送到手表"
            } else {
                phase = ScanPhase.ERROR
                message = when (result.status) {
                    WatchWifiReadStatus.ROOT_DENIED -> "未取得 Root 权限，无法读取系统 Wi-Fi 配置"
                    WatchWifiReadStatus.FILE_UNAVAILABLE -> "系统 Wi-Fi 配置不可用或尚未保存网络"
                    WatchWifiReadStatus.TIMEOUT -> "读取 Wi-Fi 配置超时，请检查 Root 管理器"
                    WatchWifiReadStatus.EMPTY -> "手机中没有可读取的已保存 Wi-Fi 网络"
                    else -> "系统 Wi-Fi 配置无法解析，可能是不受支持的 ColorOS 版本"
                }
            }
        }
    }

    @Synchronized
    fun clearCatalog() {
        WatchWifiCatalog.clear()
        phase = ScanPhase.IDLE
        message = "已清除内存中的 Wi-Fi 网络列表"
    }

    @Synchronized
    fun enqueueSelected(context: Context, ids: List<String>): Boolean {
        val selected = WatchWifiCatalog.selected(ids)
        if (selected.isEmpty()) return false
        if (WatchWifiSyncQueue.enqueueAll(selected) == 0) return false
        WatchAutoSyncService.start(context.applicationContext)
        WatchAutoSyncService.syncNow(context.applicationContext)
        return true
    }

    @Synchronized
    fun stateJson(context: Context): String {
        val enabled = WatchFeaturePreferences.read(context.applicationContext)
            .optBoolean("wifi_sync", false)
        return JSONObject()
            .put("enabled", enabled)
            .put("scanning", phase == ScanPhase.SCANNING)
            .put("phase", phase.name.lowercase())
            .put("message", message)
            .put("networks", WatchWifiCatalog.safeJson())
            .put("queue", WatchWifiSyncQueue.stateJson())
            .toString()
    }
}
