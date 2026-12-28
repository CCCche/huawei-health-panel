package xyz.orachen.health.panel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object HuaweiHealthControlCommand {
    const val PACKAGE_NAME = "com.huawei.health"

    fun packageManagerCommand(enable: Boolean): String =
        if (enable) {
            "pm enable --user 0 $PACKAGE_NAME"
        } else {
            "pm disable-user --user 0 $PACKAGE_NAME"
        }

    fun confirmsState(enable: Boolean, exitCode: Int, output: String): Boolean {
        if (exitCode != 0) return false
        val normalized = output.lowercase()
        return if (enable) {
            "new state: enabled" in normalized ||
                normalized.lineSequence().any { it.trim() == "enabled" }
        } else {
            "new state: disabled" in normalized ||
                normalized.lineSequence().any { it.trim() == "disabled-user" }
        }
    }
}

internal fun <T> withHistoryPackageState(
    temporarilyEnable: Boolean,
    initiallyEnabled: Boolean,
    rememberDisabled: () -> Boolean,
    enable: () -> Boolean,
    restore: () -> Unit,
    read: () -> T,
): T {
    if (!temporarilyEnable || initiallyEnabled) return read()
    if (!rememberDisabled()) throw ImportError("无法保存应用状态，已取消临时启用")
    try {
        if (!enable()) throw ImportError("无法临时启用华为运动健康，请检查 Root 授权")
        return read()
    } finally {
        restore()
    }
}

internal data class HuaweiHealthControlState(
    val phase: String,
    val busy: Boolean,
    val installed: Boolean,
    val enabled: Boolean,
    val action: String,
    val message: String,
    val version: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("phase", phase)
        .put("busy", busy)
        .put("installed", installed)
        .put("enabled", enabled)
        .put("action", action)
        .put("message", message)
        .put("version", version)
}

/**
 * Enables or disables Huawei Health for the current Android user through Root.
 *
 * The operation only changes the package's enabled state. It never uninstalls the package or
 * clears its account and health data, so the user can restore it for initial QR pairing.
 */
internal object HuaweiHealthControl {
    private const val RESTORE_DISABLED = "restore_disabled_after_history"
    internal const val HISTORY_OPEN_REASON =
        "需要打开华为运动健康以读取并解密历史健康数据，完成后会自动返回 Health Panel"

    private fun restoration(context: Context) =
        context.getSharedPreferences("huawei_history", Context.MODE_PRIVATE)

    fun restorePending(context: Context): Boolean =
        restoration(context).getBoolean(RESTORE_DISABLED, false)

    private fun setForHistory(context: Context, enable: Boolean): Boolean {
        runRoot(HuaweiHealthControlCommand.packageManagerCommand(enable))
        val state = awaitPackageState(context, enable)
        return state != null && state.installed && state.enabled == enable
    }

    // Persist the obligation before enabling. A killed process cannot run finally.
    fun restoreAfterInterruption(context: Context): Boolean {
        if (!restorePending(context)) return true
        val state = readPackageState(context)
        if (state.enabled && !setForHistory(context, false)) return false
        return restoration(context).edit().remove(RESTORE_DISABLED).commit()
    }

    /**
     * Extracting the history key from Huawei Health's running process requires the app
     * to be enabled, including for automatic first-sync backfill. Restore only the state
     * this operation changed, even when key recovery or decryption fails.
     */
    fun <T> duringHistory(context: Context, block: () -> T): T {
        val initial = synchronized(lock) {
            if (current?.busy == true) throw ImportError("华为运动健康正在切换状态，请稍后重试")
            val state = readPackageState(context)
            if (!state.installed) throw ImportError("未安装华为运动健康，可选择历史快照补全")
            current = HuaweiHealthControlState(
                "working", true, true, state.enabled, "history", "正在补全历史数据…", ++version,
            )
            state
        }
        try {
            return withHistoryPackageState(
                temporarilyEnable = true,
                initiallyEnabled = initial.enabled,
                rememberDisabled = { restoration(context).edit().putBoolean(RESTORE_DISABLED, true).commit() },
                enable = { setForHistory(context, true) },
                restore = { restoreAfterInterruption(context) },
                read = block,
            )
        } finally {
            synchronized(lock) {
                current = null
                version++
            }
        }
    }

    private data class PackageState(
        val installed: Boolean,
        val enabled: Boolean,
    )

    private data class RootResult(
        val exitCode: Int,
        val output: String,
    )

    private val lock = Any()
    private var current: HuaweiHealthControlState? = null
    private var version = 0L

    /** Launches Huawei Health so its database key is loaded into the app process. */
    fun launchForHistory(context: Context): Boolean {
        val app = context.applicationContext
        // The worker thread must not race the launch that immediately covers this app.
        val toastShown = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(app, HISTORY_OPEN_REASON, Toast.LENGTH_LONG).show()
            toastShown.countDown()
        }
        runCatching { toastShown.await(400, TimeUnit.MILLISECONDS) }
        val command = "am start -a android.intent.action.MAIN " +
            "-c android.intent.category.LAUNCHER -p ${HuaweiHealthControlCommand.PACKAGE_NAME}"
        if (runRoot(command).exitCode == 0) return true
        return PanelSyncManager.launchHuaweiHealth(app)
    }

    /** Returns the user to the panel after the temporary Huawei Health launch. */
    fun returnToPanel(context: Context): Boolean {
        val component = context.packageName + "/.PanelActivity"
        if (!Regex("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$").matches(component)) return false
        val command = "am start -a android.intent.action.MAIN " +
            "-c android.intent.category.LAUNCHER --activity-single-top " +
            "-n ${HelperProtocol.shellQuote(component)}"
        return runRoot(command).exitCode == 0
    }

    fun stateJson(context: Context): String = synchronized(lock) {
        val existing = current
        val state = if (existing?.busy == true) {
            existing
        } else {
            val packageState = readPackageState(context.applicationContext)
            val samePackageState = existing != null &&
                existing.installed == packageState.installed &&
                existing.enabled == packageState.enabled
            val retainedPhase = existing?.phase
                ?.takeIf { samePackageState }
                ?.takeIf { it == "success" || it == "error" }
                ?: "idle"
            val retainedMessage = existing?.message
                ?.takeIf { samePackageState }
                ?.takeIf { retainedPhase != "idle" }
                .orEmpty()
            val message = retainedMessage.ifBlank {
                when {
                    !packageState.installed -> "华为运动健康未安装"
                    packageState.enabled -> "当前已启用，可停用以释放蓝牙连接"
                    else -> "当前已停用，可恢复后扫码或使用原应用"
                }
            }
            HuaweiHealthControlState(
                phase = retainedPhase,
                busy = false,
                installed = packageState.installed,
                enabled = packageState.enabled,
                action = existing?.action.orEmpty(),
                message = message,
                version = version,
            ).also { current = it }
        }
        return state.toJson().toString()
    }

    fun request(context: Context, enable: Boolean): Boolean {
        val app = context.applicationContext
        val operation = synchronized(lock) {
            if (current?.busy == true) return false
            if (restorePending(app) && enable) return false
            val packageState = readPackageState(app)
            if (!packageState.installed || packageState.enabled == enable) return false
            version++
            HuaweiHealthControlState(
                phase = "working",
                busy = true,
                installed = true,
                enabled = packageState.enabled,
                action = if (enable) "enable" else "disable",
                message = if (enable) "正在恢复华为运动健康…" else "正在停用华为运动健康…",
                version = version,
            ).also { current = it }
        }
        Thread({
            val result = runRoot(HuaweiHealthControlCommand.packageManagerCommand(enable))
            val packageState = awaitPackageState(app, enable)
            val success = HuaweiHealthControlCommand.confirmsState(
                enable,
                result.exitCode,
                result.output,
            ) && (packageState == null || packageState.enabled == enable)
            synchronized(lock) {
                version++
                current = HuaweiHealthControlState(
                    phase = if (success) "success" else "error",
                    busy = false,
                    installed = packageState?.installed ?: true,
                    enabled = if (success) enable else readPackageState(app).enabled,
                    action = operation.action,
                    message = if (success) {
                        if (enable) {
                            "华为运动健康已恢复，账号和应用数据保持原样"
                        } else {
                            "华为运动健康已停用，账号和应用数据保持原样；扫码配对时可随时恢复"
                        }
                    } else {
                        if (enable) {
                            "未能恢复华为运动健康，请确认本应用已获得 Root 权限"
                        } else {
                            "未能停用华为运动健康，请确认本应用已获得 Root 权限"
                        }
                    },
                    version = version,
                )
            }
            WatchDiagnosticLog.info(
                app,
                "control",
                "huawei_health_changed",
                mapOf(
                    "operation" to if (enable) "enable" else "disable",
                    "success" to success,
                ),
            )
            if (success && !enable) {
                restoration(app).edit().remove(RESTORE_DISABLED).apply()
                runCatching { WatchAutoSyncService.syncNow(app) }
            }
        }, "HuaweiHealthControl").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun readPackageState(context: Context): PackageState {
        val manager = context.packageManager
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                manager.getApplicationInfo(
                    HuaweiHealthControlCommand.PACKAGE_NAME,
                    PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                manager.getApplicationInfo(HuaweiHealthControlCommand.PACKAGE_NAME, PackageManager.MATCH_DISABLED_COMPONENTS)
            }
        }.getOrNull()
        if (info == null) return PackageState(installed = false, enabled = false)
        val installed = info.flags and ApplicationInfo.FLAG_INSTALLED != 0
        return PackageState(installed = installed, enabled = installed && info.enabled)
    }

    private fun awaitPackageState(context: Context, enabled: Boolean): PackageState? {
        repeat(12) { attempt ->
            val state = readPackageState(context)
            if (!state.installed || state.enabled == enabled) return state
            if (attempt < 11) Thread.sleep(150L)
        }
        return readPackageState(context).takeIf { it.installed }
    }

    private fun runRoot(command: String): RootResult {
        var process: Process? = null
        return runCatching {
            process = ProcessBuilder("su", "-M", "-c", command)
                .redirectErrorStream(true)
                .start()
            process?.outputStream?.close()
            val finished = process?.waitFor(12, TimeUnit.SECONDS) == true
            if (!finished) process?.destroyForcibly()
            val output = process?.inputStream?.bufferedReader()?.use { reader ->
                reader.readText().takeLast(2_000)
            }.orEmpty()
            RootResult(
                exitCode = if (finished) process?.exitValue() ?: -1 else -1,
                output = output,
            )
        }.getOrElse {
            RootResult(-1, "")
        }
    }
}
