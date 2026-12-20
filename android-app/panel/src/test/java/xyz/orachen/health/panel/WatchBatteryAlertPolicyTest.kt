package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchBatteryAlertPolicyTest {
    @Test
    fun coldStartAtLowOrFullDoesNotSpam() {
        val phone = WatchBatteryAlertPolicy()
        assertNull(
            phone.onPhoneSample(
                phoneSample(15, plugged = 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 1_000),
                fullAlertEnabled = true,
                lowAlertEnabled = true,
                lowThreshold = 20,
            ),
        )
        assertNull(
            phone.onPhoneSample(
                phoneSample(100, plugged = 1, WatchBatteryAlertPolicy.STATUS_FULL, 2_000),
                fullAlertEnabled = true,
                lowAlertEnabled = true,
                lowThreshold = 20,
            ),
        )
        val watch = WatchBatteryAlertPolicy()
        assertNull(watch.onWatchSample("air", 100, true, true, true, 20, 100))
    }

    @Test
    fun phoneLowUsesThresholdAndFivePointHysteresis() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(
            policy.onPhoneSample(
                phoneSample(35, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 1_000),
                false,
                true,
                30,
            ),
        )
        val first = policy.onPhoneSample(
            phoneSample(30, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 2_000),
            false,
            true,
            30,
        ) as PhoneBatteryAlert.Low
        assertEquals(30, first.level)
        assertNull(
            policy.onPhoneSample(
                phoneSample(34, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 3_000),
                false,
                true,
                30,
            ),
        )
        assertNull(
            policy.onPhoneSample(
                phoneSample(29, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 4_000),
                false,
                true,
                30,
            ),
        )
        assertNull(
            policy.onPhoneSample(
                phoneSample(35, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 5_000),
                false,
                true,
                30,
            ),
        )
        assertNotNull(
            policy.onPhoneSample(
                phoneSample(30, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 6_000),
                false,
                true,
                30,
            ),
        )
    }

    @Test
    fun phoneFullWaitsForTrueFullAndFiresOncePerPlugSession() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(
            policy.onPhoneSample(
                phoneSample(95, 0, WatchBatteryAlertPolicy.STATUS_DISCHARGING, 1_000),
                true,
                false,
                20,
            ),
        )
        assertNull(
            policy.onPhoneSample(
                phoneSample(95, 1, WatchBatteryAlertPolicy.STATUS_CHARGING, 2_000),
                true,
                false,
                20,
            ),
        )
        assertNull(
            policy.onPhoneSample(
                phoneSample(100, 1, WatchBatteryAlertPolicy.STATUS_CHARGING, 3_000),
                true,
                false,
                20,
            ),
        )
        val alert = policy.onPhoneSample(
            phoneSample(100, 1, WatchBatteryAlertPolicy.STATUS_FULL, 4_000),
            true,
            false,
            20,
        ) as PhoneBatteryAlert.Full
        assertEquals(PhoneBatteryFullKind.STANDARD_FULL, alert.kind)
        assertNull(
            policy.onPhoneSample(
                phoneSample(100, 1, WatchBatteryAlertPolicy.STATUS_FULL, 5_000),
                true,
                false,
                20,
            ),
        )
    }

    @Test
    fun colorosLimitWaitsUntilChargingStopsThenFiresOnce() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(
            policy.onPhoneSample(
                colorosSample(85, WatchBatteryAlertPolicy.STATUS_CHARGING, 90, false, 1_000),
                true,
                false,
                20,
            ),
        )
        assertNull(
            policy.onPhoneSample(
                colorosSample(90, WatchBatteryAlertPolicy.STATUS_CHARGING, 90, true, 2_000),
                true,
                false,
                20,
            ),
        )
        val alert = policy.onPhoneSample(
            colorosSample(90, WatchBatteryAlertPolicy.STATUS_NOT_CHARGING, 90, true, 3_000),
            true,
            false,
            20,
        ) as PhoneBatteryAlert.Full
        assertEquals(PhoneBatteryFullKind.COLOROS_LIMIT, alert.kind)
        assertNull(
            policy.onPhoneSample(
                colorosSample(90, WatchBatteryAlertPolicy.STATUS_NOT_CHARGING, 90, true, 4_000),
                true,
                false,
                20,
            ),
        )
    }

    @Test
    fun smartChargeBypassAndOverheatNeverTriggerFullAlert() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(
            policy.onPhoneSample(
                phoneSample(75, 1, WatchBatteryAlertPolicy.STATUS_CHARGING, 1_000),
                true,
                false,
                20,
            ),
        )
        val smart = phoneSample(
            85,
            1,
            WatchBatteryAlertPolicy.STATUS_NOT_CHARGING,
            2_000,
        ).copy(smartChargeProtection = true)
        assertNull(policy.onPhoneSample(smart, true, false, 20))
        val bypass = phoneSample(
            85,
            1,
            WatchBatteryAlertPolicy.STATUS_NOT_CHARGING,
            30_000,
        ).copy(bypassCharging = true)
        assertNull(policy.onPhoneSample(bypass, true, false, 20))
        val overheat = phoneSample(
            85,
            1,
            WatchBatteryAlertPolicy.STATUS_NOT_CHARGING,
            60_000,
        ).copy(overheated = true)
        assertNull(policy.onPhoneSample(overheat, true, false, 20))
    }

    @Test
    fun genericChargingCapNeedsSustainedNotChargingAtPeak() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(
            policy.onPhoneSample(
                phoneSample(79, 1, WatchBatteryAlertPolicy.STATUS_CHARGING, 1_000),
                true,
                false,
                20,
            ),
        )
        assertNull(
            policy.onPhoneSample(
                phoneSample(85, 1, WatchBatteryAlertPolicy.STATUS_NOT_CHARGING, 10_000),
                true,
                false,
                20,
            ),
        )
        assertTrue(policy.pendingPhoneRecheckDelayMs(10_000) > 0)
        assertNull(
            policy.onPhoneSample(
                phoneSample(85, 1, WatchBatteryAlertPolicy.STATUS_NOT_CHARGING, 25_000),
                true,
                false,
                20,
            ),
        )
        val alert = policy.onPhoneSample(
            phoneSample(85, 1, WatchBatteryAlertPolicy.STATUS_NOT_CHARGING, 30_000),
            true,
            false,
            20,
        ) as PhoneBatteryAlert.Full
        assertEquals(PhoneBatteryFullKind.GENERIC_LIMIT, alert.kind)
    }

    @Test
    fun watchIdentitySwitchSeedsFreshLowBaseline() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(policy.onWatchSample("air", 21, false, true, true, 20, 100))
        assertNotNull(policy.onWatchSample("air", 20, false, true, true, 20, 100))
        assertNull(policy.onWatchSample("other", 15, false, true, true, 20, 100))
        assertNull(policy.onWatchSample("other", 14, false, true, true, 20, 100))
    }

    @Test
    fun watchChargeTargetFiresOnceAndYieldsToANewChargeSession() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(policy.onWatchSample("air", 70, true, false, true, 20, 80))
        val first = policy.onWatchSample("air", 80, true, false, true, 20, 80)
            as WatchBatteryAlert.Charged
        assertEquals(80, first.threshold)
        assertNull(policy.onWatchSample("air", 77, true, false, true, 20, 80))
        assertNull(policy.onWatchSample("air", 80, true, false, true, 20, 80))
        assertNull(policy.onWatchSample("air", 70, false, false, true, 20, 80))
        assertNull(policy.onWatchSample("air", 79, true, false, true, 20, 80))
        assertNotNull(policy.onWatchSample("air", 80, true, false, true, 20, 80))
    }

    @Test
    fun changingWatchTargetDoesNotRetroactivelyNotify() {
        val policy = WatchBatteryAlertPolicy()
        assertNull(policy.onWatchSample("air", 85, true, false, true, 20, 100))
        assertNull(policy.onWatchSample("air", 85, true, false, true, 20, 80))
        assertNull(policy.onWatchSample("air", 86, true, false, true, 20, 90))
        assertNotNull(policy.onWatchSample("air", 90, true, false, true, 20, 90))
    }

    private fun phoneSample(
        level: Int,
        plugged: Int,
        status: Int,
        elapsedMs: Long,
    ): PhoneBatterySample = PhoneBatterySample(
        level = level,
        plugged = plugged,
        status = status,
        overheated = false,
        bypassCharging = false,
        smartChargeProtection = false,
        regularLimitEnabled = false,
        regularLimitLevel = -1,
        regularLimitActive = false,
        chargeProtectionActive = false,
        elapsedMs = elapsedMs,
    )

    private fun colorosSample(
        level: Int,
        status: Int,
        limit: Int,
        active: Boolean,
        elapsedMs: Long,
    ): PhoneBatterySample = PhoneBatterySample(
        level = level,
        plugged = 1,
        status = status,
        overheated = false,
        bypassCharging = false,
        smartChargeProtection = false,
        regularLimitEnabled = true,
        regularLimitLevel = limit,
        regularLimitActive = active,
        chargeProtectionActive = active,
        elapsedMs = elapsedMs,
    )
}
