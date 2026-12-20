package xyz.orachen.health.panel

internal data class PhoneBatterySample(
    val level: Int,
    val plugged: Int,
    val status: Int,
    val overheated: Boolean,
    val bypassCharging: Boolean,
    val smartChargeProtection: Boolean,
    val regularLimitEnabled: Boolean,
    val regularLimitLevel: Int,
    val regularLimitActive: Boolean,
    val chargeProtectionActive: Boolean,
    val elapsedMs: Long,
)

internal enum class PhoneBatteryFullKind {
    STANDARD_FULL,
    COLOROS_LIMIT,
    GENERIC_LIMIT,
}

internal sealed interface PhoneBatteryAlert {
    data class Low(val level: Int) : PhoneBatteryAlert
    data class Full(
        val kind: PhoneBatteryFullKind,
        val level: Int,
    ) : PhoneBatteryAlert
}

internal sealed interface WatchBatteryAlert {
    data class Low(val level: Int) : WatchBatteryAlert
    data class Charged(
        val level: Int,
        val threshold: Int,
    ) : WatchBatteryAlert
}

/**
 * Original HP implementation of the phone/watch battery alert transitions documented by WatchLink.
 * It deliberately suppresses cold-start crossings, requires real charging progress for full alerts,
 * and uses a five-point low-battery hysteresis so minor fluctuations do not repeat notifications.
 */
internal class WatchBatteryAlertPolicy {
    companion object {
        const val STATUS_UNKNOWN = 1
        const val STATUS_CHARGING = 2
        const val STATUS_DISCHARGING = 3
        const val STATUS_NOT_CHARGING = 4
        const val STATUS_FULL = 5

        const val LOW_HYSTERESIS = 5
        const val MIN_CHARGE_LIMIT = 50
        const val MAX_CHARGE_LIMIT = 99
        const val GENERIC_CAP_MIN_LEVEL = 80
        const val COLOROS_LIMIT_SUSTAIN_MS = 15_000L
        const val FULL_NOT_CHARGING_SUSTAIN_MS = 20_000L
        const val GENERIC_CAP_SUSTAIN_MS = 20_000L
    }

    private var phoneSeeded = false
    private var phoneWasPlugged = false
    private var phoneSawActiveChargeBelowTarget = false
    private var phoneFullSentForPlug = false
    private var maxPhoneLevelWhilePlugged = -1
    private var colorosLimitStoppedAt = -1L
    private var fullNotChargingSince = -1L
    private var genericCapSince = -1L
    private var phoneLowSent = false

    private var watchId: String? = null
    private var watchSeeded = false
    private var watchChargeThreshold = 100
    private var watchWasCharging = false
    private var watchSawChargeBelowTarget = false
    private var watchFullSentForCharge = false
    private var watchLowSent = false

    @Synchronized
    fun reset() {
        phoneSeeded = false
        phoneWasPlugged = false
        phoneSawActiveChargeBelowTarget = false
        phoneFullSentForPlug = false
        maxPhoneLevelWhilePlugged = -1
        clearPhoneTimers()
        phoneLowSent = false
        resetWatch(null)
    }

    @Synchronized
    fun onPhoneSample(
        sample: PhoneBatterySample,
        fullAlertEnabled: Boolean,
        lowAlertEnabled: Boolean,
        lowThreshold: Int,
    ): PhoneBatteryAlert? {
        if (sample.level !in 0..100) return null
        val threshold = lowThreshold.coerceIn(1, 80)
        val resetLowAt = minOf(100, threshold + LOW_HYSTERESIS)
        val plugged = sample.plugged != 0
        val now = sample.elapsedMs
        if (!phoneSeeded) {
            phoneSeeded = true
            phoneWasPlugged = plugged
            if (plugged) {
                maxPhoneLevelWhilePlugged = sample.level
                val alreadyFull = evaluatePhoneFull(sample, now)
                phoneFullSentForPlug = alreadyFull != null
                phoneSawActiveChargeBelowTarget = alreadyFull == null &&
                    sample.status == STATUS_CHARGING &&
                    sample.level < effectiveChargeTarget(sample)
            } else {
                phoneFullSentForPlug = false
                phoneSawActiveChargeBelowTarget = false
                clearPhoneTimers()
            }
            phoneLowSent = !plugged && sample.level <= threshold
            return null
        }

        if (plugged) {
            if (!phoneWasPlugged) {
                phoneWasPlugged = true
                phoneFullSentForPlug = false
                phoneSawActiveChargeBelowTarget = false
                maxPhoneLevelWhilePlugged = sample.level
                clearPhoneTimers()
            } else if (sample.level > maxPhoneLevelWhilePlugged) {
                maxPhoneLevelWhilePlugged = sample.level
            }
            phoneLowSent = false
            val target = effectiveChargeTarget(sample)
            val fullKind = evaluatePhoneFull(sample, now)
            if (fullKind == null) {
                if (sample.status == STATUS_CHARGING && sample.level < target) {
                    phoneSawActiveChargeBelowTarget = true
                    if (sample.level <= target - 3) {
                        phoneFullSentForPlug = false
                        maxPhoneLevelWhilePlugged = sample.level
                    }
                }
                return null
            }
            if (!phoneFullSentForPlug) {
                phoneFullSentForPlug = true
                if (phoneSawActiveChargeBelowTarget && fullAlertEnabled) {
                    return PhoneBatteryAlert.Full(fullKind, sample.level)
                }
            }
            return null
        }

        phoneWasPlugged = false
        phoneFullSentForPlug = false
        phoneSawActiveChargeBelowTarget = false
        maxPhoneLevelWhilePlugged = -1
        clearPhoneTimers()
        if (sample.level >= resetLowAt) {
            phoneLowSent = false
            return null
        }
        if (sample.level in 1..threshold && !phoneLowSent) {
            phoneLowSent = true
            if (lowAlertEnabled) return PhoneBatteryAlert.Low(sample.level)
        }
        return null
    }

    @Synchronized
    fun onWatchSample(
        address: String,
        level: Int,
        charging: Boolean,
        lowAlertEnabled: Boolean,
        fullAlertEnabled: Boolean,
        lowThreshold: Int,
        chargeThreshold: Int,
    ): WatchBatteryAlert? {
        if (address.isBlank() || level !in 0..100) return null
        val lowLimit = lowThreshold.coerceIn(1, 80)
        val chargeTarget = chargeThreshold.coerceIn(60, 100)
        val resetLowAt = minOf(100, lowLimit + LOW_HYSTERESIS)
        if (!address.equals(watchId, ignoreCase = true)) resetWatch(address)

        if (watchChargeThreshold != chargeTarget) {
            watchChargeThreshold = chargeTarget
            watchWasCharging = charging
            watchFullSentForCharge = charging && level >= chargeTarget
            watchSawChargeBelowTarget = charging && level < chargeTarget
        }
        if (!watchSeeded) {
            watchSeeded = true
            watchWasCharging = charging
            watchFullSentForCharge = charging && level >= chargeTarget
            watchSawChargeBelowTarget = charging && level < chargeTarget
            watchLowSent = !charging && level <= lowLimit
            return null
        }

        if (charging) {
            if (!watchWasCharging) {
                watchWasCharging = true
                watchFullSentForCharge = false
                watchSawChargeBelowTarget = level < chargeTarget
            }
            watchLowSent = false
            if (level < chargeTarget) {
                watchSawChargeBelowTarget = true
                if (chargeTarget == 100 && level <= 98) watchFullSentForCharge = false
                return null
            }
            if (!watchFullSentForCharge && watchSawChargeBelowTarget) {
                watchFullSentForCharge = true
                if (fullAlertEnabled) {
                    return WatchBatteryAlert.Charged(level, chargeTarget)
                }
            }
            return null
        }

        val stoppedAtFull = chargeTarget == 100 &&
            watchWasCharging &&
            watchSawChargeBelowTarget &&
            level >= 100 &&
            !watchFullSentForCharge
        watchWasCharging = false
        watchSawChargeBelowTarget = false
        if (stoppedAtFull) {
            watchFullSentForCharge = true
            if (fullAlertEnabled) {
                return WatchBatteryAlert.Charged(level, chargeTarget)
            }
        }
        if (chargeTarget == 100 && level <= 98) watchFullSentForCharge = false
        if (level >= resetLowAt) {
            watchLowSent = false
            return null
        }
        if (level in 1..lowLimit && !watchLowSent) {
            watchLowSent = true
            if (lowAlertEnabled) return WatchBatteryAlert.Low(level)
        }
        return null
    }

    @Synchronized
    fun pendingPhoneRecheckDelayMs(now: Long): Long {
        var best = -1L
        fun consider(since: Long, duration: Long) {
            if (since < 0L) return
            val remaining = duration - maxOf(0L, now - since)
            if (remaining > 0L && (best < 0L || remaining < best)) best = remaining
        }
        consider(colorosLimitStoppedAt, COLOROS_LIMIT_SUSTAIN_MS)
        consider(fullNotChargingSince, FULL_NOT_CHARGING_SUSTAIN_MS)
        consider(genericCapSince, GENERIC_CAP_SUSTAIN_MS)
        return best
    }

    private fun effectiveChargeTarget(sample: PhoneBatterySample): Int =
        if (sample.regularLimitEnabled &&
            sample.regularLimitLevel in MIN_CHARGE_LIMIT..MAX_CHARGE_LIMIT
        ) {
            sample.regularLimitLevel
        } else {
            100
        }

    private fun evaluatePhoneFull(
        sample: PhoneBatterySample,
        now: Long,
    ): PhoneBatteryFullKind? {
        if (sample.plugged == 0 ||
            sample.status == STATUS_UNKNOWN ||
            sample.status == STATUS_DISCHARGING ||
            sample.overheated ||
            sample.bypassCharging ||
            sample.smartChargeProtection
        ) {
            clearPhoneTimers()
            return null
        }
        val validLimit = sample.regularLimitEnabled &&
            sample.regularLimitLevel in MIN_CHARGE_LIMIT..MAX_CHARGE_LIMIT

        if (validLimit && sample.level >= sample.regularLimitLevel) {
            fullNotChargingSince = -1L
            genericCapSince = -1L
            val chargingStopped = sample.status == STATUS_FULL ||
                sample.status == STATUS_NOT_CHARGING
            if (!chargingStopped) {
                colorosLimitStoppedAt = -1L
                return null
            }
            if (sample.status == STATUS_FULL ||
                sample.regularLimitActive ||
                sample.chargeProtectionActive
            ) {
                colorosLimitStoppedAt = -1L
                return PhoneBatteryFullKind.COLOROS_LIMIT
            }
            if (colorosLimitStoppedAt < 0L) {
                colorosLimitStoppedAt = now
            } else if (now - colorosLimitStoppedAt >= COLOROS_LIMIT_SUSTAIN_MS) {
                colorosLimitStoppedAt = -1L
                return PhoneBatteryFullKind.COLOROS_LIMIT
            }
            return null
        }
        colorosLimitStoppedAt = -1L

        if (sample.level >= 100) {
            genericCapSince = -1L
            if (sample.status == STATUS_FULL) {
                fullNotChargingSince = -1L
                return PhoneBatteryFullKind.STANDARD_FULL
            }
            if (sample.status == STATUS_NOT_CHARGING) {
                if (fullNotChargingSince < 0L) {
                    fullNotChargingSince = now
                } else if (now - fullNotChargingSince >= FULL_NOT_CHARGING_SUSTAIN_MS) {
                    fullNotChargingSince = -1L
                    return PhoneBatteryFullKind.STANDARD_FULL
                }
            } else {
                fullNotChargingSince = -1L
            }
            return null
        }
        fullNotChargingSince = -1L

        if (!validLimit &&
            sample.status == STATUS_NOT_CHARGING &&
            sample.level >= GENERIC_CAP_MIN_LEVEL &&
            sample.level >= maxPhoneLevelWhilePlugged
        ) {
            if (genericCapSince < 0L) {
                genericCapSince = now
            } else if (now - genericCapSince >= GENERIC_CAP_SUSTAIN_MS) {
                genericCapSince = -1L
                return PhoneBatteryFullKind.GENERIC_LIMIT
            }
        } else {
            genericCapSince = -1L
        }
        return null
    }

    private fun resetWatch(id: String?) {
        watchId = id
        watchSeeded = false
        watchChargeThreshold = 100
        watchWasCharging = false
        watchSawChargeBelowTarget = false
        watchFullSentForCharge = false
        watchLowSent = false
    }

    private fun clearPhoneTimers() {
        colorosLimitStoppedAt = -1L
        fullNotChargingSince = -1L
        genericCapSince = -1L
    }
}
