package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchLiveCard

class WatchGameFlashbackCoordinatorTest {
    @Test
    fun parsesOnlySupportedCountdownShapesAndBounds() {
        assertEquals(65, WatchGameFlashbackCoordinator.parseRemainingSeconds("还有1分05秒复活"))
        assertEquals(65, WatchGameFlashbackCoordinator.parseRemainingSeconds("01:05"))
        assertEquals(5, WatchGameFlashbackCoordinator.parseRemainingSeconds("5秒"))
        assertEquals(120, WatchGameFlashbackCoordinator.parseRemainingSeconds("120sec"))
        assertEquals(600, WatchGameFlashbackCoordinator.parseRemainingSeconds("10:00"))
        assertEquals(-1, WatchGameFlashbackCoordinator.parseRemainingSeconds("11:00"))
        assertEquals(-1, WatchGameFlashbackCoordinator.parseRemainingSeconds("601秒"))
        assertEquals(-1, WatchGameFlashbackCoordinator.parseRemainingSeconds("1分70秒"))
        assertEquals(-1, WatchGameFlashbackCoordinator.parseRemainingSeconds("普通卡片"))
    }

    @Test
    fun shortCountdownVibratesImmediatelyOnlyOnce() {
        val coordinator = WatchGameFlashbackCoordinator()
        val card = gameCard("还有3秒复活")

        val plan = coordinator.onSnapshot(listOf(card), 1_000L, 5)

        assertEquals(1, plan.reminders.size)
        val reminder = plan.reminders.single()
        assertFalse(reminder.standalone)
        assertEquals(3, reminder.remainingSeconds)
        assertTrue(reminder.card.capsuleRemind)
        assertEquals("即将复活 3秒", reminder.card.title)
        assertEquals(card.key, reminder.card.key)
        assertTrue(plan.timers.isEmpty())

        val repeated = coordinator.onSnapshot(listOf(card), 2_000L, 5)
        assertTrue(repeated.reminders.isEmpty())
        assertTrue(repeated.timers.isEmpty())
    }

    @Test
    fun schedulesBeforeTheCountdownEndAndFiresOneInPlaceReminder() {
        val coordinator = WatchGameFlashbackCoordinator()
        val card = gameCard("还有12秒复活")
        val first = coordinator.onSnapshot(listOf(card), 1_000L, 5)

        val timer = first.timers.single()
        assertEquals(8_000L, timer.fireAtElapsedMs)
        val reminder = coordinator.onTimer(card.key, timer.generation, 8_000L, 5)

        assertNotNull(reminder)
        assertFalse(reminder!!.standalone)
        assertEquals(5, reminder.remainingSeconds)
        assertTrue(reminder.card.capsuleRemind)
        assertEquals(card.key, reminder.card.key)
        assertNull(coordinator.onTimer(card.key, timer.generation, 8_001L, 5))
    }

    @Test
    fun zeroLeadFiresAtCompletionUsingASeparateDoneCard() {
        val coordinator = WatchGameFlashbackCoordinator()
        val card = gameCard("还有4秒复活")
        val plan = coordinator.onSnapshot(listOf(card), 1_000L, 0)

        assertEquals(5_000L, plan.timers.single().fireAtElapsedMs)
        val reminder = coordinator.onTimer(
            card.key,
            plan.timers.single().generation,
            5_000L,
            0,
        )

        assertNotNull(reminder)
        assertTrue(reminder!!.standalone)
        assertTrue(reminder.completion)
        assertEquals("${card.key}:done", reminder.card.key)
        assertEquals("已复活", reminder.card.title)
        assertTrue(reminder.card.capsuleRemind)
    }

    @Test
    fun explicitCompletionTextUsesDoneCardAndCancelsThePendingTimer() {
        val coordinator = WatchGameFlashbackCoordinator()
        val card = gameCard("还有12秒复活")
        val first = coordinator.onSnapshot(listOf(card), 1_000L, 5)

        val completed = coordinator.onSnapshot(
            listOf(card.copy(text = "复活完成", capsuleContent = "准备进场")),
            3_000L,
            5,
        )

        val reminder = completed.reminders.single()
        assertTrue(reminder.standalone)
        assertTrue(reminder.completion)
        assertEquals("${card.key}:done", reminder.card.key)
        assertTrue(card.key in completed.cancelKeys)
        assertNull(
            coordinator.onTimer(card.key, first.timers.single().generation, 8_000L, 5),
        )
    }

    @Test
    fun returningBeforeTheScheduledReminderCancelsWithoutAlerting() {
        val coordinator = WatchGameFlashbackCoordinator()
        val card = gameCard("还有15秒复活")
        val armed = coordinator.onSnapshot(listOf(card), 1_000L, 5)

        val removed = coordinator.onSnapshot(emptyList(), 4_000L, 5)

        assertTrue(removed.reminders.isEmpty())
        assertTrue(removed.timers.isEmpty())
        assertTrue(card.key in removed.cancelKeys)
        assertNull(
            coordinator.onTimer(card.key, armed.timers.single().generation, 11_000L, 5),
        )
        assertEquals(0, coordinator.trackedCount())
    }

    @Test
    fun zeroLeadRemovalOnlyAlertsAtTheCountdownEdge() {
        val early = WatchGameFlashbackCoordinator()
        val card = gameCard("还有3秒复活")
        early.onSnapshot(listOf(card), 1_000L, 0)
        assertTrue(early.onSnapshot(emptyList(), 1_000L, 0).reminders.isEmpty())

        val edge = WatchGameFlashbackCoordinator()
        edge.onSnapshot(listOf(card), 1_000L, 0)
        val reminder = edge.onSnapshot(emptyList(), 2_000L, 0).reminders.single()
        assertTrue(reminder.standalone)
        assertEquals("${card.key}:done", reminder.card.key)
    }

    @Test
    fun aReusedKeyCanArmTheNextRoundWithoutACloseEvent() {
        val coordinator = WatchGameFlashbackCoordinator()
        val firstCard = gameCard("还有3秒复活")
        coordinator.onSnapshot(listOf(firstCard), 1_000L, 5)

        val second = coordinator.onSnapshot(
            listOf(firstCard.copy(text = "还有5秒复活", capsuleContent = "5秒")),
            5_000L,
            5,
        )

        assertEquals(1, second.reminders.size)
        assertFalse(second.reminders.single().standalone)
        assertEquals(5, second.reminders.single().remainingSeconds)
    }

    @Test
    fun changingLeadTimeReschedulesOrFiresAnImmediateAlert() {
        val coordinator = WatchGameFlashbackCoordinator()
        val card = gameCard("还有20秒复活")
        coordinator.onSnapshot(listOf(card), 1_000L, 5)

        val rescheduled = coordinator.onLeadSecondsChanged(5_000L, 10)
        assertEquals(11_000L, rescheduled.timers.single().fireAtElapsedMs)

        val immediate = coordinator.onLeadSecondsChanged(12_000L, 15)
        assertTrue(immediate.timers.isEmpty())
        assertEquals(9, immediate.reminders.single().remainingSeconds)
    }

    @Test
    fun staticCardsAndNonGameKeysNeverArmATimer() {
        val coordinator = WatchGameFlashbackCoordinator()
        val staticGame = gameCard("复活").copy(capsuleContent = "复活")
        val ordinaryQueue = gameCard("排队还有3秒").copy(key = "hp-ums:42:queue")

        val plan = coordinator.onSnapshot(
            listOf(staticGame, ordinaryQueue),
            1_000L,
            5,
        )

        assertTrue(plan.reminders.isEmpty())
        assertTrue(plan.timers.isEmpty())
        assertEquals(0, coordinator.trackedCount())
    }

    @Test
    fun infersTheActionAndRecognizesCompletionAliases() {
        assertEquals("起飞", WatchGameFlashbackCoordinator.inferAction("准备起飞", "航线"))
        assertEquals("复活", WatchGameFlashbackCoordinator.inferAction("英雄复活"))
        assertTrue(WatchGameFlashbackCoordinator.isCompletionText("revived"))
        assertTrue(WatchGameFlashbackCoordinator.isCompletionText("准备起飞"))
        assertFalse(WatchGameFlashbackCoordinator.isCompletionText("即将复活"))
    }

    private fun gameCard(text: String) = WatchLiveCard(
        key = "game-fb:hp-ums:91:round-1",
        packageName = "com.tencent.tmgp.sgame",
        title = "英雄复活",
        text = text,
        capsuleTitle = "复活倒计时",
        capsuleContent = "12秒",
        eventType = WatchLiveCard.EVENT_QUEUE,
    )
}
