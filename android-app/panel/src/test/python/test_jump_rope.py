import datetime as dt
import gzip
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from dashboard_api import get_overview, get_workout_detail_full, get_workouts_list
from db import open_health_db, upsert_batch
from health_import import extract_workouts
from watch_health import import_watch_health


class JumpRopeAdaptationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.panel_db = Path(self.temp.name) / "panel.sqlite"
        self.source_db = Path(self.temp.name) / "hihealth.sqlite"
        self.tz = dt.timezone(dt.timedelta(hours=8))
        self.start_ms = 1798355528000
        self.end_ms = 1798355615000

    def tearDown(self):
        self.temp.cleanup()

    def _create_source_db_with_jump_rope(self):
        con = sqlite3.connect(self.source_db)
        con.execute(
            """
            CREATE TABLE sample_sequence (
                start_time INTEGER,
                end_time INTEGER,
                type_id INTEGER,
                sub_type_id INTEGER,
                meta_data TEXT,
                data BLOB,
                merged INTEGER,
                modified_time INTEGER
            );
            """
        )
        meta = {
            "avgHeartRate": 91,
            "maxHeartRate": 96,
            "minHeartRate": 86,
            "avgStepRate": 130,
            "bestStepRate": 11,
            "sportType": 283,
            "totalCalories": 5000,
            "totalDistance": 0,
            "totalSteps": 178,
            "totalTime": 82000,
            "mExtendTrackDataMap": {
                "skipNum": "178",
                "skipSpeed": "130",
                "maxSkippingTimes": "99",
                "stumblingRope": "2",
                "activeCalorie": "3000",
            },
            "wearSportData": {
                "load_peak": 12,
                "etraining_effect": 15,
                "anaerobic_exercise_etraining_effect": 8,
                "recovery_time": 360,
            },
        }
        seq_lines = [
            f"tp=h-r;k={self.start_ms + 10000};v=90;",
            f"tp=h-r;k={self.start_ms + 15000};v=89;",
            f"tp=h-r;k={self.start_ms + 20000};v=96;",
            f"tp=scp;k={self.start_ms + 5000};v=0;",
            f"tp=scp;k={self.start_ms + 10000};v=168;",
            f"tp=scp;k={self.start_ms + 15000};v=149;",
            f"tp=scp;k={self.start_ms + 20000};v=132;",
            f"tp=r-r-h;k={self.end_ms};v=94;",
            f"tp=r-r-h;k={self.end_ms + 60000};v=84;",
            f"tp=r-r-h;k={self.end_ms + 120000};v=80;",
        ]
        blob = gzip.compress("\n".join(seq_lines).encode("utf-8"))
        con.execute(
            "INSERT INTO sample_sequence VALUES (?, ?, 30001, 283, ?, ?, 0, ?)",
            (self.start_ms, self.end_ms, json.dumps(meta), blob, self.end_ms),
        )
        con.commit()
        con.close()

    def test_database_sync_jump_rope_full_pipeline(self):
        self._create_source_db_with_jump_rope()
        src = sqlite3.connect(self.source_db)
        src.row_factory = sqlite3.Row
        workouts, _ = extract_workouts(src, self.tz, self.end_ms, True, None, None)
        src.close()

        self.assertEqual(len(workouts), 1)
        wo = workouts[0]
        self.assertEqual(wo["sport_type_id"], 283)
        self.assertEqual(wo["sport_name"], "跳绳")
        self.assertEqual(wo["steps"], 178)
        self.assertEqual(wo["cadence_avg_spm"], 130.0)
        self.assertEqual(wo["cadence_best_spm"], 168.0)

        con = open_health_db(self.panel_db)
        upsert_batch(con, {"workouts": workouts, "synced_at_ms": self.end_ms})
        con.close()

        detail = get_workout_detail_full(self.panel_db, self.start_ms)
        self.assertEqual(detail["sport_name"], "跳绳")
        self.assertEqual(detail["jump_rope"]["skip_num"], 178)
        self.assertEqual(detail["jump_rope"]["avg_speed"], 130.0)
        self.assertEqual(detail["jump_rope"]["max_speed"], 168.0)
        self.assertEqual(detail["jump_rope"]["max_skipping_times"], 99)
        self.assertEqual(detail["jump_rope"]["stumbling_rope"], 2)
        self.assertEqual(detail["jump_rope"]["active_calories_kcal"], 3.0)
        self.assertEqual(len(detail["cadence_series"]), 3)
        self.assertEqual(len(detail["hr_series"]), 3)
        self.assertEqual(len(detail["hr_zones"]), 5)
        self.assertEqual([r["target"] for r in detail["recovery"]], [0, 60, 120])
        self.assertEqual([r["hr"] for r in detail["recovery"]], [94, 84, 80])
        self.assertEqual([r["hr"] for r in detail["recovery_series"]], [94, 84, 80])
        self.assertEqual([r["offset_s"] for r in detail["recovery_series"]], [0.0, 60.0, 120.0])

    def test_bluetooth_sync_jump_rope_and_merge_preserves_db_fields(self):
        # Step 1: Import rich DB sync record first
        self._create_source_db_with_jump_rope()
        src = sqlite3.connect(self.source_db)
        src.row_factory = sqlite3.Row
        workouts, _ = extract_workouts(src, self.tz, self.end_ms, True, None, None)
        src.close()
        con = open_health_db(self.panel_db)
        upsert_batch(con, {"workouts": workouts, "synced_at_ms": self.end_ms})
        con.close()

        # Step 2: Import Bluetooth sync for the same workout (without max_skipping_times / stumbling_rope)
        bt_payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.end_ms + 5000,
            "workouts": [
                {
                    "start_ms": self.start_ms,
                    "end_ms": self.end_ms,
                    "sport_type_id": 283,
                    "duration_s": 82,
                    "distance_m": 0,
                    "calories_kcal": 5,
                    "steps": 178,
                    "heart_rate_complete": True,
                    "heart_rate_samples": [
                        {"start_ms": self.start_ms + 10000, "bpm": 90},
                        {"start_ms": self.start_ms + 15000, "bpm": 89},
                        {"start_ms": self.start_ms + 20000, "bpm": 96},
                    ],
                }
            ],
        }
        res = json.loads(import_watch_health(str(self.panel_db), json.dumps(bt_payload)))
        self.assertEqual(res["workouts"], 1)

        # DB-only jump rope fields must still be preserved!
        detail = get_workout_detail_full(self.panel_db, self.start_ms)
        self.assertEqual(detail["jump_rope"]["max_skipping_times"], 99)
        self.assertEqual(detail["jump_rope"]["stumbling_rope"], 2)
        self.assertEqual(detail["jump_rope"]["max_speed"], 168.0)
        self.assertEqual(len(detail["cadence_series"]), 3)

    def test_bluetooth_only_jump_rope_and_legacy_name_migration(self):
        bt_start = self.start_ms - 3600_000
        bt_end = bt_start + 90_000
        bt_payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": bt_end + 1000,
            "workouts": [
                {
                    "start_ms": bt_start,
                    "end_ms": bt_end,
                    "sport_type_id": 283,
                    "duration_s": 90,
                    "distance_m": 0,
                    "calories_kcal": 8,
                    "steps": 210,
                    "max_skipping_times": 99,
                    "stumbling_rope": 2,
                    "training_load": 15,
                    "aerobic_te": 1.8,
                    "anaerobic_te": 0.7,
                    "recovery_time_min": 360,
                    "recovery_heart_rates": [
                        [bt_end, 130],
                        [bt_end + 60_000, 108],
                        [bt_end + 120_000, 96],
                    ],
                    "heart_rate_complete": True,
                    "heart_rate_samples": [
                        {"start_ms": bt_start + 10000, "bpm": 115},
                        {"start_ms": bt_start + 45000, "bpm": 135},
                    ],
                    "cadence_samples": [
                        {"start_ms": bt_start + 10000, "spm": 135},
                        {"start_ms": bt_start + 45000, "spm": 152},
                    ],
                }
            ],
        }
        import_watch_health(str(self.panel_db), json.dumps(bt_payload))
        detail = get_workout_detail_full(self.panel_db, bt_start)
        self.assertEqual(detail["sport_name"], "跳绳")
        self.assertEqual(detail["jump_rope"]["skip_num"], 210)
        self.assertEqual(detail["jump_rope"]["avg_speed"], 140.0)
        self.assertEqual(detail["jump_rope"]["max_speed"], 152.0)
        self.assertEqual(detail["jump_rope"]["max_skipping_times"], 99)
        self.assertEqual(detail["jump_rope"]["stumbling_rope"], 2)
        self.assertEqual(detail["training_metrics"]["training_load"], 15)
        self.assertEqual(detail["training_metrics"]["aerobic_te"], 1.8)
        self.assertEqual([r["hr"] for r in detail["recovery"]], [130, 108, 96])
        self.assertEqual([r["hr"] for r in detail["recovery_series"]], [130, 108, 96])
        self.assertEqual(len(detail["cadence_series"]), 2)
        self.assertEqual(len(detail["hr_series"]), 2)

        # Simulate legacy mislabeled row and verify open_health_db migrates it
        con = sqlite3.connect(self.panel_db)
        con.execute("UPDATE workouts SET sport_name = '自由训练' WHERE start_ms = ?", (bt_start,))
        con.commit()
        con.close()

        con = open_health_db(self.panel_db)
        con.close()
        listed = get_workouts_list(self.panel_db, sport="跳绳")
        self.assertEqual(listed["count"], 1)
        self.assertEqual(listed["workouts"][0]["sport_name"], "跳绳")


if __name__ == "__main__":
    unittest.main()
