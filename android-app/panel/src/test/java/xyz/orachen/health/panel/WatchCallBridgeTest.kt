package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchCallAction
import xyz.orachen.health.panel.watch.WatchCallProtocol
import xyz.orachen.health.panel.watch.WatchCallTransport
import xyz.orachen.health.panel.watch.WatchFields
import xyz.orachen.health.panel.watch.WatchWire

class WatchCallBridgeTest {
    private class FakeCallTransport(
        private val enabled: Boolean = true,
        private val splitAnswer: Boolean = true,
        private val hfpCount: Boolean = true,
        private val wechatNative: Boolean = true,
        private val incomingNumber: Boolean = true,
        private val incomingActions: ArrayDeque<WatchCallAction> = ArrayDeque(),
    ) : WatchCallTransport {
        val packets = ArrayList<Triple<Int, Int, WatchFields>>()

        override fun enableCallChannel(): Boolean = enabled
        override fun supportsSplitCallAnswer(): Boolean = splitAnswer
        override fun supportsHfpConnectCount(): Boolean = hfpCount
        override fun supportsWechatCallPush(): Boolean = wechatNative
        override fun supportsIncomingNumber(): Boolean = incomingNumber
        override fun incomingNumberMaxBytes(): Int = 30

        override fun writeCallPacket(service: Int, command: Int, fields: WatchFields) {
            packets += Triple(service, command, fields)
        }

        override fun receiveCallAction(firstByteTimeoutMs: Int): WatchCallAction? =
            incomingActions.removeFirstOrNull()
    }

    @Test
    fun recognizesDialerAndInCallPackagesAcrossAndroidRoms() {
        for (pkg in listOf(
            "com.android.incallui",
            "com.samsung.android.incallui",
            "com.google.android.dialer",
            "com.miui.incallui",
            "com.vivo.dialer",
            "com.oplus.dialer",
            "com.huawei.contacts",
            "com.hihonor.contacts",
            "com.asus.asusincallui",
            "com.custom.vendor.incallui",
        )) {
            assertTrue("Expected $pkg to be recognized", WatchCallPackages.isSystemCallPackage(pkg))
        }
        assertTrue(
            WatchCallPackages.isSystemCallPackage(
                "com.truecaller",
                defaultDialerPackage = "com.truecaller",
            ),
        )
        assertFalse(WatchCallPackages.isSystemCallPackage("com.tencent.mm"))
        assertTrue(
            WatchCallPackages.isMissedCallNotification(
                "com.android.server.telecom",
                tag = "MissedCall_1",
                channelId = "missed_call",
            ),
        )
        assertFalse(
            WatchCallPackages.isMissedCallNotification(
                "com.android.incallui",
                tag = null,
                channelId = "incallui_lite_callstyle",
            ),
        )
    }

    @Test
    fun classifiesWechatIncomingVsOngoingAndNormalMessages() {
        assertEquals(
            WatchCallNoticeKind.INCOMING,
            WatchCallPackages.classifyWechatNotification(
                category = "call",
                channelId = "voip_norify_channel_silent1793188103145",
                ongoing = true,
                flags = 0x02,
                callStyleType = null,
                actionLabels = listOf("拒绝", "接听"),
                title = "王五",
                body = "邀请你语音通话",
            ),
        )
        assertEquals(
            WatchCallNoticeKind.ONGOING,
            WatchCallPackages.classifyWechatNotification(
                category = "call",
                channelId = "voip_norify_channel_silent1793188103145",
                ongoing = true,
                flags = 0x02,
                callStyleType = null,
                actionLabels = listOf("挂断"),
                title = "王五",
                body = "正在语音通话中，轻触以返回",
            ),
        )
        assertEquals(
            WatchCallNoticeKind.IGNORE,
            WatchCallPackages.classifyWechatNotification(
                category = "msg",
                channelId = "message_channel_new_id",
                ongoing = false,
                flags = 0,
                callStyleType = null,
                actionLabels = listOf("回复"),
                title = "王五",
                body = "今晚一起吃饭吗",
            ),
        )
    }

    @Test
    fun deliversSystemCallUpgradesGenericCallerAndStopsOnAnswer() {
        val bridge = WatchCallBridge({ 1_000L }) { size -> ByteArray(size) { 2 } }
        val transport = FakeCallTransport(splitAnswer = true, hfpCount = true, incomingNumber = true)

        assertTrue(bridge.onSystemIncoming(displayName = "来电", phoneNumber = "", hfpCount = 1))
        val firstDispatch = bridge.deliver(transport)
        assertEquals(WatchCallDispatchStatus.RINGING_SENT, firstDispatch.status)
        assertEquals(1, transport.packets.size)
        assertEquals(WatchCallProtocol.TYPE_INCOMING_CALL, transport.packets[0].third.unsigned(2, -1))
        assertEquals(1, transport.packets[0].third.unsigned(28, -1))

        // Caller info arriving from notification/numbered broadcast upgrades the generic alert.
        assertTrue(bridge.onSystemIncoming(displayName = "张三", phoneNumber = "13800138000", hfpCount = 1))
        bridge.deliver(transport)
        assertEquals(2, transport.packets.size)
        val upgradedItems = WatchWire.records(
            WatchFields.parse(transport.packets[1].third.requireBytes(0x84)).requireBytes(0x8c),
        ).map { WatchFields.parse(it.value) }
        assertEquals("张三", upgradedItems[0].requireBytes(16).toString(Charsets.UTF_8))
        assertEquals("13800138000", upgradedItems[1].requireBytes(16).toString(Charsets.UTF_8))

        // Answering sends msgType 13 when split-call capability is supported.
        assertTrue(bridge.onSystemEnded(answered = true))
        val stopDispatch = bridge.deliver(transport)
        assertEquals(WatchCallDispatchStatus.STOPPED, stopDispatch.status)
        assertEquals(3, transport.packets.size)
        assertEquals(WatchCallProtocol.TYPE_ANSWER_CALL, transport.packets[2].third.unsigned(2, -1))
        assertFalse(bridge.hasWork())
    }

    @Test
    fun dropsPendingCallThatEndedBeforeConnectWithoutVibratingWatch() {
        val bridge = WatchCallBridge({ 1_000L }) { size -> ByteArray(size) { 4 } }
        val transport = FakeCallTransport()

        assertTrue(bridge.onSystemIncoming("张三", "13800138000", 1))
        assertTrue(bridge.onSystemEnded(answered = false))
        assertFalse(bridge.hasWork())
        assertEquals(WatchCallDispatchStatus.NO_WORK, bridge.deliver(transport).status)
        assertTrue(transport.packets.isEmpty())
    }

    @Test
    fun deliversWechatNativeAndLegacyFallbackAndCancelsProperly() {
        val nativeBridge = WatchCallBridge({ 1_000L }) { size -> ByteArray(size) { 5 } }
        val nativeTransport = FakeCallTransport(wechatNative = true)

        assertTrue(
            nativeBridge.onWechatIncoming(
                key = "0|com.tencent.mm|101|null|0",
                packageName = "com.tencent.mm",
                channel = "voip_norify_channel_silent1",
                id = 101,
                postedMs = 1_800_000_000_000L,
                whenMs = 1_800_000_000_000L,
                title = "赵六",
                body = "邀请你视频通话",
            ),
        )
        assertEquals(WatchCallDispatchStatus.RINGING_SENT, nativeBridge.deliver(nativeTransport).status)
        assertEquals(2, nativeTransport.packets[0].first)
        assertEquals(1, nativeTransport.packets[0].second)
        assertEquals(WatchCallProtocol.TYPE_WECHAT, nativeTransport.packets[0].third.unsigned(2, -1))
        assertEquals("call", nativeTransport.packets[0].third.requireBytes(18).toString(Charsets.UTF_8))

        assertTrue(nativeBridge.onWechatEnded("0|com.tencent.mm|101|null|0"))
        assertEquals(WatchCallDispatchStatus.STOPPED, nativeBridge.deliver(nativeTransport).status)
        assertEquals(2, nativeTransport.packets[1].first)
        assertEquals(6, nativeTransport.packets[1].second)
        assertEquals(WatchCallProtocol.TYPE_WECHAT, nativeTransport.packets[1].third.unsigned(1, -1))
        assertEquals(
            nativeTransport.packets[0].third.requireBytes(25).toString(Charsets.UTF_8),
            nativeTransport.packets[1].third.requireBytes(3).toString(Charsets.UTF_8),
        )

        // Legacy device without bit 130 falls back to type 1 + type 12 stop.
        val legacyBridge = WatchCallBridge({ 1_000L }) { size -> ByteArray(size) { 6 } }
        val legacyTransport = FakeCallTransport(wechatNative = false)
        legacyBridge.onWechatIncoming(
            key = "k2",
            packageName = "com.tencent.mm",
            channel = "voip",
            id = 202,
            postedMs = 1_800_000_000_000L,
            whenMs = 0L,
            title = "赵六",
            body = "邀请你语音通话",
        )
        legacyBridge.deliver(legacyTransport)
        assertEquals(WatchCallProtocol.TYPE_INCOMING_CALL, legacyTransport.packets[0].third.unsigned(2, -1))
        legacyBridge.onWechatEnded("k2")
        legacyBridge.deliver(legacyTransport)
        assertEquals(WatchCallProtocol.TYPE_STOP_CALL, legacyTransport.packets[1].third.unsigned(2, -1))
    }

    @Test
    fun watchRejectActionEndsPhoneCallAndStopsWatchRinging() {
        val bridge = WatchCallBridge({ 1_000L }) { size -> ByteArray(size) { 7 } }
        val transport = FakeCallTransport(
            incomingActions = ArrayDeque(listOf(WatchCallAction.REJECT)),
        )
        bridge.onSystemIncoming("测试来电", "10086", 1)
        bridge.deliver(transport)
        var rejectedOnPhone = false

        val message = bridge.waitWhileRinging(
            transport = transport,
            onRejectRequested = {
                rejectedOnPhone = true
                true
            },
            waitTimeoutMs = 500L,
        )

        assertTrue(rejectedOnPhone)
        assertEquals("手表已拒接来电", message)
        assertEquals(2, transport.packets.size)
        assertEquals(WatchCallProtocol.TYPE_STOP_CALL, transport.packets[1].third.unsigned(2, -1))
        assertFalse(bridge.hasWork())
    }
}
