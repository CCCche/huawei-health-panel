package xyz.orachen.health.panel

internal data class WatchKeepAliveStatus(
    val batteryOptimizationExempt: Boolean,
    val backgroundSyncEnabled: Boolean,
    val watchLinked: Boolean,
    val serviceRunning: Boolean,
    val lastRequest: String,
)

internal data class WatchKeepAlivePresentation(
    val phase: String,
    val message: String,
    val actionLabel: String,
    val actionable: Boolean,
)

/** Keeps the visible state tied to the actual foreground sync service and system exemption. */
internal object WatchKeepAlivePolicy {
    fun shouldRestoreAfterBoot(status: WatchKeepAliveStatus): Boolean =
        status.batteryOptimizationExempt &&
            status.backgroundSyncEnabled &&
            status.watchLinked

    fun present(status: WatchKeepAliveStatus): WatchKeepAlivePresentation {
        if (!status.batteryOptimizationExempt) {
            return when (status.lastRequest) {
                "requested" -> WatchKeepAlivePresentation(
                    phase = "requesting",
                    message = "请在系统提示中允许 Health Panel 后台运行",
                    actionLabel = "等待确认",
                    actionable = false,
                )
                "denied" -> WatchKeepAlivePresentation(
                    phase = "denied",
                    message = "系统尚未允许后台运行，请重新申请并在提示中允许 Health Panel",
                    actionLabel = "重新申请",
                    actionable = true,
                )
                else -> WatchKeepAlivePresentation(
                    phase = "ready",
                    message = "加入系统电池优化白名单，减少后台同步被系统中断",
                    actionLabel = "申请保活",
                    actionable = true,
                )
            }
        }
        if (!status.watchLinked) {
            return WatchKeepAlivePresentation(
                phase = "waiting_binding",
                message = "系统设置已完成；完成一次手表连接并同步后，后台服务会自动启动",
                actionLabel = "已生效",
                actionable = false,
            )
        }
        if (!status.backgroundSyncEnabled) {
            return WatchKeepAlivePresentation(
                phase = "background_off",
                message = "后台自动同步已关闭，点击「重新启用」恢复",
                actionLabel = "重新启用",
                actionable = true,
            )
        }
        if (!status.serviceRunning) {
            return WatchKeepAlivePresentation(
                phase = "starting",
                message = "后台同步服务尚未运行，点击「重新启动」",
                actionLabel = "重新启动",
                actionable = true,
            )
        }
        return WatchKeepAlivePresentation(
            phase = "active",
            message = "后台同步保活运行中",
            actionLabel = "已生效",
            actionable = false,
        )
    }
}
