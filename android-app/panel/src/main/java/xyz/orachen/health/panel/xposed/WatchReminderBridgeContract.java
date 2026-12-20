package xyz.orachen.health.panel.xposed;

/** Shared constants between HP and the optional ColorOS reminder LSPosed hooks. */
public final class WatchReminderBridgeContract {
    public static final String METHOD_RING = "ring";
    public static final String METHOD_CLOSE = "close";
    public static final String METHOD_LIVE_SYNC = "live_sync";
    public static final String METHOD_LIVE_UPSERT = "live_upsert";

    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_KEY = "key";
    public static final String EXTRA_POSTED = "posted";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_SNOOZE_MINUTES = "snoozeMinutes";
    public static final String EXTRA_OPERATION = "operation";
    public static final String EXTRA_KIND = "kind";
    public static final String EXTRA_LIVE_CARDS = "liveCards";
    public static final String EXTRA_LIVE_KEY = "liveKey";
    public static final String EXTRA_LIVE_PACKAGE = "livePackage";
    public static final String EXTRA_LIVE_TITLE = "liveTitle";
    public static final String EXTRA_LIVE_TEXT = "liveText";
    public static final String EXTRA_LIVE_CAPSULE_TITLE = "liveCapsuleTitle";
    public static final String EXTRA_LIVE_CAPSULE_CONTENT = "liveCapsuleContent";
    public static final String EXTRA_LIVE_EVENT = "liveEvent";
    public static final String EXTRA_LIVE_PROGRESS = "liveProgress";

    public static final String OPERATION_SNOOZE = "SNOOZE";
    public static final String OPERATION_DISMISS = "DISMISS";
    public static final String KIND_ALARM = "alarm";
    public static final String KIND_TIMER = "timer";
    public static final String KIND_CALENDAR = "calendar";

    private WatchReminderBridgeContract() {}

    public static String action(String modulePackage) {
        return modulePackage + ".action.CLOCK_REMINDER_ACTION";
    }
}
