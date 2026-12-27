"""Store and classify pulse-wave rhythm records read directly from a wearable."""

from __future__ import annotations

from contextlib import closing
import datetime as dt
import json
import math
from pathlib import Path
import re
import sqlite3

from db import open_health_db

SOURCE = "watch_independent_700004"
STATUS_META_KEY = "watch_pulse_arrhythmia_status_json"
LATEST_META_KEY = "watch_pulse_arrhythmia_last_record_ms"
LAST_FILTER_META_KEY = "watch_pulse_arrhythmia_last_watch_time_ms"
DEVICE_NAME_META_KEY = "watch_pulse_arrhythmia_device_name"
HISTORY_FLOOR_META_KEY = "watch_pulse_arrhythmia_history_floor_ms"
HISTORY_NEXT_END_META_KEY = "watch_pulse_arrhythmia_history_next_end_ms"
HISTORY_COMPLETE_META_KEY = "watch_pulse_arrhythmia_history_complete"
RESUME_NEEDED_META_KEY = "watch_pulse_arrhythmia_resume_needed"
CHECKED_THROUGH_META_KEY = "watch_pulse_arrhythmia_checked_through_ms"
RESUME_START_META_KEY = "watch_pulse_arrhythmia_resume_start_ms"
WINDOW_END_META_KEY = "watch_pulse_arrhythmia_window_end_ms"
CHECK_OVERLAP_MS = 15 * 60_000
UNSUPPORTED_RECHECK_MS = 6 * 3_600_000
MAX_RECORDS = 512
MAX_INTERVALS = 512
MIN_VALID_MS = 946_684_800_000
MAX_FUTURE_SKEW_MS = 86_400_000
WAVE_CLASS_CODES = {1: 0, 2: 3, 6: 6, 8: 8}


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


def _device_meta(connection: sqlite3.Connection, device_key: str) -> dict:
    if not connection.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='watch_pulse_sync_state'"
    ).fetchone():
        return {}
    row = connection.execute(
        "SELECT state_json FROM watch_pulse_sync_state WHERE device_key = ?", (device_key,)
    ).fetchone()
    try:
        meta = json.loads(row[0]) if row else {}
    except (TypeError, ValueError):
        return {}
    return meta if isinstance(meta, dict) else {}


def _valid_device_key(value: object) -> str:
    return value if isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) else ""


def _read_previous_capability(meta: dict) -> dict:
    raw = meta.get(STATUS_META_KEY)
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
    device_name: str = "",
    device_key: str = "",
) -> tuple[int, int] | None:
    if not isinstance(item, dict):
        return None
    raw_start_ms = item.get("start_ms")
    raw_start_valid = (
        not isinstance(raw_start_ms, bool)
        and isinstance(raw_start_ms, int)
        and MIN_VALID_MS <= raw_start_ms <= now_ms + MAX_FUTURE_SKEW_MS
    )
    watch_start_ms = item.get("watch_start_ms")
    watch_start_valid = not (
        isinstance(watch_start_ms, bool)
        or not isinstance(watch_start_ms, int)
        or watch_start_ms < MIN_VALID_MS
        or watch_start_ms > now_ms + MAX_FUTURE_SKEW_MS
    )
    if watch_start_valid:
        # The file-entry header is the authoritative UTC start time. Older app
        # versions could replace it with a local-wall-clock timestamp from the PPG
        # detail, producing a record eight hours in the future.
        start_ms = watch_start_ms
    elif raw_start_valid:
        start_ms = raw_start_ms
        watch_start_ms = raw_start_ms
    else:
        return None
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
        "watch_start_ms": watch_start_ms,
        "intervals": intervals,
        "classes": classes,
        "amplitudes": amplitudes,
        "first_valley": _positive_int(item.get("first_valley"), 1000),
        "wave_class_source": "wearable_700004",
    }
    if device_name:
        detail["device_name"] = device_name
    if device_key:
        detail["watch_device_key"] = device_key
    if valid:
        detail["min"] = round(60000 / max(valid))
        detail["max"] = round(60000 / min(valid))
    result = connection.execute(
        """
        INSERT INTO pulse_arrhythmia_local (start_ms, code, hr, detail_json)
        VALUES (?, ?, ?, ?)
        ON CONFLICT(start_ms) DO UPDATE SET
            code = excluded.code,
            hr = excluded.hr,
            detail_json = excluded.detail_json
        WHERE NOT json_valid(pulse_arrhythmia_local.detail_json)
           OR json_extract(pulse_arrhythmia_local.detail_json, '$.watch_device_key') IS NULL
           OR json_extract(pulse_arrhythmia_local.detail_json, '$.watch_device_key') = ?
        """,
        (start_ms, code, average_heart_rate, json.dumps(detail, ensure_ascii=False, separators=(",", ":")), device_key),
    )
    return (start_ms, watch_start_ms) if result.rowcount else None


def _reconcile_inconsistent_watch_records(
    connection: sqlite3.Connection,
    watch_anchor_ms: int,
) -> int:
    """Repair or remove legacy 700004 rows whose time is later than the watch cursor."""
    if watch_anchor_ms <= MIN_VALID_MS:
        return 0
    stale: list[tuple[int, object]] = []
    rows = connection.execute(
        "SELECT start_ms, detail_json FROM pulse_arrhythmia_local WHERE start_ms > ?",
        (watch_anchor_ms + 5 * 60_000,),
    )
    for start_ms, raw_detail in rows:
        try:
            detail = json.loads(raw_detail) if isinstance(raw_detail, str) else {}
        except (TypeError, ValueError):
            continue
        if isinstance(detail, dict) and detail.get("source") == SOURCE and not detail.get("watch_device_key"):
            stale.append((start_ms, detail))
    if not stale:
        return 0
    target_exists = connection.execute(
        "SELECT 1 FROM pulse_arrhythmia_local WHERE start_ms = ?",
        (watch_anchor_ms,),
    ).fetchone()
    if len(stale) == 1 and target_exists is None:
        stale_start, detail = stale[0]
        difference = stale_start - watch_anchor_ms
        timezone_shift = round(difference / (15 * 60_000)) * 15 * 60_000
        if (
            15 * 60_000 <= timezone_shift <= 14 * 3_600_000
            and abs(difference - timezone_shift) <= 5 * 60_000
        ):
            detail["watch_start_ms"] = watch_anchor_ms
            connection.execute(
                """
                UPDATE pulse_arrhythmia_local
                SET start_ms = ?, detail_json = ?
                WHERE start_ms = ?
                """,
                (
                    watch_anchor_ms,
                    json.dumps(detail, ensure_ascii=False, separators=(",", ":")),
                    stale_start,
                ),
            )
            return 1
    if stale:
        connection.executemany(
            "DELETE FROM pulse_arrhythmia_local WHERE start_ms = ?",
            ((start_ms,) for start_ms, _ in stale),
        )
    return len(stale)


def _latest_watch_record_start(connection: sqlite3.Connection) -> int:
    latest = 0
    rows = connection.execute(
        "SELECT start_ms, detail_json FROM pulse_arrhythmia_local ORDER BY start_ms DESC"
    )
    for start_ms, raw_detail in rows:
        if isinstance(start_ms, int) and start_ms > latest:
            try:
                detail = json.loads(raw_detail) if isinstance(raw_detail, str) else {}
            except (TypeError, ValueError):
                continue
            if isinstance(detail, dict) and detail.get("source") == SOURCE:
                latest = start_ms
                break
    return latest


# Recent coverage and older holes are independent. Times are inclusive device seconds.
RECENT_MS = 2 * 3_600_000
BACKFILL_MS = 6 * 3_600_000
BACKFILL_INTERVAL_MS = 3_600_000
PENDING_RANGES = "pending_ranges_ms"
NEXT_BACKFILL = "next_small_backfill_ms"
STALLED_BACKFILLS = "stalled_backfills"


def _pulse_ranges(meta, now):
    """Migrate a device's old descending cursor without forgetting the newer, unqueried tail."""
    floor = now - 30 * 86_400_000
    through = int(meta.get(CHECKED_THROUGH_META_KEY) or 0)
    if PENDING_RANGES in meta:
        ranges = list(meta[PENDING_RANGES])
    elif meta.get(RESUME_NEEDED_META_KEY) == "1":
        start = int(meta.get(RESUME_START_META_KEY) or floor)
        end = int(meta.get(HISTORY_NEXT_END_META_KEY) or now)
        ranges = [(start, end)]
        through = max(through, int(meta.get(WINDOW_END_META_KEY) or end))
    else:
        ranges = []
    ranges.append((through + 1000, now))
    merged = []
    for lo, hi in sorted(ranges, key=lambda interval: interval[0]):
        lo, hi = max(floor, lo // 1000 * 1000), min(now, hi)
        if lo > hi:
            continue
        if merged and lo <= merged[-1][1] + 1000:
            merged[-1][1] = max(merged[-1][1], hi)
        else:
            merged.append([lo, hi])
    return merged


def _apply_pulse_window(ranges, progress, now):
    start = _positive_int(progress.get("window_start_ms"), now)
    end = _positive_int(progress.get("window_end_ms"), now)
    if not start or not end or start > end:
        return ranges
    if progress.get("history_complete") is not True:
        paused = _positive_int(progress.get("resume_end_ms"), end)
        if paused is None or paused < start or paused >= end:
            return ranges
        start = paused + 1000
    remaining = []
    for lo, hi in ranges:
        if hi < start or lo > end:
            remaining.append([lo, hi])
        else:
            if lo < start:
                remaining.append([lo, start - 1000])
            if hi > end:
                remaining.append([end + 1000, hi])
    return remaining


def _recent_plan(meta, now, supported):
    now = now // 1000 * 1000
    through = int(meta.get(CHECKED_THROUGH_META_KEY) or 0)
    start = max(now - RECENT_MS, min(now, through) - CHECK_OVERLAP_MS)
    plan = {"mode": "recent", "floor_ms": now - 30 * 86_400_000, "start_ms": start,
            "end_ms": now, "confirmed_support": supported}
    if supported and now >= int(meta.get(NEXT_BACKFILL) or 0):
        older = [(lo, min(hi, start - 1000)) for lo, hi in _pulse_ranges(meta, now) if lo < start]
        if older:
            lo, hi = older[-1]
            plan.update(backfill_start_ms=max(lo, hi - BACKFILL_MS + 1000), backfill_end_ms=hi)
    return plan


def _save_recent_progress(meta, progress, now):
    end = _positive_int(progress.get("window_end_ms"), now)
    if not end or end < int(meta.get(CHECKED_THROUGH_META_KEY) or 0):
        return {}
    ranges = _apply_pulse_window(_pulse_ranges(meta, end), progress, end)
    updates = {}
    if progress.get("backfill_attempted") is True:
        older = progress.get("backfill")
        before = ranges
        if isinstance(older, dict):
            ranges = _apply_pulse_window(ranges, older, end)
        # A complete empty window advances coverage too. Only penalise repeated stalls,
        # never defer the independent latest-record query.
        stalls = 0 if ranges != before else min(4, int(meta.get(STALLED_BACKFILLS) or 0) + 1)
        updates[STALLED_BACKFILLS] = stalls
        updates[NEXT_BACKFILL] = now + BACKFILL_INTERVAL_MS * (1 << max(0, stalls - 1))
    updates[PENDING_RANGES] = ranges
    updates[CHECKED_THROUGH_META_KEY] = str(end)
    updates[HISTORY_COMPLETE_META_KEY] = "0" if ranges else "1"
    updates[RESUME_NEEDED_META_KEY] = "1" if ranges else "0"
    return updates


def store_watch_pulse_arrhythmia(
    connection: sqlite3.Connection,
    payload: dict,
    now_ms: int,
) -> dict:
    """Store watch rhythm observations and capability state in the shared HP database."""
    raw_records = payload.get("pulse_arrhythmia_records") or []
    if not isinstance(raw_records, list) or len(raw_records) > MAX_RECORDS:
        raise ValueError("手表脉搏波心律失常记录数量异常")
    raw_device_name = payload.get("watch_device_name")
    device_name = (
        raw_device_name.strip()[:80]
        if isinstance(raw_device_name, str)
        else ""
    )
    device_key = _valid_device_key(payload.get("watch_checkpoint_key"))
    current_meta = _device_meta(connection, device_key) if device_key else _meta(connection)
    previous = _read_previous_capability(current_meta)
    incoming_capability = payload.get("pulse_arrhythmia_capability")
    capability = _normalize_capability(
        incoming_capability,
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
            stored = _store_record(connection, item, now_ms, device_name, device_key)
            if stored is not None:
                stored_starts.append(stored[0])
                stored_watch_times.append(stored[1])
        metadata = {
            STATUS_META_KEY: json.dumps(capability, ensure_ascii=False, separators=(",", ":")),
        }
        if device_name:
            metadata[DEVICE_NAME_META_KEY] = device_name
        previous_watch = int(current_meta.get(LAST_FILTER_META_KEY) or 0)
        watch_anchor_ms = max([previous_watch, *stored_watch_times])
        if not device_key:
            _reconcile_inconsistent_watch_records(connection, watch_anchor_ms)
        metadata[LATEST_META_KEY] = str(
            max([int(current_meta.get(LATEST_META_KEY) or 0), *stored_starts])
            if device_key else _latest_watch_record_start(connection)
        )
        if stored_starts or watch_anchor_ms > previous_watch:
            metadata[LAST_FILTER_META_KEY] = str(watch_anchor_ms)
        mode = str(progress.get("mode") or "")
        resume_end_ms = _positive_int(progress.get("resume_end_ms"), 9_000_000_000_000)
        history_complete = progress.get("history_complete") is True
        confirmed = isinstance(incoming_capability, dict) and incoming_capability.get("state") == "supported"
        if capability.get("state") == "unsupported":
            if not device_key:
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
        if confirmed and mode in {"history", "incremental"} and resume_end_ms is not None:
            query_end_ms = _positive_int(progress.get("window_end_ms"), now_ms)
            query_start_ms = _positive_int(progress.get("window_start_ms"), now_ms)
            if query_end_ms is not None and query_start_ms is not None and query_start_ms <= query_end_ms:
                metadata[RESUME_START_META_KEY] = str(query_start_ms)
                metadata[WINDOW_END_META_KEY] = str(query_end_ms)
                if history_complete:
                    metadata[CHECKED_THROUGH_META_KEY] = str(max(
                        query_end_ms, int(current_meta.get(CHECKED_THROUGH_META_KEY) or 0)
                    ))
        if device_key and confirmed and mode == "recent":
            metadata.update(_save_recent_progress(current_meta, progress, now_ms))
        if device_key:
            if not raw_records and not progress and incoming_capability is None:
                return {"records": 0, "capability": capability}
            connection.execute(
                """INSERT INTO watch_pulse_sync_state (device_key, state_json) VALUES (?, ?)
                   ON CONFLICT(device_key) DO UPDATE SET state_json = excluded.state_json""",
                (device_key, json.dumps({**current_meta, **metadata}, separators=(",", ":"))),
            )
            # Preserve HP's existing display metadata without using it for another device's cursor.
            metadata = {STATUS_META_KEY: metadata[STATUS_META_KEY]}
            metadata[DEVICE_NAME_META_KEY] = device_name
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


def watch_pulse_arrhythmia_sync_hint(database_path: str, now_ms: int = 0, device_key: str = "") -> str:
    """Return the next bounded history/incremental range without changing the database."""
    now = now_ms if isinstance(now_ms, int) and now_ms > MIN_VALID_MS else int(
        dt.datetime.now().timestamp() * 1000
    )
    floor_ms = max(MIN_VALID_MS, now - 30 * 86_400_000)
    meta: dict[str, str] = {}
    stored_floor = 0
    last_record = 0
    last_watch_time = 0
    stored_end = 0
    checked_through = 0
    pending_start = 0
    window_end = 0
    device_key = _valid_device_key(device_key)
    path = Path(database_path)
    if path.is_file():
        with closing(open_health_db(path, readonly=True)) as connection:
            meta = _device_meta(connection, device_key) if device_key else _meta(connection)
    previous = _read_previous_capability(meta)
    checked_at = previous.get("checked_at_ms")
    if device_key and previous.get("state") == "unsupported" and isinstance(checked_at, int):
        if 0 <= now - checked_at < UNSUPPORTED_RECHECK_MS:
            return json.dumps({"mode": "deferred", "floor_ms": floor_ms, "start_ms": now, "end_ms": now})
    if device_key:
        return json.dumps(_recent_plan(meta, now, previous.get("state") == "supported"))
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
        checked_through = int(meta.get(CHECKED_THROUGH_META_KEY) or 0)
        pending_start = int(meta.get(RESUME_START_META_KEY) or 0)
        window_end = int(meta.get(WINDOW_END_META_KEY) or 0)
    except (TypeError, ValueError):
        last_record = 0
        last_watch_time = 0
        stored_end = 0
        resume_needed = False
        history_complete = False
    if (
        not history_complete
        and not resume_needed
        and stored_floor > MIN_VALID_MS
        and stored_end == stored_floor
        and (last_watch_time > MIN_VALID_MS or last_record > MIN_VALID_MS)
    ):
        # Older HP builds could overwrite history_complete when an incremental query
        # returned an empty result. A completed cursor at the floor plus saved watch
        # records identifies that state, so upgrade does not rescan all history.
        history_complete = True
    if not history_complete:
        start_ms = floor_ms
        end_ms = stored_end if resume_needed and stored_end > start_ms else now
        mode = "history"
    else:
        if resume_needed and stored_end > floor_ms:
            start_ms = pending_start if floor_ms <= pending_start < stored_end else floor_ms
            end_ms = stored_end
        else:
            if MIN_VALID_MS <= checked_through <= now:
                start_ms = max(floor_ms, checked_through - CHECK_OVERLAP_MS)
            elif last_watch_time > 0:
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
            "window_end_ms": window_end if resume_needed and end_ms <= window_end <= now else end_ms,
        },
        separators=(",", ":"),
    )
