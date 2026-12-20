package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchFields

class WatchNotificationBridgeTest {
    @Test
    fun selectedNotificationSourcesUseAnExplicitAllowlist() {
        val all = WatchNotificationAppSelection()
        assertTrue(all.allows("com.example.chat"))
        val selected = WatchNotificationAppSelection(
            mode = WatchNotificationAppMode.SELECTED,
            packages = setOf("com.example.chat"),
        )
        assertTrue(selected.allows("com.example.chat"))
        assertFalse(selected.allows("com.example.news"))
    }

    @Test
    fun mirrorsLowImportanceAmbientAndSoundlessNoVibrateChannelsAsSilent() {
        assertTrue(
            WatchNotificationSilence.phoneNotificationSilent(
                rankingImportance = 2,
                ambient = false,
                hasChannel = true,
                channelImportance = 3,
                channelHasSound = true,
                channelShouldVibrate = true,
            ),
        )
        assertTrue(
            WatchNotificationSilence.phoneNotificationSilent(
                rankingImportance = 3,
                ambient = true,
                hasChannel = true,
                channelImportance = 3,
                channelHasSound = true,
                channelShouldVibrate = true,
            ),
        )
        assertTrue(
            WatchNotificationSilence.phoneNotificationSilent(
                rankingImportance = 3,
                ambient = false,
                hasChannel = true,
                channelImportance = 3,
                channelHasSound = false,
                channelShouldVibrate = false,
            ),
        )
        assertFalse(
            WatchNotificationSilence.phoneNotificationSilent(
                rankingImportance = 3,
                ambient = false,
                hasChannel = true,
                channelImportance = 3,
                channelHasSound = false,
                channelShouldVibrate = true,
            ),
        )
    }

    @Test
    fun encodesTitleBodyIdentityAndQuietFlag() {
        val fields = WatchNotificationEncoding.encodePost(
            wireKey = "hp-ABC",
            serial = 9,
            packageName = "com.example.chat",
            channel = "messages",
            category = "msg",
            id = 42,
            postedMs = 1_800_000_000_000L,
            title = "标题",
            body = "消息正文",
            quiet = true,
        )
        assertEquals(9, fields.bytesOrEmpty(1)[1].toInt() and 0xff)
        assertEquals(0, fields.unsigned(3, -1))
        assertEquals("com.example.chat", fields.requireBytes(17).toString(Charsets.UTF_8))
        assertEquals("msg", fields.requireBytes(18).toString(Charsets.UTF_8))
        assertEquals("hp-ABC", fields.requireBytes(25).toString(Charsets.UTF_8))
        assertEquals(42, fields.intValue(26, -1))
        assertEquals("messages", fields.requireBytes(27).toString(Charsets.UTF_8))
        val deletion = WatchNotificationEncoding.encodeDeletion(
            "hp-ABC",
            "com.example.chat",
            "messages",
            "msg",
            42,
        )
        assertEquals(127, deletion.unsigned(1, -1))
        assertEquals("hp-ABC", deletion.requireBytes(3).toString(Charsets.UTF_8))
    }

    @Test
    fun wechatUsesTheGenericNotificationTypeWithAnIndependentQuietFlag() {
        for (quiet in listOf(false, true)) {
            val fields = WatchNotificationEncoding.encodePost(
                wireKey = "hp-wechat",
                serial = 17,
                packageName = "com.tencent.mm",
                channel = "messages",
                category = "msg",
                id = 88,
                postedMs = 1_800_000_000_000L,
                title = "微信",
                body = "消息正文",
                quiet = quiet,
            )
            assertEquals(127, fields.unsigned(2, -1))
            assertEquals(if (quiet) 0 else 1, fields.unsigned(3, -1))
            assertEquals(if (quiet) 0 else 15, fields.bytesOrEmpty(19)[1].toInt() and 0xff)
            assertEquals("com.tencent.mm", fields.requireBytes(17).toString(Charsets.UTF_8))

            val deletion = WatchNotificationEncoding.encodeDeletion(
                wireKey = "hp-wechat",
                packageName = "com.tencent.mm",
                channel = "messages",
                category = "msg",
                id = 88,
            )
            assertEquals(127, deletion.unsigned(1, -1))
            assertEquals("com.tencent.mm", deletion.requireBytes(2).toString(Charsets.UTF_8))
        }
    }

    @Test
    fun updatesAndRemovalsUseTheSameWireIdentityAndDropUnsentItems() {
        val posted = ArrayList<WatchFields>()
        val removed = ArrayList<WatchFields>()
        val sink = object : WatchNoticeSink {
            override fun post(fields: WatchFields) {
                posted += fields
            }

            override fun remove(fields: WatchFields) {
                removed += fields
            }
        }
        var next = 1
        val bridge = WatchNotificationBridge { size ->
            ByteArray(size) { (next++ and 0xff).toByte() }
        }
        assertTrue(bridge.enqueue(item("k1", postedMs = 100, title = "first")))
        assertFalse(bridge.enqueue(item("k1", postedMs = 90, title = "older")))
        assertTrue(bridge.enqueue(
            WatchNoticeItem(
                key = "unsent",
                packageName = "com.example",
                channel = "",
                category = "",
                id = 2,
                postedMs = 100,
                title = "temporary",
                body = "body",
                quiet = false,
            ),
        ))
        assertFalse(bridge.removed("unsent", 100))
        assertEquals(1, bridge.deliver(sink))
        assertEquals(1, posted.size)
        assertTrue(bridge.removed("k1", 101))
        assertEquals(1, bridge.deliver(sink))
        assertEquals(1, removed.size)
        val deleteKey = removed.single().requireBytes(3)
        assertEquals(
            posted.single().requireBytes(25).toString(Charsets.UTF_8),
            deleteKey.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun devicesWithoutSilentPushCapabilitySkipQuietItemsButStillReceiveNormalItems() {
        val posted = ArrayList<WatchFields>()
        val sink = object : WatchNoticeSink {
            override fun post(fields: WatchFields) {
                posted += fields
            }

            override fun remove(fields: WatchFields) = Unit
        }
        val bridge = WatchNotificationBridge { size -> ByteArray(size) { 3 } }
        bridge.enqueue(item("quiet", 100, "quiet").copy(quiet = true))
        bridge.enqueue(item("normal", 101, "normal"))

        assertEquals(1, bridge.deliver(sink, allowQuiet = false))
        assertEquals(1, posted.size)
        assertEquals(1, posted.single().unsigned(3, -1))
        assertFalse(bridge.hasWork())
    }

    @Test
    fun changingTheAllowlistDropsPendingPostsAndRemovesAlreadySentSources() {
        val posted = ArrayList<WatchFields>()
        val removed = ArrayList<WatchFields>()
        val sink = object : WatchNoticeSink {
            override fun post(fields: WatchFields) {
                posted += fields
            }

            override fun remove(fields: WatchFields) {
                removed += fields
            }
        }
        val bridge = WatchNotificationBridge { size -> ByteArray(size) { 7 } }
        assertTrue(bridge.enqueue(item("sent", 100, "sent")))
        assertEquals(1, bridge.deliver(sink))
        assertTrue(
            bridge.enqueue(
                WatchNoticeItem(
                    key = "pending",
                    packageName = "com.example.news",
                    channel = "news",
                    category = "",
                    id = 2,
                    postedMs = 200,
                    title = "pending",
                    body = "body",
                    quiet = false,
                ),
            ),
        )
        assertTrue(bridge.retainPackages { it == "com.example.chat" })
        assertTrue(bridge.retainPackages { it == "com.example.chat" }.not())
        assertEquals(1, bridge.deliver(sink))
        assertEquals(1, posted.size)
        assertEquals(1, removed.size)
        assertEquals("com.example", removed.single().requireBytes(2).toString(Charsets.UTF_8))
    }

    @Test
    fun shortDisconnectStagingKeepsFiveNewestAndReplaysOnlyNewestLoudNotification() {
        var now = 100_000L
        val posted = ArrayList<WatchFields>()
        val sink = object : WatchNoticeSink {
            override fun post(fields: WatchFields) {
                posted += fields
            }

            override fun remove(fields: WatchFields) {
                Unit
            }
        }
        val bridge = WatchNotificationBridge({ now }) { size -> ByteArray(size) { 5 } }
        for (index in 1..6) {
            now = 100_000L + index
            assertTrue(
                bridge.enqueue(
                    item(
                        key = "k$index",
                        postedMs = index.toLong(),
                        title = "message $index",
                        stagedAtElapsedMs = now,
                        originallyQuiet = false,
                        stagingEligible = true,
                    ),
                ),
            )
        }
        assertEquals(5, bridge.deliver(sink))
        assertEquals(5, posted.size)
        assertEquals(0, posted[0].unsigned(3, -1))
        assertEquals(0, posted[3].unsigned(3, -1))
        assertEquals(1, posted[4].unsigned(3, -1))
    }

    @Test
    fun stagedNotificationsExpireAfterOneMinute() {
        var now = 100_000L
        val bridge = WatchNotificationBridge({ now }) { size -> ByteArray(size) { 6 } }
        assertTrue(
            bridge.enqueue(
                item(
                    key = "expired",
                    postedMs = 1,
                    title = "old",
                    stagedAtElapsedMs = now,
                    stagingEligible = true,
                ),
            ),
        )
        now += 60_001L
        assertFalse(bridge.hasWork())
        assertEquals(
            0,
            bridge.deliver(
                object : WatchNoticeSink {
                    override fun post(fields: WatchFields) = Unit
                    override fun remove(fields: WatchFields) = Unit
                },
            ),
        )
    }

    private fun item(
        key: String,
        postedMs: Long,
        title: String,
        stagedAtElapsedMs: Long = 0L,
        originallyQuiet: Boolean = false,
        stagingEligible: Boolean = false,
    ) = WatchNoticeItem(
        key = key,
        packageName = "com.example",
        channel = "chat",
        category = "msg",
        id = 1,
        postedMs = postedMs,
        title = title,
        body = "body",
        quiet = false,
        stagedAtElapsedMs = stagedAtElapsedMs,
        originallyQuiet = originallyQuiet,
        stagingEligible = stagingEligible,
    )
}
