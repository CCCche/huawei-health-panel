"""Heart health study projections from the current Huawei research databases."""
from contextlib import closing
from pathlib import Path
import json
import sqlite3
import tempfile
import unittest

from db import open_health_db
from health_import import extract_local_arrhythmia, extract_pulse_arrhythmia
from heart_rhythm import classify_rr
from research import get_research, update_summary
from research_records import HEART, MAIN


class HeartResearchTest(unittest.TestCase):
    def test_periodic_rr_and_new_details(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            panel = root / "panel.sqlite"
            summary = root / "research-summary.json"
            with closing(open_health_db(panel)) as db, db:
                db.execute("SELECT 1")

            with closing(sqlite3.connect(root / MAIN)) as db, db:
                db.execute("""CREATE TABLE t_huawei_research_measurement_result(
                    project_code TEXT, time_stamp INTEGER, record TEXT, custom_data TEXT)""")
                db.execute("INSERT INTO t_huawei_research_measurement_result VALUES (?,?,?,?)", (
                    "heartstudy", 1700000000000,
                    json.dumps({"caption": "疑似早搏", "typeName": "心律失常筛查"}, ensure_ascii=False),
                    json.dumps({"avgHeartRate": 79}),
                ))
                db.execute("CREATE TABLE t_huawei_research_heart_rri_draw("
                           "measure_time INTEGER, mean_hr REAL, predict_value INTEGER, min_hr REAL, max_hr REAL, "
                           "rri_array TEXT, rri_array_len INTEGER, wave_class BLOB)")
                db.execute("CREATE TABLE t_huawei_research_heart_premature_beat("
                           "measure_time INTEGER, ppg_basic_point_clones TEXT)")
                packets = [{"sysTick": 1000 + i * 200, "dataArray": [100 + i, 90, 80, 70, 60]} for i in range(300)]
                db.execute("INSERT INTO t_huawei_research_heart_premature_beat VALUES (?,?)",
                           (1700000000000, json.dumps(packets)))
                db.execute("CREATE TABLE t_huawei_research_heart_atrial_ppg("
                           "measure_time INTEGER, ppg_basic_point_clones TEXT)")

            with closing(sqlite3.connect(root / HEART)) as db, db:
                db.execute("CREATE TABLE CYCLE_CHECK_PPGBEAN(TIME INTEGER, AVERAGEHR INTEGER, LOWESTHR INTEGER, HIGHESTHR INTEGER)")
                db.execute("CREATE TABLE CYCLE_CHECK_RRBEAN(TIME_STAMP INTEGER, MEAN_HR INTEGER, RRI_TYPE_RST INTEGER, "
                           "RRI_DATA_IDX TEXT, TYPE_ARR TEXT, ARRAY_HR_LEN INTEGER)")
                intervals = [800, 810, 820, 790, 800]
                classes = [0, 3, 0, 0, 0]
                db.execute("INSERT INTO CYCLE_CHECK_RRBEAN VALUES (?,?,?,?,?,?)", (
                    1700000000000, 79, 8, json.dumps(intervals + [0] * 235), json.dumps(classes), len(intervals)))
                db.execute("INSERT INTO CYCLE_CHECK_RRBEAN VALUES (?,?,?,?,?,?)", (
                    1699999940000, 65, 1, "[]", "[]", 0))
                db.execute("CREATE TABLE ECG_DETECT_RESULT_BEAN(TIME INTEGER, HEART_RATE INTEGER, PREDICT_RES INTEGER)")
                db.execute("CREATE TABLE RISK_PREDICTION_BEAN(CAL_TIME INTEGER, AF_RISK REAL, AF_CLASSIFICATION INTEGER)")
                db.execute("CREATE TABLE RISK_PREDICTION_STATISTICS_BEAN("
                           "DAY TEXT, AVG_RISK REAL, PREDICTED_COUNT INTEGER, WARNING_COUNT INTEGER)")
                db.execute("CREATE TABLE RISK_PREDICTION_HISTORY_BEAN(_id INTEGER, HISTORY_DATA TEXT)")

            self.assertTrue(update_summary(root, summary))
            result = get_research(panel, "research_heart")
            self.assertEqual(sorted((row["value"], row["code"]) for row in result["detections"]),
                             [(65, 1), (79, 8)])
            self.assertEqual(result.get("sections", {}).get("periodic_rr"), 2)
            detail = result["details"]["1700000000000"]
            self.assertEqual(detail["intervals"], intervals)
            self.assertEqual(detail["classes"], [0, 8, 0, 0, 0])
            self.assertTrue(detail["amplitudes"])
            self.assertEqual(result["reports"][0]["result"], "疑似早搏")

    def test_health_arrhythmia_extraction_and_api(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = sqlite3.connect(root / "hihealth.db")
            source.execute("CREATE TABLE sample_point_health(merged INTEGER, type_id INTEGER, start_time INTEGER, value REAL)")
            source.execute("CREATE TABLE sample_sequence(merged INTEGER, type_id INTEGER, start_time INTEGER, meta_data TEXT)")
            raw = b"".join((800).to_bytes(2, "little") for _ in range(3))
            meta = json.dumps({"rriArray": raw.hex(), "rriArrayLen": 3, "waveClass": "010601"})
            source.execute("INSERT INTO sample_point_health VALUES (0, 2200, 1000, 1)")
            source.execute("INSERT INTO sample_point_health VALUES (0, 2200, 2000, 5)")
            source.execute("INSERT INTO sample_sequence VALUES (0, 700004, 1000, ?)", (meta,))
            source.execute("INSERT INTO sample_sequence VALUES (0, 700004, 2000, ?)", (meta,))
            source.commit()
            rows = extract_pulse_arrhythmia(source)
            source.close()
            self.assertEqual([(row[0], row[1]) for row in rows], [(1000, 0), (2000, 8)])
            self.assertIsNotNone(rows[1][3])
            detail = json.loads(rows[1][3])
            self.assertEqual(len(detail["intervals"]), 3)
            self.assertEqual(detail["classes"], [0, 6, 0])

            panel = root / "panel.sqlite"
            with closing(open_health_db(panel)) as db, db:
                db.executemany(
                    "INSERT INTO pulse_arrhythmia(start_ms, code, hr, detail_json) VALUES (?,?,?,?)", rows,
                )
            summary = root / "research-summary.json"
            summary.write_text(json.dumps({"research_heart": {
                "detections": [{"time": 1000, "value": 60, "code": 0}],
                "details": {},
                "predictions": [{"time": 1000, "record_id": 1000, "value": 0.01, "code": 1}],
                "prediction_statistics": [{"time": 1000, "value": 0.01, "count": 1, "warnings": 0}],
                "prediction_history": [{"time": 1000, "record_id": 1000, "count": 0, "features": 50, "code": 1}],
            }}), encoding="utf-8")
            result = get_research(panel, "research_heart")
            self.assertEqual([(row["time"], row["code"]) for row in result["health_detections"]], [(1000, 0), (2000, 8)])
            self.assertIn("2000", result["health_details"])
            self.assertEqual(len(result["predictions"]), 1)
            self.assertNotIn("predictions", result.get("sections", {}))

    def test_local_rr_classifier(self):
        self.assertEqual(classify_rr([800] * 10)[0], 0)
        self.assertEqual(classify_rr([800] * 5 + [600, 1000] + [800] * 5)[0], 8)
        self.assertEqual(classify_rr([500, 520]), (None, None, None))
        self.assertEqual(classify_rr([]), (None, None, None))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = sqlite3.connect(root / "hihealth.db")
            source.execute("CREATE TABLE sample_point_health(merged INTEGER, type_id INTEGER, start_time INTEGER, value REAL)")
            source.execute("CREATE TABLE sample_sequence(merged INTEGER, type_id INTEGER, start_time INTEGER, meta_data TEXT)")
            intervals = [800] * 5 + [600, 1000] + [800] * 5
            raw = b"".join(value.to_bytes(2, "little") for value in intervals)
            meta = json.dumps({
                "rriArray": raw.hex(), "rriArrayLen": len(intervals),
                "waveClass": "01" * len(intervals),
            })
            source.execute("INSERT INTO sample_point_health VALUES (0, 2200, 1000, 1)")
            source.execute("INSERT INTO sample_sequence VALUES (0, 700004, 1000, ?)", (meta,))
            # Missing or too-short RR sequence should be skipped cleanly without unpacking error.
            source.execute("INSERT INTO sample_point_health VALUES (0, 2200, 2000, 1)")
            source.execute("INSERT INTO sample_point_health VALUES (0, 2200, 3000, 4)")
            short_raw = b"".join(value.to_bytes(2, "little") for value in [500, 520])
            source.execute(
                "INSERT INTO sample_sequence VALUES (0, 700004, 3000, ?)",
                (json.dumps({"rriArray": short_raw.hex(), "rriArrayLen": 2}),),
            )
            source.commit()
            rows = extract_local_arrhythmia(source)
            source.close()
            self.assertEqual(len(rows), 1)
            self.assertEqual((rows[0][0], rows[0][1]), (1000, 8))
            self.assertIn("intervals", json.loads(rows[0][3]))


if __name__ == "__main__":
    unittest.main()
