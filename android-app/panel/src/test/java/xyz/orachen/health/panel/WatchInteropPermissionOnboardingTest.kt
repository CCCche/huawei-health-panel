package xyz.orachen.health.panel

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchInteropPermissionOnboardingTest {
    @Test
    fun runtimeBatchCoversEveryWearableInteropPermission() {
        assertEquals(
            setOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.ANSWER_PHONE_CALLS,
            ),
            WatchInteropPermissionOnboarding.allRuntimePermissions.toSet(),
        )
    }
}
