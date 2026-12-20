package xyz.orachen.health.panel

import org.json.JSONObject
import xyz.orachen.health.panel.watch.WatchSessionSummary

/**
 * Capability-based profile captured from the device after authentication. Feature decisions use
 * these protocol declarations and live command replies, never the retail model name.
 */
internal data class WatchCompatibilityProfile(
    val authenticationProtocol: String,
    val authenticationProtocolLabel: String,
    val protocolVersion: Int,
    val deviceType: Int,
    val authenticationVersion: Int,
    val encryptionMethod: Int,
    val fragmentSize: Int,
    val declaresLiveWindow: Boolean,
    val declaresNewWifi: Boolean,
    val declaresTrueSleep: Boolean,
    val declaresSilentPush: Boolean,
    val declaresSleepStatus: Boolean,
    val declaresDaytimeHrv: Boolean,
    val declaresWristTemperature: Boolean,
    val declaresEcg: Boolean,
    val capabilitiesSummary: String,
    val healthSummary: String?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("authentication_protocol", authenticationProtocol)
        .put("authentication_protocol_label", authenticationProtocolLabel)
        .put("protocol_version", protocolVersion)
        .put("device_type", deviceType)
        .put("authentication_version", authenticationVersion)
        .put("encryption_method", encryptionMethod)
        .put("fragment_size", fragmentSize)
        .put("declares_live_window", declaresLiveWindow)
        .put("declares_new_wifi", declaresNewWifi)
        .put("declares_true_sleep", declaresTrueSleep)
        .put("declares_silent_push", declaresSilentPush)
        .put("declares_sleep_status", declaresSleepStatus)
        .put("declares_daytime_hrv", declaresDaytimeHrv)
        .put("declares_wrist_temperature", declaresWristTemperature)
        .put("declares_ecg", declaresEcg)
        .put("capabilities_summary", capabilitiesSummary)
        .put("health_summary", healthSummary ?: JSONObject.NULL)

    companion object {
        fun from(summary: WatchSessionSummary): WatchCompatibilityProfile =
            WatchCompatibilityProfile(
                authenticationProtocol = summary.authenticationProtocol.id,
                authenticationProtocolLabel = summary.authenticationProtocol.label,
                protocolVersion = summary.protocolVersion,
                deviceType = summary.deviceType,
                authenticationVersion = summary.authenticationVersion,
                encryptionMethod = summary.encryptionMethod,
                fragmentSize = summary.fragmentSize,
                declaresLiveWindow =
                    summary.capabilities.supports(84) || summary.capabilities.supports(219),
                declaresNewWifi = summary.capabilities.supports(241),
                declaresTrueSleep = summary.capabilities.supports(143),
                declaresSilentPush =
                    summary.capabilities.supports(94) || summary.capabilities.supports(120),
                declaresSleepStatus = summary.capabilities.supports(136),
                declaresDaytimeHrv = summary.capabilities.supports(235),
                declaresWristTemperature = summary.capabilities.supports(29),
                declaresEcg =
                    summary.capabilities.supports(106) || summary.capabilities.supports(226),
                capabilitiesSummary = summary.capabilities.supportedSummary(),
                healthSummary = summary.healthCapabilities?.supportedSummary(),
            )
    }
}
