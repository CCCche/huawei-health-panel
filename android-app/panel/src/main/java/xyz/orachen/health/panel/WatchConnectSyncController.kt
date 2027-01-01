package xyz.orachen.health.panel

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

internal data class WatchSyncCandidate(
    val address: String,
    val name: String,
)

internal data class WatchSyncTargetResolution(
    val start: WatchSyncCandidate? = null,
    val choices: List<WatchSyncCandidate> = emptyList(),
)

internal object WatchSyncTargetResolver {
    // Only a device-picker alias; transport selection never uses the advertised name.
    private val shortBandName = Regex(
        """^(?:HUAWEI\s*B\d+|Band\s*9)(?:$|[\s_-])""",
        RegexOption.IGNORE_CASE,
    )

    fun resolve(
        savedAddress: String?,
        bonded: List<WatchSyncCandidate>,
    ): WatchSyncTargetResolution {
        val normalized = bonded
            .map {
                it.copy(
                    address = it.address.trim().uppercase(),
                    name = it.name.trim().ifBlank { "已配对设备" },
                )
            }
            .filter { it.address.matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")) }
        normalized.firstOrNull {
            it.address.equals(savedAddress?.trim(), ignoreCase = true)
        }?.let { return WatchSyncTargetResolution(start = it) }

        val wearables = normalized.filter { (_, name) ->
            val huawei = name.contains("HUAWEI", ignoreCase = true) || name.contains("华为")
            val wearable = name.contains("WATCH", ignoreCase = true) ||
                name.contains("BAND", ignoreCase = true) ||
                name.contains("手表") || name.contains("手环")
            shortBandName.containsMatchIn(name) || (huawei && wearable)
        }
        if (wearables.size == 1) {
            return WatchSyncTargetResolution(start = wearables.single())
        }
        return when (wearables.size) {
            0 -> WatchSyncTargetResolution()
            1 -> WatchSyncTargetResolution(start = wearables.single())
            else -> WatchSyncTargetResolution(
                choices = wearables.sortedWith(
                    compareBy<WatchSyncCandidate> { it.name.lowercase() }
                        .thenBy { it.address },
                ),
            )
        }
    }
}

internal data class WatchConnectSyncState(
    val phase: String,
    val headline: String,
    val detail: String,
    val progress: Int,
    val devices: List<WatchSyncCandidate>,
    val canRebind: Boolean,
    val version: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("phase", phase)
        .put("headline", headline)
        .put("detail", detail)
        .put("progress", progress)
        .put(
            "devices",
            JSONArray().also { array ->
                for (device in devices) {
                    array.put(
                        JSONObject()
                            .put("address", device.address)
                            .put("name", device.name),
                    )
                }
            },
        )
        .put("can_rebind", canRebind)
        .put("version", version)
}

/**
 * Drives the one-tap watch flow from device selection through an authenticated health sync.
 * Progress is exposed as a small immutable state snapshot so the HP web UI can render every
 * step in the same glass modal used by the rest of the panel.
 */
internal class WatchConnectSyncController(
    context: Context,
    private val requestBluetoothPermission: () -> Unit,
) {
    private data class Target(
        val device: BluetoothDevice,
        val candidate: WatchSyncCandidate,
    )

    private companion object {
        const val PHASE_IDLE = "idle"
        const val PHASE_PERMISSION = "permission"
        const val PHASE_CHOOSE = "choose"
        const val PHASE_PREPARING = "preparing"
        const val PHASE_CONNECTING = "connecting"
        const val PHASE_SUCCESS = "success"
        const val PHASE_PARTIAL = "partial"
        const val PHASE_ERROR = "error"
        const val PHASE_CANCELLED = "cancelled"
        const val MAX_BUSY_RETRIES = 24
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val connection = WatchConnectionCheck(app)
    private val lock = Any()
    private val pendingTargets = LinkedHashMap<String, Target>()
    private var generation = 0
    private var version = 0L
    private var backgroundWasPaused = false
    private var pendingRebind = false
    private var operation = "manual"

    @Volatile
    private var current = WatchConnectSyncState(
        phase = PHASE_IDLE,
        headline = "",
        detail = "",
        progress = 0,
        devices = emptyList(),
        canRebind = false,
        version = 0L,
    )

    fun stateJson(): String = current.toJson().toString()

    fun begin(fromPull: Boolean = false) = begin(forceRebind = false, fromPull = fromPull)

    fun rebind() = begin(forceRebind = true)

    private fun begin(forceRebind: Boolean, fromPull: Boolean = false) {
        val requestedOperation = when {
            forceRebind -> "rebind"
            fromPull -> "pull"
            else -> "manual"
        }
        val alreadyRunning = current.phase in setOf(PHASE_PERMISSION, PHASE_PREPARING, PHASE_CONNECTING)
        WatchDiagnosticLog.info(
            app,
            "connect",
            "connect_requested",
            mapOf(
                "operation" to requestedOperation,
                "result" to if (alreadyRunning) "already_running" else "accepted",
            ),
        )
        if (alreadyRunning) return
        operation = requestedOperation
        generation++
        main.removeCallbacksAndMessages(null)
        connection.cancel()
        pendingTargets.clear()
        pendingRebind = forceRebind
        if (!PanelSyncManager.currentState(app).independent) {
            fail(
                "无法开始互联连接",
                "请先在「健康数据来源」中切换到互联模式。",
            )
            return
        }
        if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            publish(
                PHASE_PERMISSION,
                "需要附近设备权限",
                "请允许 Health Panel 访问附近设备，授权后会自动继续连接并同步。",
                progress = WatchConnectProgress.PERMISSION,
            )
            requestBluetoothPermission()
            return
        }
        resolveAndStart()
    }

    fun onPermissionResult(granted: Boolean) {
        if (current.phase != PHASE_PERMISSION) return
        if (!granted) {
            fail(
                "未能访问附近设备",
                "请先在系统应用权限中允许 Health Panel 使用附近设备，然后重试。",
                progress = WatchConnectProgress.PERMISSION,
            )
            return
        }
        resolveAndStart()
    }

    fun selectDevice(address: String) {
        if (current.phase != PHASE_CHOOSE) return
        val target = pendingTargets[address.trim().uppercase()] ?: return
        startTarget(target, pendingRebind)
    }

    fun dismiss() {
        generation++
        main.removeCallbacksAndMessages(null)
        connection.cancel()
        pendingTargets.clear()
        pendingRebind = false
        restartBackgroundIfNeeded()
        publish(PHASE_IDLE, "", "", progress = 0)
    }

    fun stop() {
        generation++
        main.removeCallbacksAndMessages(null)
        connection.cancel()
        pendingTargets.clear()
        pendingRebind = false
        restartBackgroundIfNeeded()
    }

    /** Cancels a foreground pull/connect without restarting background Bluetooth in local mode. */
    fun cancelForModeSwitch() {
        val active = current.phase in setOf(
            PHASE_PERMISSION,
            PHASE_PREPARING,
            PHASE_CONNECTING,
        ) || backgroundWasPaused
        if (!active) return
        generation++
        main.removeCallbacksAndMessages(null)
        connection.cancel()
        pendingTargets.clear()
        pendingRebind = false
        backgroundWasPaused = false
        publish(PHASE_IDLE, "", "", progress = 0)
        WatchDiagnosticLog.info(app, "connect", "connect_cancelled", mapOf("result" to "cancelled"))
    }

    @SuppressLint("MissingPermission") // begin() verifies BLUETOOTH_CONNECT before device access.
    private fun resolveAndStart() {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            fail(
                "手机蓝牙尚未开启",
                "打开手机蓝牙后点击“重试”，本应用会自动连接设备并同步健康数据。",
            )
            return
        }
        val saved = WatchDevicePreferences.device(app)
        val bonded = try {
            adapter.bondedDevices.toList()
        } catch (_: SecurityException) {
            fail(
                "无法读取系统蓝牙配对",
                "请确认附近设备权限仍然可用，然后重试。",
            )
            return
        }
        val targets = LinkedHashMap<String, Target>()
        val candidates = bonded.mapNotNull { device ->
            val address = runCatching { device.address }.getOrNull()
                ?.trim()
                ?.uppercase()
                ?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val bondedName = runCatching { device.name }.getOrNull()?.trim().orEmpty()
            val name = bondedName.ifBlank {
                if (saved?.address.equals(address, ignoreCase = true)) saved?.name else "已配对设备"
            }.orEmpty()
            val candidate = WatchSyncCandidate(address, name)
            targets[address] = Target(device, candidate)
            candidate
        }
        val resolution = WatchSyncTargetResolver.resolve(saved?.address, candidates)
        when {
            resolution.start != null -> {
                val target = targets[resolution.start.address] ?: run {
                    fail("找不到已配对设备", "请在系统蓝牙设置中重新配对设备。")
                    return
                }
                startTarget(target, pendingRebind)
            }
            resolution.choices.isNotEmpty() -> {
                pendingTargets.clear()
                for (candidate in resolution.choices) {
                    targets[candidate.address]?.let { pendingTargets[candidate.address] = it }
                }
                publish(
                    PHASE_CHOOSE,
                    "选择要连接的设备",
                    "选择后会立即连接并自动同步健康数据。",
                    resolution.choices,
                    progress = WatchConnectProgress.CHOOSE,
                )
            }
            else -> fail(
                "没有发现已配对的华为穿戴设备",
                "请先完成首次扫码配对，再回到本应用使用一键连接与同步。",
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startTarget(target: Target, createNewBinding: Boolean) {
        generation++
        val token = generation
        main.removeCallbacksAndMessages(null)
        connection.cancel()
        pendingTargets.clear()
        pendingRebind = false
        WatchAutoSyncService.stop(app)
        backgroundWasPaused = true
        publish(
            PHASE_PREPARING,
            if (createNewBinding) "正在准备重新绑定…" else "正在准备连接…",
            if (createNewBinding) {
                "将清除本应用在本机保存的旧绑定，并在设备上请求确认；不会重置设备或账号。"
            } else {
                "正在为 ${target.candidate.name} 释放后台蓝牙通道。"
            },
            progress = WatchConnectProgress.PREPARING,
        )
        WatchDiagnosticLog.info(
            app,
            "connect",
            "connect_started",
            mapOf("operation" to operation, "rebind" to createNewBinding, "retry_count" to 0),
        )
        main.postDelayed({ attempt(target, token, 0, createNewBinding) }, 180L)
    }

    @SuppressLint("MissingPermission")
    private fun attempt(
        target: Target,
        token: Int,
        retryCount: Int,
        createNewBinding: Boolean,
    ) {
        if (token != generation) return
        WatchDiagnosticLog.info(
            app,
            "connect",
            "connect_attempt",
            mapOf(
                "rebind" to createNewBinding,
                "retry_count" to retryCount,
            ),
        )
        publish(
            PHASE_CONNECTING,
            if (createNewBinding) "正在重新绑定并同步" else "正在连接并同步",
            when {
                retryCount > 0 -> "正在等待后台同步结束…"
                createNewBinding -> "正在连接设备，请准备在设备上确认新的配对请求…"
                else -> "正在建立与本应用的设备连接…"
            },
            progress = current.progress.coerceAtLeast(WatchConnectProgress.CONNECTING),
        )
        connection.startSync(
            target.device,
            target.candidate.name,
            operation = when (operation) {
                "rebind" -> WatchSyncOperation.REBIND
                "pull" -> WatchSyncOperation.PULL
                else -> WatchSyncOperation.MANUAL
            },
            createNewBinding = createNewBinding,
            progress = { stage ->
                if (token == generation) {
                    publish(
                        PHASE_CONNECTING,
                        if (createNewBinding) "正在重新绑定并同步" else "正在连接并同步",
                        stage,
                        progress = WatchConnectProgress.forStage(stage, current.progress),
                    )
                }
            },
        ) { result ->
            if (token != generation) return@startSync
            if (result.retryable && retryCount < MAX_BUSY_RETRIES) {
                publish(
                    PHASE_CONNECTING,
                    if (createNewBinding) "正在重新绑定并同步" else "正在连接并同步",
                    "正在等待后台同步结束…",
                    progress = current.progress,
                )
                main.postDelayed(
                    { attempt(target, token, retryCount + 1, createNewBinding) },
                    250L,
                )
                return@startSync
            }
            restartBackgroundIfNeeded()
            WatchDiagnosticLog.info(
                app,
                "connect",
                "connect_finished",
                mapOf(
                    "operation" to operation,
                    "success" to result.success,
                    "rebind" to createNewBinding,
                    "retry_count" to retryCount,
                    "code" to when {
                        result.success -> "completed"
                        result.partial -> "partial"
                        result.requiresRebind -> "rebind_required"
                        result.retryable -> "transport_busy"
                        else -> "failed"
                    },
                ),
            )
            if (result.success || result.partial) {
                val backfillStarted = WatchHistoryBackfill.afterFirstSync(app)
                publish(
                    if (result.partial) PHASE_PARTIAL else PHASE_SUCCESS,
                    if (result.partial) "健康同步部分完成" else "连接和同步完成",
                    if (backfillStarted) {
                        "${result.message}\n已启动历史数据补全，进度和结果可在「更多」中查看。"
                    } else {
                        result.message
                    },
                    progress = 100,
                )
            } else {
                publish(
                    PHASE_ERROR,
                    if (result.requiresRebind) {
                        "设备拒绝了本应用当前绑定"
                    } else {
                        "未能完成连接和同步"
                    },
                    result.message,
                    canRebind = result.requiresRebind,
                    progress = current.progress.coerceAtMost(WatchConnectProgress.RUNNING_MAX),
                )
            }
        }
    }

    private fun restartBackgroundIfNeeded() {
        if (!backgroundWasPaused) return
        backgroundWasPaused = false
        WatchAutoSyncService.start(app)
    }

    private fun fail(headline: String, detail: String, progress: Int = 0) {
        WatchDiagnosticLog.warn(
            app, "connect", "connect_precheck_failed", mapOf("operation" to operation),
        )
        WatchDevicePreferences.recordHealthSync(app, detail, success = false)
        WatchAutoSyncService.refreshNotification(app, detail)
        publish(PHASE_ERROR, headline, detail, progress = progress)
    }

    private fun publish(
        phase: String,
        headline: String,
        detail: String,
        devices: List<WatchSyncCandidate> = emptyList(),
        canRebind: Boolean = false,
        progress: Int = 0,
    ) {
        current = synchronized(lock) {
            version++
            WatchConnectSyncState(
                phase = phase,
                headline = headline.take(120),
                detail = detail.take(1_600),
                progress = progress.coerceIn(0, 100),
                devices = devices,
                canRebind = canRebind,
                version = version,
            )
        }
    }
}
