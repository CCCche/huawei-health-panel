package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiHealthControlTest {
    @Test
    fun historyRestoresOnlyTheAppItTemporarilyEnabledEvenOnFailure() {
        val events = mutableListOf<String>()
        fun attempt(temporarilyEnable: Boolean, enabled: Boolean, fail: Boolean) = withHistoryPackageState(
            temporarilyEnable, enabled,
            rememberDisabled = { events.add("remember") },
            enable = { events.add("enable") },
            restore = { events.add("restore") },
        ) {
            events.add("read")
            if (fail) throw ImportError("invalid source")
        }
        assertThrows(ImportError::class.java) { attempt(true, false, true) }
        assertEquals(listOf("remember", "enable", "read", "restore"), events)
        events.clear()
        attempt(true, false, false)
        assertEquals(listOf("remember", "enable", "read", "restore"), events)
        events.clear()
        attempt(true, true, false)
        attempt(false, false, false)
        assertEquals(listOf("read", "read"), events)
    }

    @Test
    fun usesOnlyCurrentUserPackageEnableCommands() {
        assertEquals(
            "pm disable-user --user 0 com.huawei.health",
            HuaweiHealthControlCommand.packageManagerCommand(enable = false),
        )
        assertEquals(
            "pm enable --user 0 com.huawei.health",
            HuaweiHealthControlCommand.packageManagerCommand(enable = true),
        )
    }

    @Test
    fun acceptsOnlySuccessfulStateTransitions() {
        assertTrue(
            HuaweiHealthControlCommand.confirmsState(
                enable = false,
                exitCode = 0,
                output = "Package com.huawei.health new state: disabled-user",
            ),
        )
        assertTrue(
            HuaweiHealthControlCommand.confirmsState(
                enable = true,
                exitCode = 0,
                output = "Package com.huawei.health new state: enabled",
            ),
        )
        assertFalse(
            HuaweiHealthControlCommand.confirmsState(
                enable = true,
                exitCode = 0,
                output = "new state: disabled-user",
            ),
        )
        assertFalse(
            HuaweiHealthControlCommand.confirmsState(
                enable = false,
                exitCode = 1,
                output = "new state: disabled-user",
            ),
        )
    }
}
