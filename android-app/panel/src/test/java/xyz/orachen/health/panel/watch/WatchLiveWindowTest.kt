package xyz.orachen.health.panel.watch

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchLiveWindowTest {
    @Test
    fun encodesTheVerifiedSmartEdgeEnvelope() {
        val card = WatchLiveCard(
            key = "hp-ums:42:order-7",
            packageName = "com.example.shop",
            title = "配送中",
            text = "骑手距你 1.2 公里",
            capsuleTitle = "预计送达",
            capsuleContent = "12 分钟",
            eventType = WatchLiveCard.EVENT_DELIVERY,
        )

        val json = JSONObject(card.toSmartEdgeJson())

        assertEquals("com.example.shop", json.getString("packageName"))
        assertEquals(card.notificationId, json.getInt("notificationId"))
        assertEquals(
            "0|com.example.shop|${card.notificationId}|watchlink-live|0",
            json.getString("notificationKey"),
        )
        assertEquals("配送中", json.getString("title"))
        assertEquals("骑手距你 1.2 公里", json.getString("text"))
        assertEquals(0, json.getInt("notification.live.operation"))
        assertEquals(1, json.getInt("notification.live.type"))
        assertEquals("DELIVERY", json.getString("notification.live.event"))
        val feature = json.getJSONObject("notification.live.feature")
        assertEquals("预计送达", feature.getString("notification.live.feature.titleText"))
        assertEquals("12 分钟", feature.getString("notification.live.feature.contentText"))
        val capsule = json.getJSONObject("notification.live.capsule")
        assertEquals(1, capsule.getInt("notification.live.capsuleStatus"))
        assertFalse(capsule.getBoolean("notification.live.capsuleRemind"))
    }

    @Test
    fun encodesProgressAndCloseAsTheWatchExpects() {
        val card = WatchLiveCard(
            key = "hp-ums:42:order-8",
            packageName = "com.example.shop",
            title = "配送中",
            text = "",
            capsuleTitle = "配送中",
            capsuleContent = "配送中",
            eventType = WatchLiveCard.EVENT_DELIVERY,
            progress = 50,
            operation = WatchLiveOperation.CLOSE,
        )

        val json = JSONObject(card.toSmartEdgeJson())
        val feature = json.getJSONObject("notification.live.feature")
        val capsule = json.getJSONObject("notification.live.capsule")

        assertEquals(2, json.getInt("notification.live.operation"))
        assertEquals(3, json.getInt("notification.live.type"))
        assertEquals(50, feature.getInt("notification.live.feature.progress"))
        assertEquals(0, capsule.getInt("notification.live.capsuleStatus"))
        assertTrue(json.getString("text").isEmpty())
    }

    @Test
    fun encodesTheGameFlashbackVibrationFlagOnlyWhenRequested() {
        val card = WatchLiveCard(
            key = "game-fb:hp-ums:42:round-1",
            packageName = "com.tencent.tmgp.sgame",
            title = "即将复活 5秒",
            text = "还有5秒复活",
            capsuleTitle = "即将复活",
            capsuleContent = "5秒",
            eventType = WatchLiveCard.EVENT_QUEUE,
            operation = WatchLiveOperation.UPDATE,
            capsuleRemind = true,
        )

        val json = JSONObject(card.toSmartEdgeJson())
        val capsule = json.getJSONObject("notification.live.capsule")

        assertTrue(capsule.getBoolean("notification.live.capsuleRemind"))
        assertEquals(1, json.getInt("notification.live.operation"))
        assertFalse(
            JSONObject(card.copy(capsuleRemind = false).toSmartEdgeJson())
                .getJSONObject("notification.live.capsule")
                .getBoolean("notification.live.capsuleRemind"),
        )
    }
}
