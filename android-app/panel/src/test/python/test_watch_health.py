from contextlib import closing
import base64
import datetime as dt
import gzip
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from db import open_health_db
from dashboard_api import get_day_detail, get_metric_detail, get_overview, get_workout_detail_full
from ecg import encode_waveform, get_record
from watch_health import MAX_SAMPLES, import_watch_health, watch_health_sync_state


def epoch_ms(year, month, day, hour, minute=0):
    return int(dt.datetime(year, month, day, hour, minute).timestamp() * 1000)


class WatchHealthImportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.database = str(Path(self.temp.name) / "panel.sqlite")
        self.day_0505 = epoch_ms(2026, 12, 19, 8, 5)
        self.day_0506 = self.day_0505 + 60_000
        self.day_start = epoch_ms(2026, 12, 19, 0, 1)
        self.sleep_light = epoch_ms(2026, 12, 18, 23, 0)
        self.sleep_deep = epoch_ms(2026, 12, 18, 23, 30)
        self.sleep_end = epoch_ms(2026, 12, 19, 0, 0)
        self.captured = epoch_ms(2026, 12, 19, 8, 10)
        self.payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "activity_samples": [
                {
                    "start_ms": self.day_0505,
                    "steps": 100,
                    "calories_mcal": 5000,
                    "distance_m": 80,
                    "heart_rate": 70,
                    "spo2": 98,
                },
                {
                    "start_ms": self.day_0506,
                    "steps": 50,
                    "calories_mcal": 3000,
                    "distance_m": 40,
                    "heart_rate": 80,
                    "spo2": 97,
                },
            ],
            "sleep_segments": [
                {
                    "start_ms": self.sleep_light,
                    "end_ms": self.sleep_deep,
                    "stage": "light",
                },
                {
                    "start_ms": self.sleep_deep,
                    "end_ms": self.sleep_end,
                    "stage": "deep",
                },
            ],
            "daily_totals": {
                "start_ms": self.day_start,
                "end_ms": self.day_0506,
                "steps": 300,
                "distance_m": 200,
                "calories_kcal": 12,
            },
            "stress_samples": [
                {
                    "start_ms": self.day_0505,
                    "end_ms": self.day_0505 + 60_000,
                    "score": 55,
                }
            ],
            "dictionary_samples": [
                {"metric": "hrv", "start_ms": self.day_0505, "value": 54},
                {
                    "metric": "skin_temperature",
                    "start_ms": self.day_0506,
                    "value": 32.1,
                },
                {
                    "metric": "body_temperature",
                    "start_ms": self.day_0506,
                    "value": 36.8,
                },
            ],
            "workouts": [
                {
                    "start_ms": self.day_0505,
                    "end_ms": self.day_0505 + 600_000,
                    "sport_type_id": 257,
                    "duration_s": 600,
                    "distance_m": 3200,
                    "calories_kcal": 123,
                    "steps": 4321,
                }
            ],
        }

    def tearDown(self):
        self.temp.cleanup()

    def test_imports_activity_vitals_and_sleep_into_hp_schema_idempotently(self):
        result = json.loads(import_watch_health(self.database, json.dumps(self.payload)))
        self.assertEqual(2, result["heart_samples"])
        self.assertEqual(2, result["oxygen_samples"])
        self.assertEqual(1, result["sleep_sessions"])
        self.assertEqual(1, result["stress_samples"])
        self.assertEqual(3, result["dictionary_samples"])
        self.assertEqual(1, result["hrv_samples"])
        self.assertEqual(1, result["wrist_temperature_samples"])
        self.assertEqual(1, result["body_temperature_samples"])
        self.assertEqual(1, result["workouts"])

        with closing(sqlite3.connect(self.database)) as connection:
            connection.row_factory = sqlite3.Row
            day = connection.execute(
                "SELECT * FROM daily_summary WHERE date = ?",
                (dt.datetime.fromtimestamp(self.day_0505 / 1000).date().isoformat(),),
            ).fetchone()
            self.assertEqual(300, day["steps"])
            self.assertEqual(200, day["distance_m"])
            self.assertEqual(12, day["calories_kcal"])
            self.assertEqual(70, day["hr_min"])
            self.assertEqual(80, day["hr_max"])
            self.assertEqual(75.0, day["hr_avg"])
            self.assertEqual(80, day["hr_last"])
            self.assertEqual(97, day["spo2_min"])
            self.assertEqual(98, day["spo2_max"])
            self.assertEqual(97.5, day["spo2_avg"])
            self.assertEqual(55, day["stress_min"])
            self.assertEqual(55, day["stress_max"])
            self.assertEqual(55, day["stress_avg"])
            self.assertEqual(1, day["stress_count"])
            self.assertEqual(54, day["hrv_avg"])
            self.assertIsNone(day["skin_temp_baseline_delta"])
            self.assertEqual(36.8, day["temp_avg"])
            self.assertEqual(60, day["sleep_total_min"])
            self.assertEqual(30, day["sleep_deep_min"])
            self.assertEqual(30, day["sleep_light_min"])

            sleep = connection.execute("SELECT * FROM sleep_sessions").fetchone()
            self.assertEqual("night", sleep["session_type"])
            self.assertEqual(60, sleep["total_sleep_min"])
            stages = json.loads(sleep["stages_json"])
            self.assertEqual(["light", "deep"], [row["stage"] for row in stages])

            metrics = dict(
                connection.execute(
                    "SELECT metric, COUNT(*) FROM vitals_points GROUP BY metric"
                ).fetchall()
            )
            self.assertEqual(
                {
                    "heart_rate": 2,
                    "spo2": 2,
                    "steps_hourly": 1,
                    "calories_hourly": 1,
                    "intensity_hourly": 1,
                    "stress": 1,
                    "hrv_rmssd": 1,
                    "skin_temperature": 1,
                    "body_temperature": 1,
                },
                metrics,
            )
            workout = connection.execute("SELECT * FROM workouts").fetchone()
            self.assertEqual("户外步行", workout["sport_name"])
            self.assertEqual(600, workout["duration_s"])
            self.assertEqual(3200, workout["distance_m"])
            self.assertEqual(123, workout["calories_kcal"])
            self.assertEqual(4321, workout["steps"])
            self.assertEqual(0, workout["has_gps"])

        import_watch_health(self.database, json.dumps(self.payload))
        with closing(sqlite3.connect(self.database)) as connection:
            self.assertEqual(
                1, connection.execute("SELECT COUNT(*) FROM sleep_sessions").fetchone()[0]
            )
            self.assertEqual(
                11, connection.execute("SELECT COUNT(*) FROM vitals_points").fetchone()[0]
            )
            self.assertEqual(1, connection.execute("SELECT COUNT(*) FROM workouts").fetchone()[0])

    def test_direct_watch_sources_are_visible_without_huawei_health_import(self):
        import_watch_health(self.database, json.dumps(self.payload))
        date_key = dt.datetime.fromtimestamp(self.day_0505 / 1000).date().isoformat()

        expected_points = {
            "heart_rate": {70.0, 80.0},
            "spo2": {97.0, 98.0},
            "hrv": {54.0},
            "body_temperature": {36.8},
            "steps": {150.0},
        }
        for metric, expected in expected_points.items():
            detail = get_metric_detail(self.database, metric, scope="D", end_date=date_key)
            self.assertFalse(detail.get("empty"), metric)
            points = detail.get("temperature_points") if metric == "body_temperature" else detail.get("source_points")
            values = {float(point["value"]) for point in points or []}
            self.assertTrue(expected <= values, (metric, values))

        sleep = get_metric_detail(self.database, "sleep", scope="D", end_date=date_key)
        self.assertFalse(sleep.get("empty"))
        self.assertIn("6", json.dumps(sleep, ensure_ascii=False))
        activity = get_metric_detail(self.database, "activity", scope="D", end_date=date_key)
        self.assertFalse(activity.get("empty"))
        self.assertEqual(300, activity["rings"]["steps"])

    def test_invalid_values_are_ignored_and_oversized_payload_is_rejected(self):
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "activity_samples": [
                {
                    "start_ms": self.day_0505,
                    "steps": 99999,
                    "heart_rate": 300,
                    "spo2": 10,
                },
                {
                    "start_ms": self.day_0506,
                    "heart_rate": 72,
                },
            ],
            "sleep_segments": [
                {
                    "start_ms": self.sleep_end,
                    "end_ms": self.sleep_light,
                    "stage": "deep",
                }
            ],
        }
        result = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(1, result["heart_samples"])
        self.assertEqual(0, result["oxygen_samples"])
        self.assertEqual(0, result["sleep_sessions"])

        oversized = dict(self.payload)
        oversized["activity_samples"] = [{}] * (MAX_SAMPLES + 1)
        with self.assertRaisesRegex(ValueError, "数量异常"):
            import_watch_health(self.database, json.dumps(oversized))

    def test_true_sleep_stages_and_summary_replace_classic_segments(self):
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "activity_samples": [],
            "sleep_segments": [
                {
                    "start_ms": self.sleep_light,
                    "end_ms": self.sleep_end,
                    "stage": "light",
                }
            ],
            "true_sleep_nights": [
                {
                    "start_ms": self.sleep_light,
                    "end_ms": self.sleep_end,
                    "sleep_score": 88,
                    "avg_heart_rate": 61,
                    "avg_spo2": 97,
                    "avg_hrv": 54,
                    "avg_breath_rate": 15,
                    "details": {
                        "efficiency": 91,
                        "latency_min": 12,
                        "snore_freq": 23,
                        "deep_part_score": 82,
                        "wake_count": 3,
                        "rdi": 4,
                        "bed_ms": self.sleep_light - 10 * 60_000,
                        "fall_asleep_ms": self.sleep_light,
                        "wakeup_ms": self.sleep_end,
                        "rising_ms": self.sleep_end + 5 * 60_000,
                    },
                    "stages": [
                        {
                            "start_ms": self.sleep_light,
                            "end_ms": self.sleep_deep,
                            "stage": "light",
                        },
                        {
                            "start_ms": self.sleep_deep,
                            "end_ms": self.sleep_end,
                            "stage": "deep",
                        },
                    ],
                }
            ],
        }
        result = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(1, result["sleep_sessions"])
        with closing(sqlite3.connect(self.database)) as connection:
            connection.row_factory = sqlite3.Row
            sleep = connection.execute("SELECT * FROM sleep_sessions").fetchone()
            self.assertEqual(88, sleep["sleep_score"])
            self.assertEqual(61, sleep["avg_hr"])
            self.assertEqual(54, sleep["avg_hrv"])
            self.assertEqual(15, sleep["avg_breath_rate"])
            self.assertEqual(12, sleep["sleep_latency_min"])
            self.assertEqual(23, sleep["snore_freq"])
            self.assertEqual(82, sleep["deep_part_score"])
            self.assertEqual(
                {
                    "efficiency": 91,
                    "latency_min": 12,
                    "snore_freq": 23,
                    "deep_part_score": 82,
                    "wake_count": 3,
                    "rdi": 4,
                    "bed_ms": self.sleep_light - 10 * 60_000,
                    "fall_asleep_ms": self.sleep_light,
                    "wakeup_ms": self.sleep_end,
                    "rising_ms": self.sleep_end + 5 * 60_000,
                },
                json.loads(sleep["watch_summary_json"]),
            )
            day = connection.execute("SELECT * FROM daily_summary").fetchone()
            self.assertEqual(60, day["sleep_total_min"])
            self.assertEqual(88, day["sleep_score"])
            self.assertEqual(61, day["sleep_avg_hr"])
            self.assertEqual(97, day["sleep_avg_spo2"])
            self.assertEqual(54, day["sleep_avg_hrv"])
            self.assertEqual(15, day["sleep_avg_breath_rate"])
            self.assertEqual(91, day["sleep_efficiency"])

    def test_osa_research_projection_backfills_existing_points_once(self):
        with closing(open_health_db(self.database)) as connection, connection:
            connection.executemany(
                """INSERT INTO vitals_points
                   (metric, ts_ms, date, ts_iso, value, unit, updated_at_ms)
                   VALUES ('osa_level', ?, ?, ?, ?, 'level', 1)""",
                [
                    (self.day_0505, "2026-12-19", "2026-12-19T08:05:00+08:00", 0),
                    (self.day_0506, "2026-12-19", "2026-12-19T08:06:00+08:00", 3),
                    (self.day_0506 + 60_000, "2026-12-19", "2026-12-19T08:07:00+08:00", 2.5),
                ],
            )
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "watch_checkpoint_key": "1" * 64,
            "watch_history_checks": {"osa": self.day_0506},
        }
        first = json.loads(import_watch_health(self.database, json.dumps(payload)))
        second = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(2, first["upserted"]["osa_backfilled"])
        self.assertEqual(0, second["upserted"]["osa_backfilled"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            self.assertEqual(
                [(self.day_0505, 0), (self.day_0506, 3)],
                [tuple(row) for row in connection.execute(
                    "SELECT start_ms, risk_code FROM sleep_apnea_results ORDER BY start_ms"
                )],
            )

    def test_ring_values_and_device_goals_are_imported_without_guessing(self):
        values = {
            "moderate_high_min": 31,
            "exercise_goal_min": 30,
            "active_goal_hours": 10,
            "ring_active_hours": 8,
            "step_goal": 8000,
            "calorie_goal_mcal": 420000,
        }
        result = json.loads(import_watch_health(self.database, json.dumps({
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "dictionary_samples": [
                {"metric": metric, "start_ms": self.day_start, "value": value}
                for metric, value in values.items()
            ],
        })))
        self.assertEqual(1, result["ring_days"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            row = connection.execute(
                """SELECT moderate_high_min, exercise_goal_min, active_goal_hours,
                          active_hours, step_goal, calorie_goal_kcal
                   FROM daily_summary WHERE date = '2026-12-19'"""
            ).fetchone()
            self.assertEqual((31, 30, 10, 8, 8000, 420.0), tuple(row))

    def test_jump_rope_average_does_not_count_as_a_synced_cadence_series(self):
        start = self.day_0505
        result = json.loads(import_watch_health(self.database, json.dumps({
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "workouts": [{
                "start_ms": start,
                "end_ms": start + 90_000,
                "sport_type_id": 283,
                "duration_s": 90,
                "steps": 210,
            }],
        })))
        self.assertEqual(0, result["workout_cadence_samples"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            row = connection.execute("SELECT * FROM workouts").fetchone()
            self.assertEqual(140, row["cadence_avg_spm"])
            self.assertNotIn("cadence_series", json.loads(row["running_dynamics_json"]))

    def test_workout_pace_cadence_and_elevation_are_preserved(self):
        start, end = self.day_0505, self.day_0505 + 600_000
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "workouts": [{
                "start_ms": start,
                "end_ms": end,
                "sport_type_id": 258,
                "duration_s": 600,
                "distance_m": 3045,
                "steps": 4000,
                "splits": [
                    {"sp": 300, "sd": 104500, "sw": 4500},
                    {"sp": 360, "sd": 200000, "sw": 10000},
                ],
                "cadence_samples": [
                    {"start_ms": start + 5_000, "spm": 168},
                    {"start_ms": start + 10_000, "spm": 176},
                ],
                "elevation_gain_m": 12.5,
                "elevation_loss_m": 8.5,
                "min_alti_m": 34.5,
                "max_alti_m": 47.0,
                "gps_points": [
                    [start + 5_000, 31.0, 121.0, 34.5],
                    [start + 10_000, 31.0001, 121.0001, 47.0],
                ],
            }],
        }
        result = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(1, result["workout_cadence_samples"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            row = connection.execute("SELECT * FROM workouts").fetchone()
            self.assertEqual(341.4, row["pace_avg_s_per_km"])
            self.assertEqual(300, row["pace_best_s_per_km"])
            self.assertEqual(172, row["cadence_avg_spm"])
            self.assertEqual(176, row["cadence_best_spm"])
            self.assertEqual(12.5, row["elevation_gain_m"])
            self.assertEqual(8.5, row["elevation_loss_m"])
            self.assertEqual(34.5, row["min_alti_m"])
            self.assertEqual(47.0, row["max_alti_m"])
            self.assertEqual(2, len(json.loads(row["splits_json"])))
            self.assertEqual(
                [[5.0, 168], [10.0, 176]],
                json.loads(row["running_dynamics_json"])["cadence_series"],
            )
            track = json.loads(gzip.decompress(row["track_points_gz"]))
            self.assertEqual([34.5, 47.0], [point[3] for point in track])

    def test_glance_report_projects_standard_vitals_and_keeps_whitelisted_fields(self):
        result = json.loads(import_watch_health(self.database, json.dumps({
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured + 3_600_000,
            "watch_checkpoint_key": "1" * 64,
            "watch_history_checks": {"glance_report_details_v4": self.captured},
            "glance_reports": [{
                "start_ms": self.day_0505,
                "fields": {
                    "averageHeartRate": 72,
                    "heartRateVariability": 44,
                    "bloodOxygen": 98,
                    "pressure": 31,
                    "heartType": 2,
                    "heartResult": 1,
                    "arrhythmiaTotal": 3,
                    "arrhythmiaRule": 1,
                    "arrhythmiaAfPrem": 0,
                    "arrhythmiaAfAtrial": 0,
                    "sleepApneaGrade": 2,
                    "systolicPressure": 120.5,
                    "diastolicPressure": 80,
                    "bpheartRate": 71,
                },
                "timestamps": {
                    "hrvTimestamp": self.day_0505 - 60_000,
                    "sleepApneaTimestamp": self.day_0505 - 120_000,
                },
            }],
        })))
        self.assertEqual(1, result["glance_reports"])
        self.assertEqual(1, result["upserted"]["glance_heart_rate"])
        self.assertEqual(1, result["upserted"]["glance_hrv"])
        self.assertEqual(1, result["upserted"]["glance_spo2"])
        self.assertEqual(1, result["upserted"]["glance_stress"])
        self.assertEqual(1, result["upserted"]["glance_blood_pressure"])
        self.assertEqual(1, result["upserted"]["glance_arrhythmia"])
        self.assertEqual(1, result["upserted"]["glance_sleep_apnea"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            report = connection.execute("SELECT * FROM glance_reports").fetchone()
            self.assertEqual(2, json.loads(report["fields_json"])["heartType"])
            self.assertEqual(3, json.loads(report["fields_json"])["arrhythmiaTotal"])
            points = {
                (metric, timestamp): (value, unit)
                for metric, timestamp, value, unit in connection.execute(
                    "SELECT metric, ts_ms, value, unit FROM vitals_points"
                )
            }
            self.assertEqual((72.0, "次/分"), points[("heart_rate", self.day_0505)])
            self.assertEqual((98.0, "%"), points[("spo2", self.day_0505)])
            self.assertEqual((31.0, "level"), points[("stress", self.day_0505)])
            self.assertEqual((44.0, "ms"), points[("hrv_rmssd", self.day_0505 - 60_000)])
            self.assertEqual((120.5, "mmHg"), points[("blood_pressure_systolic", self.day_0505)])
            self.assertEqual((80.0, "mmHg"), points[("blood_pressure_diastolic", self.day_0505)])
            self.assertEqual((2.0, "level"), points[("osa_level", self.day_0505 - 120_000)])
            self.assertEqual(1, connection.execute("SELECT COUNT(*) FROM sleep_apnea_results").fetchone()[0])
            day = connection.execute("SELECT hr_avg, spo2_avg, stress_avg, hrv_avg FROM daily_summary").fetchone()
            self.assertEqual((72.0, 98.0, 31.0, 44.0), tuple(day))
        detail = get_day_detail(self.database, "2026-12-19")
        self.assertEqual(2, detail["glance_reports"][0]["fields"]["heartType"])
        self.assertEqual(self.day_0505 - 60_000,
                         detail["glance_reports"][0]["timestamps"]["hrvTimestamp"])

    def test_sleep_views_ignore_a_saved_fragment_inside_the_complete_night(self):
        fragment_start = self.sleep_light + 5 * 60_000
        fragment_end = self.sleep_deep + 5 * 60_000
        nap_start = self.sleep_end + 2 * 3600_000
        import_watch_health(self.database, json.dumps({
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "sleep_segments": [
                {"start_ms": fragment_start, "end_ms": fragment_end, "stage": "light"},
                {"start_ms": nap_start, "end_ms": nap_start + 20 * 60_000, "stage": "nap"},
            ],
        }))
        import_watch_health(self.database, json.dumps({
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "true_sleep_nights": [{
                "start_ms": self.sleep_light,
                "end_ms": self.sleep_end,
                "sleep_score": 88,
                "stages": [
                    {"start_ms": self.sleep_light, "end_ms": self.sleep_deep, "stage": "light"},
                    {"start_ms": self.sleep_deep, "end_ms": self.sleep_end, "stage": "deep"},
                ],
            }],
        }))

        overview = get_overview(self.database)
        self.assertEqual(60, overview["latest_night_sleep"]["total_sleep_min"])
        self.assertEqual(self.sleep_light, overview["latest_night_sleep"]["start_ms"])
        day = get_day_detail(self.database, overview["latest_night_sleep"]["date"])
        self.assertCountEqual(["night", "nap"], [s["session_type"] for s in day["sleep_sessions"]])

        detail = get_metric_detail(self.database, "sleep", "D")["sleep_detail"]
        self.assertEqual(60, detail["total_min"])
        self.assertEqual(20, detail["nap_min"])
        self.assertEqual(
            [(self.sleep_light, self.sleep_deep), (self.sleep_deep, self.sleep_end)],
            [(s["start_ms"], s["end_ms"]) for s in detail["stages"]],
        )
        with closing(sqlite3.connect(self.database)) as connection:
            self.assertEqual(3, connection.execute("SELECT count(*) FROM sleep_sessions").fetchone()[0])

    def test_explicit_nap_does_not_add_to_night_total_or_receive_its_score(self):
        nap_end = self.sleep_end + 20 * 60_000
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "true_sleep_nights": [{
                "start_ms": self.sleep_light,
                "end_ms": nap_end,
                "sleep_score": 88,
                "stages": [
                    {"start_ms": self.sleep_light, "end_ms": self.sleep_end, "stage": "light"},
                    {"start_ms": self.sleep_end, "end_ms": nap_end, "stage": "nap"},
                ],
            }],
        }
        import_watch_health(self.database, json.dumps(payload))
        detail = get_metric_detail(self.database, "sleep", "D")["sleep_detail"]
        self.assertEqual(60, detail["total_min"])
        self.assertEqual(20, detail["nap_min"])
        self.assertEqual(20, detail["naps"][0]["duration_min"])
        self.assertEqual(self.sleep_end, detail["end_ms"])
        with closing(sqlite3.connect(self.database)) as connection:
            self.assertEqual(
                [("night", 60.0, 88.0), ("nap", 20.0, None)],
                connection.execute(
                    "SELECT session_type, total_sleep_min, sleep_score FROM sleep_sessions ORDER BY start_ms"
                ).fetchall(),
            )

    def test_partial_watch_totals_and_nap_preserve_imported_day(self):
        with closing(open_health_db(self.database)) as con, con:
            con.execute("""INSERT INTO daily_summary
                (date, steps, distance_m, calories_kcal, sleep_total_min, sleep_rem_min, updated_at_ms)
                VALUES ('2026-12-19', 8000, 4500, 320, 420, 80, 0)""")
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "watch_checkpoint_key": "1" * 64,
            "watch_history_checks": {"activity_backfill": self.day_0505},
            "daily_totals": {"start_ms": self.day_start, "steps": 12, "distance_m": 0},
            "activity_samples": [{"start_ms": self.day_0505, "steps": 20, "calories_mcal": 1000}],
            "sleep_segments": [{"start_ms": self.day_start, "end_ms": self.day_start + 1200000, "stage": "nap"}],
        }
        for _ in range(2):
            import_watch_health(self.database, json.dumps(payload))
        with closing(sqlite3.connect(self.database)) as con:
            self.assertEqual((8000, 4500, 320, 420, 80, 20), con.execute("""
                SELECT steps, distance_m, calories_kcal, sleep_total_min, sleep_rem_min,
                sleep_nap_min FROM daily_summary""").fetchone())
        state = json.loads(watch_health_sync_state(self.database, "1" * 64, self.captured))
        self.assertEqual(self.day_0505, state["checks"]["activity_backfill"])

    def test_backfill_cursor_is_saved_with_history_and_cannot_move_forward(self):
        key = "a" * 64
        stream = "activity_backfill_oldest_v2"
        def sync(start, heart_rate):
            import_watch_health(self.database, json.dumps({
                "source": "watch_independent_v1",
                "captured_at_ms": self.captured,
                "watch_checkpoint_key": key,
                "watch_history_checks": {stream: start},
                "activity_samples": [{"start_ms": start, "heart_rate": heart_rate}],
            }))
        sync(self.day_0506, 70)
        sync(self.day_0505, 69)
        sync(self.day_0506, 70)
        state = json.loads(watch_health_sync_state(self.database, key, self.captured))
        self.assertEqual(self.day_0505, state["checks"][stream])
        with closing(sqlite3.connect(self.database)) as con:
            self.assertEqual([(69.0,), (70.0,)], con.execute(
                "SELECT value FROM vitals_points WHERE metric='heart_rate' ORDER BY ts_ms"
            ).fetchall())

    def test_incremental_minutes_and_vitals_update_without_erasing_the_day(self):
        key = "1" * 64
        base = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "watch_checkpoint_key": key,
        }
        first = dict(base, activity_samples=[
            {"start_ms": self.day_0505, "steps": 10, "calories_mcal": 1000, "heart_rate": 60},
        ], watch_history_checks={"activity": self.day_0505, "true_sleep": self.sleep_end})
        delta = dict(base, activity_samples=[
            {"start_ms": self.day_0506, "steps": 20, "calories_mcal": 2000, "heart_rate": 80},
        ], watch_history_checks={"activity": self.day_0506})
        import_watch_health(self.database, json.dumps(first))
        import_watch_health(self.database, json.dumps(delta))
        import_watch_health(self.database, json.dumps(delta))
        import_watch_health(self.database, json.dumps(dict(base, stress_samples=[
            {"start_ms": self.day_0506, "end_ms": self.day_0506 + 1000, "score": 42}
        ])))
        state = json.loads(watch_health_sync_state(self.database, key, self.captured))
        self.assertEqual({"activity": self.day_0506, "true_sleep": self.sleep_end}, state["checks"])
        self.assertEqual({}, json.loads(watch_health_sync_state(self.database, "2" * 64, self.captured))["checks"])
        with closing(sqlite3.connect(self.database)) as connection:
            self.assertEqual((30, 3.0, 120, 60.0, 70.0, 80.0, 80.0), connection.execute(
                "SELECT steps, calories_kcal, active_duration_s, hr_min, hr_avg, hr_max, hr_last FROM daily_summary"
            ).fetchone())
            self.assertEqual(30, connection.execute(
                "SELECT value FROM vitals_points WHERE metric = 'steps_hourly'"
            ).fetchone()[0])

    def test_checkpoint_and_points_are_saved_atomically(self):
        with closing(open_health_db(self.database)) as connection, connection:
            connection.execute("""
                CREATE TRIGGER fail_checkpoint BEFORE INSERT ON watch_sync_checkpoints
                BEGIN SELECT RAISE(ABORT, 'checkpoint write failure'); END
            """)
        key = "1" * 64
        with self.assertRaises(sqlite3.IntegrityError):
            import_watch_health(self.database, json.dumps({
                "source": "watch_independent_v1",
                "captured_at_ms": self.captured,
                "watch_checkpoint_key": key,
                "watch_history_checks": {"activity": self.day_0505},
                "activity_samples": [{"start_ms": self.day_0505, "steps": 1, "heart_rate": 60}],
            }))
        with closing(open_health_db(self.database, readonly=True)) as connection:
            for table in ("watch_sync_checkpoints", "watch_activity_minutes", "vitals_points"):
                self.assertEqual(0, connection.execute(f"SELECT count(*) FROM {table}").fetchone()[0])

    def test_real_rest_and_exercise_are_not_inferred_from_steps_or_heart_rate(self):
        base = {"source": "watch_independent_v1", "captured_at_ms": self.captured}
        sample = {"start_ms": self.captured - 60000, "steps": 150, "heart_rate": 105}
        def summary():
            with closing(open_health_db(self.database)) as con:
                return tuple(con.execute("select hr_rest, moderate_high_min from daily_summary").fetchone())
        import_watch_health(self.database, json.dumps(dict(base, activity_samples=[sample])))
        self.assertEqual((None, None), summary())
        active = dict(sample, exercise_intensity=1)
        for _ in range(2):
            import_watch_health(self.database, json.dumps(dict(base, activity_samples=[
                active, dict(active, start_ms=self.captured, exercise_intensity=0)])))
        self.assertEqual((None, 1), summary())
        ring = {"metric": "moderate_high_min", "start_ms": self.captured - 120000, "value": 0}
        import_watch_health(self.database, json.dumps(dict(base, activity_samples=[
            dict(sample, resting_hr=55)], dictionary_samples=[ring])))
        self.assertEqual((55, 0), summary())
        import_watch_health(self.database, json.dumps(dict(base, activity_samples=[
            dict(sample, start_ms=self.captured - 120000, resting_hr=62)],
            dictionary_samples=[dict(ring, value=21)])))
        self.assertEqual((55, 21), summary())

    def test_new_intervals_are_not_hidden_by_an_earlier_zero_ring(self):
        base = {"source": "watch_independent_v1", "captured_at_ms": self.captured}
        ring = {"metric": "moderate_high_min", "start_ms": self.day_start, "value": 0}
        def sync(**fields):
            import_watch_health(self.database, json.dumps(dict(base, **fields)))
            with closing(open_health_db(self.database)) as con:
                return con.execute("select moderate_high_min from daily_summary").fetchone()[0]
        self.assertEqual(0, sync(dictionary_samples=[ring]))
        active = {"start_ms": self.captured + 60_000, "exercise_intensity": 1}
        base["captured_at_ms"] += 600_000
        self.assertEqual(1, sync(activity_samples=[active, active]))
        self.assertEqual(3, sync(dictionary_samples=[dict(ring, value=3)], activity_samples=[active]))

    def test_upsert_counts_use_valid_unique_metric_keys_including_replays(self):
        sample = {"start_ms": self.day_0505, "end_ms": self.day_0506, "status": 1, "valence": 12}
        active = {"start_ms": self.day_0505, "exercise_intensity": 1}
        payload = json.dumps({
            "source": "watch_independent_v1", "captured_at_ms": self.captured,
            "emotion_samples": [sample, sample, dict(sample, status=8, arousal=200)],
            "activity_samples": [active, active],
        })
        for _ in range(2):
            stored = json.loads(import_watch_health(self.database, payload))["upserted"]
            self.assertEqual(1, stored["emotion_status"])
            self.assertEqual(1, stored["emotion_valence"])
            self.assertNotIn("emotion_arousal", stored)
            self.assertEqual(1, stored["exercise_intensity"])

    def test_watch_emotion_dictionary_records_keep_their_own_status_and_scores(self):
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "emotion_samples": [
                {
                    "start_ms": self.day_0505,
                    "end_ms": self.day_0505 + 300_000,
                    "status": 3,
                    "valence": 76.5,
                    "arousal": 41.25,
                },
                {
                    "start_ms": self.day_0506,
                    "end_ms": self.day_0506 + 240_000,
                    "status": 1,
                    "valence": 18.0,
                    "arousal": 72.5,
                },
            ],
        }
        result = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(2, result["emotion_samples"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            rows = connection.execute(
                """SELECT metric, value FROM vitals_points
                   WHERE metric LIKE 'emotion_%' ORDER BY metric, ts_ms"""
            ).fetchall()
            self.assertEqual(
                [
                    ("emotion_arousal", 41.25),
                    ("emotion_arousal", 72.5),
                    ("emotion_status", 3.0),
                    ("emotion_status", 1.0),
                    ("emotion_valence", 76.5),
                    ("emotion_valence", 18.0),
                ],
                [tuple(row) for row in rows],
            )
            summary = connection.execute(
                """SELECT emotion_total_count, emotion_pleasant_count,
                          emotion_peace_count, emotion_unpleasant_count
                   FROM daily_summary WHERE emotion_total_count > 0"""
            ).fetchone()
            self.assertEqual((2, 1, 0, 1), tuple(summary))
            day = connection.execute(
                "SELECT date FROM vitals_points WHERE metric = 'emotion_status' LIMIT 1"
            ).fetchone()[0]
        detail = get_metric_detail(self.database, "stress", "D", end_date=day)
        self.assertEqual({"total": 2, "pleasant": 1, "peace": 0, "unpleasant": 1},
                         detail["emotion"])

    def test_basic_sleep_refresh_cannot_replace_saved_science_sleep_at_the_same_start(self):
        base = {"source": "watch_independent_v1", "captured_at_ms": self.captured}
        import_watch_health(self.database, json.dumps(dict(base, true_sleep_nights=[{
            "start_ms": self.sleep_light,
            "end_ms": self.sleep_end,
            "sleep_score": 85,
            "stages": [{"start_ms": self.sleep_light, "end_ms": self.sleep_end, "stage": "rem"}],
        }])))
        import_watch_health(self.database, json.dumps(dict(base, sleep_segments=[{
            "start_ms": self.sleep_light, "end_ms": self.sleep_deep, "stage": "light",
        }])))
        with closing(open_health_db(self.database, readonly=True)) as connection:
            row = connection.execute(
                "SELECT end_ms, total_sleep_min, rem_min, sleep_score FROM sleep_sessions"
            ).fetchone()
            self.assertEqual((self.sleep_end, 60.0, 60.0, 85.0), tuple(row))

    def test_workout_heart_cache_requires_complete_saved_samples_for_the_current_device(self):
        key = "1" * 64
        start, end = self.day_0505, self.day_0505 + 120_000
        workout = {
            "start_ms": start, "end_ms": end, "sport_type_id": 257,
            "duration_s": 120, "heart_rate_samples": [{"start_ms": start, "bpm": 90}],
        }
        base = {"source": "watch_independent_v1", "captured_at_ms": self.captured, "watch_checkpoint_key": key}
        import_watch_health(self.database, json.dumps(dict(base, workouts=[workout])))
        self.assertEqual([], json.loads(watch_health_sync_state(self.database, key, self.captured))["saved_workout_heart"])
        complete = dict(workout, heart_rate_complete=True)
        import_watch_health(self.database, json.dumps(dict(base, workouts=[complete])))
        self.assertEqual([[start, end]], json.loads(watch_health_sync_state(self.database, key, self.captured))["saved_workout_heart"])
        self.assertEqual([], json.loads(watch_health_sync_state(self.database, "2" * 64, self.captured))["saved_workout_heart"])

    def test_pending_workout_survives_summary_checkpoint_and_resumes_only_missing_details(self):
        key = "1" * 64
        start = self.captured - 3 * 86_400_000
        end = start + 120_000
        partial = {
            "start_ms": start, "end_ms": end, "number": 12, "page_count": 3,
            "next_page": 2, "needs_gps": True, "retry_at_ms": self.captured, "failures": 0,
        }
        base = {"source": "watch_independent_v1", "captured_at_ms": self.captured, "watch_checkpoint_key": key}
        workout = {"start_ms": start, "end_ms": end, "sport_type_id": 257, "duration_s": 120}
        import_watch_health(self.database, json.dumps(dict(
            base, watch_workout_backlog=[partial], watch_history_checks={"workout": self.captured},
            workouts=[dict(workout, heart_rate_samples=[{"start_ms": start, "bpm": 80}])],
        )))
        state = json.loads(watch_health_sync_state(self.database, key, self.captured + 600_000))
        self.assertEqual(self.captured, state["checks"]["workout"])
        self.assertEqual(2, state["workout_backlog"][0]["next_page"])
        self.assertTrue(state["workout_backlog"][0]["needs_gps"])
        state_other = json.loads(watch_health_sync_state(self.database, "2" * 64, self.captured + 600_000))
        self.assertEqual([], state_other["workout_backlog"])
        import_watch_health(self.database, json.dumps(dict(
            base, watch_workout_backlog=[dict(partial, next_page=3, needs_gps=False)],
            workouts=[dict(workout, heart_rate_complete=True,
                           heart_rate_samples=[{"start_ms": start + 60_000, "bpm": 120}],
                           gps_points=[[start, 35.0, 109.0], [end, 35.001, 109.001]])],
        )))
        state = json.loads(watch_health_sync_state(self.database, key, self.captured + 600_000))
        self.assertEqual([], state["workout_backlog"])
        self.assertEqual([[start, end]], state["saved_workout_heart"])
        self.assertEqual([[start, end]], state["saved_gps"])
        with closing(open_health_db(self.database, readonly=True)) as connection:
            row = connection.execute("SELECT hr_min, hr_avg, hr_max, has_gps FROM workouts").fetchone()
            self.assertEqual((80.0, 100.0, 120.0, 1), tuple(row))

    def test_workout_heart_rate_populates_details_and_survives_summary_refresh(self):
        start = self.day_0505
        end = start + 120_000
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "activity_samples": [],
            "workouts": [
                {
                    "start_ms": start,
                    "end_ms": end,
                    "sport_type_id": 257,
                    "duration_s": 120,
                    "distance_m": 180,
                    "calories_kcal": 12,
                    "steps": 200,
                    "heart_rate_samples": [
                        {"start_ms": start + 10_000, "bpm": 96},
                        {"start_ms": start + 25_000, "bpm": 110},
                        {"start_ms": start + 40_000, "bpm": 120},
                        {"start_ms": start + 45_000, "bpm": 300},
                        {"start_ms": end + 5_000, "bpm": 130},
                    ],
                    "gps_points": [
                        [start + 5_000, 31.0, 121.0],
                        [start + 15_000, 31.0001, 121.0001],
                        [start + 30_000, 31.0002, 121.0002],
                        [start + 40_000, 100.0, 121.0],
                    ],
                }
            ],
        }
        result = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(1, result["workouts"])
        self.assertEqual(3, result["workout_heart_rate_samples"])
        self.assertEqual(3, result["workout_gps_points"])

        with closing(sqlite3.connect(self.database)) as connection:
            connection.row_factory = sqlite3.Row
            workout = connection.execute("SELECT * FROM workouts").fetchone()
            self.assertEqual(96, workout["hr_min"])
            self.assertEqual(108.7, workout["hr_avg"])
            self.assertEqual(120, workout["hr_max"])
            self.assertEqual(1, workout["has_gps"])
            self.assertEqual(3, workout["gps_point_count"])
            track_points = json.loads(gzip.decompress(workout["track_points_gz"]))
            self.assertEqual(
                [
                    [start + 5_000, 31.0, 121.0, None, None, None],
                    [start + 15_000, 31.0001, 121.0001, None, None, None],
                    [start + 30_000, 31.0002, 121.0002, None, None, None],
                ],
                track_points,
            )
            self.assertEqual(
                [96, 110, 120],
                [
                    int(row[0])
                    for row in connection.execute(
                        "SELECT value FROM vitals_points "
                        "WHERE metric='heart_rate' ORDER BY ts_ms"
                    )
                ],
            )
            day = connection.execute("SELECT * FROM daily_summary").fetchone()
            self.assertEqual(96, day["hr_min"])
            self.assertEqual(108.7, day["hr_avg"])
            self.assertEqual(120, day["hr_max"])
            self.assertEqual(120, day["hr_last"])

        detail = get_workout_detail_full(self.database, start, max_points=100)
        self.assertEqual(3, len(detail["hr_series"]))
        self.assertEqual([96, 110, 120], [point["hr"] for point in detail["hr_series"]])
        self.assertEqual(3, len(detail["gps_track"]))
        self.assertEqual(31.0, detail["gps_track"][0]["lat"])
        self.assertEqual(121.0, detail["gps_track"][0]["lon"])
        self.assertTrue(detail["has_gps"])

        import_watch_health(self.database, json.dumps(payload))
        payload["workouts"][0].pop("heart_rate_samples")
        payload["workouts"][0].pop("gps_points")
        import_watch_health(self.database, json.dumps(payload))
        with closing(sqlite3.connect(self.database)) as connection:
            connection.row_factory = sqlite3.Row
            self.assertEqual(
                3,
                connection.execute(
                    "SELECT COUNT(*) FROM vitals_points WHERE metric='heart_rate'"
                ).fetchone()[0],
            )
            workout = connection.execute("SELECT * FROM workouts").fetchone()
            self.assertEqual(96, workout["hr_min"])
            self.assertEqual(108.7, workout["hr_avg"])
            self.assertEqual(120, workout["hr_max"])
            self.assertEqual(1, workout["has_gps"])
            self.assertEqual(3, workout["gps_point_count"])
            self.assertEqual(
                track_points,
                json.loads(gzip.decompress(workout["track_points_gz"])),
            )

    def test_imports_compressed_ecg_and_keeps_it_across_idempotent_syncs(self):
        start = self.day_0505
        payload = {
            "source": "watch_independent_v1",
            "captured_at_ms": self.captured,
            "ecg_records": [
                {
                    "start_ms": start,
                    "end_ms": start + 30_000,
                    "avg_hr": 72,
                    "sample_rate_hz": 500,
                    "duration_s": 30,
                    "classification_code": 1,
                    "source_version": "1.2.3",
                    "waveform_gz_b64": base64.b64encode(
                        encode_waveform([1.0] * 15_000)
                    ).decode("ascii"),
                },
                {
                    "start_ms": start + 60_000,
                    "end_ms": start + 90_000,
                    "avg_hr": 70,
                    "classification_code": 3,
                    "source_version": "1.2.3",
                    "waveform_gz_b64": "not-base64",
                },
            ],
        }
        result = json.loads(import_watch_health(self.database, json.dumps(payload)))
        self.assertEqual(1, result["ecg_records"])
        record = get_record(self.database, start)
        self.assertEqual(72, record["avg_hr"])
        self.assertEqual(1, record["classification_code"])
        self.assertEqual(15_000, len(record["waveform_mv"]))
        self.assertEqual(1.0, record["waveform_mv"][0])
        with closing(sqlite3.connect(self.database)) as connection:
            meta = connection.execute("SELECT meta_json FROM ecg_records").fetchone()[0]
        self.assertIn("watch_independent_ecg_v0", meta)

        import_watch_health(self.database, json.dumps(payload))
        with closing(sqlite3.connect(self.database)) as connection:
            self.assertEqual(
                1,
                connection.execute("SELECT COUNT(*) FROM ecg_records").fetchone()[0],
            )


if __name__ == "__main__":
    unittest.main()
