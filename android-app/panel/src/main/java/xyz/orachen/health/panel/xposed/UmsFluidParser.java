package xyz.orachen.health.panel.xposed;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Converts the common ColorOS Pantanal UMS Fluid Cloud display shapes into the SmartEdge card
 * model used by compatible Huawei wearables.
 *
 * <p>UMS packs card content in nested JSON whose field names vary by service. The parser retains
 * only display fields needed by the watch, prefers source-provided titles and capsule text, and
 * rejects cards that cannot be mapped to one of Huawei's live event classes.
 */
final class UmsFluidParser {
    private static final int MAX_TITLE = 256;
    private static final int MAX_TEXT = 512;
    private static final String GENERIC_PACKAGE = "com.oplus.pantanal.ums";
    private static final String GAME_FLASHBACK_PREFIX = "game-fb:";
    private static final String AMAP_PACKAGE = "com.autonavi.minimap";
    private static final String DIDI_PACKAGE = "com.sdu.didi.psnger";
    private static final long AMAP_TAXI_SERVICE_ID = 536879321L;
    private static final long DIDI_TAXI_SERVICE_ID = 536879187L;

    private static final Set<String> GAME_FLASHBACK_PACKAGES = new HashSet<>(Arrays.asList(
            "com.oplus.games",
            "com.coloros.gamespace",
            "com.coloros.gamespaceui",
            "com.nearme.gamecenter",
            "com.tencent.tmgp.sgame",
            "com.tencent.tmgp.pubgmhd",
            "com.tencent.af"
    ));

    private static final Pattern COUNTDOWN_WORDS = Pattern.compile(
            "(?<!\\d)(?:\\d{1,2}\\s*分(?:钟)?\\s*\\d{1,2}\\s*秒|" +
                    "\\d{1,3}\\s*(?:秒|s|sec)(?![A-Za-z0-9]))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COUNTDOWN_CLOCK =
            Pattern.compile("(?<!\\d)\\d{1,2}:\\d{2}(?!\\d)");

    private static final Set<String> EXCLUDED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.heytap.market",
            "com.coloros.alarmclock",
            "com.android.deskclock",
            "com.oneplus.deskclock",
            "com.heytap.speechassist",
            "com.huawei.health",
            "io.github.maimaiguanfan.watchlink",
            "xyz.orachen.health.panel"
    ));

    private static final Set<Long> EXCLUDED_SERVICE_IDS = new HashSet<>(Arrays.asList(
            268451854L,
            268451943L,
            268451930L,
            268451950L
    ));

    private static final Pattern SIMPLE_PAIR = Pattern.compile(
            "\"?([A-Za-z0-9_.-]+)\"?\\s*[:=]\\s*\"?([^\"\\r\\n,}\\]]+)");

    private static final String[] PACKAGE_KEYS = {
            "launchpackage", "datasourcepkgname", "datasourcepackagename", "targetpackage",
            "apppackage", "packagename", "pkgname", "hostpackage", "originpackage",
            "serviceprovider"
    };
    private static final String[] TITLE_KEYS = {
            "fluidtitle", "maincontent", "bigcardtitle", "smallcardtitle",
            "cardtitle", "maintitle", "title", "primaryinfo", "rightinfo",
            "firstdesc", "first_description", "primarytext", "extratitle", "extra_title"
    };
    private static final String[] TEXT_KEYS = {
            "fluidcontent", "subcontent", "bigcarddescription", "smallcarddescription",
            "carddescription", "subtitle", "content", "text", "desc", "description",
            "secondaryinfo", "seconddesc", "second_description", "secondarytext",
            "extracontent", "extra_content"
    };
    private static final String[] CAPSULE_TITLE_KEYS = {
            "capsuletitle", "capsuletextleft", "capsuletext", "capsulecontent1"
    };
    private static final String[] CAPSULE_CONTENT_KEYS = {
            "capsulecontent", "capsuletextright", "capsulecontent2"
    };
    private static final String[] TAXI_TITLE_KEYS = {
            "primaryinfo", "shorttitle", "tickertitle", "title",
            "fluidpnaeltitle", "maintitle"
    };
    private static final String[] TAXI_TEXT_KEYS = {
            "secondaryinfo", "shortcontent", "tickercontent", "ticker",
            "content", "des", "desc", "subtitle", "text", "description"
    };
    private static final String[] TAXI_CAPSULE_TITLE_KEYS = {
            "fluidcapsuleleft", "tickertitle", "capsuletitle",
            "capsuletextleft", "capsuletext"
    };
    private static final String[] TAXI_CAPSULE_CONTENT_KEYS = {
            "fluidcapsulestatus", "tickercontent", "ticker",
            "capsulecontent", "capsuletextright", "capsulecontent2"
    };

    private UmsFluidParser() {}

    static final class Card {
        final String key;
        final String packageName;
        final String title;
        final String text;
        final String capsuleTitle;
        final String capsuleContent;
        final String eventType;
        final int progress;

        Card(
                String key,
                String packageName,
                String title,
                String text,
                String capsuleTitle,
                String capsuleContent,
                String eventType,
                int progress) {
            this.key = key;
            this.packageName = packageName;
            this.title = title;
            this.text = text;
            this.capsuleTitle = capsuleTitle;
            this.capsuleContent = capsuleContent;
            this.eventType = eventType;
            this.progress = progress;
        }
    }

    static Card parseRow(
            long serviceId,
            String serviceInstanceId,
            String hostPackage,
            String domain,
            String subDomain,
            String businessData,
            String param) {
        return parseRow(
                serviceId,
                serviceInstanceId,
                hostPackage,
                domain,
                subDomain,
                businessData,
                param,
                "");
    }

    static Card parseRow(
            long serviceId,
            String serviceInstanceId,
            String hostPackage,
            String domain,
            String subDomain,
            String businessData,
            String param,
            String seedlingCardOptions) {
        if (EXCLUDED_SERVICE_IDS.contains(serviceId)) return null;

        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        flattenJson(businessData, fields, 0);
        flattenJson(param, fields, 0);
        flattenJson(seedlingCardOptions, fields, 0);
        String packageName = resolvePackage(fields, hostPackage);
        if (isExcludedPackage(packageName)) return null;

        String title = sanitize(first(fields, TITLE_KEYS), MAX_TITLE);
        String text = sanitize(first(fields, TEXT_KEYS), MAX_TEXT);
        String capsuleTitle = sanitize(first(fields, CAPSULE_TITLE_KEYS), MAX_TITLE);
        String sourceCapsuleContent = sanitize(
                first(fields, CAPSULE_CONTENT_KEYS), MAX_TEXT);
        String capsuleContent = sourceCapsuleContent;
        if (title.isEmpty() && text.isEmpty()) return null;
        if (title.isEmpty()) title = truncate(text, MAX_TITLE);
        if (capsuleTitle.isEmpty()) capsuleTitle = truncate(title, MAX_TITLE);
        if (capsuleContent.isEmpty()) {
            capsuleContent = truncate(text.isEmpty() ? title : text, MAX_TEXT);
        }

        String scene = safe(domain) + " " + safe(subDomain) + " " +
                packageName + " " + title + " " + text + " " +
                capsuleTitle + " " + capsuleContent + " " +
                String.join(" ", fields.keySet());
        boolean gameFlashback = isGameFlashback(
                scene, packageName, fields, title, text, capsuleTitle, capsuleContent);
        String event = gameFlashback ? "QUEUE" : classifyScene(scene);
        if (event == null) return null;

        if (gameFlashback) {
            int numericSeconds = numericCountdownSeconds(fields);
            String gameText = title + " " + text + " " +
                    capsuleTitle + " " + capsuleContent;
            boolean alreadyVisible = COUNTDOWN_WORDS.matcher(gameText).find() ||
                    COUNTDOWN_CLOCK.matcher(gameText).find();
            boolean completed = containsAny(gameText,
                    "已复活", "复活完成", "立刻复活", "立即进场",
                    "准备起飞", "已起飞", "revived");
            if (numericSeconds >= 0 && !alreadyVisible && !completed &&
                    sourceCapsuleContent.isEmpty()) {
                capsuleContent = numericSeconds + "秒";
            }
        }

        String baseKey;
        String instance = safe(serviceInstanceId).trim();
        if (serviceId > 0L && !instance.isEmpty()) {
            baseKey = "hp-ums:" + serviceId + ":" + instance;
        } else {
            baseKey = "hp-ums:h:" + sha256(packageName + "\0" + serviceId + "\0" +
                    title + "\0" + text).substring(0, 24);
        }
        String key = gameFlashback ? GAME_FLASHBACK_PREFIX + baseKey : baseKey;
        return new Card(
                key,
                packageName,
                title,
                text,
                capsuleTitle,
                capsuleContent,
                event,
                progress(fields));
    }

    static Card parseNavigationPush(
            int cardType,
            int cardId,
            String widgetCode,
            String layoutName,
            String cardName,
            String uiData,
            long fallbackServiceId,
            String fallbackInstanceId,
            String fallbackPackage) {
        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        flattenJson(uiData, fields, 0);
        String hints = safe(widgetCode) + " " + safe(layoutName) + " " + safe(cardName);
        long explicitServiceId = longField(fields, "serviceid", "service_id");
        if (explicitServiceId <= 0L) explicitServiceId = serviceIdFromWidget(widgetCode);
        String packageName = resolvePackage(fields, "");
        if (isTaxiCard(explicitServiceId, packageName, fields, hints)) {
            String taxiPackage = taxiPackage(explicitServiceId, packageName);
            long taxiServiceId = explicitServiceId > 0L
                    ? explicitServiceId
                    : taxiServiceId(taxiPackage);
            String instance = resolveInstance(fields, widgetCode, fallbackInstanceId);
            Card taxi = buildTaxiCard(
                    taxiServiceId,
                    instance,
                    taxiPackage,
                    fields,
                    widgetCode + "|" + cardId);
            if (taxi != null) return taxi;
        }
        if (GENERIC_PACKAGE.equals(packageName) && !safe(fallbackPackage).trim().isEmpty()) {
            packageName = normalizePackage(fallbackPackage);
        }
        String evidence = (hints + " " + String.join(" ", fields.keySet()))
                .toLowerCase(Locale.ROOT);
        if (!containsAny(evidence,
                "navigation", "导航", "expand_navigation_icon", "nodelabels", "first_desc")) {
            return null;
        }
        if (isExcludedPackage(packageName)) return null;

        String title = sanitize(first(fields, TITLE_KEYS), MAX_TITLE);
        String text = sanitize(first(fields, TEXT_KEYS), MAX_TEXT);
        if (title.isEmpty() && text.isEmpty()) return null;
        if (title.isEmpty()) title = truncate(text, MAX_TITLE);
        if (text.isEmpty()) text = title;
        if ((title.contains("导航开始") || title.contains("步行导航开始")) &&
                (text.isEmpty() || text.contains("从当前位置出发")) &&
                !text.matches(".*\\d.*")) {
            return null;
        }

        long serviceId = explicitServiceId > 0L ? explicitServiceId : fallbackServiceId;
        String instance = resolveInstance(fields, widgetCode, fallbackInstanceId);
        String key = serviceId > 0L
                ? "hp-ums:" + serviceId + ":" + truncate(instance, 48)
                : "hp-ums:push:" + cardType + ":" + cardId;

        String remaining = sanitize(
                first(fields, new String[]{"nodelabels", "node_labels"}),
                MAX_TEXT);
        return new Card(
                key,
                packageName,
                title,
                text,
                title,
                remaining.isEmpty() ? text : remaining,
                "QUEUE",
                progress(fields));
    }

    /**
     * Parses a UMS channel callback used by ColorOS seedling cards.
     *
     * <p>The callback envelope contains the same nested UI JSON as the strategy push. Driving and
     * cycling navigation are intentionally ignored here; only ride-hailing order cards are mapped.
     */
    static Card parseCardCallback(String callbackId, String decodedJson) {
        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        flattenJson(decodedJson, fields, 0);
        long serviceId = longField(fields, "serviceid", "service_id");
        if (serviceId <= 0L) {
            serviceId = serviceIdFromWidget(first(
                    fields,
                    new String[]{"carduniquekey", "card_unique_key"}));
        }
        String packageName = resolvePackage(fields, "");
        if (!isTaxiCard(serviceId, packageName, fields, safe(callbackId))) return null;
        String taxiPackage = taxiPackage(serviceId, packageName);
        long taxiServiceId = serviceId > 0L ? serviceId : taxiServiceId(taxiPackage);
        String instance = safe(first(fields, new String[]{
                "serviceinstanceid", "service_instance_id", "instanceid", "instance_id"
        })).trim();
        if (instance.isEmpty()) instance = "0";
        return buildTaxiCard(
                taxiServiceId,
                instance,
                taxiPackage,
                fields,
                callbackId);
    }

    private static Card buildTaxiCard(
            long serviceId,
            String instance,
            String packageName,
            Map<String, String> fields,
            String fallbackIdentity) {
        if (isExcludedPackage(packageName)) return null;
        String title = sanitize(firstMeaningful(fields, TAXI_TITLE_KEYS), MAX_TITLE);
        String text = sanitize(firstMeaningful(fields, TAXI_TEXT_KEYS), MAX_TEXT);
        if (title.isEmpty() && text.isEmpty()) return null;
        if (title.isEmpty()) title = truncate(text, MAX_TITLE);
        if (text.isEmpty()) text = truncate(title, MAX_TEXT);
        String capsuleTitle = sanitize(
                firstMeaningful(fields, TAXI_CAPSULE_TITLE_KEYS),
                MAX_TITLE);
        String capsuleContent = sanitize(
                firstMeaningful(fields, TAXI_CAPSULE_CONTENT_KEYS),
                MAX_TEXT);
        if (capsuleTitle.isEmpty()) capsuleTitle = title;
        if (capsuleContent.isEmpty()) capsuleContent = text;
        String key = serviceId > 0L
                ? "hp-ums:" + serviceId + ":" + truncate(safe(instance).trim().isEmpty()
                        ? "0" : instance, 48)
                : "hp-ums:taxi:" + sha256(
                        packageName + "\0" + safe(fallbackIdentity)).substring(0, 24);
        return new Card(
                key,
                packageName,
                title,
                text,
                capsuleTitle,
                capsuleContent,
                "TAXI",
                taxiProgress(fields));
    }

    private static boolean isTaxiCard(
            long serviceId,
            String packageName,
            Map<String, String> fields,
            String hints) {
        if (serviceId == AMAP_TAXI_SERVICE_ID || serviceId == DIDI_TAXI_SERVICE_ID) {
            return true;
        }
        String pkg = safe(packageName).toLowerCase(Locale.ROOT);
        String hint = safe(hints).toLowerCase(Locale.ROOT);
        if (pkg.equals(DIDI_PACKAGE) || pkg.contains("ridehailing") ||
                pkg.contains("taxi") || hint.contains("ridehailing") ||
                hint.contains("taxi_")) {
            return true;
        }
        if (fields.containsKey("fluidcapsulestatus") ||
                fields.containsKey("fluidcapsuleleft") ||
                fields.containsKey("fluidpnaeltitle") ||
                fields.containsKey("fluidpnaeldetailinfo")) {
            return true;
        }
        boolean rideFields = fields.containsKey("carnumber") &&
                (fields.containsKey("orderstatus") ||
                        fields.containsKey("tickertitle") ||
                        fields.containsKey("shorttitle"));
        if (rideFields) return true;
        String scene = (pkg + " " + hint + " " + String.join(" ", fields.keySet()))
                .toLowerCase(Locale.ROOT);
        return containsAny(scene,
                "ride_hailing", "ridehailing", "taxi_order", "网约车", "打车", "出租车");
    }

    private static String taxiPackage(long serviceId, String resolvedPackage) {
        if (!GENERIC_PACKAGE.equals(resolvedPackage)) return resolvedPackage;
        if (serviceId == AMAP_TAXI_SERVICE_ID) return AMAP_PACKAGE;
        if (serviceId == DIDI_TAXI_SERVICE_ID) return DIDI_PACKAGE;
        return resolvedPackage;
    }

    private static long taxiServiceId(String packageName) {
        if (AMAP_PACKAGE.equals(packageName)) return AMAP_TAXI_SERVICE_ID;
        if (DIDI_PACKAGE.equals(packageName)) return DIDI_TAXI_SERVICE_ID;
        return 0L;
    }

    private static String resolveInstance(
            Map<String, String> fields,
            String widgetCode,
            String fallbackInstanceId) {
        String instance = first(fields, new String[]{
                "serviceinstanceid", "service_instance_id", "instanceid", "instance_id"
        }).trim();
        if (instance.isEmpty()) instance = instanceFromWidget(widgetCode);
        if (instance.isEmpty()) instance = safe(fallbackInstanceId).trim();
        return instance.isEmpty() ? "0" : instance;
    }

    private static String firstMeaningful(Map<String, String> fields, String... keys) {
        for (String key : keys) {
            String value = first(fields, key);
            String clean = value == null ? "" : value.trim();
            if (clean.isEmpty()) continue;
            String lower = clean.toLowerCase(Locale.ROOT);
            if ("true".equals(lower) || "false".equals(lower) ||
                    "null".equals(lower) || "none".equals(lower)) {
                continue;
            }
            return clean;
        }
        return "";
    }

    private static int taxiProgress(Map<String, String> fields) {
        Double fluid = number(fields.get("fluidpercent"));
        if (fluid != null) {
            return clampPercent((int) Math.round(fluid));
        }
        Double big = number(fields.get("bigprogress"));
        if (big != null && big >= 0d && big <= 100d) {
            return clampPercent((int) Math.round(big));
        }
        Double small = number(fields.get("smallprogress"));
        if (small != null && small >= 0d && small <= 100d) {
            return clampPercent((int) Math.round(small));
        }
        Integer direct = percent(fields.get("percent"));
        return direct != null ? direct : progress(fields);
    }

    private static long longField(Map<String, String> fields, String... keys) {
        String value = first(fields, keys);
        if (value.isEmpty()) return 0L;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static long serviceIdFromWidget(String raw) {
        String value = safe(raw).trim();
        if (value.matches("\\d{6,}")) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        Matcher sid = Pattern.compile(
                "(?i)(?:^|[^a-z0-9])sid[=:_-](\\d{6,})").matcher(value);
        if (!sid.find()) return 0L;
        try {
            return Long.parseLong(sid.group(1));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String instanceFromWidget(String raw) {
        String value = safe(raw).trim();
        Matcher matcher = Pattern.compile(
                "(?i)(?:^|[^a-z0-9])instance_?id[=:_-]([A-Za-z0-9_.-]{1,48})")
                .matcher(value);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static boolean isGameFlashback(
            String scene,
            String packageName,
            Map<String, String> fields,
            String title,
            String text,
            String capsuleTitle,
            String capsuleContent) {
        String lowerScene = safe(scene).toLowerCase(Locale.ROOT);
        String lowerPackage = safe(packageName).toLowerCase(Locale.ROOT);
        String content = (safe(title) + " " + safe(text) + " " +
                safe(capsuleTitle) + " " + safe(capsuleContent))
                .toLowerCase(Locale.ROOT);

        boolean travelContext = containsAny(lowerScene,
                "flight", "airline", "boarding", "train", "railway",
                "航班", "登机", "机票", "值机", "检票", "候车", "列车", "高铁", "站台");
        if (travelContext) return false;

        boolean reviveAction = containsAny(content, "复活", "revived");
        boolean freefallAction = containsAny(content, "跳伞", "航线准备");
        boolean explicitScene = containsAny(lowerScene,
                "game_flashback", "game_revive", "game_assistant",
                "gamespace", "flashback_game");
        boolean reviveField = fields.containsKey("revivetime") ||
                fields.containsKey("reviveseconds");
        boolean gamePackage = GAME_FLASHBACK_PACKAGES.contains(lowerPackage) ||
                lowerPackage.contains(".tmgp.") ||
                lowerPackage.contains("gamespace") ||
                lowerPackage.startsWith("com.oplus.games") ||
                lowerPackage.startsWith("com.nearme.gamecenter");
        boolean gameContext = explicitScene || reviveField || gamePackage;
        boolean namedRevive = containsAny(content,
                "英雄复活", "复活倒计时", "等待复活", "即将复活",
                "立即复活", "立刻复活", "复活完成", "准备进场", "revived");
        if (!(gameContext || namedRevive || freefallAction)) return false;
        if (reviveAction || freefallAction) return true;

        boolean takeoffAction = containsAny(content, "起飞", "takeoff");
        boolean countdown = COUNTDOWN_WORDS.matcher(content).find() ||
                COUNTDOWN_CLOCK.matcher(content).find();
        return gameContext && (
                takeoffAction || countdown || numericCountdownSeconds(fields) >= 0);
    }

    private static int numericCountdownSeconds(Map<String, String> fields) {
        String[] keys = {
                "revivetime", "reviveseconds", "countdown", "countdownseconds",
                "remaintime", "lefttime", "remainsec"
        };
        for (String key : keys) {
            String raw = fields.get(key);
            if (raw == null) continue;
            try {
                double value = Double.parseDouble(raw.trim());
                if (value >= 0d && value <= 600d) {
                    return (int) Math.round(value);
                }
            } catch (NumberFormatException ignored) {
                // A non-numeric display field with the same leaf name is not a countdown.
            }
        }
        return -1;
    }

    private static String resolvePackage(Map<String, String> fields, String hostPackage) {
        String fallback = normalizePackage(hostPackage);
        for (String key : PACKAGE_KEYS) {
            String value = normalizePackage(fields.get(key));
            if (!GENERIC_PACKAGE.equals(value)) return value;
        }
        if (!GENERIC_PACKAGE.equals(fallback)) return fallback;
        return GENERIC_PACKAGE;
    }

    private static boolean isExcludedPackage(String packageName) {
        if (packageName == null) return true;
        if (EXCLUDED_PACKAGES.contains(packageName)) return true;
        for (String excluded : EXCLUDED_PACKAGES) {
            if (packageName.startsWith(excluded + ".")) return true;
        }
        return false;
    }

    private static String classifyScene(String value) {
        String scene = value.toLowerCase(Locale.ROOT);
        if (containsAny(scene,
                "taxi", "ride_hailing", "ridehailing", "网约车", "打车", "出租车",
                "司机接单", "行程中", "车牌")) {
            return "TAXI";
        }
        if (containsAny(scene,
                "queue", "queuing", "排号", "排队", "等位", "前方桌", "等待桌")) {
            return "QUEUE";
        }
        if (containsAny(scene,
                "pickup", "pick_up", "meal_pickup", "parcel_pickup", "取件", "取餐",
                "取货", "取件码", "取餐码", "自提", "核销", "丰巢", "菜鸟", "待取")) {
            return "PICK_UP";
        }
        if (containsAny(scene,
                "movie", "cinema", "电影票", "取票码", "影票")) {
            return "PICK_UP";
        }
        if (containsAny(scene,
                "flight", "train", "airport", "boarding", "railway", "航班", "登机",
                "检票", "站台", "列车", "高铁", "行李转盘")) {
            return "TAXI";
        }
        if (containsAny(scene,
                "navigation", "navigate", "导航", "路线", "turn by turn", "剩余公里")) {
            return "QUEUE";
        }
        if (containsAny(scene,
                "delivery", "takeout", "takeaway", "express", "logistics", "courier",
                "外卖", "骑手", "配送", "快递", "派件", "送达", "备餐", "订单")) {
            return "DELIVERY";
        }
        return null;
    }

    private static boolean containsAny(String value, String... needles) {
        for (String needle : needles) {
            if (value.contains(needle)) return true;
        }
        return false;
    }

    private static int progress(Map<String, String> fields) {
        Integer direct = percent(fields.get("progresspercent"));
        if (direct == null) direct = percent(fields.get("percent"));
        if (direct != null) return direct;
        String[][] pairs = {
                {"currentprogress", "totalprogress"},
                {"bigcardprogress", "bigcardprogressmax"},
                {"smallcardprogress", "smallcardprogressmax"},
                {"progress", "progresscount"}
        };
        for (String[] pair : pairs) {
            Double current = number(fields.get(pair[0]));
            Double total = number(fields.get(pair[1]));
            if (current == null || total == null || total <= 0d || current < 0d) continue;
            double value = current <= 1d && total <= 1d
                    ? current * 100d : current / total * 100d;
            return clampPercent((int) Math.round(value));
        }
        return -1;
    }

    private static Integer percent(String raw) {
        Double value = number(raw);
        if (value == null) return null;
        if (value >= 0d && value <= 1d) value *= 100d;
        return clampPercent((int) Math.round(value));
    }

    private static int clampPercent(int value) {
        return Math.max(0, Math.min(100, value));
    }

    private static Double number(String raw) {
        if (raw == null) return null;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void flattenJson(
            String raw, LinkedHashMap<String, String> fields, int depth) {
        if (raw == null || depth > 3) return;
        String value = raw.trim();
        if (value.isEmpty() || value.length() > 512 * 1024) return;
        try {
            if (value.startsWith("{")) {
                flattenObject(new JSONObject(value), "", fields, depth);
                return;
            }
            if (value.startsWith("[")) {
                flattenArray(new JSONArray(value), "", fields, depth);
                return;
            }
        } catch (Exception ignored) {
            // Some UMS builds wrap JSON with a small prefix. A conservative pair scan still
            // extracts plain display fields without attempting to execute or evaluate anything.
        }
        Matcher matcher = SIMPLE_PAIR.matcher(value);
        int count = 0;
        while (matcher.find() && count++ < 256) {
            putField(fields, matcher.group(1), matcher.group(2));
        }
    }

    private static void flattenObject(
            JSONObject object,
            String prefix,
            LinkedHashMap<String, String> fields,
            int depth) {
        Iterator<String> keys = object.keys();
        int count = 0;
        while (keys.hasNext() && count++ < 512) {
            String key = keys.next();
            Object value = object.opt(key);
            flattenValue(prefix.isEmpty() ? key : prefix + "." + key, value, fields, depth);
        }
    }

    private static void flattenArray(
            JSONArray array,
            String prefix,
            LinkedHashMap<String, String> fields,
            int depth) {
        int length = Math.min(array.length(), 128);
        for (int index = 0; index < length; index++) {
            flattenValue(prefix, array.opt(index), fields, depth);
        }
    }

    private static void flattenValue(
            String path,
            Object value,
            LinkedHashMap<String, String> fields,
            int depth) {
        if (value == null || value == JSONObject.NULL) return;
        if (value instanceof JSONObject) {
            flattenObject((JSONObject) value, path, fields, depth + 1);
        } else if (value instanceof JSONArray) {
            flattenArray((JSONArray) value, path, fields, depth + 1);
        } else if (value instanceof String) {
            String text = ((String) value).trim();
            if ((text.startsWith("{") || text.startsWith("[")) &&
                    text.length() < 128 * 1024 && depth < 3) {
                flattenJson(text, fields, depth + 1);
            }
            putField(fields, path, text);
        } else {
            putField(fields, path, String.valueOf(value));
        }
    }

    private static void putField(
            LinkedHashMap<String, String> fields, String path, String value) {
        String cleanPath = safe(path).toLowerCase(Locale.ROOT);
        if (cleanPath.isEmpty() || value == null) return;
        String leaf = cleanPath;
        int dot = leaf.lastIndexOf('.');
        if (dot >= 0) leaf = leaf.substring(dot + 1);
        String compact = leaf.replace("_", "").replace("-", "");
        String stored = safe(value).trim();
        if (stored.isEmpty()) return;
        fields.putIfAbsent(compact, stored);
        fields.putIfAbsent(leaf, stored);
    }

    private static String first(Map<String, String> fields, String... keys) {
        for (String key : keys) {
            String normalized = key.toLowerCase(Locale.ROOT)
                    .replace("_", "").replace("-", "");
            String value = fields.get(normalized);
            if (value != null && !value.trim().isEmpty()) return value;
        }
        return "";
    }

    private static String normalizePackage(String raw) {
        String value = safe(raw).trim();
        if (value.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) return value;
        return GENERIC_PACKAGE;
    }

    private static String sanitize(String raw, int maximum) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder result = new StringBuilder(Math.min(raw.length(), maximum));
        boolean previousSpace = false;
        for (int index = 0; index < raw.length(); index++) {
            char value = raw.charAt(index);
            if (value == '\r' || value == '\n' || value == '\t') value = ' ';
            if (value < 0x20 || value == 0x7f) continue;
            if (value == ' ') {
                if (result.length() == 0 || previousSpace) continue;
                previousSpace = true;
            } else {
                previousSpace = false;
            }
            result.append(value);
            if (result.length() > maximum) break;
        }
        return truncate(result.toString().trim(), maximum);
    }

    private static String truncate(String value, int maximum) {
        if (value.length() <= maximum) return value;
        int end = maximum - 1;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end).trim() + "…";
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", item & 0xff));
            }
            return hex.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
