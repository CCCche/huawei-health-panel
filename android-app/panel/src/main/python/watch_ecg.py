"""Import v0 ECG files obtained from a user's watch."""
import datetime as dt
import json
import math
import re
import struct

from ecg import encode_waveform

MAX_FILE_BYTES = 4 * 1024 * 1024
SOURCE_META = '{"source":"watch_ecg_file_v0"}'
_RECORD = struct.Struct(">III32sIHHI")
_WAVEFORM = struct.Struct(">15000f")


def parse_watch_ecg(data, timezone, now_ms):
    if not 32 <= len(data) <= MAX_FILE_BYTES:
        raise ValueError("心电文件大小无效")
    declared, kind, version, package_size = struct.unpack_from(">IHHB", data)
    pos = 32 + package_size
    package = data[32:pos].rstrip(b"\0")
    if (kind not in (8, 24) or version != 0 or declared not in (len(data), len(data) - 32)
            or package not in (b"com.huawei.watch.health.ecganalysis", b"hw.health.ecganalysis")):
        raise ValueError("不支持的手表心电文件格式")
    strict = kind == 8
    rows = {}
    while pos < len(data):
        if len(data) - pos < _RECORD.size or len(rows) >= 32:
            raise ValueError("心电记录头或记录数量无效")
        start, end, length, app_version, result, heart, _, _ = _RECORD.unpack_from(data, pos)
        pos += _RECORD.size
        if length > len(data) - pos:
            raise ValueError("心电采样长度无效")
        start_ms, end_ms = start * 1000, end * 1000
        version_text = app_version.rstrip(b"\0").strip()
        if (not start or end - start != 30 or end_ms > now_ms + 60_000 or start_ms in rows
                or length != _WAVEFORM.size
                or not 1 <= heart <= 250 or result not in (0, 1, 2, 4, 8, 16, 32, 64, 128)
                or not re.fullmatch(rb"[0-9A-Za-z._-]*", version_text)):
            if strict:
                raise ValueError("心电记录字段无效")
            pos += length
            continue
        samples = _WAVEFORM.unpack_from(data, pos)
        pos += length
        if any(not math.isfinite(sample) for sample in samples):
            if strict:
                raise ValueError("心电波形包含无效采样")
            continue
        instant = dt.datetime.fromtimestamp(start, tz=timezone)
        meta_json = SOURCE_META if strict else json.dumps(
            {
                "source": "watch_ecg_file_v0",
                "source_version": version_text.decode("ascii"),
            },
            ensure_ascii=False,
            separators=(",", ":"),
        )
        rows[start_ms] = {
            "start_ms": start_ms, "end_ms": end_ms, "date": instant.date().isoformat(),
            "start_iso": instant.isoformat(timespec="seconds"), "classification": "华为手表心电记录",
            "classification_code": result, "avg_hr": heart, "sample_rate_hz": 500,
            "duration_s": 30, "lead_count": 1,
            "meta_json": meta_json,
            "waveform_gz": encode_waveform([sample / 1_000_000 for sample in samples]),
            "updated_at_ms": now_ms,
        }
    if not rows:
        raise ValueError("文件内没有完整心电记录")
    return list(rows.values())
