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
