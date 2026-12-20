package xyz.orachen.health.panel

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

internal data class WatchSleepVideoApp(
    val packageName: String,
    val label: String,
)

internal data class InstalledWatchSleepVideoApp(
    val packageName: String,
    val label: String,
    val system: Boolean,
)

/**
 * One source of truth for the video apps stopped by sleep linkage.
 *
 * Built-in entries work without user configuration. Additional apps come from Android's
 * launcher catalog so users choose names instead of typing package identifiers.
 */
internal object WatchSleepVideoApps {
    val builtIn: List<WatchSleepVideoApp> = listOf(
        WatchSleepVideoApp("com.ss.android.ugc.aweme", "抖音"),
        WatchSleepVideoApp("com.ss.android.ugc.aweme.lite", "抖音极速版"),
        WatchSleepVideoApp("com.smile.gifmaker", "快手"),
        WatchSleepVideoApp("com.kuaishou.nebula", "快手极速版"),
        WatchSleepVideoApp("tv.danmaku.bili", "哔哩哔哩"),
        WatchSleepVideoApp("com.tencent.qqlive", "腾讯视频"),
        WatchSleepVideoApp("com.youku.phone", "优酷视频"),
        WatchSleepVideoApp("com.qiyi.video", "爱奇艺"),
        WatchSleepVideoApp("com.ss.android.article.video", "西瓜视频"),
    )

    private val builtInPackages = builtIn.mapTo(LinkedHashSet()) { it.packageName }

    fun targetPackages(custom: Set<String>): Set<String> = builtInPackages + custom

    fun isBuiltIn(packageName: String): Boolean = packageName in builtInPackages

    fun catalogJson(
        context: Context,
        customPackages: Set<String>,
    ): JSONObject {
        val app = context.applicationContext
        val manager = app.packageManager
        val installedApps = installedLauncherApps(app, manager)
        val builtInJson = JSONArray().also { array ->
            for (item in builtIn) {
                val installed = runCatching {
                    manager.getApplicationInfo(item.packageName, 0)
                }.isSuccess
                array.put(
                    JSONObject()
                        .put("package", item.packageName)
                        .put("label", item.label)
                        .put("installed", installed),
                )
            }
        }
        val apps = LinkedHashMap<String, InstalledWatchSleepVideoApp>()
        for (item in installedApps) {
            if (!isBuiltIn(item.packageName)) apps[item.packageName] = item
        }
        // Preserve previously selected non-launcher packages so they remain removable.
        for (packageName in customPackages) {
            if (packageName in apps || isBuiltIn(packageName)) continue
            val info = runCatching { manager.getApplicationInfo(packageName, 0) }.getOrNull()
                ?: continue
            val label = runCatching { info.loadLabel(manager).toString().trim() }
                .getOrDefault("")
                .ifBlank { packageName }
                .take(80)
            apps[packageName] = InstalledWatchSleepVideoApp(
                packageName = packageName,
                label = label,
                system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            )
        }
        val appJson = JSONArray().also { array ->
            for (item in apps.values.sortedWith(
                compareBy<InstalledWatchSleepVideoApp> { it.system }
                    .thenBy { it.label.lowercase() }
                    .thenBy { it.packageName },
            )) {
                array.put(
                    JSONObject()
                        .put("package", item.packageName)
                        .put("label", item.label)
                        .put("system", item.system)
                        .put("selected", item.packageName in customPackages),
                )
            }
        }
        return JSONObject()
            .put("built_in", builtInJson)
            .put("apps", appJson)
            .put("custom_packages", JSONArray(customPackages.sorted()))
    }

    private fun installedLauncherApps(
        context: Context,
        manager: PackageManager,
    ): List<InstalledWatchSleepVideoApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            manager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            manager.queryIntentActivities(intent, 0)
        }
        val result = LinkedHashMap<String, InstalledWatchSleepVideoApp>()
        for (item in resolved) {
            val info = item.activityInfo?.applicationInfo ?: continue
            val packageName = info.packageName ?: continue
            if (packageName == context.packageName ||
                packageName in WatchNotificationListener.BLOCKED_PACKAGES ||
                WatchSleepLinkSettings.normalizePackage(packageName) == null
            ) {
                continue
            }
            val label = runCatching { info.loadLabel(manager).toString().trim() }
                .getOrDefault("")
                .ifBlank { packageName }
                .take(80)
            result.putIfAbsent(
                packageName,
                InstalledWatchSleepVideoApp(
                    packageName = packageName,
                    label = label,
                    system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                ),
            )
        }
        return result.values.toList()
    }
}
