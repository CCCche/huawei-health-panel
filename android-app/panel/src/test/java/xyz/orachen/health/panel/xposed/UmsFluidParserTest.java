package xyz.orachen.health.panel.xposed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.json.JSONObject;

public class UmsFluidParserTest {
    @Test
    public void mapsDeliveryDisplayFieldsAndProgress() {
        UmsFluidParser.Card card = UmsFluidParser.parseRow(
                9001L,
                "order-7",
                "com.oplus.pantanal.ums",
                "takeout",
                "delivery",
                "{\"launchPackage\":\"com.example.shop\",\"fluidTitle\":\"配送中\","
                        + "\"fluidContent\":\"骑手距你 1.2 公里\","
                        + "\"capsuleTitle\":\"预计送达\",\"capsuleContent\":\"12 分钟\","
                        + "\"currentProgress\":2,\"totalProgress\":4}",
                "{}");

        assertNotNull(card);
        assertEquals("hp-ums:9001:order-7", card.key);
        assertEquals("com.example.shop", card.packageName);
        assertEquals("配送中", card.title);
        assertEquals("骑手距你 1.2 公里", card.text);
        assertEquals("预计送达", card.capsuleTitle);
        assertEquals("12 分钟", card.capsuleContent);
        assertEquals("DELIVERY", card.eventType);
        assertEquals(50, card.progress);
    }

    @Test
    public void readsNestedParamAndClassifiesTaxi() {
        UmsFluidParser.Card card = UmsFluidParser.parseRow(
                9002L,
                "ride-9",
                "com.oplus.pantanal.ums",
                "travel",
                "ride_hailing",
                "{}",
                "{\"card\":{\"mainTitle\":\"司机已接单\","
                        + "\"subTitle\":\"车辆 3 分钟后到达\","
                        + "\"capsuleTextLeft\":\"网约车\","
                        + "\"capsuleTextRight\":\"3 分钟\"}}");

        assertNotNull(card);
        assertEquals("司机已接单", card.title);
        assertEquals("车辆 3 分钟后到达", card.text);
        assertEquals("TAXI", card.eventType);
        assertEquals(-1, card.progress);
    }

    @Test
    public void excludesClockCardsAndUnsupportedAmbientScenes() {
        assertNull(UmsFluidParser.parseRow(
                268451854L,
                "timer-1",
                "com.coloros.alarmclock",
                "clock",
                "timer",
                "{\"fluidTitle\":\"倒计时\",\"fluidContent\":\"05:00\"}",
                "{}"));
        assertNull(UmsFluidParser.parseRow(
                9003L,
                "weather-1",
                "com.coloros.weather2",
                "weather",
                "current",
                "{\"fluidTitle\":\"晴\",\"fluidContent\":\"26°C\"}",
                "{}"));
    }

    @Test
    public void marksGameFlashbackBeforeTravelSceneClassification() {
        UmsFluidParser.Card card = UmsFluidParser.parseRow(
                9101L,
                "match-round-8",
                "com.oplus.pantanal.ums",
                "game_assistant",
                "game_revive",
                "{\"launchPackage\":\"com.tencent.tmgp.sgame\","
                        + "\"fluidTitle\":\"英雄复活\","
                        + "\"fluidContent\":\"还有8秒复活\","
                        + "\"capsuleTitle\":\"复活倒计时\","
                        + "\"capsuleContent\":\"8秒\"}",
                "{}");

        assertNotNull(card);
        assertEquals("game-fb:hp-ums:9101:match-round-8", card.key);
        assertEquals("com.tencent.tmgp.sgame", card.packageName);
        assertEquals("QUEUE", card.eventType);
        assertEquals("8秒", card.capsuleContent);
    }

    @Test
    public void realFlightTakeoffTextRemainsATravelCard() {
        UmsFluidParser.Card card = UmsFluidParser.parseRow(
                9102L,
                "flight-ca1234",
                "com.example.airline",
                "flight",
                "boarding",
                "{\"launchPackage\":\"com.example.airline\","
                        + "\"fluidTitle\":\"准备起飞\","
                        + "\"fluidContent\":\"登机口 B12\","
                        + "\"capsuleTitle\":\"航班\","
                        + "\"capsuleContent\":\"即将起飞\"}",
                "{}");

        assertNotNull(card);
        assertEquals("hp-ums:9102:flight-ca1234", card.key);
        assertEquals("TAXI", card.eventType);
    }

    @Test
    public void ordinaryPromotionUsingReviveWordIsNotAGameCard() {
        assertNull(UmsFluidParser.parseRow(
                9103L,
                "promo-1",
                "com.example.shop",
                "marketing",
                "promotion",
                "{\"launchPackage\":\"com.example.shop\","
                        + "\"fluidTitle\":\"会员活动\","
                        + "\"fluidContent\":\"复活节优惠还有5秒结束\"}",
                "{}"));
    }

    @Test
    public void fillsMissingGameCapsuleCountdownFromNumericUmsField() {
        UmsFluidParser.Card card = UmsFluidParser.parseRow(
                9104L,
                "match-round-9",
                "com.oplus.pantanal.ums",
                "game_assistant",
                "game_revive",
                "{\"launchPackage\":\"com.tencent.tmgp.sgame\","
                        + "\"fluidTitle\":\"英雄复活中\","
                        + "\"fluidContent\":\"等待复活\","
                        + "\"capsuleTitle\":\"复活倒计时\","
                        + "\"reviveSeconds\":18}",
                "{}");

        assertNotNull(card);
        assertEquals("game-fb:hp-ums:9104:match-round-9", card.key);
        assertEquals("18秒", card.capsuleContent);
        assertEquals("QUEUE", card.eventType);
    }

    @Test
    public void parsesAmapSceneNavigationFieldsAndKeepsUpdateKeyStable() {
        String options = "{\"dataSourcePkgName\":\"com.autonavi.minimap\","
                + "\"immersiveCardType\":1}";
        UmsFluidParser.Card first = UmsFluidParser.parseRow(
                536879184L,
                "0",
                "com.coloros.sceneservice",
                "",
                "navigation",
                "{\"initData\":{\"rightInfo\":\"导航开始\","
                        + "\"primaryInfo\":\"步行导航开始\","
                        + "\"secondaryInfo\":\"从当前位置出发\","
                        + "\"percent\":0}}",
                "{}",
                options);
        UmsFluidParser.Card next = UmsFluidParser.parseRow(
                536879184L,
                "0",
                "com.coloros.sceneservice",
                "",
                "navigation",
                "{\"initData\":{\"rightInfo\":\"左转\","
                        + "\"primaryInfo\":\"前方 50 米左转\","
                        + "\"secondaryInfo\":\"进入深南大道\","
                        + "\"percent\":25}}",
                "{}",
                options);

        assertNotNull(first);
        assertNotNull(next);
        assertEquals("hp-ums:536879184:0", first.key);
        assertEquals(first.key, next.key);
        assertEquals("com.autonavi.minimap", first.packageName);
        assertEquals("步行导航开始", first.title);
        assertEquals("从当前位置出发", first.text);
        assertEquals("QUEUE", first.eventType);
        assertEquals(0, first.progress);
        assertEquals("前方 50 米左转", next.title);
        assertEquals("进入深南大道", next.text);
        assertEquals(25, next.progress);
    }

    @Test
    public void parsesLiveAmapNavigationPushIntoReadableDirectionAndDistance() {
        String uiData = "{\"initData\":{\"primaryInfo\":\"沿示例路\","
                + "\"secondaryInfo\":\"直行488米\",\"isDoubleLine\":true,"
                + "\"percent\":0,\"node_labels\":[\"剩余12km，2小时58分钟\",\"目的地\"],"
                + "\"showProgress\":true,"
                + "\"expand_navigation_icon\":\"assets/images/fnt_action0.png\"}}";
        UmsFluidParser.Card card = UmsFluidParser.parseNavigationPush(
                10001207,
                123,
                "",
                "pages/index",
                "",
                uiData,
                536879184L,
                "0",
                "com.autonavi.minimap");

        assertNotNull(card);
        assertEquals("hp-ums:536879184:0", card.key);
        assertEquals("com.autonavi.minimap", card.packageName);
        assertEquals("沿示例路", card.title);
        assertEquals("直行488米", card.text);
        assertEquals("剩余12km，2小时58分钟", card.capsuleContent);
        assertEquals("QUEUE", card.eventType);
        assertEquals(0, card.progress);

        assertNull(UmsFluidParser.parseNavigationPush(
                10001207,
                123,
                "",
                "pages/index",
                "",
                "{\"initData\":{\"primaryInfo\":\"步行导航开始\","
                        + "\"secondaryInfo\":\"从当前位置出发\",\"percent\":0,"
                        + "\"node_labels\":[\"剩余12km，2小时58分钟\",\"目的地\"],"
                        + "\"expand_navigation_icon\":\"assets/images/foot_tab_start.png\"}}",
                536879184L,
                "0",
                "com.autonavi.minimap"));
    }

    @Test
    public void parsesAmapTaxiCallbackWithStatusCapsuleAndProgress() throws Exception {
        JSONObject uiData = new JSONObject()
                .put("primaryInfo", "司机已接单")
                .put("secondaryInfo", "车牌 测A12345 正赶来")
                .put("fluid_capsule_left", "预计到达")
                .put("fluid_capsule_status", "3分钟")
                .put("fluid_percent", 45);
        String envelope = callbackEnvelope(
                10000301,
                "10000301&1&20_sid=536879321_rk=abc_sk=random",
                "com.autonavi.minimap",
                uiData);
        UmsFluidParser.Card card = UmsFluidParser.parseCardCallback(
                "card:10000301&1&20", envelope);

        assertNotNull(card);
        assertEquals("hp-ums:536879321:0", card.key);
        assertEquals("com.autonavi.minimap", card.packageName);
        assertEquals("司机已接单", card.title);
        assertEquals("车牌 测A12345 正赶来", card.text);
        assertEquals("预计到达", card.capsuleTitle);
        assertEquals("3分钟", card.capsuleContent);
        assertEquals("TAXI", card.eventType);
        assertEquals(45, card.progress);
    }

    @Test
    public void parsesAmapTaxiStrategyPushWithoutNavigationMarkers() throws Exception {
        String uiData = new JSONObject()
                .put("ui_data", new JSONObject()
                        .put("primaryInfo", "司机已到达")
                        .put("secondaryInfo", "请尽快前往上车点")
                        .put("fluid_capsule_left", "订单状态")
                        .put("fluid_capsule_status", "已到达"))
                .toString();
        UmsFluidParser.Card card = UmsFluidParser.parseNavigationPush(
                11162008,
                301,
                "10000301&1&20_sid=536879321_rk=abc",
                "pages/index",
                "高德打车",
                uiData,
                536879184L,
                "0",
                "com.autonavi.minimap");

        assertNotNull(card);
        assertEquals("hp-ums:536879321:0", card.key);
        assertEquals("TAXI", card.eventType);
        assertEquals("司机已到达", card.title);
        assertEquals("请尽快前往上车点", card.text);
        assertEquals("已到达", card.capsuleContent);
    }

    @Test
    public void parsesDiDiRideCardUsingCompactTitleAndTicker() throws Exception {
        JSONObject uiData = new JSONObject()
                .put("shortTitle", "司机正在赶来")
                .put("shortContent", "预计 4 分钟")
                .put("tickerTitle", "滴滴出行")
                .put("tickerContent", "车辆 测A12345")
                .put("progress", "35")
                .put("progressCount", "100");
        String envelope = callbackEnvelope(
                10000302,
                "10000302&1&20_sid=536879187_rk=abc_sk=random",
                "com.sdu.didi.psnger",
                uiData);
        UmsFluidParser.Card card = UmsFluidParser.parseCardCallback(
                "card:10000302&1&20", envelope);

        assertNotNull(card);
        assertEquals("hp-ums:536879187:0", card.key);
        assertEquals("com.sdu.didi.psnger", card.packageName);
        assertEquals("司机正在赶来", card.title);
        assertEquals("预计 4 分钟", card.text);
        assertEquals("滴滴出行", card.capsuleTitle);
        assertEquals("车辆 测A12345", card.capsuleContent);
        assertEquals("TAXI", card.eventType);
        assertEquals(35, card.progress);
    }

    @Test
    public void ignoresDrivingNavigationCallbacksOutsideRequestedScope() throws Exception {
        JSONObject uiData = new JSONObject()
                .put("distanceWithUnit", "21米")
                .put("operation", "进入")
                .put("where", "示例二路")
                .put("bigLightName", "assets/images/big_red_light.svg");
        String envelope = callbackEnvelope(
                10000227,
                "10000227&12&20_sid=536878696_rk=abc_sk=random",
                "com.autonavi.minimap",
                uiData);

        assertNull(UmsFluidParser.parseCardCallback(
                "card:10000227&12&20", envelope));
    }

    private static String callbackEnvelope(
            int cardId,
            String uniqueKey,
            String packageName,
            JSONObject uiData) throws Exception {
        JSONObject inner = new JSONObject()
                .put("card_unique_key", uniqueKey)
                .put("options", new JSONObject()
                        .put("dataSourcePkgName", packageName))
                .put("ui_data", uiData);
        return new JSONObject()
                .put("cardId", cardId)
                .put("data", inner.toString())
                .put("compress", 0)
                .toString();
    }
}
