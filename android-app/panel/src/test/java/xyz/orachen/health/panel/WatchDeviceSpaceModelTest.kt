package xyz.orachen.health.panel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDeviceSpaceModelTest {
    @Test
    fun derivesAStablePrivateIdAndBoundsTheDisplayName() {
        val id = WatchDeviceSpaceModel.syntheticDeviceId("02:AA:BB:CC:DD:01")
        assertEquals(id, WatchDeviceSpaceModel.syntheticDeviceId("02:aa:bb:cc:dd:01"))
        assertNotEquals(id, WatchDeviceSpaceModel.syntheticDeviceId("00:11:22:33:44:55"))
        assertTrue(id.startsWith(WatchDeviceSpaceModel.DEVICE_ID_PREFIX))
        assertEquals("HUAWEI WATCH", WatchDeviceSpaceModel.sanitizeDisplayName("\n"))
        assertEquals(36, WatchDeviceSpaceModel.sanitizeDisplayName("x".repeat(80)).length)
    }

    @Test
    fun encodesConnectionBatteryAndChargingForTheColorOsCard() {
        val snapshot = WatchDeviceSpaceModel.Snapshot(
            WatchDeviceSpaceModel.syntheticDeviceId("02:00:00:00:00:01"),
            "HUAWEI \"WATCH\"\nAir",
            true,
            58,
            true,
            1_800_000_000_000L,
        )
        assertTrue(snapshot.valid())
        val json = JSONObject(
            WatchDeviceSpaceModel.toDeviceDataJson(snapshot, "xyz.orachen.health.panel"),
        )
        assertEquals("CONNECTED", json.getString("mConnectState"))
        assertEquals("WATCH", json.getString("mDeviceType"))
        assertEquals("HUAWEI \"WATCH\" Air".length, json.getString("mDeviceName").length)
        assertEquals("", json.getString("mMacAddress"))
        assertEquals("xyz.orachen.health.panel", json.getString("associatedPackageName"))
        val battery = json.getJSONArray("mBatteryInfoList").getJSONObject(0)
        assertEquals(58, battery.getInt("value"))
        assertTrue(battery.getBoolean("charge"))
        assertEquals("CONNECTED", json.getJSONObject("connection").getString("connectState"))
    }

    @Test
    fun omitsKnownBatteryWhenTheWatchDidNotReportOne() {
        val snapshot = WatchDeviceSpaceModel.Snapshot(
            WatchDeviceSpaceModel.syntheticDeviceId("02:00:00:00:00:01"),
            "HUAWEI WATCH Air",
            false,
            -1,
            false,
            1L,
        )
        val json = JSONObject(WatchDeviceSpaceModel.toDeviceDataJson(snapshot, "owner"))
        assertEquals(0, json.getJSONArray("mBatteryInfoList").length())
        assertEquals("DISCONNECTED", json.getString("mConnectState"))
        assertFalse(
            WatchDeviceSpaceModel.Snapshot("bad", "watch", true, 1, false, 1L).valid(),
        )
    }

    @Test
    fun placesTheCachedDeviceImageInBothCardIconFields() {
        val snapshot = WatchDeviceSpaceModel.Snapshot(
            WatchDeviceSpaceModel.syntheticDeviceId("02:00:00:00:00:01"),
            "HUAWEI WATCH Air",
            true,
            75,
            false,
            2L,
        )
        val icon = "content://com.oplus.mydevices.fileprovider/deviceIcon/" +
            "healthpanel_watch_icon_example.webp"
        val json = JSONObject(
            WatchDeviceSpaceModel.toDeviceDataJson(snapshot, "owner", icon),
        )
        assertEquals(icon, json.getString("iconUrl"))
        assertEquals(icon, json.getString("mIconUrl"))

        val fallback = JSONObject(
            WatchDeviceSpaceModel.toDeviceDataJson(snapshot, "owner", "  "),
        )
        assertTrue(fallback.getString("iconUrl").endsWith("/drawable/default_watch"))
        assertEquals(fallback.getString("iconUrl"), fallback.getString("mIconUrl"))
    }
}
