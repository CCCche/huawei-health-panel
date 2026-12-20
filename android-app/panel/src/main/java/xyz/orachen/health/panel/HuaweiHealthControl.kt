package xyz.orachen.health.panel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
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
                    PackageManager.ApplicationInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                manager.getApplicationInfo(HuaweiHealthControlCommand.PACKAGE_NAME, 0)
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
