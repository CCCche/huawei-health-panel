package xyz.orachen.health.panel

import android.content.Context
import android.net.Uri
import com.chaquo.python.PyException
import org.json.JSONObject
import java.io.File
import java.util.TimeZone

internal class WatchHistorySourceException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Huawei Health needs a moment to start and open its database after being temporarily enabled.
 * Reuse the local-mode snapshot/key helper, but retry only the errors that mean the process or
 * database is not ready yet. A denied Root prompt or wrong-key error must not loop.
 */
internal object HuaweiHistorySnapshotRetry {
    val delaysMs = longArrayOf(0L, 1_000L, 1_500L, 2_000L, 2_500L, 3_000L, 4_000L, 5_000L, 6_000L)

    fun <T> fetch(
        snapshot: () -> T,
        launchHealth: () -> Boolean,
        waitBeforeRetry: (Long) -> Unit = { delay ->
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw SyncCancelledException()
            }
        },
        onLaunched: () -> Unit = {},
        onProgress: (String) -> Unit = {},
        delays: LongArray = delaysMs,
    ): T {
        var launchAttempted = false
        var lastError: SyncError? = null
        for ((index, delay) in delays.withIndex()) {
            if (delay > 0) waitBeforeRetry(delay)
            try {
                return snapshot()
            } catch (error: SyncCancelledException) {
                throw error
            } catch (error: SyncError) {
                lastError = error
                if (!error.needsHuaweiHealth) throw error
                if (!launchAttempted) {
                    launchAttempted = true
                    onProgress("正在启动华为运动健康以读取历史数据…")
                    if (launchHealth()) {
                        onLaunched()
                    }
                }
                if (index == delays.lastIndex) break
            }
        }
        throw lastError ?: SyncError("无法读取华为运动健康数据库快照")
    }
}

internal object WatchHistoryBackfill {
    private const val ATTEMPTED = "first_watch_history_attempted"

    private fun prefs(app: Context) = app.getSharedPreferences("huawei_history", Context.MODE_PRIVATE)

    fun afterFirstSync(app: Context): Boolean =
        if (!prefs(app).getBoolean(ATTEMPTED, false)) {
            PanelSyncManager.startHistory(app, automatic = true)
        } else false

    fun reset(app: Context) = prefs(app).edit().remove(ATTEMPTED).apply()

    fun run(
        app: Context,
        automatic: Boolean,
        document: Uri?,
        onProgress: (String) -> Unit = {},
    ): Int {
        if (automatic) prefs(app).edit().putBoolean(ATTEMPTED, true).apply()
        val file = File.createTempFile("watch-history-", ".sqlite", app.cacheDir)
        val plainFile = File.createTempFile("watch-history-plain-", ".sqlite", app.cacheDir)
        var launchedHealth = false
        var sourceMode = "file_snapshot"
        try {
            val counts = if (document != null) {
                val input = app.contentResolver.openInputStream(document)
                    ?: throw WatchHistorySourceException("open_failed", "无法打开历史快照")
                input.use { source -> file.outputStream().use { source.copyTo(it) } }
                merge(app, file)
            } else {
                try {
                    HuaweiHealthControl.duringHistory(app) {
                        val keyCache = KeyCache(app)
                        onProgress("正在读取华为运动健康与数据库密钥…")
                        val snapshot = HuaweiHistorySnapshotRetry.fetch(
                            snapshot = {
                                HuaweiHealthSync.snapshotAndResolveKey(
                                    context = app,
                                    snapshotFile = file,
                                    cachedKeyHex = keyCache.loadHex(),
                                    forceRecoverKey = false,
                                    ifChangedMeta = null,
                                    onProgress = onProgress,
                                    isCancelled = { false },
                                )
                            },
                            launchHealth = { HuaweiHealthControl.launchForHistory(app) },
                            onLaunched = { launchedHealth = true },
                            onProgress = onProgress,
                        )
                        if (snapshot.unchanged) {
                            throw WatchHistorySourceException("snapshot_unchanged", "未能取得新的历史数据库快照")
                        }
                        if (snapshot.isPlain) {
                            sourceMode = "plain_database"
                            onProgress("正在解析并合并历史健康记录…")
                            PanelSyncManager.normalizeSqliteHeader(file)
                            merge(app, file)
                        } else {
                            val keyHex = snapshot.effectiveKeyHex?.trim().orEmpty()
                            if (keyHex.isEmpty()) {
                                throw WatchHistorySourceException("missing_key", "未能取得华为运动健康数据库密钥")
                            }
                            onProgress("正在解密华为运动健康数据库…")
                            decryptSnapshot(
                                snapshotFile = file,
                                plainFile = plainFile,
                                keyHex = keyHex,
                                totalBytes = snapshot.copiedBytes ?: file.length(),
                                onProgress = onProgress,
                            )
                            PanelSyncManager.normalizeSqliteHeader(plainFile)
                            onProgress("正在解析并合并历史健康记录…")
                            val merged = merge(app, plainFile)
                            sourceMode = if (snapshot.recoveredNewKey) "recovered_key" else "cached_key"
                            if (snapshot.recoveredNewKey) keyCache.saveHex(keyHex)
                            merged
                        }
                    }
                } catch (error: WatchHistorySourceException) {
                    throw error
                } catch (error: SyncError) {
                    throw WatchHistorySourceException(
                        historyErrorCode(error),
                        error.message ?: "无法读取华为运动健康历史数据",
                        error,
                    )
                } catch (error: ImportError) {
                    throw WatchHistorySourceException(
                        "decrypt_failed",
                        error.message ?: "华为运动健康数据库解密失败",
                        error,
                    )
                } catch (error: PyException) {
                    throw WatchHistorySourceException("merge_failed", "历史健康数据解析或合并失败", error)
                } finally {
                    if (launchedHealth) {
                        onProgress("正在返回 Health Panel…")
                        HuaweiHealthControl.returnToPanel(app)
                    }
                }
            }
            prefs(app).edit().putBoolean(ATTEMPTED, true).apply()
            val changed = counts.getInt("changed")
            WatchDiagnosticLog.info(app, "sync", "history_backfill", mapOf(
                "operation" to if (automatic) "auto" else if (document != null) "file" else "manual",
                "result" to "merged", "count" to changed, "heart_rate_rows" to counts.getInt("heart_rate"),
                "code" to sourceMode,
            ))
            return changed
        } finally {
            file.delete()
            plainFile.delete()
        }
    }

    private fun historyErrorCode(error: SyncError): String {
        val message = error.message.orEmpty()
        return when {
            error.needsHuaweiHealth -> "huawei_health_not_ready"
            message.contains("Root") -> "root_denied"
            message.contains("超时") -> "root_timeout"
            message.contains("WAL") -> "database_busy"
            else -> "key_recovery_failed"
        }
    }

    internal fun decryptSnapshot(
        snapshotFile: File,
        plainFile: File,
        keyHex: String,
        totalBytes: Long,
        onProgress: (String) -> Unit,
    ) {
        val key = try {
            DatabaseDecryptor.rawKey(keyHex)
        } catch (error: IllegalArgumentException) {
            throw WatchHistorySourceException("invalid_key", error.message ?: "数据库密钥格式无效", error)
        }
        try {
            plainFile.outputStream().buffered().use { output ->
                snapshotFile.inputStream().buffered().use { input ->
                    DatabaseDecryptor.decrypt(input, output, key, totalBytes) { done, total ->
                        if (done == 1 || done == total || done % 512 == 0) {
                            val pct = ((done * 100L) / maxOf(total, 1)).coerceIn(0L, 100L)
                            onProgress("正在解密华为运动健康数据库… $pct%")
                        }
                    }
                }
            }
        } catch (error: ImportError) {
            throw WatchHistorySourceException(
                "decrypt_failed",
                error.message ?: "华为运动健康数据库解密失败",
                error,
            )
        } finally {
            key.fill(0)
        }
    }

    private fun merge(app: Context, file: File): JSONObject {
        val header = ByteArray(16)
        file.inputStream().use { input ->
            if (input.read(header) != header.size || !DatabaseDecryptor.isPlain(header)) {
                throw WatchHistorySourceException(
                    "sqlite_unreadable", "来源已加密或不是 SQLite 快照。可用「从快照合并」选择可读取的数据库",
                )
            }
        }
        PanelSyncManager.normalizeSqliteHeader(file)
        val offset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        // Huawei-format snapshots go through the same parser as local sync. The final
        // merge keeps the independent watch's records and checkpoints in place.
        return JSONObject(panelPython(app).callAttr(
            "merge_watch_history", file.path, File(app.noBackupFilesDir, "panel.sqlite").path, offset,
        ).toString())
    }
}
