import json
import tempfile
import unittest
from contextlib import closing
from datetime import datetime
from pathlib import Path

from dashboard_api import get_metric_detail
from db import open_health_db


def timestamp_ms(iso):
    return int(datetime.fromisoformat(iso).timestamp() * 1000)


class SleepScheduleTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory()
        self.addCleanup(fixture.cleanup)
        self.db = Path(fixture.name) / "panel.sqlite"

    def seed_night(self, stages, asleep, wake, total_min):
        start, end = stages[0][1], stages[-1][2]
        date = wake[:10]
        stages_json = json.dumps([
            {"stage": stage, "start_ms": timestamp_ms(left), "end_ms": timestamp_ms(right)}
            for stage, left, right in stages
        ])
        with closing(open_health_db(self.db)) as con, con:
            con.execute(
                """INSERT INTO daily_summary
                       (date, sleep_total_min, sleep_fall_asleep_iso, sleep_wakeup_iso, updated_at_ms)
                   VALUES (?, ?, ?, ?, 0)""",
                (date, total_min, asleep, wake),
            )
            con.execute(
                """INSERT INTO sleep_sessions
                       (start_ms, end_ms, date, start_iso, end_iso, session_type, total_sleep_min,
                        deep_min, light_min, rem_min, awake_min, nap_min, stages_json, updated_at_ms)
                   VALUES (?, ?, ?, ?, ?, 'night', ?, 0, 0, 0, 0, 0, ?, 0)""",
                (timestamp_ms(start), timestamp_ms(end), date, start, end, total_min, stages_json),
            )

    def assert_segments(self, date, bed_h, wake_h, expected):
        for scope in ("W", "M"):
            with self.subTest(scope=scope):
                data = get_metric_detail(self.db, "sleep", scope=scope, end_date=date)
                bucket = next(bucket for bucket in data["buckets"] if bucket["key"] == date)
                self.assertEqual((bucket["bed_h"], bucket["wake_h"]), (bed_h, wake_h))
                self.assertEqual(bucket["stage_segs"], expected)
                for _, start, end in bucket["stage_segs"]:
                    self.assertTrue(bed_h <= start < end <= wake_h)

    def test_97_minutes_awake_before_sleep_do_not_wrap_to_next_day(self):
        start = "2026-12-03T01:25:00+08:00"
        asleep = "2026-12-03T03:02:00+08:00"
        awake = "2026-12-03T06:00:00+08:00"
        resume = "2026-12-03T06:05:00+08:00"
        wake = "2026-12-03T10:18:00+08:00"
        self.seed_night([
            ("awake", start, asleep), ("light", asleep, awake),
            ("awake", awake, resume), ("deep", resume, wake),
        ], asleep, wake, 431)

        self.assert_segments("2026-12-03", 27.03, 34.3, [
            ["l", 27.03, 30.0], ["a", 30.0, 30.08], ["d", 30.08, 34.3],
        ])

    def test_cross_midnight_with_stages_overlapping_both_window_edges(self):
        start = "2026-12-02T23:20:00+08:00"
        asleep = "2026-12-02T23:30:00+08:00"
        deep = "2026-12-03T00:30:00+08:00"
        wake = "2026-12-03T07:00:00+08:00"
        end = "2026-12-03T07:10:00+08:00"
        self.seed_night([("light", start, deep), ("deep", deep, end)], asleep, wake, 450)

        self.assert_segments("2026-12-03", 23.5, 31.0, [
            ["l", 23.5, 24.5], ["d", 24.5, 31.0],
        ])
