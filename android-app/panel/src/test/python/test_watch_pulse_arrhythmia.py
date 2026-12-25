from contextlib import closing
import json
from pathlib import Path
import tempfile
import unittest

from db import open_health_db
from local_panel import request, watch_pulse_arrhythmia_sync_hint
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

    def payload(self, capability, records=None, progress=None, device_name=None, device_key=None):
        return json.dumps(
            {
                "source": "watch_independent_v1",
                "captured_at_ms": self.now_ms,
                "watch_device_name": device_name,
                "watch_checkpoint_key": device_key,
                "pulse_arrhythmia_capability": capability,
                "pulse_arrhythmia_records": records or [],
                "pulse_arrhythmia_progress": progress,
            }
        )

    def test_completed_empty_scan_only_rechecks_recent_data_on_the_same_device(self):
        device_a, device_b = "a" * 64, "b" * 64
        first = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms, device_a))
        self.assertEqual("recent", first["mode"])
        progress = {
            "mode": "history", "floor_ms": first["floor_ms"], "resume_end_ms": first["floor_ms"],
            "window_start_ms": first["floor_ms"], "window_end_ms": self.now_ms, "history_complete": True,
        }
        import_watch_health(self.database, self.payload(
            {"state": "supported", "reason_code": "no_records"}, progress=progress, device_key=device_a,
        ))
        a = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 600_000, device_a))
        b = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 600_000, device_b))
        self.assertEqual("recent", a["mode"])
        self.assertNotIn("backfill_end_ms", a)
        self.assertEqual(self.now_ms - 15 * 60_000, a["start_ms"])
        self.assertEqual("recent", b["mode"])
        self.assertEqual(2 * 3_600_000, b["end_ms"] - b["start_ms"])
        import_watch_health(self.database, self.payload({"state": "unsupported"}, device_key=device_b))
        self.assertEqual("deferred", json.loads(watch_pulse_arrhythmia_sync_hint(
            self.database, self.now_ms + 600_000, device_b,
        ))["mode"])
        self.assertEqual(a, json.loads(watch_pulse_arrhythmia_sync_hint(
            self.database, self.now_ms + 600_000, device_a,
        )))

    def test_paused_recent_range_resumes_its_own_bounds_without_advancing_coverage(self):
        key = "a" * 64
        floor = self.now_ms - 29 * 86_400_000
        start = self.now_ms - 30 * 60_000
        middle = self.now_ms - 10 * 60_000
        supported = {"state": "supported", "reason_code": "partial"}
        part = {
            "mode": "incremental", "floor_ms": floor, "resume_end_ms": middle,
            "window_start_ms": start, "window_end_ms": self.now_ms, "history_complete": False,
        }
        import_watch_health(self.database, self.payload(supported, progress=part, device_key=key))
        resume = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 60_000, key))
        self.assertEqual(self.now_ms + 60_000, resume["end_ms"])
        self.assertLessEqual(resume["start_ms"], start)
        import_watch_health(self.database, self.payload(
            supported, progress={**part, "resume_end_ms": middle, "history_complete": True}, device_key=key,
        ))
        next_hint = json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + 120_000, key))
        self.assertEqual(self.now_ms - 15 * 60_000, next_hint["start_ms"])

    def test_old_stalled_history_never_blocks_today_and_backfill_is_rate_limited(self):
        key = "a" * 64
        hour = 3_600_000
        old = self.now_ms - 23 * hour
        cap = {"state": "supported", "reason_code": "partial"}
        history = {"mode": "history", "floor_ms": old - 30 * 24 * hour,
                   "window_start_ms": old - 30 * 24 * hour, "window_end_ms": old,
                   "resume_end_ms": old - 16 * hour, "history_complete": False}
        import_watch_health(self.database, self.payload(cap, progress=history, device_key=key))
        def plan(delta):
            return json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + delta, key))
        first = plan(0)
        self.assertEqual((self.now_ms - 2 * hour, self.now_ms), (first["start_ms"], first["end_ms"]))
        self.assertLess(first["backfill_end_ms"], first["start_ms"])
        self.assertLessEqual(first["backfill_end_ms"] - first["backfill_start_ms"], 6 * hour)
        recent = {"mode": "recent", "window_start_ms": first["start_ms"], "window_end_ms": self.now_ms,
                  "history_complete": True, "backfill_attempted": True}
        import_watch_health(self.database, self.payload(cap, progress=recent, device_key=key))
        self.assertNotIn("backfill_end_ms", plan(600_000))
        self.assertEqual(self.now_ms - 900_000, plan(600_000)["start_ms"])
        self.assertEqual(first["backfill_end_ms"], plan(hour)["backfill_end_ms"])
        recent["backfill"] = {"window_start_ms": first["backfill_start_ms"],
                              "window_end_ms": first["backfill_end_ms"], "history_complete": True}
        import_watch_health(self.database, self.payload(cap, progress=recent, device_key=key))
        self.assertLess(plan(hour)["backfill_end_ms"], first["backfill_start_ms"])

    def test_stalled_backfill_backs_off_without_skipping_recent_or_losing_coverage(self):
        key = "c" * 64
        hour = 3_600_000
        def plan(delta):
            return json.loads(watch_pulse_arrhythmia_sync_hint(self.database, self.now_ms + delta, key))
        def sync(backfill):
            progress = dict(mode="recent", window_start_ms=self.now_ms - hour, window_end_ms=self.now_ms,
                            history_complete=True, backfill_attempted=True, backfill=backfill)
            import_watch_health(self.database, self.payload({"state": "supported", "reason_code": "ok"},
                                                            progress=progress, device_key=key))
        sync(None)
        first = plan(hour)
        end = first["backfill_end_ms"]
        older = dict(window_start_ms=first["backfill_start_ms"], window_end_ms=end,
                     history_complete=False, resume_end_ms=end)
        sync(older)
        self.assertNotIn("backfill_end_ms", plan(hour))
        self.assertEqual("recent", plan(hour)["mode"])
        self.assertEqual(end, plan(2 * hour)["backfill_end_ms"])
        sync({**older, "resume_end_ms": end - 600_000})
        self.assertEqual(end - 600_000, plan(hour)["backfill_end_ms"])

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

    def test_heart_rate_card_uses_the_newest_direct_watch_records(self):
        intervals = [800, 760, 820, 780, 800, 740, 800, 780]
        import_watch_health(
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
                        "watch_start_ms": self.start_ms,
                        "intervals_ms": intervals,
                        "wave_classes": [1] * len(intervals),
                        "amplitudes": [1000] * len(intervals),
                    }
                ],
                device_name="HUAWEI WATCH Air-80A",
            ),
        )

        status, _, _, body = json.loads(request(
            self.database,
            "/api/v1/dashboard/metric",
            "type=heart_rate",
        ))
        self.assertEqual(200, status)
        pulse = json.loads(body)["pulse_arrhythmia"]
        self.assertEqual("watch_independent_700004", pulse["source"])
        self.assertEqual(self.start_ms, pulse["detections"][-1]["time"])
        self.assertEqual("HUAWEI WATCH Air-80A", pulse["device"]["name"])
        self.assertEqual("设备", pulse["device"]["label"])
        self.assertIn("intervals", pulse["details"][str(self.start_ms)])

    def test_file_header_time_wins_over_an_eight_hour_detail_clock_shift(self):
        watch_time = self.now_ms - 20 * 60_000
        shifted_time = watch_time + 8 * 3_600_000 + 688
        intervals = [800, 760, 820, 780, 800, 740, 800, 780]
        import_watch_health(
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
                        "start_ms": shifted_time,
                        "watch_start_ms": watch_time,
                        "intervals_ms": intervals,
                        "wave_classes": [1] * len(intervals),
                        "amplitudes": [1000] * len(intervals),
                    }
                ],
            ),
        )

        with closing(open_health_db(self.database, readonly=True)) as connection:
            rows = connection.execute(
                "SELECT start_ms, detail_json FROM pulse_arrhythmia_local ORDER BY start_ms"
            ).fetchall()
            latest = connection.execute(
                "SELECT value FROM sync_meta WHERE key = 'watch_pulse_arrhythmia_last_record_ms'"
            ).fetchone()["value"]
        self.assertEqual(1, len(rows))
        self.assertEqual(watch_time, rows[0]["start_ms"])
        self.assertEqual(watch_time, json.loads(rows[0]["detail_json"])["watch_start_ms"])
        self.assertEqual(str(watch_time), latest)

    def test_import_repairs_a_legacy_future_row_with_the_same_watch_cursor(self):
        watch_time = self.now_ms - 20 * 60_000
        shifted_time = watch_time + 8 * 3_600_000
        intervals = [800, 760, 820, 780, 800, 740, 800, 780]
        legacy_detail = json.dumps(
            {
                "source": "watch_independent_700004",
                "intervals": intervals,
                "classes": [1] * len(intervals),
                "amplitudes": [1000] * len(intervals),
            },
            separators=(",", ":"),
        )
        with closing(open_health_db(self.database, readonly=False)) as connection:
            with connection:
                connection.execute(
                    """
                    INSERT INTO pulse_arrhythmia_local(start_ms, code, hr, detail_json)
                    VALUES (?, 0, 75.0, ?)
                    """,
                    (shifted_time, legacy_detail),
                )
                connection.execute(
                    """
                    INSERT INTO sync_meta(key, value) VALUES (?, ?)
                    ON CONFLICT(key) DO UPDATE SET value = excluded.value
                    """,
                    ("watch_pulse_arrhythmia_last_watch_time_ms", str(watch_time)),
                )

        import_watch_health(
            self.database,
            self.payload(
                {
                    "state": "supported",
                    "reason_code": "no_records",
                    "message": "支持读取，本次没有记录",
                    "checked_at_ms": self.now_ms,
                }
            ),
        )

        with closing(open_health_db(self.database, readonly=True)) as connection:
            rows = connection.execute(
                "SELECT start_ms, detail_json FROM pulse_arrhythmia_local ORDER BY start_ms"
            ).fetchall()
            latest = connection.execute(
                "SELECT value FROM sync_meta WHERE key = 'watch_pulse_arrhythmia_last_record_ms'"
            ).fetchone()["value"]
        self.assertEqual(1, len(rows))
        self.assertEqual(watch_time, rows[0]["start_ms"])
        self.assertEqual(watch_time, json.loads(rows[0]["detail_json"])["watch_start_ms"])
        self.assertEqual(str(watch_time), latest)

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
