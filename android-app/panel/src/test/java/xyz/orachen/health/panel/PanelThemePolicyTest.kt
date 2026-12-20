package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelThemePolicyTest {
    @Test
    fun oldDefaultLightMigratesToFollowingThePhone() {
        val lightPhone = PanelThemePolicy.resolve(
            storedMode = null,
            legacyTheme = "light",
            systemNight = false,
        )
        val darkPhone = PanelThemePolicy.resolve(
            storedMode = null,
            legacyTheme = "light",
            systemNight = true,
        )

        assertEquals("system", lightPhone.mode)
        assertFalse(lightPhone.dark)
        assertEquals("system", darkPhone.mode)
        assertTrue(darkPhone.dark)
    }

    @Test
    fun oldExplicitDarkPreferenceIsPreserved() {
        val selection = PanelThemePolicy.resolve(
            storedMode = null,
            legacyTheme = "dark",
            systemNight = false,
        )

        assertEquals("dark", selection.mode)
        assertTrue(selection.dark)
    }

    @Test
    fun followPhoneModeTracksTheCurrentSystemPeriod() {
        assertFalse(
            PanelThemePolicy.resolve("system", null, systemNight = false, explicitMode = true).dark,
        )
        assertTrue(
            PanelThemePolicy.resolve("system", null, systemNight = true, explicitMode = true).dark,
        )
    }

    @Test
    fun manualLightAndDarkOverrideThePhone() {
        val light = PanelThemePolicy.resolve("light", null, systemNight = true, explicitMode = true)
        val dark = PanelThemePolicy.resolve("dark", null, systemNight = false, explicitMode = true)

        assertEquals("light", light.mode)
        assertFalse(light.dark)
        assertEquals("dark", dark.mode)
        assertTrue(dark.dark)
    }
}
