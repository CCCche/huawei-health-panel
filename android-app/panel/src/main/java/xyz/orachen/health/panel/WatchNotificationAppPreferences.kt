package xyz.orachen.health.panel

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

internal enum class WatchNotificationAppMode {
    ALL,
    SELECTED,
}

internal data class WatchNotificationAppSelection(
    val mode: WatchNotificationAppMode = WatchNotificationAppMode.ALL,
    val packages: Set<String> = emptySet(),
) {
    fun allows(packageName: String): Boolean =
        mode == WatchNotificationAppMode.ALL || packageName in packages
}

internal data class SelectableNotificationApp(
    val packageName: String,
    val label: String,
    val system: Boolean,
)

/** Persists the user's notification-source allowlist without exposing notification content. */
internal object WatchNotificationAppPreferences {
    private const val PREFERENCES = "watch_notification_apps"
    private const val KEY_MODE = "mode"
    private const val KEY_PACKAGES = "packages"
    private const val MAX_SELECTED = 2_000

    fun read(context: Context): WatchNotificationAppSelection {
        val preferences = context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        )
        val mode = when (preferences.getString(KEY_MODE, null)) {
            "selected" -> WatchNotificationAppMode.SELECTED
            else -> WatchNotificationAppMode.ALL
        }
        val packages = preferences.getStringSet(KEY_PACKAGES, emptySet())
            .orEmpty()
            .asSequence()
            .filter(::validPackage)
            .take(MAX_SELECTED)
            .toSet()
        return WatchNotificationAppSelection(mode, packages)
    }

    fun allows(context: Context, packageName: String): Boolean =
        validPackage(packageName) && read(context).allows(packageName)

    fun selectableApps(context: Context): List<SelectableNotificationApp> {
        val app = context.applicationContext
        val manager = app.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            manager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            manager.queryIntentActivities(intent, 0)
        }
        val byPackage = LinkedHashMap<String, SelectableNotificationApp>()
        for (item in resolved) {
            val info = item.activityInfo?.applicationInfo ?: continue
            val packageName = info.packageName ?: continue
            if (!eligible(app, packageName, manager)) continue
            val label = runCatching { info.loadLabel(manager).toString().trim() }
                .getOrDefault("")
                .ifBlank { packageName }
                .take(80)
            byPackage.putIfAbsent(
                packageName,
                SelectableNotificationApp(
                    packageName = packageName,
                    label = label,
                    system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                ),
            )
        }
        // Keep a previously selected non-launcher package visible so it can be deselected.
        for (packageName in read(app).packages) {
            if (byPackage.containsKey(packageName) || !eligible(app, packageName, manager)) {
                continue
            }
            val info = runCatching { manager.getApplicationInfo(packageName, 0) }
                .getOrNull() ?: continue
            val label = runCatching { info.loadLabel(manager).toString().trim() }
                .getOrDefault(packageName)
                .ifBlank { packageName }
                .take(80)
            byPackage[packageName] = SelectableNotificationApp(
                packageName,
                label,
                info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            )
        }
        return byPackage.values.sortedWith(
            compareBy<SelectableNotificationApp> { it.system }
                .thenBy { it.label.lowercase() }
                .thenBy { it.packageName },
        )
    }

    fun stateJson(context: Context): String {
        val selection = read(context)
        val apps = JSONArray().also { array ->
            for (app in selectableApps(context)) {
                array.put(
                    JSONObject()
                        .put("package", app.packageName)
                        .put("label", app.label)
                        .put("system", app.system),
                )
            }
        }
        return JSONObject()
            .put(
                "mode",
                if (selection.mode == WatchNotificationAppMode.SELECTED) "selected" else "all",
            )
            .put("packages", JSONArray(selection.packages.sorted()))
            .put("apps", apps)
            .toString()
    }

    fun saveJson(context: Context, raw: String): Boolean {
        if (raw.length > 1_000_000) return false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val mode = when (root.optString("mode")) {
            "all" -> WatchNotificationAppMode.ALL
            "selected" -> WatchNotificationAppMode.SELECTED
            else -> return false
        }
        val app = context.applicationContext
        val manager = app.packageManager
        val packages = LinkedHashSet<String>()
        val rawPackages = root.optJSONArray("packages") ?: JSONArray()
        for (index in 0 until minOf(rawPackages.length(), MAX_SELECTED)) {
            val packageName = rawPackages.optString(index).trim()
            if (packageName in packages || !eligible(app, packageName, manager)) continue
            if (runCatching { manager.getApplicationInfo(packageName, 0) }.isFailure) continue
            packages += packageName
        }
        val saved = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, if (mode == WatchNotificationAppMode.SELECTED) "selected" else "all")
            .putStringSet(KEY_PACKAGES, packages)
            .commit()
        if (!saved) return false
        val selection = WatchNotificationAppSelection(mode, packages)
        if (WatchNotificationQueue.bridge.retainPackages { selection.allows(it) }) {
            WatchAutoSyncService.syncNow(app)
        }
        return true
    }

    private fun eligible(
        context: Context,
        packageName: String,
        manager: PackageManager,
    ): Boolean =
        validPackage(packageName) &&
            packageName != context.packageName &&
            packageName !in WatchNotificationListener.BLOCKED_PACKAGES &&
            runCatching { manager.getApplicationInfo(packageName, 0) }.isSuccess

    private fun validPackage(packageName: String): Boolean =
        packageName.length in 3..256 &&
            packageName.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"))
}
