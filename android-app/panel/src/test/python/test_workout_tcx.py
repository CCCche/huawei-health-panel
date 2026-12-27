import gzip
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile

from db import open_health_db
import local_panel
from workout_tcx_export import NS_TCX, build_activity_tcx, export_workouts_tcx_zip


class WorkoutTcxExportTest(unittest.TestCase):
    def test_outdoor_points_sorted_deduped_and_hr_value(self):
        row = {
            "start_ms": 1767000000000,
            "end_ms": 1767000060000,
            "duration_s": 60.0,
            "sport_name": "户外跑步",
            "distance_m": 500.0,
            "calories_kcal": 65.4,
            "hr_avg": 145.2,
            "hr_max": 170,
        }
        t = 1767000000000
        pts = [
            (t + 2000, 30.2, 120.1, 15.0, 150, 175),
            (t + 1000, 0.0, 0.0, 12.0, 149, 174),
            (t + 1000, 30.3, 120.2, 99.0, 180, 199),
        ]
        xml_bytes = build_activity_tcx(row, pts)
        root = ET.fromstring(xml_bytes)
        ns = "{%s}" % NS_TCX
        act = root.find(f"{ns}Activities/{ns}Activity")
        self.assertEqual("Running", act.attrib["Sport"])
        self.assertEqual("户外跑步", act.find(f"{ns}Notes").text)
        lap = act.find(f"{ns}Lap")
        lap_tags = [c.tag.replace(ns, "") for c in lap]
        self.assertEqual(lap_tags, sorted(
            lap_tags,
            key=lambda x: ["TotalTimeSeconds", "DistanceMeters", "MaximumSpeed", "Calories",
                           "AverageHeartRateBpm", "MaximumHeartRateBpm", "Intensity", "Cadence",
                           "TriggerMethod", "Track"].index(x),
        ))
        trackpoints = lap.findall(f"{ns}Track/{ns}Trackpoint")
        self.assertEqual(2, len(trackpoints))
        # (0, 0) must never be emitted as a Position
        self.assertIsNone(trackpoints[0].find(f"{ns}Position"))
        self.assertIsNotNone(trackpoints[1].find(f"{ns}Position"))
        hr = trackpoints[0].find(f"{ns}HeartRateBpm/{ns}Value")
        self.assertEqual("149", hr.text)

    def test_indoor_without_track_writes_summary_only_and_maps_bike(self):
        row = {
            "start_ms": 1767000000000,
            "end_ms": 1767000180000,
            "duration_s": 180.0,
            "sport_name": "室内骑行",
            "distance_m": 0,
            "calories_kcal": None,
        }
        root = ET.fromstring(build_activity_tcx(row, None))
        ns = "{%s}" % NS_TCX
        act = root.find(f"{ns}Activities/{ns}Activity")
        self.assertEqual("Biking", act.attrib["Sport"])
        lap = act.find(f"{ns}Lap")
        self.assertIsNone(lap.find(f"{ns}Track"))
        self.assertEqual("180.0", lap.find(f"{ns}TotalTimeSeconds").text)

    def test_indoor_dynamics_series_builds_trackpoints_without_position(self):
        start_ms = 1767000000000
        row = {
            "start_ms": start_ms,
            "end_ms": start_ms + 120_000,
            "duration_s": 120.0,
            "sport_name": "室内跑步",
            "distance_m": 400.0,
            "calories_kcal": 40.0,
            "running_dynamics_json": json.dumps({
                "hr_series": [[0, 128], [10, 142]],
                "cadence_series": [[0, 170], [10, 176]],
            }),
        }
        root = ET.fromstring(build_activity_tcx(row, None))
        ns = "{%s}" % NS_TCX
        tps = root.findall(f"{ns}Activities/{ns}Activity/{ns}Lap/{ns}Track/{ns}Trackpoint")
        self.assertEqual(2, len(tps))
        for tp in tps:
            self.assertIsNone(tp.find(f"{ns}Position"))
        self.assertEqual("128", tps[0].find(f"{ns}HeartRateBpm/{ns}Value").text)
        self.assertEqual("170", tps[0].find(f"{ns}Cadence").text)
        self.assertEqual("142", tps[1].find(f"{ns}HeartRateBpm/{ns}Value").text)
        self.assertEqual("176", tps[1].find(f"{ns}Cadence").text)

    def test_namespace_not_corrupted_after_gpx_namespace_registration(self):
        ET.register_namespace("", "http://www.topografix.com/GPX/1/1")
        row = {
            "start_ms": 1767000000000,
            "end_ms": 1767000060000,
            "duration_s": 60.0,
            "sport_name": "跳绳",
            "distance_m": 0,
            "calories_kcal": 80000,
            "hr_max": 299,
        }
        xml_bytes = build_activity_tcx(row, [(1767000005000, None, None, None, 280, 255)])
        xml_text = xml_bytes.decode("utf-8")
        self.assertIn(f'<TrainingCenterDatabase xmlns="{NS_TCX}"', xml_text)
        self.assertNotIn("ns0:", xml_text)
        root = ET.fromstring(xml_bytes)
        ns = "{%s}" % NS_TCX
        lap = root.find(f"{ns}Activities/{ns}Activity/{ns}Lap")
        self.assertEqual("65535", lap.find(f"{ns}Calories").text)
        self.assertEqual("255", lap.find(f"{ns}MaximumHeartRateBpm/{ns}Value").text)
        tp = lap.find(f"{ns}Track/{ns}Trackpoint")
        self.assertEqual("255", tp.find(f"{ns}HeartRateBpm/{ns}Value").text)
        self.assertIsNone(tp.find(f"{ns}Cadence"))

    def test_export_zip_missing_and_empty_db_returns_zero_without_creating_zip(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            missing_db = Path(tmpdir) / "missing.sqlite"
            out_zip = Path(tmpdir) / "out.zip"
            stats = json.loads(export_workouts_tcx_zip(str(missing_db), str(out_zip)))
            self.assertEqual(0, stats["count"])
            self.assertFalse(out_zip.exists())

            empty_db = Path(tmpdir) / "empty.sqlite"
            con = open_health_db(empty_db)
            con.close()
            stats = json.loads(local_panel.export_workouts_tcx_zip(str(empty_db), str(out_zip)))
            self.assertEqual(0, stats["count"])
            self.assertFalse(out_zip.exists())

    def test_export_zip_end_to_end_outdoor_watch_and_indoor_and_corrupt_track(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "panel.sqlite"
            out_zip = Path(tmpdir) / "workouts.zip"
            con = open_health_db(db_path)
            t1 = 1767000000000
            t2 = 1767000000000 + 30_000  # same minute -> tests filename dedup suffix
            t3 = 1767003600000
            watch_gps = gzip.compress(json.dumps([
                [t1 + 1000, 31.2304, 121.4737, 12.5, None, None],
                [t1 + 6000, 31.2310, 121.4742, 13.0, None, None],
            ]).encode("utf-8"))
            con.execute(
                """INSERT INTO workouts(
                    start_ms, end_ms, date, start_iso, end_iso, duration_s,
                    sport_type_id, sport_name, distance_m, calories_kcal,
                    hr_avg, hr_max, has_gps, gps_point_count,
                    running_dynamics_json, track_points_gz, updated_at_ms
                ) VALUES (?, ?, '2025-12-29', '', '', 60.0, 258, '户外跑步', 300.0, 35.0,
                          150.0, 165, 1, 2, ?, ?, ?)""",
                (t1, t1 + 60_000, json.dumps({"cadence_series": [[1, 172], [6, 178]]}), watch_gps, t1),
            )
            con.execute(
                """INSERT INTO vitals_points(metric, ts_ms, date, ts_iso, value, unit, updated_at_ms)
                VALUES ('heart_rate', ?, '2025-12-29', '', 152.0, 'bpm', ?),
                       ('heart_rate', ?, '2025-12-29', '', 160.0, 'bpm', ?)""",
                (t1 + 1000, t1, t1 + 6000, t1),
            )
            con.execute(
                """INSERT INTO workouts(
                    start_ms, end_ms, date, start_iso, end_iso, duration_s,
                    sport_type_id, sport_name, distance_m, calories_kcal,
                    hr_avg, hr_max, has_gps, gps_point_count,
                    running_dynamics_json, track_points_gz, updated_at_ms
                ) VALUES (?, ?, '2025-12-29', '', '', 120.0, 258, '户外跑步', 0.0, 50.0,
                          140.0, 155, 0, 0, ?, ?, ?)""",
                (t2, t2 + 120_000, json.dumps({"hr_series": [[0, 138], [5, 144]]}), b"not-a-gzip", t2),
            )
            con.execute(
                """INSERT INTO workouts(
                    start_ms, end_ms, date, start_iso, end_iso, duration_s,
                    sport_type_id, sport_name, distance_m, calories_kcal,
                    hr_avg, hr_max, has_gps, gps_point_count,
                    running_dynamics_json, track_points_gz, updated_at_ms
                ) VALUES (?, ?, '2025-12-29', '', '', 300.0, 281, '划船机', 1000.0, 90.0,
                          132.0, 148, 0, 0, NULL, NULL, ?)""",
                (t3, t3 + 300_000, t3),
            )
            con.commit()
            con.close()

            stats = json.loads(local_panel.export_workouts_tcx_zip(str(db_path), str(out_zip)))
            self.assertEqual(3, stats["count"])
            self.assertEqual(1, stats["with_track"])
            self.assertEqual(2, stats["without_track"])
            self.assertTrue(out_zip.is_file())

            with zipfile.ZipFile(out_zip, "r") as zf:
                names = zf.namelist()
                self.assertEqual(3, len(names))
                self.assertEqual(3, len(set(n.lower() for n in names)))
                ns = "{%s}" % NS_TCX
                # First workout: Bluetooth watch GPS enriched with vitals_points HR + dynamics cadence
                root1 = ET.fromstring(zf.read(names[0]))
                tps1 = root1.findall(f"{ns}Activities/{ns}Activity/{ns}Lap/{ns}Track/{ns}Trackpoint")
                self.assertEqual(2, len(tps1))
                self.assertIsNotNone(tps1[0].find(f"{ns}Position"))
                self.assertEqual("152", tps1[0].find(f"{ns}HeartRateBpm/{ns}Value").text)
                self.assertEqual("172", tps1[0].find(f"{ns}Cadence").text)
                self.assertEqual("160", tps1[1].find(f"{ns}HeartRateBpm/{ns}Value").text)
                self.assertEqual("178", tps1[1].find(f"{ns}Cadence").text)
                # Second workout: corrupt track_points_gz falls back to running_dynamics hr_series
                root2 = ET.fromstring(zf.read(names[1]))
                tps2 = root2.findall(f"{ns}Activities/{ns}Activity/{ns}Lap/{ns}Track/{ns}Trackpoint")
                self.assertEqual(2, len(tps2))
                self.assertIsNone(tps2[0].find(f"{ns}Position"))
                self.assertEqual("138", tps2[0].find(f"{ns}HeartRateBpm/{ns}Value").text)
                # Third workout: summary-only rowing
                root3 = ET.fromstring(zf.read(names[2]))
                act3 = root3.find(f"{ns}Activities/{ns}Activity")
                self.assertEqual("Other", act3.attrib["Sport"])
                self.assertEqual("划船机", act3.find(f"{ns}Notes").text)
                self.assertIsNone(act3.find(f"{ns}Lap/{ns}Track"))


if __name__ == "__main__":
    unittest.main()
