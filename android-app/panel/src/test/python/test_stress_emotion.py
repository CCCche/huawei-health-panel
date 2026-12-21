import json
import tempfile
import unittest
from contextlib import closing
from datetime import date, datetime, time, timedelta
from pathlib import Path

from dashboard_api import TZ_PLUS8, _build_emotion_rhythm
from db import open_health_db, upsert_batch
from local_panel import request


class StressDetailTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory()
        self.addCleanup(fixture.cleanup)
        self.db = Path(fixture.name) / "panel.sqlite"
        self.end = date(2026, 12, 4)

    def point(self, metric, offset, hour, minute, value):
        day = self.end + timedelta(days=offset)
        stamp = datetime.combine(day, time(hour, minute), TZ_PLUS8)
        return {
            "date": day.isoformat(),
            "ts_ms": int(stamp.timestamp() * 1000),
            "ts_iso": stamp.isoformat(),
            "metric": metric,
            "value": value,
            "unit": "level" if metric == "emotion_status" else "score",
        }

    def seed(self, day_stress, points=()):
        days = [
            {"date": (self.end + timedelta(days=offset)).isoformat(), "stress_avg": stress}
            for offset, stress in day_stress.items()
        ]
        with closing(open_health_db(self.db)) as con:
            upsert_batch(con, {"daily_summary": days, "vitals_points": points})

    def detail(self, scope):
        code, _, _, body = json.loads(request(self.db, "/api/v1/dashboard/metric",
                                              f"type=stress&scope={scope}&end={self.end}"))
        self.assertEqual(code, 200, body)
        return json.loads(body)

    def assert_load(self, data, labels, values):
        self.assertNotIn("records", data)
        self.assertNotIn("sub_metrics", data)
        self.assertEqual(len(data["highlights"]), 1)
        highlight = data["highlights"][0]
        self.assertEqual(highlight["title"], "压力负荷水平")
        self.assertNotIn("badge", highlight)
        self.assertNotIn("insight", highlight)
        self.assertEqual([bar["label"] for bar in highlight["bars"]], labels)
        self.assertEqual([bar["pct"] for bar in highlight["bars"]], values)

    def test_day_raw_samples_and_fixed_load_scale(self):
        self.seed({-8: 100, -7: 20, -1: 40, 0: 42}, [
            self.point("stress", 0, 8, 25, 46),
            self.point("stress", 0, 8, 5, 32),
            self.point("emotion_status", 0, 0, 4, 3),
            self.point("emotion_status", 0, 5, 10, 1),
            self.point("emotion_status", 0, 8, 12, 2),
            self.point("emotion_status", 0, 8, 14, 4),
        ])
        data = self.detail("D")
        self.assert_load(data, ["当日均值", "近 7 天均值"], [39, 30])
        self.assertEqual(data["stress_average"], 39)
        self.assertTrue(data["hourly_available"])
        self.assertEqual(data["stress_latest"], {"minute": 505, "time": "08:25", "value": 46})
        self.assertEqual([point["time"] for point in data["stress_points"]], ["08:05", "08:25"])
        self.assertEqual(data["buckets"][8]["avg"], 39)
        self.assertEqual(data["emotion_points"], [
            {"minute": 4, "time": "00:04", "value": 3},
            {"minute": 310, "time": "05:10", "value": 1},
            {"minute": 492, "time": "08:12", "value": 2},
        ])
        self.assertEqual(data["emotion"], {"total": 3, "pleasant": 1, "peace": 1, "unpleasant": 1})

    def test_load_clamps_both_ends_and_supports_summary_only_snapshots(self):
        self.seed({-1: 125, 0: -5})
        with closing(open_health_db(self.db)) as con, con:
            con.execute("UPDATE daily_summary SET emotion_pleasant_count = 3, emotion_peace_count = 1 WHERE date = ?",
                        (self.end.isoformat(),))
        data = self.detail("D")
        self.assert_load(data, ["当日均值", "近 7 天均值"], [0, 100])
        self.assertIsNone(data["stress_latest"])
        self.assertFalse(data["hourly_available"])
        self.assertEqual(data["emotion_points"], [])
        self.assertEqual(data["emotion"]["total"], 4)
        self.assertIsNone(data["emotion_rhythm_30d"]["most_pleasant"])

    def test_period_buckets_and_rhythm_cutoff_are_independent_of_scope(self):
        self.seed({-30: 16, -8: 32, -6: 62, 0: 38, 1: 80}, [
            self.point("emotion_status", offset, 14, 12, value)
            for offset, value in [(-30, 1), (-29, 1), (-6, 3), (-2, 2), (0, 2), (1, 1)]
        ])
        day_rhythm = self.detail("D")["emotion_rhythm_30d"]
        self.assertEqual(day_rhythm["days"], 30)
        self.assertEqual(day_rhythm["sample_count"], 4)
        self.assertEqual(day_rhythm["hourly"][14]["unpleasant"], 1)
        for scope, bucket_count, emotion_count in [("W", 7, 3), ("M", 30, 4), ("6M", 26, 5), ("Y", 12, 5)]:
            with self.subTest(scope=scope):
                data = self.detail(scope)
                self.assertEqual(data["emotion_rhythm_30d"], day_rhythm)
                self.assertEqual(len(data["buckets"]), bucket_count)
                self.assertEqual(sum(bucket["emotion"]["total"] for bucket in data["buckets"]), emotion_count)
                self.assertEqual(data["emotion"]["total"], emotion_count)
        week = self.detail("W")
        self.assert_load(week, ["本期均值", "上期均值"], [50, 32])
        self.assertEqual(week["buckets"][-3]["emotion"]["peace"], 1)
        self.assertIsNone(week["buckets"][-3]["avg"])


class EmotionRhythmTest(unittest.TestCase):
    def rhythm(self, *samples):
        hourly = [dict(pleasant=0, peace=0, unpleasant=0, total=0) for _ in range(24)]
        for hour, pleasant, peace, unpleasant in samples:
            hourly[hour].update(pleasant=pleasant, peace=peace, unpleasant=unpleasant,
                                total=pleasant + peace + unpleasant)
        return _build_emotion_rhythm(hourly)

    def test_typical_distribution(self):
        result = self.rhythm((9, 0, 30, 1), (14, 8, 1, 0), (15, 9, 0, 0), (19, 0, 2, 7), (20, 0, 1, 8))
        self.assertEqual(result["most_pleasant"]["label"], "14:00–16:00")
        self.assertEqual(result["most_pleasant"]["ratio_pct"], 94.4)
        self.assertEqual(result["most_unpleasant"]["label"], "19:00–21:00")
        self.assertEqual(result["most_unpleasant"]["sample_count"], 18)

    def test_midnight_window_and_distinct_negative_window(self):
        result = self.rhythm((23, 5, 0, 1), (0, 6, 0, 1), (8, 0, 4, 1))
        self.assertEqual(result["most_pleasant"]["label"], "23:00–01:00")
        self.assertNotEqual(result["most_unpleasant"]["start_hour"], 23)
        self.assertEqual(len(result["hourly"]), 24)

    def test_sample_threshold_filters_isolated_reading_and_has_sparse_fallback(self):
        result = self.rhythm((4, 1, 0, 0), (12, 4, 16, 0), (18, 0, 800, 0))
        self.assertEqual(result["most_pleasant"]["count"], 4)
        self.assertEqual(result["most_pleasant"]["sample_count"], 20)
        self.assertIsNone(result["most_unpleasant"])
        sparse = self.rhythm((4, 1, 0, 0))
        self.assertEqual(sparse["most_pleasant"]["sample_count"], 1)
        self.assertIsNone(sparse["most_unpleasant"])
        self.assertIsNone(self.rhythm()["most_pleasant"])


if __name__ == "__main__":
    unittest.main()
