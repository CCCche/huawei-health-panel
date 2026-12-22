import gzip
import json
import math
import sqlite3
import tempfile
import unittest
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path

from db import open_health_db, upsert_batch
from ecg import classify_waveform, encode_waveform
from local_panel import import_snapshot, mcp_read, request


class TemperatureEcgTest(unittest.TestCase):
    def setUp(self):
        self.fixture_dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.fixture_dir.cleanup)
        self.directory = Path(self.fixture_dir.name)
        self.panel = self.directory / "panel.sqlite"
        self.start = datetime(2026, 11, 24, 12, tzinfo=timezone.utc)

    def get(self, route, query=""):
        code, mime, _, body = json.loads(request(self.panel, "/api/v1/dashboard/" + route, query))
        self.assertEqual(code, 200, body)
        return json.loads(body) if mime == "application/json" else body

    def test_daily_resting_heart_rate_is_only_from_the_selected_day(self):
        with closing(open_health_db(self.panel)) as conn:
            upsert_batch(conn, {"daily_summary": [
                {"date": "2026-11-24", "hr_rest": 57.5, "hr_avg": 69},
                {"date": "2026-11-25", "hr_avg": 70},
            ]})
        day = self.get("metric", "type=heart_rate&scope=D&end=2026-11-24")
        self.assertEqual(day["resting_hr"], 57.5)
        missing = self.get("metric", "type=heart_rate&scope=D&end=2026-11-25")
        self.assertIsNone(missing["resting_hr"])
        self.assertNotIn("resting_hr", self.get("metric", "type=heart_rate&scope=W"))

    def test_heart_rate_ecg_availability_is_independent_of_scope_and_selected_date(self):
        with closing(open_health_db(self.panel)) as conn:
            upsert_batch(conn, {"daily_summary": [{"date": "2026-11-24", "hr_rest": 58}]})
        day_query = "type=heart_rate&scope=D&end=2026-11-24"
        empty = self.get("metric", day_query)
        self.assertIs(empty["has_ecg"], False)
        self.assertIsNone(empty["latest_ecg"])

        with closing(open_health_db(self.panel)) as conn, conn:
            conn.execute("DROP TABLE ecg_records")
        self.assertIs(self.get("metric", day_query)["has_ecg"], False)

        old = self.start - timedelta(days=45)
        start_ms = int(old.timestamp() * 1000)
        with closing(open_health_db(self.panel)) as conn:
            upsert_batch(conn, {"ecg_records": [{
                "start_ms": start_ms, "end_ms": start_ms + 30000, "date": old.date().isoformat(),
                "start_iso": old.isoformat(), "classification": "合成测试记录",
            }]})
        for query in (day_query, "type=heart_rate&scope=W&end=2026-11-24"):
            with self.subTest(query=query):
                detail = self.get("metric", query)
                self.assertIs(detail["has_ecg"], True)
                self.assertEqual(detail["latest_ecg"]["start_ms"], start_ms)
                self.assertNotIn("waveform_mv", detail["latest_ecg"])

    def test_metric_display_names_use_chinese_titles(self):
        with closing(open_health_db(self.panel)) as conn:
            upsert_batch(conn, {"daily_summary": [{"date": "2026-11-24", "distance_m": 2800}]})
        for metric, title in {
            "distance": "距离", "hrv": "心率变异性", "spo2": "血氧饱和度",
            "vo2max": "最大摄氧量", "training_index": "训练指数", "running_index": "跑步指数",
        }.items():
            with self.subTest(metric=metric):
                detail = self.get("metric", f"type={metric}&scope=W&end=2026-11-24")
                self.assertEqual(detail["title"], title)
                self.assertNotRegex(detail.get("hero", {}).get("kicker", ""), r"[（(][A-Za-z]")

    def test_documented_body_temperature_survives_raw_snapshot_import(self):
        original = self.directory / "original.sqlite"
        start_ms = int(self.start.timestamp() * 1000)
        with closing(sqlite3.connect(original)) as conn, conn:
            conn.execute("CREATE TABLE sample_point_health (_id INTEGER PRIMARY KEY, type_id INTEGER, start_time INTEGER, value REAL, merged INTEGER, modified_time INTEGER)")
            conn.executemany("INSERT INTO sample_point_health VALUES (?, 2104, ?, ?, 0, ?)", [
                (1, start_ms, 36.4, start_ms),
                (2, start_ms + 60000, 37.2, start_ms + 60000),
                (3, start_ms + 120000, 368, start_ms + 120000),  # unverified scaling
            ])
        import_snapshot(original, self.panel, 0)
        day = self.get("metric", "type=body_temperature&scope=D")
        self.assertEqual(day["temperature_points"], [{"label": "12:00", "value": 36.4}, {"label": "12:01", "value": 37.2}])
        combined = self.get("metric", "type=temperature&scope=D")
        self.assertEqual([point["minute"] for point in combined["temperature_points"]], [720, 721])
        self.assertIsNone(combined["daily_wrist"])
        week = self.get("metric", "type=body_temperature&scope=W")
        self.assertEqual(week["temperature_points"][-1]["value"], 36.8)

    def _temperature_snapshot(self, rows):
        source = self.directory / "temperature-source.sqlite"
        with closing(sqlite3.connect(source)) as conn, conn:
            conn.execute("""
                CREATE TABLE IF NOT EXISTS sample_point_health (
                    type_id INTEGER, start_time INTEGER, value REAL, unit_id INTEGER,
                    merged INTEGER, sync_status INTEGER, modified_time INTEGER
                )
            """)
            conn.executemany("INSERT INTO sample_point_health VALUES (?,?,?,?,?,?,?)", rows)
        return source

    def test_plaintext_snapshot_imports_dictionary_temperatures_separately(self):
        pair = int(self.start.timestamp() * 1000)
        skin_only = pair + 86_400_000
        source = self._temperature_snapshot([
            (2104, pair, 36.0, 0, 0, 0, pair),
            (400011975, pair, 36.8, 0, 0, 0, pair),
            (400012430, pair, 32.1, 0, 0, 0, pair),
            (400012430, skin_only, 31.4, 0, 0, 0, skin_only),
            (400012430, skin_only + 1000, 32.9, 1, 0, 0, skin_only),  # unverified unit
            (400012430, skin_only + 2000, 321, 0, 0, 0, skin_only),   # unverified scaling
            (400011975, skin_only + 3000, 35.1, 0, 0, 2, skin_only),  # deleted record
        ])

        import_snapshot(source, self.panel, 0)
        both = self.get("metric", "type=temperature&scope=D&end=2026-11-24")
        self.assertEqual(both["temperature_points"], [
            {"minute": 720, "label": "12:00", "body": 36.8, "skin": 32.1},
        ])
        skin = self.get("metric", "type=temperature&scope=D&end=2026-11-25")
        self.assertEqual(skin["anchor_date"], "2026-11-25")
        self.assertEqual(skin["temperature_points"], [{"minute": 720, "label": "12:00", "skin": 31.4}])
        self.assertIsNone(skin["daily_body"])
        self.assertIsNone(skin["daily_wrist"])

    def test_next_incremental_import_backfills_temperature_from_old_source_rows(self):
        pair = int(self.start.timestamp() * 1000)
        later = pair + 5 * 86_400_000
        source = self._temperature_snapshot([(2104, later, 36.5, 0, 0, 0, later)])
        import_snapshot(source, self.panel, 0)
        with closing(open_health_db(self.panel)) as conn, conn:
            # Simulate a database created before these two dictionary types were imported.
            conn.execute("DELETE FROM sync_meta WHERE key = 'huawei_temperature_dictionary_v1'")
        self._temperature_snapshot([
            (400011975, pair, 36.8, 0, 0, 0, pair),
            (400012430, pair, 32.1, 0, 0, 0, pair),
        ])

        result = json.loads(import_snapshot(source, self.panel, 0))
        self.assertTrue(result["incremental"])
        import_snapshot(source, self.panel, 0)
        day = self.get("metric", "type=temperature&scope=D&end=2026-11-24")
        self.assertEqual(day["temperature_points"], [
            {"minute": 720, "label": "12:00", "body": 36.8, "skin": 32.1},
        ])

    def test_absolute_skin_temperature_does_not_become_an_overnight_deviation(self):
        today = self.start.date().isoformat()
        yesterday = (self.start.date() - timedelta(days=1)).isoformat()
        start_ms = int(self.start.timestamp() * 1000)
        with closing(open_health_db(self.panel)) as conn:
            upsert_batch(conn, {
                "daily_summary": [
                    {"date": yesterday, "skin_temp_baseline_delta": 0.3, "sleep_total_min": 430},
                    # A legacy sync wrote the absolute reading into the deviation too.
                    {"date": today, "temp_avg": 36.8, "skin_temp_baseline_delta": 32.1,
                     "sleep_total_min": 425},
                ],
                "vitals_points": [
                    {"metric": metric, "date": today, "ts_ms": start_ms,
                     "ts_iso": self.start.isoformat(), "value": value, "unit": "°C"}
                    for metric, value in (("skin_temperature", 32.1), ("body_temperature", 36.8))
                ],
            })

        day = self.get("metric", "type=temperature&scope=D")
        self.assertIsNone(day["daily_wrist"])
        self.assertEqual(day["temperature_points"], [
            {"minute": 720, "label": "12:00", "body": 36.8, "skin": 32.1},
        ])
        week = self.get("metric", "type=temperature&scope=W")["temperature_points"]
        self.assertEqual(week[-1]["skin"], 32.1)
        self.assertIsNone(week[-1]["wrist"])
        self.assertEqual(week[-2]["wrist"], 0.3)
        skin = self.get("metric", "type=skin_temperature_absolute&scope=D")
        self.assertEqual(skin["temperature_points"][0]["value"], 32.1)
        wrist = self.get("metric", "type=skin_temperature&scope=W")
        self.assertEqual(wrist["temperature_points"][-2]["value"], 0.3)
        self.assertIsNone(wrist["temperature_points"][-1]["value"])
        overview = self.get("overview")
        self.assertEqual(overview["latest_skin_temperature"], 32.1)
        self.assertIsNone(overview["latest_day"]["skin_temp_baseline_delta"])
        self.assertNotIn("skin_temperature", {item["metric"] for item in overview["overnight_vitals"]["items"]})

    def test_legacy_schema_and_normalized_ecg_with_explicit_millivolts(self):
        legacy = self.directory / "legacy.sqlite"
        with closing(open_health_db(legacy)) as conn:
            for column in ("temp_min", "temp_max", "temp_avg", "temp_last", "skin_temp_baseline_delta"):
                conn.execute(f"ALTER TABLE daily_summary DROP COLUMN {column}")
            conn.execute("DROP TABLE ecg_records")
            conn.commit()
        import_snapshot(legacy, self.panel, 0)
        self.assertEqual(self.get("ecg")["records"], [])
        start_ms = int(self.start.timestamp() * 1000)
        fixture = self.directory / "normalized.sqlite"
        samples = [
            sum(height * math.exp(-((i / 500 % 1 - center) ** 2) / (2 * width ** 2))
                for center, width, height in ((.12, .02, .12), (.25, .012, -.14), (.28, .013, 1.15),
                                              (.32, .013, -.21), (.52, .041, .31)))
            for i in range(15000)
        ]
        blob = encode_waveform(samples)
        self.assertLess(len(blob), 30000)
        with closing(open_health_db(fixture)) as conn:
            upsert_batch(conn, {
                "daily_summary": [{"date": (self.start.date() - timedelta(days=i)).isoformat(),
                                   "skin_temp_baseline_delta": .3 - i / 10, "sleep_total_min": 420}
                                  for i in range(6)],
                "ecg_records": [{
                    "start_ms": start_ms, "end_ms": start_ms + 30000, "date": "2026-11-24",
                    "start_iso": self.start.isoformat(), "classification": "合成测试记录", "avg_hr": 60,
                    "sample_rate_hz": 500, "duration_s": 30, "waveform_gz": blob,
                }],
            })
        import_snapshot(fixture, self.panel, 0)
        wrist = self.get("metric", "type=skin_temperature&scope=W")
        self.assertEqual(wrist["temperature_points"][-1]["value"], .3)
        self.assertIsNotNone(wrist["typical_band"])
        weekly = self.get("metric", "type=temperature&scope=W")
        self.assertEqual(weekly["temperature_points"][-1]["wrist"], .3)
        self.assertIsNone(weekly["temperature_points"][-1]["body"])
        self.assertIsNotNone(weekly["typical_band"])
        day = self.get("metric", "type=temperature&scope=D")
        self.assertEqual(day["daily_wrist"], .3)
        self.assertEqual(day["temperature_points"], [])
        vitals = self.get("overview")["overnight_vitals"]["items"]
        self.assertIn("skin_temperature", {item["metric"] for item in vitals})
        recent = self.get("ecg")["records"][0]
        self.assertIn("preview_mv", recent)
        self.assertNotIn("waveform_mv", recent)
        record = self.get("ecg", f"id={start_ms}")
        self.assertEqual(len(record["waveform_mv"]), 15000)
        self.assertLess(max(abs(a - b) for a, b in zip(samples, record["waveform_mv"])), .00051)
        self.assertEqual(record["analysis"]["type"], "sinus_rhythm")
        self.assertAlmostEqual(record["analysis"]["bpm"], 60, delta=2)
        csv = self.get("ecg.csv", f"id={start_ms}")
        self.assertEqual(len(csv.splitlines()), 15001)
        mcp = json.loads(mcp_read(self.panel, "get_ecg_records", "{}"))
        self.assertNotIn("waveform_mv", mcp["records"][0])

    def _synth_waveform(self, beat_times, hz=500, duration_s=30.0, pvc_indices=None):
        pvc_set = set(pvc_indices or ())
        n = int(round(duration_s * hz))
        out = [0.0] * n
        for b_idx, t_r in enumerate(beat_times):
            is_pvc = b_idx in pvc_set
            lo = max(0, int((t_r - 0.25) * hz))
            hi = min(n, int((t_r + 0.40) * hz))
            for idx in range(lo, hi):
                dt = idx / hz - t_r
                if is_pvc:
                    out[idx] += -1.35 * math.exp(-(dt ** 2) / (2 * 0.042 ** 2)) + 0.35 * math.exp(-((dt - 0.16) ** 2) / (2 * 0.045 ** 2))
                else:
                    out[idx] += (
                        0.12 * math.exp(-((dt + 0.16) ** 2) / (2 * 0.021 ** 2))
                        - 0.14 * math.exp(-((dt + 0.03) ** 2) / (2 * 0.012 ** 2))
                        + 1.15 * math.exp(-(dt ** 2) / (2 * 0.013 ** 2))
                        - 0.21 * math.exp(-((dt - 0.04) ** 2) / (2 * 0.013 ** 2))
                        + 0.31 * math.exp(-((dt - 0.24) ** 2) / (2 * 0.041 ** 2))
                    )
        return out

    def _regular_beats(self, period, duration_s=30.0, start=0.5):
        beats = []
        t = start
        while t < duration_s - 0.35:
            beats.append(t)
            t += period
        return beats

    def test_ecg_rhythm_classifier_categories(self):
        hz = 500
        sinus = self.get_cls(self._synth_waveform(self._regular_beats(0.82), hz))
        self.assertEqual(sinus["type"], "sinus_rhythm")
        self.assertTrue(70 <= sinus["bpm"] <= 76)

        brady = self.get_cls(self._synth_waveform(self._regular_beats(1.30), hz))
        self.assertEqual(brady["type"], "sinus_bradycardia")
        self.assertTrue(43 <= brady["bpm"] <= 49)

        tachy = self.get_cls(self._synth_waveform(self._regular_beats(0.50), hz))
        self.assertEqual(tachy["type"], "sinus_tachycardia")
        self.assertTrue(115 <= tachy["bpm"] <= 125)

        afib_rr = [0.56, 0.94, 0.62, 1.12, 0.58, 0.89, 0.53, 1.05, 0.68, 0.49, 0.97, 0.61, 1.16, 0.57,
                   0.84, 0.52, 1.09, 0.66, 0.91, 0.55, 1.02, 0.63, 0.87, 0.54, 1.07, 0.60, 0.95, 0.59]
        afib_beats = [0.45]
        for rr in afib_rr:
            if afib_beats[-1] + rr < 29.6:
                afib_beats.append(afib_beats[-1] + rr)
        afib = self.get_cls(self._synth_waveform(afib_beats, hz))
        self.assertEqual(afib["type"], "afib_suspected")

        pvc_rr = [0.80] * 35
        pvc_rr[8] = 0.50
        pvc_rr[9] = 1.10
        pvc_rr[20] = 0.50
        pvc_rr[21] = 1.10
        pvc_beats = [0.50]
        for rr in pvc_rr:
            if pvc_beats[-1] + rr < 29.6:
                pvc_beats.append(pvc_beats[-1] + rr)
        pvc = self.get_cls(self._synth_waveform(pvc_beats, hz, pvc_indices={9, 21}))
        self.assertEqual(pvc["type"], "premature_beat")
        self.assertIn("室性早搏", pvc["label"])
        self.assertGreaterEqual(pvc["premature_count"], 1)

        arr_beats = [0.50]
        idx = 0
        while arr_beats[-1] < 29.2:
            rr = 0.84 + 0.14 * math.sin(2.0 * math.pi * idx / 8.0)
            arr_beats.append(arr_beats[-1] + rr)
            idx += 1
        sa = self.get_cls(self._synth_waveform(arr_beats, hz))
        self.assertEqual(sa["type"], "sinus_arrhythmia")

        flat = self.get_cls([0.005 * math.sin(i * 0.05) for i in range(10000)])
        self.assertEqual(flat["type"], "poor_signal")

        short = self.get_cls([0.1] * 500)
        self.assertEqual(short["type"], "signal_too_short")

    def get_cls(self, samples, hz=500):
        return classify_waveform(samples, hz)

    def test_cycling_speed_curve_above_30kmh_and_non_running_biomechanics(self):
        start_ms = int(self.start.timestamp() * 1000)
        end_ms = start_ms + 590_000
        track_pts = [
            [start_ms + i * 10_000, 31.2304 + i * 0.00089932, 121.4737, 12.0, 142 + (i % 4), 85]
            for i in range(60)
        ]
        dyn = {
            "cadence_series": [[i * 30, 85] for i in range(10)],
            "posture_series": [[i * 30, 240, 50.0, 8.2] for i in range(10)],
        }
        swim_start_ms = end_ms + 600_000
        swim_end_ms = swim_start_ms + 600_000
        swim_splits = [
            {"sn": str(i + 1), "st": 60, "sd": 5000, "sp": 1200, "shr": 136 + i}
            for i in range(10)
        ]
        swim_hrs = [
            {"metric": "heart_rate", "ts_ms": swim_start_ms + i * 30_000, "date": "2026-11-24",
             "ts_iso": (self.start + timedelta(seconds=600 + i * 30)).isoformat(),
             "value": 135 + (i % 5), "unit": "bpm"}
            for i in range(20)
        ]
        ow_start_ms = swim_end_ms + 600_000
        ow_end_ms = ow_start_ms + 800_000
        ow_pts = [
            [ow_start_ms + i * 25_000, 31.2304 + i * 0.0001192, 121.4737, 0.0, 145 + (i % 5), 24]
            for i in range(33)
        ]
        fixture = self.directory / "cycling_swim.sqlite"
        with closing(open_health_db(fixture)) as conn:
            upsert_batch(conn, {
                "daily_summary": [
                    {"date": "2026-11-24", "sleep_total_min": 420},
                ],
                "workouts": [
                    {
                        "start_ms": start_ms,
                        "end_ms": end_ms,
                        "date": "2026-11-24",
                        "start_iso": self.start.isoformat(),
                        "end_iso": (self.start + timedelta(seconds=590)).isoformat(),
                        "duration_s": 590.0,
                        "sport_type_id": 259,
                        "sport_name": "户外骑行",
                        "distance_m": 5900.0,
                        "hr_avg": 143.0,
                        "pace_avg_s_per_km": 100.0,
                        "pace_best_s_per_km": 90.0,
                        "has_gps": 1,
                        "gps_point_count": len(track_pts),
                        "running_dynamics_json": json.dumps(dyn),
                        "track_points_gz": gzip.compress(json.dumps(track_pts).encode("utf-8")),
                    },
                    {
                        "start_ms": swim_start_ms,
                        "end_ms": swim_end_ms,
                        "date": "2026-11-24",
                        "start_iso": (self.start + timedelta(seconds=600)).isoformat(),
                        "end_iso": (self.start + timedelta(seconds=1200)).isoformat(),
                        "duration_s": 600.0,
                        "sport_type_id": 262,
                        "sport_name": "泳池游泳",
                        "distance_m": 500.0,
                        "hr_avg": 137.0,
                        "pace_avg_s_per_km": 1200.0,
                        "has_gps": 0,
                        "gps_point_count": 0,
                        "splits_json": json.dumps(swim_splits),
                        "running_dynamics_json": json.dumps(dyn),
                    },
                    {
                        "start_ms": ow_start_ms,
                        "end_ms": ow_end_ms,
                        "date": "2026-11-24",
                        "start_iso": (self.start + timedelta(seconds=1800)).isoformat(),
                        "end_iso": (self.start + timedelta(seconds=2600)).isoformat(),
                        "duration_s": 825.0,
                        "sport_type_id": 266,
                        "sport_name": "开放水域游泳",
                        "distance_m": 437.0,
                        "hr_avg": 147.0,
                        "pace_avg_s_per_km": 1887.8718,
                        "has_gps": 1,
                        "gps_point_count": len(ow_pts),
                        "track_points_gz": gzip.compress(json.dumps(ow_pts).encode("utf-8")),
                    },
                ],
                "vitals_points": swim_hrs,
            })
        import_snapshot(fixture, self.panel, 0)

        cycling = self.get("workout", f"id={start_ms}&max_points=100")
        speeds = [pt["speed_kmh"] for pt in cycling["gps_track"] if pt.get("speed_kmh") is not None]
        self.assertTrue(len(speeds) > 40)
        self.assertTrue(any(s > 34.0 for s in speeds))
        bio_c = cycling["biomechanics"]
        self.assertIn("km/h", bio_c["first_half_pace"])
        self.assertIn("km/h", bio_c["second_half_pace"])
        self.assertIn("km/h", bio_c["verdict"])
        labels_c = {row["label"] for row in bio_c["drift_rows"]}
        self.assertEqual(labels_c, {"心率漂移"})

        swim = self.get("workout", f"id={swim_start_ms}&max_points=100")
        bio_s = swim["biomechanics"]
        self.assertEqual(bio_s["first_half_pace"], "2'00\"/百米")
        self.assertEqual(bio_s["second_half_pace"], "2'00\"/百米")
        self.assertIn("/百米", bio_s["verdict"])
        self.assertNotIn("/km", bio_s["verdict"])
        labels_s = {row["label"] for row in bio_s["drift_rows"]}
        self.assertEqual(labels_s, {"心率漂移"})

        ow_swim = self.get("workout", f"id={ow_start_ms}&max_points=100")
        ow_paces_100 = [pt["pace_s_per_100m"] for pt in ow_swim["gps_track"] if pt.get("pace_s_per_100m") is not None]
        ow_paces_km = [pt["pace_s_per_km"] for pt in ow_swim["gps_track"] if pt.get("pace_s_per_km") is not None]
        self.assertGreater(len(ow_paces_100), 10)
        self.assertEqual(len(ow_paces_100), len(ow_paces_km))
        self.assertTrue(all(160.0 <= p <= 220.0 for p in ow_paces_100))
        bio_ow = ow_swim["biomechanics"]
        self.assertTrue(bio_ow["first_half_pace"].endswith("/百米"))
        self.assertTrue(bio_ow["second_half_pace"].endswith("/百米"))
        self.assertIn("/百米", bio_ow["verdict"])

        overview = self.get("overview", "days=7")
        rec_wos = overview.get("recent_workouts") or []
        self.assertTrue(len(rec_wos) >= 3)
        self.assertTrue(all("sport_type_id" in w for w in rec_wos))


if __name__ == "__main__":
    unittest.main()
