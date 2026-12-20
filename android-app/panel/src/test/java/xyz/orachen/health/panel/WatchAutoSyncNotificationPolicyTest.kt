package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchAutoSyncNotificationPolicyTest {
    @Test
    fun keepAliveNotificationShowsDeviceNameAndLastSyncTimeOnly() {
        assertEquals("Health Panel", WatchAutoSyncNotificationPolicy.COLLAPSED_TITLE)
        assertEquals("保活服务运行中", WatchAutoSyncNotificationPolicy.COLLAPSED_TEXT)
        assertEquals(
            "HUAWEI WATCH Sample-1A2B",
            WatchAutoSyncNotificationPolicy.title("HUAWEI WATCH Sample-1A2B"),
        )
        assertEquals(
            "上次同步 12-20 19:45",
            WatchAutoSyncNotificationPolicy.content(
                "HUAWEI WATCH Sample-1A2B",
                "12-20 19:45",
            ),
        )
        assertEquals(
            "尚未绑定穿戴设备",
            WatchAutoSyncNotificationPolicy.content(null, null),
        )
    }

    @Test
    fun expandedNotificationNeverShowsBackgroundServiceStatusText() {
        val content = WatchAutoSyncNotificationPolicy.content(
            "HUAWEI WATCH Sample-1A2B",
            "12-20 20:04",
        )
        assertFalse(content.contains("运行中"))
        assertFalse(content.contains("后台服务"))
        assertFalse(content.contains("手表数据"))
        assertEquals("上次同步 尚未同步", WatchAutoSyncNotificationPolicy.content("HUAWEI WATCH Sample-1A2B", null))
    }

    @Test
    fun failedSyncChangesCollapsedTextAndShowsReasonWhenExpanded() {
        assertEquals(
            "保活服务运行中",
            WatchAutoSyncNotificationPolicy.collapsedText(syncFailed = false),
        )
        assertEquals(
            "同步失败",
            WatchAutoSyncNotificationPolicy.collapsedText(syncFailed = true),
        )
        assertEquals(
            "同步失败：设备连接等待超时。请保持手机亮屏，并确认设备靠近手机后重试。",
            WatchAutoSyncNotificationPolicy.content(
                "HUAWEI WATCH Sample-1A2B",
                "12-20 23:10",
                "  设备连接等待超时。请保持手机亮屏，并确认设备靠近手机后重试。  ",
            ),
        )
    }

    @Test
    fun legacyVerboseFailureQuoteKeepsOnlyTheActualReason() {
        val legacy = """
            本应用与手表的独立连接已建立。
            绑定：正在使用本应用保存在本机的绑定。
            手表支持的能力：实况窗、真睡眠、心电图。
            健康服务：步数、睡眠、心率与体征字典。
            基础健康同步未完成：设备连接等待超时，请保持手机亮屏，并确认设备靠近手机后重试。
            已保存到本应用：每日汇总 8 天、心率 164 条。
        """.trimIndent()

        assertEquals(
            "同步失败：基础健康同步未完成：设备连接等待超时，请保持手机亮屏，并确认设备靠近手机后重试。",
            WatchAutoSyncNotificationPolicy.content(
                "HUAWEI WATCH Sample-1A2B",
                "12-20 23:30",
                legacy,
            ),
        )
    }

    @Test
    fun expandedLayoutStaysInlineUntilMeasuredContentExceedsAvailableWidth() {
        val availableWidthPx = WatchAutoSyncNotificationPolicy.availableContentWidthPx(
            screenWidthPx = 1440,
            density = 3.5f,
        )
        assertEquals(1062f, availableWidthPx, 0.01f)
        assertTrue(
            WatchAutoSyncNotificationPolicy.fitsInline(
                deviceWidthPx = 235f,
                detailWidthPx = 375f,
                gapPx = 42f,
                availableWidthPx = availableWidthPx,
            ),
        )
        assertTrue(
            WatchAutoSyncNotificationPolicy.fitsInline(
                deviceWidthPx = 620f,
                detailWidthPx = 400f,
                gapPx = 42f,
                availableWidthPx = availableWidthPx,
            ),
        )
        assertFalse(
            WatchAutoSyncNotificationPolicy.fitsInline(
                deviceWidthPx = 621f,
                detailWidthPx = 400f,
                gapPx = 42f,
                availableWidthPx = availableWidthPx,
            ),
        )
    }
}
