package xyz.orachen.health.panel

import android.content.Context
import android.annotation.SuppressLint
import android.util.Log
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Reloads running ColorOS hosts after LSPosed scope changes without rebooting the phone. */
internal object LsposedScopeReloader {
    private const val TAG = "HealthPanelScopeReload"
    private val scopedPackages = setOf(
        "com.coloros.alarmclock",
        "com.coloros.calendar",
        "com.oplus.pantanal.ums",
        "com.heytap.mydevices",
    )
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HealthPanel-lsposed-reload").apply { isDaemon = true }
    }

    @Volatile
    private var service: XposedService? = null

    @Volatile
    private var listenerRegistered = false

    @Volatile
    private var phase = "idle"

    @Volatile
    private var busy = false

    @Volatile
    private var message = "勾选或取消作用域后，可在这里让已运行的系统应用重新加载"

    @Volatile
    private var version = 0L

    @Volatile
    private var diagnosticContext: Context? = null

    fun stateJson(): String = JSONObject()
        .put("busy", busy)
        .put("phase", phase)
        .put("message", message)
        .put("version", version)
        .toString()

    @Synchronized
    fun request(context: Context): Boolean {
        ensureListener()
        if (busy) return false
        busy = true
        phase = "working"
        message = "正在查找运行中的作用域进程…"
        version += 1
        diagnosticContext = context.applicationContext
        WatchDiagnosticLog.info(context, "lsposed", "scope_reload_started")
        worker.execute { performReload() }
        return true
    }

    private fun ensureListener() {
        if (listenerRegistered) return
        synchronized(this) {
            if (listenerRegistered) return
            runCatching {
                XposedServiceHelper.registerListener(
                    object : XposedServiceHelper.OnServiceListener {
                        override fun onServiceBind(bound: XposedService) {
                            service = bound
                        }

                        override fun onServiceDied(dead: XposedService) {
                            if (service === dead) service = null
                        }
                    },
                )
            }.onSuccess { listenerRegistered = true }
        }
    }

    @SuppressLint("XposedNewApi") // Guarded below by bound.apiVersion < XposedService.API_102.
    private fun performReload() {
        try {
            var bound = service
            for (attempt in 0 until 25) {
                if (bound != null) break
                Thread.sleep(100)
                bound = service
            }
            if (bound == null) {
                val root = rootRestart(emptySet())
                if (root.first) {
                    finish("success", root.second)
                } else {
                    finish(
                        "error",
                        "尚未连接到 LSPosed 服务；Root 重启也失败，请在 KernelSU 中授权 Health Panel",
                    )
                }
                return
            }
            if (bound.apiVersion < XposedService.API_102) {
                val root = rootRestart(emptySet())
                if (root.first) {
                    finish("success", root.second)
                } else {
                    finish(
                        "error",
                        "当前 LSPosed 不支持热重载，且 Root 重启失败；请授权 Root 后重试",
                    )
                }
                return
            }
            val targets = bound.runningTargets.orEmpty().filter { target ->
                target.processName.substringBefore(':') in scopedPackages
            }
            if (targets.isEmpty()) {
                finish(
                    "success",
                    "当前没有运行中的作用域进程；下次打开对应应用时会加载新配置",
                )
                return
            }
            val remaining = CountDownLatch(targets.size)
            val succeeded = AtomicInteger(0)
            val failed = AtomicInteger(0)
            targets.forEach { target ->
                try {
                    bound.hotReloadModule(
                        target,
                        null,
                        XposedService.HotReloadCallback { _, result ->
                            val status = runCatching { result.status() }.getOrNull()
                            if (status == HotReloadResult.Status.SUCCEEDED ||
                                status == HotReloadResult.Status.PROCESS_DIED
                            ) {
                                succeeded.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            remaining.countDown()
                        },
                    )
                } catch (_: Throwable) {
                    failed.incrementAndGet()
                    remaining.countDown()
                }
            }
            val completed = remaining.await(8, TimeUnit.SECONDS)
            if (!completed) {
                fallbackOrFail(targets, "LSPosed 热重载超时")
            } else if (failed.get() == 0) {
                finish(
                    "success",
                    "已重载 ${succeeded.get()} 个运行中的作用域进程",
                )
            } else {
                fallbackOrFail(targets, "LSPosed 拒绝或未能热重载")
            }
        } catch (_: Throwable) {
            val root = rootRestart(emptySet())
            if (root.first) {
                finish("success", root.second)
            } else {
                finish("error", "无法读取 LSPosed 运行状态，且 Root 重启失败")
            }
        }
    }

    @SuppressLint("XposedNewApi") // Only called after performReload checks API_102.
    private fun fallbackOrFail(
        targets: List<io.github.libxposed.service.HookedTarget>,
        reason: String,
    ) {
        val packages = targets
            .map { it.processName.substringBefore(':') }
            .filter { it in scopedPackages }
            .toSet()
        val root = rootRestart(packages)
        if (root.first) {
            finish("success", "$reason；${root.second}")
        } else {
            finish(
                "error",
                "$reason；Root 重启失败，请在 KernelSU 中授权 Health Panel 后重试",
            )
        }
    }

    private fun rootRestart(requestedPackages: Set<String>): Pair<Boolean, String> {
        val packages = if (requestedPackages.isEmpty()) scopedPackages else requestedPackages
        val commands = buildList {
            if ("com.heytap.mydevices" in packages) {
                add("am force-stop com.heytap.mydevices")
            }
            for (packageName in packages.sorted()) {
                if (packageName == "com.heytap.mydevices") continue
                add("if pidof $packageName >/dev/null 2>&1; then am kill $packageName; fi")
            }
        }
        if (commands.isEmpty()) {
            return true to "当前没有需要重启的运行进程"
        }
        val command = commands.joinToString("; ")
        try {
            val process = ProcessBuilder("su", "-M", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(12, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            if (finished && process.exitValue() == 0) {
                Log.i(TAG, "Root scope reload completed: $command")
                return true to "已通过 Root 重启作用域后台进程，重新打开对应应用后生效"
            }
            Log.w(TAG, "Root scope reload failed exit=${if (finished) process.exitValue() else -1} output=${output.take(240)}")
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to start root scope reload", error)
        }
        return false to ""
    }

    private fun finish(nextPhase: String, nextMessage: String) {
        phase = nextPhase
        message = nextMessage
        busy = false
        version += 1
        diagnosticContext?.let { context ->
            WatchDiagnosticLog.info(
                context,
                "lsposed",
                "scope_reload_finished",
                mapOf(
                    "result" to nextPhase,
                    "root_fallback" to nextMessage.contains("Root"),
                ),
            )
        }
    }
}
