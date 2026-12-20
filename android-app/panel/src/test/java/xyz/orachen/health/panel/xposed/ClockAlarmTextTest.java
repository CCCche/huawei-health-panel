package xyz.orachen.health.panel.xposed;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ClockAlarmTextTest {
    private static final String SAMPLE =
            "AlarmSchedule{mId=936, mAlarmState=1, mAlarmId=17, mAlarm=Alarm{mId=17, " +
                    "mLabel=' 示例提醒 ', mAlert=content://media/internal/audio/media/215?" +
                    "title=ringtone_035&canonical=1, mRingName='默认铃声, mSnoozeTime=10, " +
                    "mRingAbsolutePath=/data/oplus/multimedia/ringtones/ringtone_035.ogg}}";

    @Test
    public void extractsCustomLabelAndConfiguredSnoozeOnly() {
        assertEquals("示例提醒", ClockAlarmText.titleFromDump(SAMPLE));
        assertEquals(10, ClockAlarmText.snoozeMinutesFromDump(SAMPLE));
    }

    @Test
    public void readsPublicClockModelFieldsEvenWhenOccurrenceTextIsRedacted() {
        FakeOccurrence occurrence = new FakeOccurrence();
        occurrence.q = new FakeAlarm();
        assertEquals("示例提醒", ClockAlarmText.title(occurrence));
        assertEquals(8, ClockAlarmText.snoozeMinutes(occurrence));
    }

    @Test
    public void timerLabelsUseASafeFallbackWithoutInternalClockText() {
        assertEquals("示例提醒", ClockAlarmText.safeLabel(" 示例提醒 ", "倒计时"));
        assertEquals("倒计时", ClockAlarmText.safeLabel("content://media/timer", "倒计时"));
        assertEquals("倒计时", ClockAlarmText.safeLabel("", "倒计时"));
    }

    @Test
    public void blankOrUnsafeInternalTextFallsBackToPhoneAlarm() {
        assertEquals(
                ClockAlarmText.DEFAULT_TITLE,
                ClockAlarmText.titleFromDump("Alarm{mLabel='', mAlert=content://media/internal}"));
        assertEquals(
                ClockAlarmText.DEFAULT_TITLE,
                ClockAlarmText.titleFromDump(
                        "Alarm{mLabel='content://media/internal/audio/media/215'}"));
        assertEquals(
                ClockAlarmText.DEFAULT_TITLE,
                ClockAlarmText.titleFromDump("Alarm{mLabel='line1\nline2'}"));
        assertEquals(ClockAlarmText.DEFAULT_TITLE, ClockAlarmText.titleFromDump(null));
        assertEquals(
                ClockAlarmText.DEFAULT_SNOOZE_MINUTES,
                ClockAlarmText.snoozeMinutesFromDump("Alarm{mSnoozeTime=999}"));
    }

    public static final class FakeOccurrence {
        public FakeAlarm q;

        @Override
        public String toString() {
            return "redacted";
        }
    }

    public static final class FakeAlarm {
        public String j = "示例提醒";
        public int D = 8;
    }
}
