import datetime
import json
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))

import dashboard_api
import db
import local_panel
import watch_health


def _create_mock_huawei_db(path: Path) -> None:
    con = sqlite3.connect(path)
    con.executescript(
        """
        CREATE TABLE hihealth_device (
            _id INTEGER PRIMARY KEY, deviceName TEXT, model TEXT,
            manufacturer TEXT, firmwareVersion TEXT
        );
        CREATE TABLE hihealth_stat_day (
            _id INTEGER PRIMARY KEY, date INTEGER, stat_type INTEGER,
            value REAL, modified_time INTEGER
        );
        CREATE TABLE sample_point (
            start_time INTEGER, end_time INTEGER, type_id INTEGER,
            value REAL, merged INTEGER, modified_time INTEGER
        );
        CREATE TABLE sample_point_health (
            start_time INTEGER, end_time INTEGER, type_id INTEGER,
            value REAL, metadata TEXT, merged INTEGER, modified_time INTEGER
        );
        CREATE TABLE sample_point_health_stress (
            start_time INTEGER, end_time INTEGER, type_id INTEGER,
            value REAL, metadata TEXT, merged INTEGER, modified_time INTEGER
        );
        CREATE TABLE sample_sequence (
            start_time INTEGER, end_time INTEGER, type_id INTEGER,
            sub_type_id INTEGER, data BLOB, meta_data TEXT,
            simple_data TEXT, merged INTEGER, modified_time INTEGER
        );
        CREATE TABLE sample_session_core (
            start_time INTEGER, end_time INTEGER, type_id INTEGER,
            merged INTEGER, modified_time INTEGER
        );
        """
    )
    con.execute(
        "INSERT INTO hihealth_device VALUES (3, 'HUAWEI WATCH FIT 4', 'FIT4', 'HUAWEI', '5.0')"
    )
    tz = datetime.timezone(datetime.timedelta(hours=8))
    # Historical day (stat_day only, no minute points)
    con.execute("INSERT INTO hihealth_stat_day VALUES (1, 20261215, 200003236, 12.4, 1797300000000)")
    con.execute("INSERT INTO hihealth_stat_day VALUES (2, 20261215, 200003642, 48.8, 1797300000000)")

    # Recent day with minute-by-minute points + one out-of-range outlier
    base_dt = datetime.datetime(2026, 12, 21, 8, 0, tzinfo=tz)
    samples = [
        (0, 18.2),
        (1, 18.2),
        (2, 18.3),
        (10, 25.6),
        (20, 42.4),
        (30, 60.5),
        (40, 31.0),
        (45, 25000.0),  # invalid outlier
    ]
    for offset_min, alt in samples:
        ts_ms = int((base_dt + datetime.timedelta(minutes=offset_min)).timestamp() * 1000)
        con.execute(
            "INSERT INTO sample_point_health VALUES (?, ?, 200003586, ?, NULL, 0, ?)",
            (ts_ms, ts_ms + 60000, alt, ts_ms),
        )
    con.execute("INSERT INTO hihealth_stat_day VALUES (3, 20261221, 200003236, 18.2, 1797850000000)")
    con.execute("INSERT INTO hihealth_stat_day VALUES (4, 20261221, 200003642, 60.5, 1797850000000)")
    con.commit()
    con.close()


class AltitudeTests(unittest.TestCase):
    def test_import_and_dashboard_altitude_api(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src_db = tmp_dir / "hihealth_003.sqlite"
            out_db = tmp_dir / "health.db"
            _create_mock_huawei_db(src_db)

            res = json.loads(local_panel.import_snapshot(str(src_db), str(out_db), 480, mode_label="测试导入"))
            self.assertGreaterEqual(res["daily"], 2)

            con = db.open_health_db(out_db, readonly=True)
            pts = con.execute(
                "SELECT value FROM vitals_points WHERE metric='altitude' ORDER BY ts_ms"
            ).fetchall()
            # 7 valid points, 1 outlier (25000.0) filtered out
            self.assertEqual(len(pts), 7)

            d21 = dict(con.execute("SELECT * FROM daily_summary WHERE date='2026-12-21'").fetchone())
            self.assertAlmostEqual(d21["altitude_min_m"], 18.2, places=1)
            self.assertAlmostEqual(d21["altitude_max_m"], 60.5, places=1)
            self.assertAlmostEqual(d21["altitude_last_m"], 31.0, places=1)
            self.assertIsNotNone(d21["altitude_avg_m"])

            d15 = dict(con.execute("SELECT * FROM daily_summary WHERE date='2026-12-15'").fetchone())
            self.assertAlmostEqual(d15["altitude_min_m"], 12.4, places=1)
            self.assertAlmostEqual(d15["altitude_max_m"], 48.8, places=1)
            con.close()

            # Test D scope API
            detail_d = dashboard_api.get_metric_detail(str(out_db), "altitude", "D", "2026-12-21")
            self.assertEqual(detail_d["metric"], "altitude")
            self.assertEqual(detail_d["hero"]["unit"], "米")
            self.assertEqual(detail_d["hero"]["primary"], "18–60")
            self.assertEqual(len(detail_d["altitude_series"]), 7)
            self.assertEqual(len(detail_d["buckets"]), 24)
            self.assertTrue(detail_d["hourly_available"])
            self.assertGreaterEqual(len(detail_d["records"]), 4)

            # Test W scope API (covers both 2026-12-15 stat-only and 2026-12-21)
            detail_w = dashboard_api.get_metric_detail(str(out_db), "altitude", "W", "2026-12-21")
            self.assertEqual(detail_w["hero"]["primary"], "12–60")
            self.assertEqual(detail_w["hero"]["unit"], "米")
            non_empty = [b for b in detail_w["buckets"] if b.get("min") is not None]
            self.assertEqual(len(non_empty), 2)

    def test_watch_direct_ble_dictionary_altitude_import(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_db = Path(tmp) / "watch_health.db"
            tz = datetime.timezone(datetime.timedelta(hours=8))
            t1 = int(datetime.datetime(2026, 12, 22, 9, 0, tzinfo=tz).timestamp() * 1000)
            t2 = int(datetime.datetime(2026, 12, 22, 9, 10, tzinfo=tz).timestamp() * 1000)
            payload = {
                "source": "watch_independent_v1",
                "now_ms": t2 + 60_000,
                "dictionary_samples": [
                    {"metric": "altitude", "start_ms": t1, "value": 18.4},
                    {"metric": "altitude", "start_ms": t2, "value": 32.6},
                    {"metric": "altitude", "start_ms": t2 + 1000, "value": 25000.0},
                ],
            }
            res = json.loads(watch_health.import_watch_health(str(out_db), json.dumps(payload)))
            self.assertEqual(res["altitude_samples"], 2)
            detail_d = dashboard_api.get_metric_detail(str(out_db), "altitude", "D", "2026-12-22")
            self.assertEqual(detail_d["hero"]["primary"], "18–33")
            self.assertEqual(len(detail_d["altitude_series"]), 2)


if __name__ == "__main__":
    unittest.main()
