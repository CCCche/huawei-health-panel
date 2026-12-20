"""Store and classify pulse-wave rhythm records read directly from a wearable."""

from __future__ import annotations

from contextlib import closing
import datetime as dt
import json
import math
from pathlib import Path
import sqlite3

from db import open_health_db

SOURCE = "watch_independent_700004"
STATUS_META_KEY = "watch_pulse_arrhythmia_status_json"
LATEST_META_KEY = "watch_pulse_arrhythmia_last_record_ms"
LAST_FILTER_META_KEY = "watch_pulse_arrhythmia_last_watch_time_ms"
HISTORY_FLOOR_META_KEY = "watch_pulse_arrhythmia_history_floor_ms"
HISTORY_NEXT_END_META_KEY = "watch_pulse_arrhythmia_history_next_end_ms"
HISTORY_COMPLETE_META_KEY = "watch_pulse_arrhythmia_history_complete"
RESUME_NEEDED_META_KEY = "watch_pulse_arrhythmia_resume_needed"
MAX_RECORDS = 512
MAX_INTERVALS = 512
MIN_VALID_MS = 946_684_800_000
MAX_FUTURE_SKEW_MS = 86_400_000
WAVE_CLASS_CODES = {1: 0, 2: 3, 6: 6, 8: 8}
CLASS_LABELS = {
    0: "未见明显异常",
    1: "不规则心律",
    4: "疑似房颤",
    6: "信号不足",
    8: "疑似早搏",
}


def _quantile(sorted_values: list[float], quantile: float) -> float:
    if not sorted_values:
        return 0.0
    position = (len(sorted_values) - 1) * quantile
    low = int(math.floor(position))
    high = min(len(sorted_values) - 1, low + 1)
    return sorted_values[low] + (sorted_values[high] - sorted_values[low]) * (position - low)


def classify_rr(intervals: list[int]) -> tuple[int, float | None]:
    """Classify one measurement with the same categories used by Health Panel."""
    values = [
        float(value)
        for value in intervals
        if isinstance(value, int) and 240 <= value <= 2400
    ]
    if len(values) < 8:
        return 6, None
    sorted_rr = sorted(values)
    median_rr = _quantile(sorted_rr, 0.50)
    q10 = _quantile(sorted_rr, 0.10)
    q90 = _quantile(sorted_rr, 0.90)
    mean_rr = sum(values) / len(values)
    standard_deviation = math.sqrt(
        sum((value - mean_rr) ** 2 for value in values) / len(values)
    )
    cv_rr = standard_deviation / mean_rr if mean_rr > 0 else 0.0
    iqr_ratio = (
        (_quantile(sorted_rr, 0.75) - _quantile(sorted_rr, 0.25)) / median_rr
        if median_rr > 0
        else 0.0
    )
    differences = [
        abs(values[index + 1] - values[index]) for index in range(len(values) - 1)
    ]
    rmssd_ratio = (
        math.sqrt(sum(diff * diff for diff in differences) / len(differences)) / median_rr
        if differences and median_rr > 0
        else 0.0
    )
    irregular_step_ratio = (
        sum(1 for diff in differences if diff / median_rr > 0.15) / len(differences)
        if differences and median_rr > 0
        else 0.0
    )
    premature_count = 0
    for index, value in enumerate(values):
        if (
            value < 0.80 * median_rr
            and index + 1 < len(values)
            and values[index + 1] > 1.05 * median_rr
        ):
            premature_count += 1
    if (
        irregular_step_ratio >= 0.40
        and cv_rr >= 0.12
        and (rmssd_ratio >= 0.15 or iqr_ratio >= 0.10)
    ):
        code = 4
    elif premature_count >= 1 and irregular_step_ratio < 0.45:
        code = 8
    elif (
        cv_rr >= 0.15
        or ((q90 - q10) >= 200 and (q90 - q10) / median_rr >= 0.22)
        or irregular_step_ratio >= 0.25
    ):
        code = 1
    else:
        code = 0
    return code, round(60000 / mean_rr, 1)


def _meta(connection: sqlite3.Connection) -> dict[str, str]:
    exists = connection.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sync_meta'"
    ).fetchone()
    if not exists:
        return {}
    return {
        str(row["key"]): str(row["value"])
        for row in connection.execute("SELECT key, value FROM sync_meta")
    }


def _read_previous_capability(connection: sqlite3.Connection) -> dict:
    raw = _meta(connection).get(STATUS_META_KEY)
    if not raw:
        return {}
    try:
        value = json.loads(raw)
    except (TypeError, ValueError):
        return {}
    return value if isinstance(value, dict) else {}


def _normalize_capability(raw: object, now_ms: int, previous: dict) -> dict:
    if not isinstance(raw, dict):
        return previous or {
            "state": "unknown",
            "reason_code": "not_checked",
            "message": "连接并同步一次后，将检查当前设备是否提供脉搏波心律失常原始记录。",
            "checked_at_ms": 0,
        }
    state = str(raw.get("state") or "error")
    if state not in {"supported", "unsupported", "error", "unknown"}:
        state = "error"
    reason_code = str(raw.get("reason_code") or "")
    message = str(raw.get("message") or "")[:240]
    checked_at = raw.get("checked_at_ms")
    if not isinstance(checked_at, int) or checked_at <= 0:
        checked_at = now_ms
    capability = {
        "state": state,
        "reason_code": reason_code[:80],
        "message": message,
        "checked_at_ms": checked_at,
    }
    if previous.get("state") == "supported" and state in {"error", "unknown"}:
        capability = {
            **previous,
            "last_error": {
                "reason_code": reason_code,
                "message": message,
                "checked_at_ms": checked_at,
            },
            "checked_at_ms": checked_at,
        }
    return capability


def _positive_int(value: object, upper: int) -> int | None:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0 or value > upper:
        return None
    return value


def _normalize_wave_class(value: object) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0 or value > 255:
        return 0
    if value == 0:
        return 0
    return WAVE_CLASS_CODES.get(value, 6)


def _store_record(
    connection: sqlite3.Connection,
    item: object,
    now_ms: int,
) -> tuple[int, int] | None:
    if not isinstance(item, dict):
        return None
    start_ms = item.get("start_ms")
    if (
        isinstance(start_ms, bool)
        or not isinstance(start_ms, int)
        or start_ms < MIN_VALID_MS
        or start_ms > now_ms + MAX_FUTURE_SKEW_MS
    ):
        return None
    watch_start_ms = item.get("watch_start_ms")
    if (
        isinstance(watch_start_ms, bool)
        or not isinstance(watch_start_ms, int)
        or watch_start_ms < MIN_VALID_MS
        or watch_start_ms > now_ms + MAX_FUTURE_SKEW_MS
    ):
        watch_start_ms = start_ms
    raw_intervals = item.get("intervals_ms")
    if not isinstance(raw_intervals, list) or not raw_intervals or len(raw_intervals) > MAX_INTERVALS:
        return None
    intervals = [_positive_int(value, 5000) for value in raw_intervals]
    if any(value is None for value in intervals):
        return None
    raw_classes = item.get("wave_classes")
    if not isinstance(raw_classes, list) or len(raw_classes) > MAX_INTERVALS:
        return None
    classes = [_normalize_wave_class(value) for value in raw_classes[:len(intervals)]]
    classes.extend([0] * (len(intervals) - len(classes)))
    raw_amplitudes = item.get("amplitudes")
    amplitudes: list[int | None] = []
    if isinstance(raw_amplitudes, list) and len(raw_amplitudes) <= MAX_INTERVALS:
        amplitudes = [
            _positive_int(value, 10_000_000)
            if value is not None
            else None
            for value in raw_amplitudes[:len(intervals)]
        ]
    amplitudes.extend([None] * (len(intervals) - len(amplitudes)))
    code, average_heart_rate = classify_rr(intervals)
    valid = [value for value in intervals if 240 <= value <= 2400]
    detail = {
        "source": SOURCE,
        "intervals": intervals,
        "classes": classes,
        "amplitudes": amplitudes,
        "first_valley": _positive_int(item.get("first_valley"), 1000),
        "wave_class_source": "wearable_700004",
    }
    if valid:
        detail["min"] = round(60000 / max(valid))
        detail["max"] = round(60000 / min(valid))
    connection.execute(
        """
        INSERT INTO pulse_arrhythmia_local (start_ms, code, hr, detail_json)
        VALUES (?, ?, ?, ?)
        ON CONFLICT(start_ms) DO UPDATE SET
            code = excluded.code,
            hr = excluded.hr,
            detail_json = excluded.detail_json
        """,
        (start_ms, code, average_heart_rate, json.dumps(detail, ensure_ascii=False, separators=(",", ":"))),
    )
    return start_ms, watch_start_ms


def store_watch_pulse_arrhythmia(
    connection: sqlite3.Connection,
    payload: dict,
    now_ms: int,
) -> dict:
    """Store watch rhythm observations and capability state in the shared HP database."""
    raw_records = payload.get("pulse_arrhythmia_records") or []
    if not isinstance(raw_records, list) or len(raw_records) > MAX_RECORDS:
        raise ValueError("手表脉搏波心律失常记录数量异常")
    previous = _read_previous_capability(connection)
    capability = _normalize_capability(
        payload.get("pulse_arrhythmia_capability"),
        now_ms,
        previous,
    )
    progress = payload.get("pulse_arrhythmia_progress")
    if not isinstance(progress, dict):
        progress = {}
    stored_starts: list[int] = []
    stored_watch_times: list[int] = []
    with connection:
        for item in raw_records:
            stored = _store_record(connection, item, now_ms)
            if stored is not None:
                stored_starts.append(stored[0])
                stored_watch_times.append(stored[1])
        metadata = {
            STATUS_META_KEY: json.dumps(capability, ensure_ascii=False, separators=(",", ":")),
        }
        if stored_starts:
            previous_latest = int(_meta(connection).get(LATEST_META_KEY) or 0)
            previous_watch = int(_meta(connection).get(LAST_FILTER_META_KEY) or 0)
            metadata[LATEST_META_KEY] = str(max([previous_latest, *stored_starts]))
            metadata[LAST_FILTER_META_KEY] = str(max([previous_watch, *stored_watch_times]))
        elif capability.get("state") != "supported":
            metadata[LATEST_META_KEY] = "0"
        current_meta = _meta(connection)
        mode = str(progress.get("mode") or "")
        resume_end_ms = _positive_int(progress.get("resume_end_ms"), 9_000_000_000_000)
        history_complete = progress.get("history_complete") is True
        if capability.get("state") == "unsupported":
            metadata[LAST_FILTER_META_KEY] = "0"
            metadata[HISTORY_COMPLETE_META_KEY] = "0"
            metadata[RESUME_NEEDED_META_KEY] = "0"
        elif mode == "history" and resume_end_ms is not None:
            floor_ms = _positive_int(
                progress.get("floor_ms"),
                9_000_000_000_000,
            ) or int(current_meta.get(HISTORY_FLOOR_META_KEY) or max(MIN_VALID_MS, now_ms - 30 * 86_400_000))
            metadata[HISTORY_FLOOR_META_KEY] = str(floor_ms)
            metadata[HISTORY_NEXT_END_META_KEY] = str(resume_end_ms)
            metadata[RESUME_NEEDED_META_KEY] = "0" if history_complete else "1"
            if history_complete:
                metadata[HISTORY_COMPLETE_META_KEY] = "1"
            else:
                metadata[HISTORY_COMPLETE_META_KEY] = "0"
        elif mode == "incremental" and resume_end_ms is not None:
            metadata[HISTORY_COMPLETE_META_KEY] = "1"
            metadata[RESUME_NEEDED_META_KEY] = "0" if history_complete else "1"
            metadata[HISTORY_NEXT_END_META_KEY] = str(resume_end_ms)
        connection.executemany(
            """
            INSERT INTO sync_meta (key, value) VALUES (?, ?)
            ON CONFLICT(key) DO UPDATE SET value = excluded.value
            """,
            list(metadata.items()),
        )
    return {
        "records": len(stored_starts),
        "capability": capability,
    }


def _clean_record(row: sqlite3.Row) -> dict | None:
    try:
        detail = json.loads(row["detail_json"] or "{}")
    except (TypeError, ValueError):
        return None
    if not isinstance(detail, dict) or detail.get("source") != SOURCE:
        return None
    code = int(row["code"])
    return {
        "start_ms": int(row["start_ms"]),
        "code": code,
        "label": CLASS_LABELS.get(code, "未分类"),
        "hr": row["hr"],
        "min": detail.get("min"),
        "max": detail.get("max"),
        "intervals": detail.get("intervals") or [],
        "classes": detail.get("classes") or [],
        "amplitudes": detail.get("amplitudes") or [],
        "first_valley": detail.get("first_valley"),
        "source": SOURCE,
    }


def watch_pulse_arrhythmia_summary(database_path: str) -> str:
    """Return capability and recent watch-only rhythm records for the settings dialog."""
    path = Path(database_path)
    capability = {
        "state": "unknown",
        "reason_code": "not_checked",
        "message": "连接并同步一次后，将检查当前设备是否提供脉搏波心律失常原始记录。",
        "checked_at_ms": 0,
    }
    records: list[dict] = []
    if path.is_file():
        with closing(open_health_db(path, readonly=True)) as connection:
            meta = _meta(connection)
            try:
                parsed = json.loads(meta.get(STATUS_META_KEY) or "{}")
                if isinstance(parsed, dict):
                    capability = parsed
            except (TypeError, ValueError):
                pass
            table = connection.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='pulse_arrhythmia_local'"
            ).fetchone()
            if table:
                for row in connection.execute(
                    """
                    SELECT start_ms, code, hr, detail_json
                    FROM pulse_arrhythmia_local
                    ORDER BY start_ms DESC
                    """
                ):
                    cleaned = _clean_record(row)
                    if cleaned is not None:
                        records.append(cleaned)
    dates = []
    if records:
        zone = dt.datetime.now().astimezone().tzinfo
        dates = [
            dt.datetime.fromtimestamp(record["start_ms"] / 1000, zone).strftime("%Y-%m-%d")
            for record in records
        ]
    result = {
        "capability": capability,
        "record_count": len(records),
        "date_min": min(dates) if dates else None,
        "date_max": max(dates) if dates else None,
        "recent": records[:12],
        "latest": records[0] if records else None,
        "source_label": "本软件算法",
    }
    return json.dumps(result, ensure_ascii=False, separators=(",", ":"))


def latest_watch_pulse_arrhythmia_ms(database_path: str) -> int:
    path = Path(database_path)
    if not path.is_file():
        return 0
    with closing(open_health_db(path, readonly=True)) as connection:
        meta = _meta(connection)
        try:
            capability = json.loads(meta.get(STATUS_META_KEY) or "{}")
        except (TypeError, ValueError):
            capability = {}
        if capability.get("state") != "supported":
            return 0
        try:
            return max(0, int(meta.get(LATEST_META_KEY) or 0))
        except (TypeError, ValueError):
            return 0


def watch_pulse_arrhythmia_sync_hint(database_path: str, now_ms: int = 0) -> str:
    """Return the next bounded history/incremental range without changing the database."""
    now = now_ms if isinstance(now_ms, int) and now_ms > MIN_VALID_MS else int(
        dt.datetime.now().timestamp() * 1000
    )
    floor_ms = max(MIN_VALID_MS, now - 30 * 86_400_000)
    meta: dict[str, str] = {}
    path = Path(database_path)
    if path.is_file():
        with closing(open_health_db(path, readonly=True)) as connection:
            meta = _meta(connection)
    try:
        history_complete = meta.get(HISTORY_COMPLETE_META_KEY) == "1"
        resume_needed = meta.get(RESUME_NEEDED_META_KEY) == "1"
        stored_floor = int(meta.get(HISTORY_FLOOR_META_KEY) or 0)
        if stored_floor > MIN_VALID_MS:
            if history_complete and not resume_needed:
                floor_ms = min(now, max(floor_ms, stored_floor))
            else:
                floor_ms = min(now, stored_floor)
        last_record = int(meta.get(LATEST_META_KEY) or 0)
        last_watch_time = int(meta.get(LAST_FILTER_META_KEY) or 0)
        stored_end = int(meta.get(HISTORY_NEXT_END_META_KEY) or 0)
    except (TypeError, ValueError):
        last_record = 0
        last_watch_time = 0
        stored_end = 0
        resume_needed = False
        history_complete = False
    if not history_complete:
        start_ms = floor_ms
        end_ms = stored_end if resume_needed and stored_end > start_ms else now
        mode = "history"
    else:
        if resume_needed and stored_end > floor_ms:
            start_ms = floor_ms
            end_ms = stored_end
        else:
            if last_watch_time > 0:
                start_ms = max(floor_ms, last_watch_time + 1000)
            elif last_record > 0:
                # Older HP databases predate the separate device-filter timestamp.
                # Overlap one day once so an 8–14 hour device clock bias cannot skip records.
                start_ms = max(floor_ms, last_record - 24 * 3_600_000)
            else:
                start_ms = floor_ms
            end_ms = now
        mode = "incremental"
    end_ms = min(now, max(start_ms, end_ms))
    return json.dumps(
        {
            "mode": mode,
            "floor_ms": floor_ms,
            "start_ms": start_ms,
            "end_ms": end_ms,
        },
        separators=(",", ":"),
    )
