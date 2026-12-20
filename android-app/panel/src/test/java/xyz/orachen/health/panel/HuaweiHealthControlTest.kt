package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiHealthControlTest {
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
