package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class PanelReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseName: String,
    val publishedAt: String,
    val notes: String,
    val htmlUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val apkVersionCode: Long?,
    val hasUpdate: Boolean,
)

internal object PanelUpdateVersion {
    const val LATEST_RELEASE_API = "https://api.github.com/repos/CCCche/huawei-health-panel/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/CCCche/huawei-health-panel/releases"
    private const val MAX_JSON_BYTES = 256 * 1024
    private val vcRegex = Regex("""-vc(\d+)\.apk$""", RegexOption.IGNORE_CASE)
    private val semverPartRegex = Regex("""^(\d+)(?:[-.]?(.*))?$""")

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").trim()

    fun extractApkVersionCode(fileName: String): Long? =
        vcRegex.find(fileName.trim())?.groupValues?.getOrNull(1)?.toLongOrNull()

    fun compareSemver(remoteRaw: String, currentRaw: String): Int {
        val remote = normalizeVersion(remoteRaw)
        val current = normalizeVersion(currentRaw)
        if (remote == current) return 0
        if (remote.isEmpty()) return -1
        if (current.isEmpty()) return 1

        val (remoteCore, remotePre) = splitPrerelease(remote)
        val (currentCore, currentPre) = splitPrerelease(current)
        val remoteNums = remoteCore.split('.').map { parseLeadingInt(it) }
        val currentNums = currentCore.split('.').map { parseLeadingInt(it) }
        val maxLen = maxOf(remoteNums.size, currentNums.size)
        for (i in 0 until maxLen) {
            val r = remoteNums.getOrElse(i) { 0 }
            val c = currentNums.getOrElse(i) { 0 }
            if (r != c) return r.compareTo(c)
        }
        if (remotePre.isEmpty() && currentPre.isEmpty()) return 0
        if (remotePre.isEmpty()) return 1
        if (currentPre.isEmpty()) return -1
        return remotePre.compareTo(currentPre, ignoreCase = true)
    }

    private fun splitPrerelease(version: String): Pair<String, String> {
        val dash = version.indexOf('-')
        return if (dash < 0) version to ""
        else version.substring(0, dash) to version.substring(dash + 1)
    }

    private fun parseLeadingInt(part: String): Int =
        semverPartRegex.find(part.trim())?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    fun isNewer(
        remoteVersion: String,
        remoteVersionCode: Long?,
        currentVersion: String,
        currentVersionCode: Long,
    ): Boolean {
        val cmp = compareSemver(remoteVersion, currentVersion)
        if (cmp > 0) return true
        if (cmp < 0) return false
        return remoteVersionCode != null && currentVersionCode > 0L && remoteVersionCode > currentVersionCode
    }

    fun isAllowedDownloadUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        val path = uri.path ?: ""
        return when (host) {
            "github.com" -> path.startsWith("/CCCche/huawei-health-panel/")
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            -> path.isNotEmpty()
            else -> false
        }
    }

    fun parseRelease(
        rawJson: String,
        currentVersionName: String,
        currentVersionCode: Long,
    ): PanelReleaseInfo {
        val json = JSONObject(rawJson)
        if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
            throw IOException("当前最新记录不是正式版本")
        }
        val tagName = json.optString("tag_name").trim()
        val versionName = normalizeVersion(tagName)
        if (versionName.isEmpty()) {
            throw IOException("未读取到有效版本号")
        }
        val releaseName = json.optString("name").trim().ifEmpty { "Health Panel $tagName" }
        val publishedAt = json.optString("published_at").trim()
        val notes = json.optString("body").trim().take(24_000)
        val rawHtmlUrl = json.optString("html_url").trim()
        val htmlUrl = if (isAllowedDownloadUrl(rawHtmlUrl)) rawHtmlUrl else RELEASES_PAGE_URL

        var bestApkName = ""
        var bestApkUrl = ""
        var bestApkSize = 0L
        var bestApkVc: Long? = null
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").trim()
                val downloadUrl = asset.optString("browser_download_url").trim()
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                if (!isAllowedDownloadUrl(downloadUrl)) continue
                val isPanelApk = name.startsWith("health-panel", ignoreCase = true)
                if (bestApkUrl.isEmpty() || isPanelApk) {
                    bestApkName = name
                    bestApkUrl = downloadUrl
                    bestApkSize = asset.optLong("size", 0L).coerceAtLeast(0L)
                    bestApkVc = extractApkVersionCode(name)
                    if (isPanelApk) break
                }
            }
        }

        val hasUpdate = isNewer(
            remoteVersion = versionName,
            remoteVersionCode = bestApkVc,
            currentVersion = currentVersionName,
            currentVersionCode = currentVersionCode,
        )
        return PanelReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            releaseName = releaseName,
            publishedAt = publishedAt,
            notes = notes,
            htmlUrl = htmlUrl,
            apkName = bestApkName,
            apkUrl = bestApkUrl,
            apkSize = bestApkSize,
            apkVersionCode = bestApkVc,
            hasUpdate = hasUpdate,
        )
    }

    fun readBoundedUtf8(stream: InputStream, maxBytes: Int = MAX_JSON_BYTES): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw IOException("响应内容超出安全大小上限")
            out.write(buffer, 0, count)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

internal class PanelUpdateController(
    private val context: Context,
    private val openExternalUrl: (String) -> Unit,
    private val emitEvent: (String) -> Unit,
) {
    private val prefs = context.getSharedPreferences("panel_prefs", Context.MODE_PRIVATE)

    @Suppress("DEPRECATION")
    private val installedPair: Pair<String, Long> = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        (info.versionName?.trim().orEmpty().ifEmpty { "1.0.0" }) to info.longVersionCode
    }.getOrDefault("1.0.0" to -1L)

    fun state(): JSONObject = synchronized(lock) { buildStateLocked() }

    fun setAutoCheck(enabled: Boolean): JSONObject {
        prefs.edit().putBoolean(PREF_AUTO_CHECK, enabled).apply()
        val snapshot = synchronized(lock) { buildStateLocked() }
        return JSONObject().put("ok", true).put("state", snapshot)
    }

    fun ignoreVersion(tag: String): JSONObject {
        val clean = tag.trim().take(64)
        prefs.edit().putString(PREF_IGNORED_TAG, clean).apply()
        val snapshot = synchronized(lock) { buildStateLocked() }
        return JSONObject().put("ok", true).put("state", snapshot)
    }

    fun openUrl(kind: String): JSONObject {
        val target = synchronized(lock) {
            val info = cachedRelease
            when (kind) {
                "apk" -> info?.apkUrl?.takeIf { it.isNotEmpty() } ?: info?.htmlUrl
                else -> info?.htmlUrl
            } ?: PanelUpdateVersion.RELEASES_PAGE_URL
        }
        if (!PanelUpdateVersion.isAllowedDownloadUrl(target)) {
            return JSONObject().put("ok", false).put("error", "无效的下载链接")
        }
        openExternalUrl(target)
        return JSONObject().put("ok", true).put("url", target)
    }

    fun check(silent: Boolean): JSONObject {
        if (silent) {
            if (!isAutoCheckEnabled()) {
                return JSONObject().put("ok", true).put("skipped", true).put("state", state())
            }
            if (!autoCheckedThisProcess.compareAndSet(false, true)) {
                return JSONObject().put("ok", true).put("skipped", true).put("state", state())
            }
        }
        val startedState: JSONObject
        synchronized(lock) {
            if (busy) {
                return JSONObject().put("ok", true).put("busy", true).put("state", buildStateLocked())
            }
            busy = true
            busySilent = silent
            if (!silent) lastError = null
            startedState = buildStateLocked()
        }
        if (!silent) {
            emitEvent(
                JSONObject()
                    .put("type", "started")
                    .put("silent", false)
                    .put("state", startedState)
                    .toString(),
            )
        }

        executor.execute {
            val currentName = installedPair.first
            val currentCode = installedPair.second
            val outcome = runCatching { fetchLatestRelease(currentName, currentCode) }
            val eventJson = synchronized(lock) {
                busy = false
                if (outcome.isSuccess) {
                    val info = outcome.getOrThrow()
                    cachedRelease = info
                    lastCheckedAt = System.currentTimeMillis()
                    lastError = null
                    if (!silent && info.hasUpdate && ignoredTag() == info.tagName) {
                        prefs.edit().remove(PREF_IGNORED_TAG).apply()
                    }
                    val prompt = info.hasUpdate && (!silent || ignoredTag() != info.tagName)
                    JSONObject()
                        .put("type", "done")
                        .put("ok", true)
                        .put("silent", silent)
                        .put("hasUpdate", info.hasUpdate)
                        .put("prompt", prompt)
                        .put("state", buildStateLocked())
                } else {
                    val reason = friendlyError(outcome.exceptionOrNull())
                    if (!silent) {
                        lastError = reason
                    }
                    JSONObject()
                        .put("type", "done")
                        .put("ok", false)
                        .put("silent", silent)
                        .put("hasUpdate", false)
                        .put("prompt", false)
                        .put("error", if (silent) "" else reason)
                        .put("state", buildStateLocked())
                }
            }
            emitEvent(eventJson.toString())
        }
        return JSONObject().put("ok", true).put("started", true).put("state", startedState)
    }

    private fun fetchLatestRelease(currentVersionName: String, currentVersionCode: Long): PanelReleaseInfo {
        val connection = (URL(PanelUpdateVersion.LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 10_000
            useCaches = false
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "HealthPanel/$currentVersionName")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException(
                    when (code) {
                        403, 429 -> "GitHub 请求过于频繁，请稍后再试"
                        404 -> "暂未找到已发布的正式版本"
                        else -> "服务器返回状态码 $code"
                    },
                )
            }
            val body = connection.inputStream.buffered().use { PanelUpdateVersion.readBoundedUtf8(it) }
            return PanelUpdateVersion.parseRelease(body, currentVersionName, currentVersionCode)
        } finally {
            connection.disconnect()
        }
    }

    private fun friendlyError(error: Throwable?): String {
        val msg = error?.message?.trim().orEmpty()
        return when {
            msg.contains("GitHub 请求过于频繁") ||
                msg.contains("暂未找到") ||
                msg.contains("状态码") ||
                msg.contains("正式版本") -> msg
            error is java.net.SocketTimeoutException -> "连接超时，请检查网络后重试"
            error is java.net.UnknownHostException -> "无法连接 GitHub，请检查网络状态"
            else -> "网络连接失败，请稍后重试"
        }
    }

    private fun isAutoCheckEnabled(): Boolean = prefs.getBoolean(PREF_AUTO_CHECK, true)

    private fun ignoredTag(): String = prefs.getString(PREF_IGNORED_TAG, null)?.trim().orEmpty()

    private fun buildStateLocked(): JSONObject {
        val info = cachedRelease
        val ignored = ignoredTag()
        return JSONObject()
            .put("currentVersion", installedPair.first)
            .put("currentVersionCode", installedPair.second)
            .put("autoCheck", isAutoCheckEnabled())
            .put("ignoredTag", ignored)
            .put("busy", busy)
            .put("busySilent", busySilent)
            .put("lastCheckedAt", lastCheckedAt)
            .put("lastError", lastError ?: JSONObject.NULL)
            .put("hasUpdate", info?.hasUpdate == true)
            .put("shouldPrompt", info?.hasUpdate == true && info.tagName != ignored)
            .put("latestTag", info?.tagName ?: "")
            .put("latestVersion", info?.versionName ?: "")
            .put("releaseName", info?.releaseName ?: "")
            .put("publishedAt", info?.publishedAt ?: "")
            .put("notes", info?.notes ?: "")
            .put("htmlUrl", info?.htmlUrl ?: PanelUpdateVersion.RELEASES_PAGE_URL)
            .put("apkName", info?.apkName ?: "")
            .put("apkUrl", info?.apkUrl ?: "")
            .put("apkSize", info?.apkSize ?: 0L)
    }

    companion object {
        private const val PREF_AUTO_CHECK = "update_auto_check"
        private const val PREF_IGNORED_TAG = "update_ignored_tag"
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "panel-update-check").apply { isDaemon = true }
        }
        private val autoCheckedThisProcess = AtomicBoolean(false)
        private val lock = Any()
        private var busy = false
        private var busySilent = false
        private var lastCheckedAt = 0L
        private var lastError: String? = null
        private var cachedRelease: PanelReleaseInfo? = null
    }
}
