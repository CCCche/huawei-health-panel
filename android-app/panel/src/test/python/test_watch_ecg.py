import datetime as dt
from pathlib import Path
import struct
import tempfile
import unittest

from db import open_health_db
from ecg import get_record
from local_panel import import_snapshot, import_watch_ecg, latest_watch_ecg_end_ms
from watch_ecg import parse_watch_ecg


START = 1_780_000_000


def watch_file(first_sample=1_000_000):
    package = b"com.huawei.watch.health.ecganalysis\0"
    record = struct.pack(">III32sIHHI", START, START + 30, 60_000, b"1.0", 1, 70, 0, 0)
    waveform = struct.pack(">15000f", first_sample, *([0.0] * 14999))
    length = 32 + len(package) + len(record) + len(waveform)
    return struct.pack(">IHHB23x", length - 32, 8, 0, len(package)) + package + record + waveform


def extended_ecg_record(start, result=1):
    record = struct.pack(
        ">III32sIHHI",
        start,
        start + 30,
        60_000,
        b"1.2.3",
        result,
        72,
        0,
        0,
    )
    waveform = struct.pack(">15000f", 1_000_000, *([0.0] * 14999))
    return record + waveform


def extended_ecg_file():
    package = b"hw.health.ecganalysis\0"
    records = extended_ecg_record(START, result=3) + extended_ecg_record(
        START + 60,
        result=1,
    )
    total = 32 + len(package) + len(records)
    return struct.pack(">IHHB23x", total, 24, 0, len(package)) + package + records


class WatchEcgTest(unittest.TestCase):
    def test_import_round_trip_and_survive_full_snapshot(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source, panel, snapshot = (root / name for name in ("watch.bin", "panel.sqlite", "other.sqlite"))
            source.write_bytes(watch_file())
            self.assertEqual(import_watch_ecg(source, panel, 480), 1)
            self.assertEqual(import_watch_ecg(source, panel, 480), 0)
            self.assertEqual((START + 30) * 1000, latest_watch_ecg_end_ms(panel))
            open_health_db(snapshot).close()
            import_snapshot(snapshot, panel, 480)
            result = get_record(panel, START * 1000)
            self.assertEqual(result["sample_rate_hz"], 500)
            self.assertEqual(len(result["waveform_mv"]), 15000)
            self.assertEqual(result["waveform_mv"][0], 1.0)

    def test_rejects_truncated_or_nonfinite_waveform(self):
        for data in (watch_file()[:-1], watch_file(float("nan"))):
            with self.subTest(), self.assertRaises(ValueError):
                parse_watch_ecg(data, dt.timezone.utc, (START + 60) * 1000)

    def test_reads_extended_file_and_skips_an_invalid_record(self):
        records = parse_watch_ecg(
            extended_ecg_file(),
            dt.timezone(dt.timedelta(hours=8)),
            (START + 180) * 1000,
        )
        self.assertEqual(1, len(records))
        self.assertEqual((START + 60) * 1000, records[0]["start_ms"])
        self.assertEqual("1.2.3", __import__("json").loads(records[0]["meta_json"])["source_version"])
