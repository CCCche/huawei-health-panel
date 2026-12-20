package xyz.orachen.health.panel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchLiveCard
import xyz.orachen.health.panel.watch.WatchLiveOperation

class WatchLiveWindowQueueTest {
    @After
    fun cleanQueue() {
        WatchLiveWindowQueue.clear()
    }

    @Test
    fun reconcilesCreateUpdateAndCloseWithoutRepeatingUnchangedCards() {
        val first = card(text = "骑手距你 1.2 公里", progress = 50)
        assertTrue(WatchLiveWindowQueue.sync(listOf(first)))
        assertTrue(WatchLiveWindowQueue.hasWork())
        assertEquals(1, WatchLiveWindowQueue.activeCount())

        assertFalse(WatchLiveWindowQueue.sync(listOf(first.copy())))
        assertTrue(
            WatchLiveWindowQueue.sync(
                listOf(card(text = "正在上楼", progress = 80)),
            ),
        )
        assertTrue(WatchLiveWindowQueue.sync(emptyList()))
        assertEquals(0, WatchLiveWindowQueue.activeCount())
        assertTrue(WatchLiveWindowQueue.hasWork())
        assertFalse(WatchLiveWindowQueue.sync(emptyList()))
    }

    @Test
    fun gameReminderKeepsTheNewBaseCreateAndTurnsOnWatchVibration() {
        val base = gameCard()
        WatchLiveWindowQueue.sync(listOf(base))
        val reminder = base.copy(
            title = "即将复活 5秒",
            text = "还有5秒复活",
            capsuleTitle = "即将复活",
            capsuleContent = "5秒",
            capsuleRemind = true,
        )

        assertTrue(WatchLiveWindowQueue.alert(reminder, standalone = false))

        val queued = WatchLiveWindowQueue.pendingSnapshot().single()
        assertEquals(base.key, queued.key)
        assertEquals(WatchLiveOperation.CREATE, queued.operation)
        assertTrue(queued.capsuleRemind)
        assertEquals("5秒", queued.capsuleContent)
    }

    @Test
    fun standaloneCompletionUsesDoneKeyAndClosesSeparately() {
        val done = gameCard().copy(
            key = "game-fb:hp-ums:91:round-1:done",
            title = "已复活",
            text = "准备进场",
            capsuleRemind = true,
        )

        assertTrue(WatchLiveWindowQueue.alert(done, standalone = true))
        assertEquals(
            WatchLiveOperation.CREATE,
            WatchLiveWindowQueue.pendingSnapshot().single().operation,
        )

        assertTrue(WatchLiveWindowQueue.closeAlert(done.key))
        val closed = WatchLiveWindowQueue.pendingSnapshot().single()
        assertEquals(done.key, closed.key)
        assertEquals(WatchLiveOperation.CLOSE, closed.operation)
        assertFalse(WatchLiveWindowQueue.closeAlert(done.key))
    }

    @Test
    fun clearingGameFlashbackLeavesUnrelatedLiveCardsAlone() {
        val regular = card(text = "骑手正在送货", progress = 60)
        val game = gameCard()
        WatchLiveWindowQueue.sync(listOf(regular, game))
        val done = game.copy(
            key = "${game.key}:done",
            title = "已复活",
            capsuleRemind = true,
        )
        WatchLiveWindowQueue.alert(done, standalone = true)

        assertTrue(WatchLiveWindowQueue.clearGameFlashback())

        val pending = WatchLiveWindowQueue.pendingSnapshot()
        assertTrue(pending.any { it.key == regular.key && it.operation == WatchLiveOperation.CREATE })
        assertTrue(pending.any { it.key == game.key && it.operation == WatchLiveOperation.CLOSE })
        assertTrue(pending.any { it.key == done.key && it.operation == WatchLiveOperation.CLOSE })
        assertEquals(1, WatchLiveWindowQueue.activeCount())
    }

    @Test
    fun staleReminderIsSkippedButItsCloseIsStillDelivered() {
        val reminder = gameCard().copy(
            capsuleRemind = true,
            operation = WatchLiveOperation.UPDATE,
            expiresAtElapsedMs = 5_000L,
        )

        assertFalse(WatchLiveWindowQueue.shouldSkipPending(reminder, 4_999L))
        assertTrue(WatchLiveWindowQueue.shouldSkipPending(reminder, 5_001L))
        assertFalse(
            WatchLiveWindowQueue.shouldSkipPending(
                reminder.copy(operation = WatchLiveOperation.CLOSE),
                50_000L,
            ),
        )
    }

    @Test
    fun navigationPushSurvivesStaleDecisionSnapshotAndClosesWithTheService() {
        val initial = WatchLiveCard(
            key = "hp-ums:536879184:0",
            packageName = "com.autonavi.minimap",
            title = "步行导航开始",
            text = "从当前位置出发",
            capsuleTitle = "步行导航开始",
            capsuleContent = "从当前位置出发",
            eventType = WatchLiveCard.EVENT_QUEUE,
            progress = 0,
        )
        val dynamic = initial.copy(
            title = "沿示例路",
            text = "直行488米",
            capsuleTitle = "沿示例路",
            capsuleContent = "剩余12km，2小时58分钟",
        )
        WatchLiveWindowQueue.sync(listOf(initial))
        assertTrue(WatchLiveWindowQueue.upsertFromPush(dynamic))

        assertFalse(WatchLiveWindowQueue.sync(listOf(initial)))
        val pending = WatchLiveWindowQueue.pendingSnapshot().single()
        assertEquals("沿示例路", pending.title)
        assertEquals("直行488米", pending.text)
        assertEquals("剩余12km，2小时58分钟", pending.capsuleContent)
        assertEquals(WatchLiveOperation.UPDATE, pending.operation)

        assertTrue(WatchLiveWindowQueue.sync(emptyList()))
        assertEquals(WatchLiveOperation.CLOSE, WatchLiveWindowQueue.pendingSnapshot().single().operation)
        assertEquals(0, WatchLiveWindowQueue.activeCount())
    }

    @Test
    fun externalMediaCardSurvivesUmsSnapshotsAndClosesWithItsSession() {
        val media = WatchLiveCard(
            key = "hp-media:com.netease.cloudmusic:session-1",
            packageName = "com.netease.cloudmusic",
            title = "正在播放的歌曲",
            text = "歌手",
            capsuleTitle = "网易云音乐",
            capsuleContent = "正在播放",
            eventType = WatchLiveCard.EVENT_QUEUE,
        )

        assertTrue(WatchLiveWindowQueue.upsertExternal(media))
        assertFalse(WatchLiveWindowQueue.upsertExternal(media.copy()))
        assertFalse(WatchLiveWindowQueue.sync(emptyList()))
        assertEquals(WatchLiveOperation.CREATE, WatchLiveWindowQueue.pendingSnapshot().single().operation)

        assertTrue(WatchLiveWindowQueue.closeExternal(media.key))
        assertEquals(WatchLiveOperation.CLOSE, WatchLiveWindowQueue.pendingSnapshot().single().operation)
        assertEquals(0, WatchLiveWindowQueue.activeCount())
        assertFalse(WatchLiveWindowQueue.closeExternal(media.key))
    }

    @Test
    fun mediaPolicyBuildsPlayingCardAndRejectsPausedOrEmptySessions() {
        val playing = WatchMediaSnapshot(
            packageName = "com.netease.cloudmusic",
            sessionId = "ABC-123",
            appLabel = "网易云音乐",
            title = " 播客标题 ",
            subtitle = "主播名称",
            playing = true,
            buffering = false,
        )
        val card = WatchMediaCardPolicy.card(playing)!!

        assertEquals("hp-media:com.netease.cloudmusic:abc123", card.key)
        assertEquals("播客标题", card.title)
        assertEquals("主播名称", card.text)
        assertEquals("网易云音乐", card.capsuleTitle)
        assertEquals("正在播放", card.capsuleContent)
        assertEquals(WatchLiveCard.EVENT_QUEUE, card.eventType)
        assertNull(WatchMediaCardPolicy.card(playing.copy(playing = false)))
        assertNull(WatchMediaCardPolicy.card(playing.copy(title = " ")))
    }

    private fun card(text: String, progress: Int) = WatchLiveCard(
        key = "hp-ums:42:order-7",
        packageName = "com.example.shop",
        title = "配送中",
        text = text,
        capsuleTitle = "预计送达",
        capsuleContent = "12 分钟",
        eventType = WatchLiveCard.EVENT_DELIVERY,
        progress = progress,
    )

    private fun gameCard() = WatchLiveCard(
        key = "game-fb:hp-ums:91:round-1",
        packageName = "com.tencent.tmgp.sgame",
        title = "英雄复活",
        text = "还有12秒复活",
        capsuleTitle = "复活倒计时",
        capsuleContent = "12秒",
        eventType = WatchLiveCard.EVENT_QUEUE,
    )
}
