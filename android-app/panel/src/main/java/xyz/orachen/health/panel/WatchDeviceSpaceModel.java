package xyz.orachen.health.panel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/** Pure-Java model and ColorOS DeviceModel JSON encoder for HP's virtual watch card. */
public final class WatchDeviceSpaceModel {
    public static final String VIRTUAL_AUTHORITY = "healthpanel.virtual.devices";
    public static final String VIRTUAL_TABLE = "device_info_table_new";
    public static final String VIRTUAL_URI =
            "content://" + VIRTUAL_AUTHORITY + "/" + VIRTUAL_TABLE;
    public static final String DEVICE_ID_PREFIX = "healthpanel_watch_";
    public static final String BROADCAST_SUFFIX = ".mydevices.SYNC_V1";
    public static final String PULL_SUFFIX = ".mydevices.PULL_V1";
    public static final String EXTRA_ENABLED = "enabled";
    public static final String EXTRA_DEVICE_ID = "deviceId";
    public static final String EXTRA_WATCH_NAME = "watchName";
    public static final String EXTRA_CONNECTED = "connected";
    public static final String EXTRA_BATTERY = "battery";
    public static final String EXTRA_CHARGING = "charging";
    public static final String EXTRA_UPDATED_AT = "updatedAt";
    public static final String EXTRA_ICON_BYTES = "iconBytes";
    public static final String EXTRA_ICON_HASH = "iconHash";
    public static final String EXTRA_REFRESH = "refresh";
    private static final String DEFAULT_WATCH_ICON_URI =
            "android.resource://com.heytap.mydevices/drawable/default_watch";

    public static final class Snapshot {
        private final String deviceId;
        private final String watchName;
        private final boolean connected;
        private final int batteryPercent;
        private final boolean charging;
        private final long updatedAtMs;

        public Snapshot(
                String deviceId,
                String watchName,
                boolean connected,
                int batteryPercent,
                boolean charging,
                long updatedAtMs) {
            this.deviceId = deviceId;
            this.watchName = watchName;
            this.connected = connected;
            this.batteryPercent = batteryPercent;
            this.charging = charging;
            this.updatedAtMs = updatedAtMs;
        }

        public String deviceId() { return deviceId; }
        public String watchName() { return watchName; }
        public boolean connected() { return connected; }
        public int batteryPercent() { return batteryPercent; }
        public boolean charging() { return charging; }
        public long updatedAtMs() { return updatedAtMs; }

        public boolean valid() {
            return deviceId != null
                    && deviceId.startsWith(DEVICE_ID_PREFIX)
                    && deviceId.length() <= 80
                    && watchName != null
                    && !watchName.isEmpty();
        }
    }

    public static String syntheticDeviceId(String rawMac) {
        String seed = rawMac == null ? "" : rawMac.trim().toUpperCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("healthpanel:" + seed).getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder(DEVICE_ID_PREFIX);
            for (int index = 0; index < 8; index++) {
                value.append(String.format(Locale.ROOT, "%02x", digest[index] & 0xff));
            }
            return value.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static String sanitizeDisplayName(String rawName) {
        if (rawName == null) return "HUAWEI WATCH";
        String cleaned = rawName.replace('\n', ' ').replace('\r', ' ').trim();
        if (cleaned.isEmpty()) return "HUAWEI WATCH";
        return cleaned.length() > 36 ? cleaned.substring(0, 36).trim() : cleaned;
    }

    public static String toDeviceDataJson(Snapshot snapshot, String associatedPackage) {
        return toDeviceDataJson(snapshot, associatedPackage, null);
    }

    public static String toDeviceDataJson(
            Snapshot snapshot, String associatedPackage, String customIconUri) {
        if (snapshot == null || !snapshot.valid()) return "";
        String connected = snapshot.connected() ? "CONNECTED" : "DISCONNECTED";
        long timestamp = snapshot.updatedAtMs() > 0
                ? snapshot.updatedAtMs() : System.currentTimeMillis();
        String battery = snapshot.batteryPercent() >= 0 && snapshot.batteryPercent() <= 100
                ? String.valueOf(snapshot.batteryPercent()) : "";
        String iconUri = customIconUri == null || customIconUri.trim().isEmpty()
                ? DEFAULT_WATCH_ICON_URI : customIconUri;
        StringBuilder json = new StringBuilder(512);
        json.append('{');
        stringField(json, "mDeviceId", snapshot.deviceId(), false);
        stringField(json, "mDeviceName", sanitizeDisplayName(snapshot.watchName()), true);
        stringField(json, "mMacAddress", "", true);
        stringField(json, "modelId", "OW19W3", true);
        stringField(json, "mDeviceType", "WATCH", true);
        stringField(json, "iconUrl", iconUri, true);
        stringField(json, "mIconUrl", iconUri, true);
        stringField(json, "mConnectState", connected, true);
        stringField(json, "mAuthority", VIRTUAL_AUTHORITY, true);
        stringField(json, "associatedPackageName", associatedPackage, true);
        json.append(",\"isActive\":true,\"cardStyle\":1")
                .append(",\"timestamp\":").append(timestamp)
                .append(",\"versionCode\":1,\"feature\":0,\"linkageVersion\":1")
                .append(",\"autoSwitch\":false,\"revision\":").append(timestamp)
                .append(",\"connection\":{");
        stringField(json, "connectState", connected, false);
        stringField(json, "coordinationState", "DEFAULT", true);
        json.append(",\"lastConnectTime\":")
                .append(snapshot.connected() ? timestamp : 0L)
                .append(",\"lastDisconnectTime\":")
                .append(snapshot.connected() ? 0L : timestamp)
                .append("},\"mBatteryInfoList\":[");
        if (!battery.isEmpty()) {
            json.append("{\"batteryType\":\"SINGLE\",\"value\":")
                    .append(battery)
                    .append(",\"charge\":")
                    .append(snapshot.charging())
                    .append('}');
        }
        json.append("],\"mBatteryList\":[")
                .append(battery)
                .append("]}");
        return json.toString();
    }

    private static void stringField(
            StringBuilder output, String key, String value, boolean comma) {
        if (comma) output.append(',');
        output.append('"').append(key).append("\":");
        appendJsonString(output, value == null ? "" : value);
    }

    private static void appendJsonString(StringBuilder output, String value) {
        output.append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '"') output.append("\\\"");
            else if (character == '\\') output.append("\\\\");
            else if (character == '\b') output.append("\\b");
            else if (character == '\f') output.append("\\f");
            else if (character == '\n') output.append("\\n");
            else if (character == '\r') output.append("\\r");
            else if (character == '\t') output.append("\\t");
            else if (character < 0x20) {
                output.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
            } else output.append(character);
        }
        output.append('"');
    }

    private WatchDeviceSpaceModel() {}
}
