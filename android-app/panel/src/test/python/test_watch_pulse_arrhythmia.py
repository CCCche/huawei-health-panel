from contextlib import closing
import json
from pathlib import Path
import tempfile
import unittest

from db import open_health_db
from local_panel import watch_pulse_arrhythmia_sync_hint
from research import get_research
from watch_health import import_watch_health
from watch_pulse_arrhythmia import classify_rr


class WatchPulseArrhythmiaImportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.database = str(Path(self.temp.name) / "panel.sqlite")
        self.now_ms = 1_797_776_000_000
        self.start_ms = 1_797_720_000_000

    def tearDown(self):
        self.temp.cleanup()

    def payload(self, capability, records=None, progress=None):
        return json.dumps(
            {
                "source": "watch_independent_v1",
                "captured_at_ms": self.now_ms,
                "pulse_arrhythmia_capability": capability,
                "pulse_arrhythmia_records": records or [],
                "pulse_arrhythmia_progress": progress,
            }
        )

    def test_supported_record_is_stored_as_local_algorithm_data(self):
        intervals = [800, 760, 820, 780, 800, 740, 800, 780, 760, 800]
        raw = import_watch_health(
            self.database,
            self.payload(
                {
                    "state": "supported",
                    "reason_code": "ok",
                    "message": "已确认支持",
                    "checked_at_ms": self.now_ms,
                },
                [
                    {
                        "start_ms": self.start_ms,
                        "intervals_ms": intervals,
                        "wave_classes": [1] * len(intervals),
                        "amplitudes": [1200 + index for index in range(len(intervals))],
                        "first_valley": 1,
                    }
                ],
            ),
        )
        result = json.loads(raw)
        self.assertEqual(1, result["pulse_arrhythmia_records"])
        self.assertEqual("supported", result["pulse_arrhythmia_capability"]["state"])

        with closing(open_health_db(self.database, readonly=True)) as connection:
            row = connection.execute(
                "SELECT code, hr, detail_json FROM pulse_arrhythmia_local WHERE start_ms = ?",
                (self.start_ms,),
            ).fetchone()
            detail = json.loads(row["detail_json"])
            status = json.loads(connection.execute(
                "SELECT value FROM sync_meta WHERE key = 'watch_pulse_arrhythmia_status_json'"
            ).fetchone()["value"])
            self.assertEqual(
                1,
                connection.execute("SELECT COUNT(*) FROM pulse_arrhythmia_local").fetchone()[0],
            )
            self.assertEqual(
                0,
                connection.execute("SELECT COUNT(*) FROM pulse_arrhythmia").fetchone()[0],
            )
        self.assertEqual("supported", status["state"])
        self.assertEqual(0, row["code"])
        self.assertEqual(intervals, detail["intervals"])
        self.assertEqual(10, len(detail["amplitudes"]))
        research = get_research(self.database, "research_heart")
        self.assertEqual([], research["health_detections"])
        self.assertEqual(self.start_ms, research["local_detections"][0]["time"])
        self.assertEqual(
            intervals,
            research["local_details"][str(self.start_ms)]["intervals"],
        )

    def test_unsupported_device_records_status_without_inventing_records(self):
        import_watch_health(
            self.database,
            self.payload(
                {
                    "state": "unsupported",
                    "reason_code": "watch_result_207",
                    "message": "当前设备未提供原始记录（返回码 207）",
                    "checked_at_ms": self.now_ms,
                }
            ),
        )

        with closing(open_health_db(self.database, readonly=True)) as connection:
            status = json.loads(connection.execute(
                "SELECT value FROM sync_meta WHERE key = 'watch_pulse_arrhythmia_status_json'"
            ).fetchone()["value"])
            count = connection.execute(
                "SELECT COUNT(*) FROM pulse_arrhythmia_local"
            ).fetchone()[0]
        self.assertEqual("unsupported", status["state"])
        self.assertEqual("watch_result_207", status["reason_code"])
        self.assertEqual(0, count)

    def test_transient_error_does_not_remove_a_previously_supported_entry(self):
        supported = self.payload(
            {
                "state": "supported",
                "reason_code": "no_records",
                "message": "支持读取，本次没有记录",
                "checked_at_ms": self.now_ms,
            }
        )
        import_watch_health(self.database, supported)
        import_watch_health(
            self.database,
            self.payload(
                {
                    "state": "error",
                    "reason_code": "read_failed",
                    "message": "蓝牙传输中断",
                    "checked_at_ms": self.now_ms + 1000,
                }
            ),
        )

        with closing(open_health_db(self.database, readonly=True)) as connection:
            status = json.loads(connection.execute(
                "SELECT value FROM sync_meta WHERE key = 'watch_pulse_arrhythmia_status_json'"
            ).fetchone()["value"])
        self.assertEqual("supported", status["state"])
        self.assertEqual("蓝牙传输中断", status["last_error"]["message"])

    def test_classifier_returns_insufficient_signal_for_short_records(self):
        code, heart_rate = classify_rr([600, 610, 620])
        self.assertEqual(6, code)
        self.assertIsNone(heart_rate)

    def test_history_cursor_survives_sessions_and_switches_to_incremental(self):
        first = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms))
        self.assertEqual("history", first["mode"])
        self.assertEqual(self.now_ms, first["end_ms"])
        floor_ms = first["floor_ms"]
        resumed_end = self.now_ms - 6 * 3_600_000
        supported = {
            "state": "supported",
            "reason_code": "partial",
            "message": "先同步最新记录",
            "checked_at_ms": self.now_ms,
        }
        import_watch_health(
            self.database,
            self.payload(
                supported,
                progress={
                    "mode": "history",
                    "floor_ms": floor_ms,
                    "resume_end_ms": resumed_end,
                    "history_complete": False,
                },
            ),
        )
        second = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 1000))
        self.assertEqual("history", second["mode"])
        self.assertEqual(resumed_end, second["end_ms"])
        self.assertEqual(floor_ms, second["start_ms"])

        imported_at = self.now_ms - 60_000
        watch_time = imported_at - 8 * 3_600_000
        import_watch_health(
            self.database,
            self.payload(
                supported,
                records=[
                    {
                        "start_ms": imported_at,
                        "watch_start_ms": watch_time,
                        "intervals_ms": [800, 760, 820, 780, 800, 740, 800, 780],
                        "wave_classes": [1] * 8,
                        "amplitudes": [1000] * 8,
                    }
                ],
                progress={
                    "mode": "history",
                    "floor_ms": floor_ms,
                    "resume_end_ms": floor_ms,
                    "history_complete": True,
                },
            ),
        )
        third = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 2000))
        self.assertEqual("incremental", third["mode"])
        self.assertEqual(watch_time + 1000, third["start_ms"])
        self.assertEqual(self.now_ms + 2000, third["end_ms"])

        incremental_resume = self.now_ms - 2 * 3_600_000
        import_watch_health(
            self.database,
            self.payload(
                supported,
                progress={
                    "mode": "incremental",
                    "floor_ms": floor_ms,
                    "resume_end_ms": incremental_resume,
                    "history_complete": False,
                },
            ),
        )
        fourth = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 3000))
        self.assertEqual("incremental", fourth["mode"])
        self.assertEqual(floor_ms, fourth["start_ms"])
        self.assertEqual(incremental_resume, fourth["end_ms"])

    def test_completed_history_recovers_from_legacy_empty_result_reset(self):
        first = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms))
        floor_ms = first["floor_ms"]
        imported_at = self.now_ms - 60_000
        watch_time = imported_at - 8 * 3_600_000
        import_watch_health(
            self.database,
            self.payload(
                {
                    "state": "supported",
                    "reason_code": "ok",
                    "message": "历史完成",
                    "checked_at_ms": self.now_ms,
                },
                records=[
                    {
                        "start_ms": imported_at,
                        "watch_start_ms": watch_time,
                        "intervals_ms": [800, 760, 820, 780, 800, 740, 800, 780],
                        "wave_classes": [1] * 8,
                        "amplitudes": [1000] * 8,
                    }
                ],
                progress={
                    "mode": "history",
                    "floor_ms": floor_ms,
                    "resume_end_ms": floor_ms,
                    "history_complete": True,
                },
            ),
        )
        with closing(open_health_db(self.database, readonly=False)) as connection:
            with connection:
                connection.execute(
                    "UPDATE sync_meta SET value = '0' WHERE key = ?",
                    ("watch_pulse_arrhythmia_history_complete",),
                )
                connection.execute(
                    "UPDATE sync_meta SET value = '0' WHERE key = ?",
                    ("watch_pulse_arrhythmia_resume_needed",),
                )

        hint = json.loads(watch_pulse_arrhythmia_sync_hint(
            self.database,
            self.now_ms + 1000,
        ))
        self.assertEqual("incremental", hint["mode"])
        self.assertEqual(watch_time + 1000, hint["start_ms"])


if __name__ == "__main__":
    unittest.main()
