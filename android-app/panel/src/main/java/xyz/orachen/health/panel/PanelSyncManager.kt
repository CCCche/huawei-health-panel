package xyz.orachen.health.panel

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.TimeZone
import java.util.concurrent.Executors

internal class SyncCancelledException : RuntimeException()

internal fun panelPython(context: Context): PyObject = synchronized(Python::class.java) {
    if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
    Python.getInstance().getModule("local_panel")
}

internal object PanelSyncManager {
    private const val PREFS_NAME = "panel_prefs"
    private const val KEY_AUTO_SYNC = "auto_sync_on_open"
    private const val KEY_INDEPENDENT = "independent_watch_mode"
    private const val KEY_SOURCE_SIG = "source_db_signature"
    private const val KEY_IMPORT_SCHEMA = "source_import_schema"
    private const val KEY_RESEARCH_ISSUES = "research_issues"
    private const val IMPORT_SCHEMA = 10
    private const val INCREMENTAL_BASE_SCHEMA = 5

    enum class SyncTrigger { AUTO, PULL, MANUAL }

    data class SyncState(
        val busy: Boolean = false,
        val message: String? = null,
        val shortLabel: String? = null,
        val error: Boolean = false,
        val needsHuaweiHealth: Boolean = false,
        val canLaunchHuaweiHealth: Boolean = false,
        val hasCachedKey: Boolean = false,
        val autoSyncOnOpen: Boolean = true,
        val independent: Boolean = false,
        val revision: Int = 0,
        val syncResult: String? = null,
        val syncTrigger: String? = null,
        val eventSeq: Int = 0,
        val researchIssues: List<ResearchIssue> = emptyList(),
    ) {
        fun toJson(): String = JSONObject().apply {
            put("busy", busy)
            put("message", message ?: JSONObject.NULL)
            put("short_label", shortLabel ?: JSONObject.NULL)
            put("error", error)
            put("needs_huawei_health", needsHuaweiHealth)
            put("can_launch_huawei_health", canLaunchHuaweiHealth)
            put("has_cached_key", hasCachedKey)
            put("auto_sync_on_open", autoSyncOnOpen)
            put("independent", independent)
            put("revision", revision)
            put("sync_result", syncResult ?: JSONObject.NULL)
            put("sync_trigger", syncTrigger ?: JSONObject.NULL)
            put("event_seq", eventSeq)
            put("research_issues", ResearchIssue.listToJson(researchIssues))
        }.toString()
    }

    private fun readResearchIssues(context: Context): List<ResearchIssue> =
        ResearchIssue.listFromJson(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_RESEARCH_ISSUES, null)
        )

    private fun saveResearchIssues(context: Context, issues: List<ResearchIssue>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESEARCH_ISSUES, ResearchIssue.listToJson(issues).toString())
            .apply()
    }

    private val syncExecutor = Executors.newSingleThreadExecutor()
    fun queueFileOperation(operation: () -> Unit) = syncExecutor.execute(operation)

    private var initialized = false
    private var suppressNextAutoSync = false
    private var listener: ((SyncState) -> Unit)? = null
    private var generationCounter = System.nanoTime()
    @Volatile
    private var activeGeneration = 0L
    @Volatile
    private var state = SyncState()

    @Synchronized
    fun setListener(context: Context, cb: ((SyncState) -> Unit)?) {
        listener = cb
        if (cb != null) {
            cb(currentState(context))
        }
    }

    @Synchronized
    fun currentState(context: Context): SyncState {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val independent = prefs.getBoolean(KEY_INDEPENDENT, false)
        val hasKey = !independent && KeyCache(appContext).hasKey()
        val autoSync = !independent && prefs.getBoolean(KEY_AUTO_SYNC, true)
        val canLaunch = canLaunchHuaweiHealth(appContext)
        state = state.copy(
            hasCachedKey = hasKey,
            autoSyncOnOpen = autoSync,
            independent = independent,
            canLaunchHuaweiHealth = canLaunch,
            researchIssues = readResearchIssues(appContext),
        )
        return state
    }

    @Synchronized
    fun suppressNextAutoSync() {
        suppressNextAutoSync = true
    }

    @Synchronized
    fun clearSourceDbSignature(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SOURCE_SIG)
            .remove(KEY_IMPORT_SCHEMA)
            .apply()
    }

    @Synchronized
    fun notifyExternalUpdate(context: Context, message: String) {
        val appContext = context.applicationContext
        updateState(
            currentState(appContext).copy(
                busy = false,
                message = message,
                shortLabel = null,
                error = false,
                needsHuaweiHealth = false,
                revision = state.revision + 1,
                syncResult = "updated",
                syncTrigger = null,
                eventSeq = state.eventSeq + 1,
            ),
        )
    }

    @Synchronized
    fun setIndependent(context: Context, enabled: Boolean): SyncState {
        val current = currentState(context)
        if (current.busy) return current
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_INDEPENDENT, enabled).apply()
        return currentState(context).copy(
            message = null, shortLabel = null, error = false, needsHuaweiHealth = false,
        ).also(::updateState)
    }

    @Synchronized
    fun setAutoSyncOnOpen(context: Context, enabled: Boolean): SyncState {
        val current = currentState(context)
        if (current.independent) return current
        val appContext = context.applicationContext
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_SYNC, enabled)
            .apply()
        val updated = currentState(appContext).copy(autoSyncOnOpen = enabled)
        updateState(updated)
        return updated
    }

    @Synchronized
    fun onAppStart(context: Context) {
        val appContext = context.applicationContext
        if (!initialized) {
            initialized = true
            cleanupTempFiles(appContext)
            if (HuaweiHealthControl.restorePending(appContext)) {
                queueFileOperation {
                    if (!HuaweiHealthControl.restoreAfterInterruption(appContext)) {
                        WatchDiagnosticLog.warn(appContext, "control", "history_restore_failed")
                    }
                }
            }
            appContext.cacheDir.listFiles()?.filter { it.name.startsWith("panel-export-") }?.forEach(File::delete)
            currentState(appContext)
        }
        val wasSuppressed = suppressNextAutoSync
        suppressNextAutoSync = false
        if (wasSuppressed) return

        val cur = currentState(appContext)
        if (!cur.autoSyncOnOpen || cur.busy) return

        startSync(appContext, forceRecoverKey = false, trigger = SyncTrigger.AUTO)
    }

    @Synchronized
    fun startSync(
        context: Context,
        forceRecoverKey: Boolean = false,
        trigger: SyncTrigger = SyncTrigger.MANUAL,
    ): SyncState {
        val appContext = context.applicationContext
        val cur = currentState(appContext)
        if (cur.busy || cur.independent) return cur

        val initialMsg = when (trigger) {
            SyncTrigger.AUTO -> "正在检查华为运动健康数据更新…"
            SyncTrigger.PULL -> "正在增量检查数据更新…"
            SyncTrigger.MANUAL -> "正在准备自动同步…"
        }
        val initialShort = when (trigger) {
            SyncTrigger.AUTO, SyncTrigger.PULL -> "检查更新"
            SyncTrigger.MANUAL -> "准备同步"
        }
        val pending = cur.copy(
            busy = true,
            message = initialMsg,
            shortLabel = initialShort,
            error = false,
            needsHuaweiHealth = false,
            syncResult = null,
            syncTrigger = trigger.name.lowercase(),
        )
        val generation = ++generationCounter
        activeGeneration = generation
        updateState(pending)

        syncExecutor.execute {
            runSyncWorker(
                appContext,
                forceRecoverKey = forceRecoverKey,
                trigger = trigger,
                generation = generation,
            )
        }
        return pending
    }

    @Synchronized
    fun startHistory(context: Context, automatic: Boolean = false, document: Uri? = null): Boolean {
        val app = context.applicationContext
        val cur = currentState(app)
        if (!cur.independent || cur.busy) return false
        updateState(cur.copy(
            busy = true, syncTrigger = "history", syncResult = null, error = false,
            shortLabel = "补全中", message = "正在准备补全历史数据…",
        ))
        queueFileOperation {
            val onProgress: (String) -> Unit = { message ->
                synchronized(this) {
                    if (state.busy && state.syncTrigger == "history") {
                        updateState(state.copy(message = message, shortLabel = "补全中"))
                    }
                }
            }
            val result = runCatching {
                WatchHistoryBackfill.run(app, automatic, document, onProgress)
            }
            val changed = result.getOrDefault(0)
            val restoreFailed = HuaweiHealthControl.restorePending(app)
            val error = result.exceptionOrNull()
            val sourceError = error as? WatchHistorySourceException
            val message = when {
                restoreFailed -> "未能恢复停用状态，请手动停用华为运动健康"
                result.isFailure -> sourceError?.message ?: (error as? ImportError)?.message
                    ?: (error as? SyncError)?.message
                    ?: "补全失败，请确认数据来源完整可读"
                changed == 0 -> "没有缺失的历史记录"
                else -> "已补全 $changed 条健康记录"
            }
            if (result.isFailure || restoreFailed) {
                WatchDiagnosticLog.warn(app, "sync", "history_backfill", mapOf(
                    "operation" to if (automatic) "auto" else if (document != null) "file" else "manual",
                    "result" to if (restoreFailed) "restore_failed" else "failed",
                    "code" to (sourceError?.code ?: if (result.isFailure) "import_failed" else "restore_failed"),
                ))
            }
            synchronized(this) {
                val failed = result.isFailure || restoreFailed
                updateState(currentState(app).copy(
                    busy = false, error = failed, shortLabel = null, message = message,
                    revision = state.revision + if (changed > 0) 1 else 0,
                    eventSeq = state.eventSeq + 1, syncTrigger = "history",
                    syncResult = if (failed) "error" else if (changed > 0) "updated" else "unchanged",
                ))
            }
        }
        return true
    }

    @Synchronized
    fun cancelSync(context: Context): SyncState {
        val appContext = context.applicationContext
        val current = currentState(appContext)
        if (!current.busy || current.syncTrigger == "history") return current
        val cancelledGeneration = activeGeneration
        activeGeneration = ++generationCounter
        runCatching {
            cancelMarker(appContext, cancelledGeneration).writeText("cancelled")
        }
        val cancelled = current.copy(
            busy = false,
            message = "同步已取消",
            shortLabel = null,
            error = false,
            needsHuaweiHealth = false,
            syncResult = "cancelled",
            syncTrigger = null,
            eventSeq = state.eventSeq + 1,
        )
        updateState(cancelled)
        WatchDiagnosticLog.info(
            appContext,
            "sync",
            "local_sync_cancelled",
            mapOf("result" to "cancelled"),
        )
        return cancelled
    }

    fun clearAll(context: Context, onDone: (SyncState) -> Unit) {
        val appContext = context.applicationContext
        syncExecutor.execute {
            val database = File(appContext.noBackupFilesDir, "panel.sqlite")
            runCatching { panelPython(appContext).callAttr("clear_database", database.path) }
            WatchHistoryBackfill.reset(appContext)
            KeyCache(appContext).clear()
            appContext.noBackupFilesDir.listFiles()?.filter {
                it.name.startsWith("research-key-") && it.name.endsWith(".bin")
            }?.forEach(File::delete)
            clearSourceDbSignature(appContext)
            saveResearchIssues(appContext, emptyList())
            cleanupTempFiles(appContext)
            val next = synchronized(this) {
                val updated = currentState(appContext).copy(
                    busy = false,
                    message = "已清除本机健康数据与缓存密钥",
                    shortLabel = null,
                    error = false,
                    needsHuaweiHealth = false,
                    hasCachedKey = false,
                    revision = state.revision + 1,
                    syncResult = "updated",
                    syncTrigger = null,
                    eventSeq = state.eventSeq + 1,
                )
                updateState(updated)
                updated
            }
            onDone(next)
        }
    }

    fun launchHuaweiHealth(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(HuaweiHealthSync.HUAWEI_HEALTH_PACKAGE)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun canLaunchHuaweiHealth(context: Context): Boolean =
        context.packageManager.getLaunchIntentForPackage(HuaweiHealthSync.HUAWEI_HEALTH_PACKAGE) != null

    fun normalizeSqliteHeader(file: File) {
        if (!file.isFile) return
        RandomAccessFile(file, "rw").use { raf ->
            if (raf.length() < 20L) return
            val header = ByteArray(20)
            raf.readFully(header)
            if (DatabaseDecryptor.isPlain(header.copyOfRange(0, 16)) &&
                header[18] == 2.toByte() &&
                header[19] == 2.toByte()
            ) {
                raf.seek(18L)
                raf.write(1)
                raf.write(1)
            }
        }
    }

    private fun runSyncWorker(
        context: Context,
        forceRecoverKey: Boolean,
        trigger: SyncTrigger,
        generation: Long,
    ) {
        val database = File(context.noBackupFilesDir, "panel.sqlite")
        val snapshotFile = File(context.noBackupFilesDir, "huawei-snapshot.db")
        val keyCache = KeyCache(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cancellationMarker = cancelMarker(context, generation)
        fun cancellationRequested(): Boolean =
            generation != activeGeneration || cancellationMarker.exists()

        fun requireActive() {
            if (cancellationRequested()) throw SyncCancelledException()
        }

        val importSchema = prefs.getInt(KEY_IMPORT_SCHEMA, 0)
        val importSchemaCurrent = importSchema == IMPORT_SCHEMA
        val ifChangedMeta = if (!forceRecoverKey && trigger != SyncTrigger.MANUAL && database.exists() && importSchemaCurrent) {
            prefs.getString(KEY_SOURCE_SIG, null)
        } else {
            null
        }

        fun refreshResearch(): PanelExport.Companion.ResearchRefresh {
            requireActive()
            publishProgress(generation, "正在检查华为创新研究…", "研究数据")
            return runCatching { PanelExport.refreshResearchSummary(context) }
                .getOrDefault(PanelExport.Companion.ResearchRefresh(
                    false,
                    3,
                    listOf(ResearchIssue("", "华为创新研究", "读取研究数据失败")),
                ))
                .also {
                    requireActive()
                    saveResearchIssues(context, it.issues)
                }
        }

        var finalState: SyncState? = null
        for (attempt in 0..1) {
            var decryptedTemp: File? = null
            try {
                requireActive()
                val cachedHex = if (forceRecoverKey) null else keyCache.loadHex()
                val snapResult = HuaweiHealthSync.snapshotAndResolveKey(
                    context = context,
                    snapshotFile = snapshotFile,
                    cachedKeyHex = cachedHex,
                    forceRecoverKey = forceRecoverKey,
                    ifChangedMeta = ifChangedMeta,
                    onProgress = { msg -> publishProgress(generation, msg) },
                    isCancelled = ::cancellationRequested,
                )
                requireActive()

                if (snapResult.unchanged && database.exists()) {
                    val research = refreshResearch()
                    val unchangedMsg = when {
                        research.changed -> "华为创新研究数据已更新"
                        research.missing > 0 -> "运动健康数据已是最新，${research.missing} 个研究数据源暂不可读"
                        trigger == SyncTrigger.PULL -> "已是最新健康数据"
                        else -> null
                    }
                    val unchangedShort = when {
                        research.missing > 0 -> "部分研究库暂不可读"
                        trigger == SyncTrigger.PULL && !research.changed -> "已是最新"
                        else -> null
                    }
                    finalState = currentState(context).copy(
                        busy = false,
                        message = unchangedMsg,
                        shortLabel = unchangedShort,
                        error = false,
                        needsHuaweiHealth = false,
                        revision = if (research.changed) state.revision + 1 else state.revision,
                        syncResult = when {
                            research.missing > 0 -> "partial"
                            research.changed -> "updated"
                            else -> "unchanged"
                        },
                        syncTrigger = trigger.name.lowercase(),
                        eventSeq = state.eventSeq + 1,
                    )
                    break
                }

                val effectiveHex = if (snapResult.isPlain) "" else snapResult.effectiveKeyHex.orEmpty()
                val totalBytes = snapResult.copiedBytes ?: snapshotFile.length()
                decryptedTemp = File.createTempFile("health-import-", ".sqlite", context.cacheDir)

                BufferedInputStream(snapshotFile.inputStream()).use { input ->
                    requireActive()
                    input.mark(16)
                    val header = ByteArray(16)
                    if (readBlock(input, header) != header.size) throw ImportError("数据库文件不完整")
                    input.reset()
                    decryptedTemp.outputStream().buffered().use { output ->
                        if (DatabaseDecryptor.isPlain(header)) {
                            publishProgress(generation, "检测到明文数据库，正在读取…")
                            copyCancellable(input, output, ::requireActive)
                        } else {
                            val key = DatabaseDecryptor.rawKey(effectiveHex)
                            try {
                                DatabaseDecryptor.decrypt(input, output, key, totalBytes) { done, total ->
                                    requireActive()
                                    if (total > 0) {
                                        val pct = ((done * 100L) / total).coerceIn(0L, 100L)
                                        publishProgress(
                                            generation,
                                            "正在解密数据库… $pct%",
                                            "解密 $pct%",
                                        )
                                    }
                                }
                            } finally {
                                key.fill(0)
                            }
                        }
                    }
                }
                snapshotFile.delete()
                requireActive()
                normalizeSqliteHeader(decryptedTemp)

                publishProgress(generation, "正在解析健康记录…", "解析数据")
                val offsetMinutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
                val modeLabel = when (trigger) {
                    SyncTrigger.AUTO -> "自动同步"
                    SyncTrigger.PULL -> "下拉增量同步"
                    SyncTrigger.MANUAL -> "一键同步"
                }
                val allowIncremental = !forceRecoverKey && importSchema in INCREMENTAL_BASE_SCHEMA..IMPORT_SCHEMA
                val resultJson = JSONObject(
                    panelPython(context).callAttr(
                        "import_snapshot",
                        decryptedTemp.path,
                        database.path,
                        offsetMinutes,
                        modeLabel,
                        snapResult.dbMeta.orEmpty(),
                        allowIncremental,
                        cancellationMarker.path,
                    ).toString(),
                )
                requireActive()

                if (snapResult.recoveredNewKey && effectiveHex.isNotEmpty()) {
                    keyCache.saveHex(effectiveHex)
                }
                if (!snapResult.dbMeta.isNullOrBlank()) {
                    prefs.edit().putString(KEY_SOURCE_SIG, snapResult.dbMeta)
                        .putInt(KEY_IMPORT_SCHEMA, IMPORT_SCHEMA).apply()
                }

                val research = refreshResearch()
                requireActive()
                val researchStatus = when {
                    research.missing > 0 -> "；${research.missing} 个研究数据源暂不可读"
                    research.changed -> "；已更新华为创新研究"
                    else -> ""
                }
                val dailyCount = resultJson.optInt("daily", 0)
                val workoutCount = resultJson.optInt("workouts", 0)
                val usedIncremental = resultJson.optBoolean("incremental", false)
                val keyStatus = when {
                    snapResult.isPlain -> "明文数据库"
                    snapResult.recoveredNewKey -> "已自动获取并缓存新密钥"
                    else -> "已使用缓存密钥"
                }
                val prefix = when (trigger) {
                    SyncTrigger.AUTO -> "已自动同步"
                    SyncTrigger.PULL -> if (usedIncremental) "增量同步完成" else "同步完成"
                    SyncTrigger.MANUAL -> "同步完成"
                }
                finalState = currentState(context).copy(
                    busy = false,
                    message = "$prefix（$keyStatus）：$dailyCount 天记录，$workoutCount 项训练$researchStatus",
                    shortLabel = if (research.missing > 0) "部分研究库暂不可读" else null,
                    error = false,
                    needsHuaweiHealth = false,
                    hasCachedKey = keyCache.hasKey(),
                    revision = state.revision + 1,
                    syncResult = if (research.missing > 0) "partial" else "updated",
                    syncTrigger = trigger.name.lowercase(),
                    eventSeq = state.eventSeq + 1,
                )
                break
            } catch (_: SyncCancelledException) {
                break
            } catch (e: SyncError) {
                if (cancellationRequested()) break
                finalState = currentState(context).copy(
                    busy = false,
                    message = e.message,
                    shortLabel = "同步失败",
                    error = true,
                    needsHuaweiHealth = e.needsHuaweiHealth,
                    syncResult = "error",
                    syncTrigger = trigger.name.lowercase(),
                    eventSeq = state.eventSeq + 1,
                )
                break
            } catch (e: ImportError) {
                if (cancellationRequested()) break
                if (attempt == 0 && !e.message.orEmpty().contains("密钥不正确")) {
                    Thread.sleep(350)
                    continue
                }
                finalState = currentState(context).copy(
                    busy = false,
                    message = e.message,
                    shortLabel = "同步失败",
                    error = true,
                    needsHuaweiHealth = false,
                    syncResult = "error",
                    syncTrigger = trigger.name.lowercase(),
                    eventSeq = state.eventSeq + 1,
                )
                break
            } catch (e: PyException) {
                if (cancellationRequested()) break
                val msg = e.message.orEmpty()
                if (attempt == 0 && (msg.contains("完整性") || msg.contains("malformed") || msg.contains("disk image"))) {
                    Thread.sleep(350)
                    continue
                }
                finalState = currentState(context).copy(
                    busy = false,
                    message = "解析数据库失败（${formatExceptionDetail(e)}）",
                    shortLabel = "同步失败",
                    error = true,
                    needsHuaweiHealth = false,
                    syncResult = "error",
                    syncTrigger = trigger.name.lowercase(),
                    eventSeq = state.eventSeq + 1,
                )
                break
            } catch (e: IOException) {
                if (cancellationRequested()) break
                finalState = currentState(context).copy(
                    busy = false,
                    message = "同步失败，请检查存储空间和文件权限（${formatExceptionDetail(e)}）",
                    shortLabel = "同步失败",
                    error = true,
                    needsHuaweiHealth = false,
                    syncResult = "error",
                    syncTrigger = trigger.name.lowercase(),
                    eventSeq = state.eventSeq + 1,
                )
                break
            } catch (e: Exception) {
                if (cancellationRequested()) break
                finalState = currentState(context).copy(
                    busy = false,
                    message = "自动同步失败（${formatExceptionDetail(e)}）",
                    shortLabel = "同步失败",
                    error = true,
                    needsHuaweiHealth = false,
                    syncResult = "error",
                    syncTrigger = trigger.name.lowercase(),
                    eventSeq = state.eventSeq + 1,
                )
                break
            } finally {
                snapshotFile.delete()
                decryptedTemp?.delete()
                cancellationMarker.delete()
            }
        }

        if (generation == activeGeneration) {
            finalState?.let { updateState(it) }
        }
    }

    private fun publishProgress(
        generation: Long,
        message: String,
        explicitShort: String? = null,
    ) {
        if (generation != activeGeneration) throw SyncCancelledException()
        val shortText = explicitShort ?: when {
            message.contains("Root") && message.contains("请求") -> "请求权限"
            message.contains("检查数据库快照") || message.contains("复制数据库") -> "读取快照"
            message.contains("校验密钥") -> "校验密钥"
            message.contains("内存恢复") -> "恢复密钥"
            message.contains("明文") -> "读取明文"
            message.contains("解析") -> "解析数据"
            else -> "同步中"
        }
        synchronized(this) {
            if (generation != activeGeneration) throw SyncCancelledException()
            updateState(state.copy(busy = true, message = message, shortLabel = shortText, error = false))
        }
    }

    private fun copyCancellable(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        requireActive: () -> Unit,
    ) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            requireActive()
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
        }
    }

    private fun cancelMarker(context: Context, generation: Long): File =
        File(context.cacheDir, "panel-sync-cancel-$generation.flag")

    @Synchronized
    private fun updateState(next: SyncState) {
        state = next
        listener?.invoke(next)
    }

    private fun cleanupTempFiles(context: Context) {
        runCatching { File(context.noBackupFilesDir, "huawei-snapshot.db").delete() }
        runCatching {
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith("health-import-") && it.name.endsWith(".sqlite") }
                ?.forEach(File::delete)
        }
    }

    private fun formatExceptionDetail(error: Throwable): String {
        val msg = error.message?.trim()?.lineSequence()?.firstOrNull()?.take(140).orEmpty()
        return if (msg.isNotEmpty()) "${error.javaClass.simpleName}: $msg" else error.javaClass.simpleName
    }
}
