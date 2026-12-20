package xyz.orachen.health.panel.xposed;

import java.lang.reflect.Field;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extracts only safe, user-facing alarm fields from Clock's internal occurrence description. */
final class ClockAlarmText {
    static final String DEFAULT_TITLE = "手机闹钟";
    static final int DEFAULT_SNOOZE_MINUTES = 5;

    private static final Pattern LABEL = Pattern.compile("mLabel='([^']*)'");
    private static final Pattern SNOOZE = Pattern.compile("mSnoozeTime=(\\d+)");

    private ClockAlarmText() {}

    static String title(Object occurrence) {
        try {
            Object model = alarmModel(occurrence);
            if (model != null) {
                Field label = model.getClass().getField("j");
                if (label.getType() == String.class) {
                    Object value = label.get(model);
                    if (value instanceof String) return safeTitle((String) value);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Fall through to the older text-compatible path.
        }
        return titleFromDump(occurrence == null ? null : occurrence.toString());
    }

    static String titleFromDump(String dump) {
        if (dump == null) return DEFAULT_TITLE;
        Matcher matcher = LABEL.matcher(dump);
        if (!matcher.find()) return DEFAULT_TITLE;
        return safeTitle(matcher.group(1));
    }

    private static String safeTitle(String raw) {
        return safeLabel(raw, DEFAULT_TITLE);
    }

    static String safeLabel(String raw, String fallback) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || value.length() > 64 ||
                value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 ||
                value.startsWith("content://") || value.startsWith("file://") ||
                value.contains("://") || value.contains("mAlert=") ||
                value.contains("mRingAbsolutePath=")) {
            return fallback;
        }
        return value;
    }

    static int snoozeMinutes(Object occurrence) {
        try {
            Object model = alarmModel(occurrence);
            if (model != null) {
                Field minutes = model.getClass().getField("D");
                if (minutes.getType() == int.class) {
                    return validSnooze(minutes.getInt(model));
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Fall through to the textual compatibility path.
        }
        return snoozeMinutesFromDump(occurrence == null ? null : occurrence.toString());
    }

    static int snoozeMinutesFromDump(String dump) {
        if (dump == null) return DEFAULT_SNOOZE_MINUTES;
        Matcher matcher = SNOOZE.matcher(dump);
        if (!matcher.find()) return DEFAULT_SNOOZE_MINUTES;
        try {
            return validSnooze(Integer.parseInt(matcher.group(1)));
        } catch (NumberFormatException invalid) {
            return DEFAULT_SNOOZE_MINUTES;
        }
    }

    private static Object alarmModel(Object occurrence) throws ReflectiveOperationException {
        if (occurrence == null) return null;
        Field model = occurrence.getClass().getField("q");
        if (model.getType().isPrimitive() || model.getType() == String.class) return null;
        return model.get(occurrence);
    }

    private static int validSnooze(int minutes) {
        return minutes >= 1 && minutes <= 60 ? minutes : DEFAULT_SNOOZE_MINUTES;
    }
}
