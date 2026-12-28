package xyz.orachen.health.panel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** One-time introduction and the complete runtime permission batch for wearable interop. */
internal object WatchInteropPermissionOnboarding {
    private const val PREFERENCES = "watch_interop_permission_onboarding"
    private const val KEY_INTRODUCED = "introduced"

    val allRuntimePermissions: List<String> = listOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.ANSWER_PHONE_CALLS,
    )

    val runtimePermissions: List<String>
        get() = allRuntimePermissions.filter {
            it != Manifest.permission.POST_NOTIFICATIONS ||
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        }

    fun missingRuntimePermissions(context: Context): Array<String> =
        runtimePermissions
            .filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            .toTypedArray()

    fun notificationAccessMissing(context: Context): Boolean =
        !WatchNotificationListener.isAccessGranted(context.applicationContext)

    fun shouldIntroduce(context: Context): Boolean {
        val app = context.applicationContext
        val preferences = preferences(app)
        if (preferences.getBoolean(KEY_INTRODUCED, false)) return false
        val nothingToRequest =
            missingRuntimePermissions(app).isEmpty() &&
                !notificationAccessMissing(app)
        if (nothingToRequest) {
            preferences.edit().putBoolean(KEY_INTRODUCED, true).apply()
            return false
        }
        return true
    }

    fun markIntroduced(context: Context) {
        preferences(context.applicationContext).edit()
            .putBoolean(KEY_INTRODUCED, true)
            .commit()
    }

    private fun preferences(context: Context) = context.getSharedPreferences(
        PREFERENCES,
        Context.MODE_PRIVATE,
    )
}
