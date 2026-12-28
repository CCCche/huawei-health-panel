import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

from db import open_health_db
from local_panel import merge_watch_history


class HistoryMergeTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.source = Path(root.name) / "history.sqlite"
        self.panel = Path(root.name) / "panel.sqlite"
        with closing(open_health_db(self.panel)) as con, con:
            con.execute("INSERT INTO watch_sync_checkpoints VALUES ('device', 'activity', 200)")
            con.execute("INSERT INTO daily_summary(date, steps, updated_at_ms) VALUES ('2026-12-27', 900, 1)")
            con.execute("INSERT INTO vitals_points VALUES ('heart_rate', 200,'2026-12-27','',80,'bpm',1)")

    def merge(self):
        return json.loads(merge_watch_history(self.source, self.panel, 480))

    def test_merges_once_without_replacing_watch_or_copying_cursors(self):
        with closing(open_health_db(self.source)) as con, con:
            con.execute("INSERT INTO watch_sync_checkpoints VALUES ('device', 'activity', 999)")
            con.execute("INSERT INTO daily_summary(date,steps,distance_m,updated_at_ms) VALUES ('2026-12-27',800,650,1)")
            con.executemany("INSERT INTO vitals_points VALUES ('heart_rate',?,?, '',?,'bpm',1)",
                            [(50, '2026-12-26', 65), (100, '2026-12-27', 70), (200, '2026-12-27', 90)])
        self.assertEqual(self.merge()["heart_rate"], 2)
        self.assertEqual(self.merge()["changed"], 0)
        with closing(open_health_db(self.panel, readonly=True)) as con:
            self.assertEqual(con.execute("SELECT checked_through_ms FROM watch_sync_checkpoints").fetchone()[0], 200)
            self.assertEqual(con.execute("SELECT count(*) FROM vitals_points").fetchone()[0], 3)
            row = con.execute("SELECT steps,distance_m,hr_avg,hr_last FROM daily_summary WHERE date='2026-12-27'")
            self.assertEqual(tuple(row.fetchone()), (900, 650, 75, 80))
            self.assertEqual(con.execute("SELECT hr_avg FROM daily_summary WHERE date='2026-12-26'").fetchone()[0], 65)

    def test_huawei_source_adds_previous_day(self):
        with closing(sqlite3.connect(self.source)) as con, con:
            con.execute("CREATE TABLE sample_point_health(type_id,start_time,end_time,value,merged,modified_time)")
            con.execute("INSERT INTO sample_point_health VALUES (2002,1798264800000,1798264800000,72,0,1)")
        self.assertEqual(self.merge()["heart_rate"], 1)
        self.assertEqual(self.merge()["heart_rate"], 0)

    def test_duplicate_history_still_repairs_missing_weekly_summary(self):
        with closing(open_health_db(self.source)) as con, con:
            con.execute("INSERT INTO vitals_points VALUES ('heart_rate', 200,'2026-12-27','',95,'bpm',1)")
        self.assertEqual(self.merge(), {"changed": 1, "heart_rate": 0})
        self.assertEqual(self.merge()["changed"], 0)
        with closing(open_health_db(self.panel, readonly=True)) as con:
            self.assertEqual(tuple(con.execute("SELECT hr_min,hr_avg,hr_max,hr_last FROM daily_summary").fetchone()),
                             (80, 80, 80, 80))

    def test_invalid_late_table_rolls_back_earlier_rows(self):
        with closing(open_health_db(self.source)) as con, con:
            con.execute("INSERT INTO daily_summary(date,steps,updated_at_ms) VALUES ('2026-12-27',4000,1)")
            con.execute("DROP TABLE workouts")
            con.execute("CREATE TABLE workouts(bad INTEGER)")
        with self.assertRaises(ValueError):
            self.merge()
        with closing(open_health_db(self.panel, readonly=True)) as con:
            self.assertEqual(con.execute("SELECT steps FROM daily_summary").fetchone()[0], 900)
