package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchKeepAlivePolicyTest {
    private fun status(
        exempt: Boolean = false,
        background: Boolean = true,
        linked: Boolean = true,
        running: Boolean = true,
        request: String = "none",
    ) = WatchKeepAliveStatus(
        batteryOptimizationExempt = exempt,
        backgroundSyncEnabled = background,
        watchLinked = linked,
        serviceRunning = running,
        lastRequest = request,
    )

    @Test
    fun requestsSystemExemptionBeforeReportingSuccess() {
        val ready = WatchKeepAlivePolicy.present(status())
        assertEquals("ready", ready.phase)
        assertEquals("申请保活", ready.actionLabel)
        assertTrue(ready.actionable)

        val denied = WatchKeepAlivePolicy.present(status(request = "denied"))
        assertEquals("denied", denied.phase)
        assertEquals("重新申请", denied.actionLabel)
        assertTrue(denied.actionable)
    }

    @Test
    fun reportsActiveOnlyWhenTheRealSyncServiceIsRunning() {
        val active = WatchKeepAlivePolicy.present(
            status(exempt = true, request = "granted"),
        )
        assertEquals("active", active.phase)
        assertEquals("已生效", active.actionLabel)
        assertFalse(active.actionable)

        val starting = WatchKeepAlivePolicy.present(
            status(exempt = true, running = false, request = "granted"),
        )
        assertEquals("starting", starting.phase)
        assertTrue(starting.actionable)
    }

    @Test
    fun distinguishesMissingBindingAndDisabledBackgroundSync() {
        val waiting = WatchKeepAlivePolicy.present(
            status(exempt = true, linked = false, running = false),
        )
        assertEquals("waiting_binding", waiting.phase)
        assertTrue(waiting.message.contains("完成一次手表连接"))

        val backgroundOff = WatchKeepAlivePolicy.present(
            status(exempt = true, background = false, running = true),
        )
        assertEquals("background_off", backgroundOff.phase)
        assertTrue(backgroundOff.message.contains("后台自动同步"))
    }

    @Test
    fun restoresAfterBootOnlyWhenKeepAliveHasEverythingItNeeds() {
        assertTrue(
            WatchKeepAlivePolicy.shouldRestoreAfterBoot(
                status(exempt = true, background = true, linked = true, running = false),
            ),
        )
        assertFalse(
            WatchKeepAlivePolicy.shouldRestoreAfterBoot(
                status(exempt = false, background = true, linked = true),
            ),
        )
        assertFalse(
            WatchKeepAlivePolicy.shouldRestoreAfterBoot(
                status(exempt = true, background = false, linked = true),
            ),
        )
        assertFalse(
            WatchKeepAlivePolicy.shouldRestoreAfterBoot(
                status(exempt = true, background = true, linked = false),
            ),
        )
    }
}
