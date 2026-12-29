"""Import Health Panel watch observations into the normalized HP SQLite schema."""

from __future__ import annotations

import base64
from collections import Counter, defaultdict
from contextlib import closing
import datetime as dt
import gzip
import json
import math
from pathlib import Path
import re

from db import open_health_db, upsert_batch
from ecg import decode_waveform
from watch_pulse_arrhythmia import store_watch_pulse_arrhythmia

MAX_SAMPLES = 5000
MAX_SLEEP_SEGMENTS = 20000
MAX_TRUE_SLEEP_NIGHTS = 1000
MAX_STRESS_SAMPLES = 5000
MAX_DICTIONARY_SAMPLES = 60000
MAX_EMOTION_SAMPLES = 4096
MAX_WORKOUTS = 1000
MAX_WORKOUT_HR_SAMPLES = 4096
MAX_TOTAL_WORKOUT_HR_SAMPLES = 16384
MAX_WORKOUT_GPS_POINTS = 12000
MAX_ECG_RECORDS = 32
MAX_ECG_WAVEFORM_B64 = 65536
MAX_GLANCE_REPORTS = 4096
# One sync may now carry bounded workout heart-rate pages, GPS points and compressed ECG
# waveforms. Every collection still has its own strict count/format limit above and below.
MAX_PAYLOAD_BYTES = 8_000_000
ACTIVITY_METRICS = {"light", "deep", "rem", "awake", "nap"}
CHECKPOINT_STREAMS = {
    "activity", "activity_backfill", "activity_backfill_oldest_v2",
    "basic_sleep", "true_sleep", "stress", "rri", "ecg", "hrv",
    "skin_temperature", "body_temperature", "altitude", "emotion_pages", "osa", "workout",
    "hrv_recheck", "skin_recheck", "body_recheck", "altitude_recheck", "osa_recheck",
    "glance_report", "glance_report_recheck", "emotion_config", "activity_rings",
    "daily_rings_recheck", "emotion_recheck_v2", "rest_config", "fitness_fields", "intensity",
    "true_sleep_details_v2", "glance_report_details_v4", "activity_ring_goals_v2",
    "workout_details_v3",
}
SPORT_NAMES = {
    140: "力量训练",
    210: "攀岩",
    257: "户外步行",
    258: "户外跑步",
    259: "户外骑行",
    260: "室内骑行",
    262: "泳池游泳",
    264: "室内跑步",
    265: "椭圆机",
    266: "开放水域游泳",
    273: "徒步",
    274: "登山",
    280: "越野跑",
    281: "划船机",
    282: "自由训练",
    283: "跳绳",
    10001: "HIIT",
}
GLANCE_FIELD_RANGES = {
    "averageHeartRate": (1, 250),
    "heartRateVariability": (1, 1000),
    "bloodOxygen": (50, 100),
    "pressure": (0, 100),
    "heartType": (0, 100000),
    "heartResult": (0, 100000),
    "arrhythmiaTotal": (0, 100000),
    "arrhythmiaRule": (0, 100000),
    "arrhythmiaAfPrem": (0, 100000),
    "arrhythmiaAfAtrial": (0, 100000),
    "sleepApneaGrade": (0, 1000),
    "systolicPressure": (50, 260),
    "diastolicPressure": (30, 180),
    "bpheartRate": (1, 250),
}
GLANCE_TIMESTAMP_FIELDS = {"hrvTimestamp", "sleepApneaTimestamp"}


def _local_datetime(ms: int) -> dt.datetime:
    return dt.datetime.fromtimestamp(ms / 1000.0).astimezone()


def _date(ms: int) -> str:
    return _local_datetime(ms).date().isoformat()


def _iso(ms: int) -> str:
    return _local_datetime(ms).isoformat(timespec="seconds")


def _hour_ms(ms: int) -> int:
    value = _local_datetime(ms).replace(minute=0, second=0, microsecond=0)
    return int(value.timestamp() * 1000)


def _integer(value, upper: int, lower: int = 0) -> int | None:
    if isinstance(value, bool) or not isinstance(value, int):
        return None
    return value if lower <= value <= upper else None


def _valid_ms(value, now_ms: int) -> int | None:
    parsed = _integer(value, now_ms + 86400_000, 946684800000)
    return parsed


def _bounded_score(value, low: float, high: float) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    result = float(value)
    return result if math.isfinite(result) and low <= result <= high else None


def _daily_bucket(daily: dict[str, dict], date: str) -> dict:
    return daily.setdefault(
        date,
        {
            "steps": 0,
            "calories_kcal": 0.0,
            "distance_m": 0.0,
            "active_duration_s": 0,
            "active_hours": set(),
            "hr_min": None,
            "hr_max": None,
            "hr_sum": 0.0,
            "hr_count": 0,
            "hr_last": None,
            "_hr_last_ms": 0,
            "hr_rest": None,
            "_hr_rest_last_ms": 0,
            "spo2_min": None,
            "spo2_max": None,
            "spo2_sum": 0.0,
            "spo2_count": 0,
            "spo2_last": None,
            "stress_min": None,
            "stress_max": None,
            "stress_sum": 0.0,
            "stress_count": 0,
            "stress_last": None,
            "hrv_min": None,
            "hrv_max": None,
            "hrv_sum": 0.0,
            "hrv_count": 0,
            "hrv_last": None,
            "temp_min": None,
            "temp_max": None,
            "temp_sum": 0.0,
            "temp_count": 0,
            "temp_last": None,
            "altitude_min": None,
            "altitude_max": None,
            "altitude_sum": 0.0,
            "altitude_count": 0,
            "altitude_last": None,
            "_altitude_last_ms": 0,
            "sleep_total_min": 0.0,
            "sleep_deep_min": 0.0,
            "sleep_light_min": 0.0,
            "sleep_rem_min": 0.0,
            "sleep_awake_min": 0.0,
            "sleep_nap_min": 0.0,
            "sleep_score": None,
            "sleep_avg_hr": None,
            "sleep_avg_spo2": None,
            "sleep_avg_hrv": None,
            "sleep_avg_breath_rate": None,
            "_steps": False,
            "_calories": False,
            "_distance": False,
            "_active_detail": False,
        },
    )


def _extreme(bucket: dict, prefix: str, value: float) -> None:
    low_key, high_key = f"{prefix}_min", f"{prefix}_max"
    bucket[low_key] = value if bucket[low_key] is None else min(bucket[low_key], value)
    bucket[high_key] = value if bucket[high_key] is None else max(bucket[high_key], value)


def _build_sleep_sessions(
    raw_segments: list,
    now_ms: int,
    daily: dict[str, dict],
) -> list[dict]:
    segments: list[tuple[int, int, str]] = []
    for item in raw_segments[:MAX_SLEEP_SEGMENTS]:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        end = _valid_ms(item.get("end_ms"), now_ms)
        stage = item.get("stage")
        if start is None or end is None or end <= start or end - start > 24 * 3600_000:
            continue
        if stage not in ACTIVITY_METRICS:
            continue
        segments.append((start, end, stage))
    segments.sort(key=lambda row: (row[0], row[1]))

    groups: list[list[tuple[int, int, str]]] = []
    current: list[tuple[int, int, str]] = []
    previous_end = 0
    for segment in segments:
        if current and (
            segment[0] - previous_end > 30 * 60_000
            or (segment[2] == "nap") != (current[-1][2] == "nap")
        ):
            groups.append(current)
            current = []
            previous_end = 0
        current.append(segment)
        previous_end = max(previous_end, segment[1])
    if current:
        groups.append(current)

    sessions: list[dict] = []
    for group in groups:
        start_ms = min(row[0] for row in group)
        end_ms = max(row[1] for row in group)
        totals: defaultdict[str, float] = defaultdict(float)
        stages = []
        for seg_start, seg_end, stage in group:
            minutes = round((seg_end - seg_start) / 60_000.0, 2)
            totals[stage] += minutes
            stages.append(
                {
                    "stage": stage,
                    "start_ms": seg_start,
                    "end_ms": seg_end,
                    "min": minutes,
                }
            )
        is_nap = all(row[2] == "nap" for row in group)
        total_sleep = (
            round(totals["nap"], 1)
            if is_nap
            else round(totals["deep"] + totals["light"] + totals["rem"], 1)
        )
        date = _date(end_ms)
        row = {
            "start_ms": start_ms,
            "end_ms": end_ms,
            "date": date,
            "start_iso": _iso(start_ms),
            "end_iso": _iso(end_ms),
            "session_type": "nap" if is_nap else "night",
            "total_sleep_min": total_sleep,
            "deep_min": round(totals["deep"], 1),
            "light_min": round(totals["light"], 1),
            "rem_min": round(totals["rem"], 1),
            "awake_min": round(totals["awake"], 1),
            "nap_min": round(totals["nap"], 1),
            "sleep_score": None,
            "sleep_latency_min": None,
            "avg_hr": None,
            "avg_hrv": None,
            "avg_breath_rate": None,
            "snore_freq": None,
            "deep_part_score": None,
            "baselines_json": None,
            "stages_json": json.dumps(stages, ensure_ascii=False, separators=(",", ":")),
        }
        sessions.append(row)
        bucket = _daily_bucket(daily, date)
        if not is_nap:
            bucket["sleep_total_min"] += row["total_sleep_min"]
        bucket["sleep_deep_min"] += row["deep_min"]
        bucket["sleep_light_min"] += row["light_min"]
        bucket["sleep_rem_min"] += row["rem_min"]
        bucket["sleep_awake_min"] += row["awake_min"]
        bucket["sleep_nap_min"] += row["nap_min"]
    return sessions


def _average_into(bucket: dict, key: str, value: float | int, weight: float = 1.0) -> None:
    sum_key, count_key = f"_{key}_sum", f"_{key}_count"
    bucket[sum_key] = bucket.get(sum_key, 0.0) + float(value) * weight
    bucket[count_key] = bucket.get(count_key, 0.0) + weight
    bucket[key] = bucket[sum_key] / bucket[count_key]


def _build_true_sleep_sessions(
    raw_nights: list,
    now_ms: int,
    daily: dict[str, dict],
) -> list[dict]:
    sessions: list[dict] = []
    for item in raw_nights[:MAX_TRUE_SLEEP_NIGHTS]:
        if not isinstance(item, dict):
            continue
        start_ms = _valid_ms(item.get("start_ms"), now_ms)
        end_ms = _valid_ms(item.get("end_ms"), now_ms)
        raw_stages = item.get("stages")
        if (
            start_ms is None
            or end_ms is None
            or end_ms <= start_ms
            or end_ms - start_ms > 36 * 3600_000
            or not isinstance(raw_stages, list)
            or len(raw_stages) > 10000
        ):
            continue
        stages = []
        for raw in raw_stages:
            if not isinstance(raw, dict):
                continue
            stage_start = _valid_ms(raw.get("start_ms"), now_ms)
            stage_end = _valid_ms(raw.get("end_ms"), now_ms)
            stage = raw.get("stage")
            if (
                stage_start is None
                or stage_end is None
                or stage_end <= stage_start
                or stage_end - stage_start > 24 * 3600_000
                or stage not in ACTIVITY_METRICS
                or stage_start < start_ms - 60_000
                or stage_end > end_ms + 60_000
            ):
                continue
            minutes = round((stage_end - stage_start) / 60_000.0, 2)
            stages.append(
                {
                    "stage": stage,
                    "start_ms": stage_start,
                    "end_ms": stage_end,
                    "min": minutes,
                }
            )
        naps = [s for s in stages if s["stage"] == "nap"]
        if naps:
            sessions.extend(_build_sleep_sessions(naps, now_ms, daily))
            stages = [s for s in stages if s["stage"] != "nap"]
        if not any(s["stage"] != "awake" for s in stages):
            continue
        if naps:
            start_ms = min(s["start_ms"] for s in stages)
            end_ms = max(s["end_ms"] for s in stages)
        totals: defaultdict[str, float] = defaultdict(float)
        for stage in stages:
            totals[stage["stage"]] += stage["min"]

        date = _date(end_ms)
        bucket = _daily_bucket(daily, date)
        total_sleep = round(totals["deep"] + totals["light"] + totals["rem"], 1)
        score = _integer(item.get("sleep_score"), 100, 1)
        avg_hr = _integer(item.get("avg_heart_rate"), 250, 20)
        avg_spo2 = _integer(item.get("avg_spo2"), 100, 50)
        avg_hrv = _integer(item.get("avg_hrv"), 200, 1)
        avg_breath = _integer(item.get("avg_breath_rate"), 80, 6)
        details = {}
        raw_details = item.get("details")
        if isinstance(raw_details, dict):
            for key, limit in {
                "efficiency": 100, "latency_min": 1440, "snore_freq": 1000, "deep_part_score": 100,
                "wake_count": 1000, "rdi": 100, "data_quality": 100, "min_hr": 250, "max_hr": 250,
                "min_hrv": 200, "max_hrv": 200, "min_spo2": 100, "max_spo2": 100,
                "min_breath": 80, "max_breath": 80,
            }.items():
                number = _integer(raw_details.get(key), limit)
                if number is not None:
                    details[key] = number
            times = {}
            for key in ("bed", "fall_asleep", "wakeup", "rising"):
                stamp = _valid_ms(raw_details.get(key + "_ms"), now_ms)
                if stamp and start_ms - 6 * 3600_000 <= stamp <= end_ms + 6 * 3600_000:
                    times[key] = stamp
            if list(times.values()) == sorted(times.values()):
                details.update({key + "_ms": stamp for key, stamp in times.items()})
            if total_sleep > bucket.get("_longest_summary", 0):
                bucket["_longest_summary"] = total_sleep
                bucket["sleep_details"] = details
        row = {
            "start_ms": start_ms,
            "end_ms": end_ms,
            "date": date,
            "start_iso": _iso(start_ms),
            "end_iso": _iso(end_ms),
            "session_type": "night",
            "total_sleep_min": total_sleep,
            "deep_min": round(totals["deep"], 1),
            "light_min": round(totals["light"], 1),
            "rem_min": round(totals["rem"], 1),
            "awake_min": round(totals["awake"], 1),
            "nap_min": round(totals["nap"], 1),
            "sleep_score": float(score) if score is not None else None,
            "sleep_latency_min": details.get("latency_min"),
            "avg_hr": float(avg_hr) if avg_hr is not None else None,
            "avg_hrv": float(avg_hrv) if avg_hrv is not None else None,
            "avg_breath_rate": float(avg_breath) if avg_breath is not None else None,
            "snore_freq": details.get("snore_freq"),
            "deep_part_score": details.get("deep_part_score"),
            "watch_summary_json": json.dumps(details, separators=(",", ":")) if details else None,
            "baselines_json": None,
            "stages_json": json.dumps(stages, ensure_ascii=False, separators=(",", ":")),
        }
        sessions.append(row)
        bucket["sleep_total_min"] += total_sleep
        bucket["sleep_deep_min"] += row["deep_min"]
        bucket["sleep_light_min"] += row["light_min"]
        bucket["sleep_rem_min"] += row["rem_min"]
        bucket["sleep_awake_min"] += row["awake_min"]
        bucket["sleep_nap_min"] += row["nap_min"]
        weight = max(total_sleep, 1.0)
        if score is not None:
            _average_into(bucket, "sleep_score", score)
        if avg_hr is not None:
            _average_into(bucket, "sleep_avg_hr", avg_hr, weight)
        if avg_spo2 is not None:
            _average_into(bucket, "sleep_avg_spo2", avg_spo2, weight)
        if avg_hrv is not None:
            _average_into(bucket, "sleep_avg_hrv", avg_hrv, weight)
        if avg_breath is not None:
            _average_into(bucket, "sleep_avg_breath_rate", avg_breath, weight)
    return sessions


def import_watch_health(database_path: str, payload_json: str) -> str:
    """Validate watch observations and idempotently upsert them into the HP database."""
    if not isinstance(payload_json, str) or len(payload_json.encode("utf-8")) > MAX_PAYLOAD_BYTES:
        raise ValueError("手表健康数据超过单次导入上限")
    payload = json.loads(payload_json)
    if not isinstance(payload, dict) or payload.get("source") != "watch_independent_v1":
        raise ValueError("无法识别手表健康数据格式")
    raw_samples = payload.get("activity_samples") or []
    raw_sleep = payload.get("sleep_segments") or []
    raw_true_sleep = payload.get("true_sleep_nights") or []
    raw_stress = payload.get("stress_samples") or []
    raw_emotion = payload.get("emotion_samples") or []
    raw_dictionary = payload.get("dictionary_samples") or []
    raw_workouts = payload.get("workouts") or []
    raw_ecg = payload.get("ecg_records") or []
    raw_glance_reports = payload.get("glance_reports") or []
    if not isinstance(raw_samples, list) or len(raw_samples) > MAX_SAMPLES:
        raise ValueError("手表活动采样数量异常")
    if not isinstance(raw_sleep, list) or len(raw_sleep) > MAX_SLEEP_SEGMENTS:
        raise ValueError("手表睡眠分段数量异常")
    if not isinstance(raw_true_sleep, list) or len(raw_true_sleep) > MAX_TRUE_SLEEP_NIGHTS:
        raise ValueError("手表真睡眠记录数量异常")
    if not isinstance(raw_stress, list) or len(raw_stress) > MAX_STRESS_SAMPLES:
        raise ValueError("手表压力采样数量异常")
    if not isinstance(raw_emotion, list) or len(raw_emotion) > MAX_EMOTION_SAMPLES:
        raise ValueError("手表情绪状态采样数量异常")
    if not isinstance(raw_dictionary, list) or len(raw_dictionary) > MAX_DICTIONARY_SAMPLES:
        raise ValueError("手表体征字典采样数量异常")
    if not isinstance(raw_workouts, list) or len(raw_workouts) > MAX_WORKOUTS:
        raise ValueError("手表运动记录数量异常")
    if not isinstance(raw_ecg, list) or len(raw_ecg) > MAX_ECG_RECORDS:
        raise ValueError("手表心电图记录数量异常")
    if not isinstance(raw_glance_reports, list) or len(raw_glance_reports) > MAX_GLANCE_REPORTS:
        raise ValueError("手表微体检报告数量异常")

    now_ms = int(payload.get("captured_at_ms") or dt.datetime.now().timestamp() * 1000)
    device_key = payload.get("watch_checkpoint_key")
    if not isinstance(device_key, str) or not re.fullmatch(r"[0-9a-f]{64}", device_key):
        device_key = None
    checked = payload.get("watch_history_checks")
    checkpoints = []
    if device_key and isinstance(checked, dict):
        checkpoints = [
            (device_key, stream, until)
            for stream in CHECKPOINT_STREAMS
            if type(until := checked.get(stream)) is int and 0 < until <= now_ms
        ]
    daily: dict[str, dict] = {}
    vitals: dict[tuple[str, int], dict] = {}
    hourly: dict[tuple[str, int], dict] = {}
    cached_activity = []
    heart_count = 0
    oxygen_count = 0
    activity_count = 0
    stress_count = 0
    dictionary_count = 0
    hrv_count = 0
    wrist_count = 0
    body_temperature_count = 0
    altitude_count = 0
    emotion_count = 0
    osa_count = 0
    glance_by_start: dict[int, dict] = {}
    workout_heart_rate_count = 0
    workout_cadence_count = 0
    workout_gps_point_count = 0
    workout_rows: list[dict] = []
    ready_workouts = []
    workout_heart_rows = []
    workout_backlog = []
    raw_backlog = payload.get("watch_workout_backlog")
    if device_key and isinstance(raw_backlog, list) and len(raw_backlog) <= 100:
        for item in raw_backlog:
            if not isinstance(item, dict):
                continue
            start, end = (_valid_ms(item.get(key), now_ms) for key in ("start_ms", "end_ms"))
            number = _integer(item.get("number"), 65535)
            pages = _integer(item.get("page_count"), 32)
            next_page = _integer(item.get("next_page"), 32)
            retry_at = _integer(item.get("retry_at_ms"), now_ms + 86_400_000)
            failures = _integer(item.get("failures"), 8)
            gps = item.get("needs_gps")
            if (
                start is None or end is None or end <= start or number is None or pages is None
                or next_page is None or next_page > pages or retry_at is None or failures is None
                or not isinstance(gps, bool)
            ):
                continue
            workout_backlog.append((device_key, start, end, number, pages, next_page, int(gps), retry_at, failures))
    ecg_rows: list[dict] = []
    ecg_by_start: dict[int, dict] = {}

    for item in raw_samples:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        if start is None:
            continue
        date = _date(start)
        bucket = _daily_bucket(daily, date)
        steps = _integer(item.get("steps"), 1000)
        calories = _integer(item.get("calories_mcal"), 100_000)
        distance = _integer(item.get("distance_m"), 10_000)
        if steps is not None or calories is not None or distance is not None:
            activity_count += 1
            if device_key:
                hour = _hour_ms(start)
                cached_activity.append((device_key, start, date, hour, _iso(hour), steps, calories, distance))
                steps = calories = distance = None
            if steps is not None:
                bucket["_steps"] = True
                bucket["_active_detail"] = True
                bucket["steps"] += steps
                if steps > 0:
                    bucket["active_duration_s"] += 60
                    bucket["active_hours"].add(_hour_ms(start))
                    _merge_hourly(hourly, "steps_hourly", "步", start, steps, date)
                    _merge_hourly(hourly, "intensity_hourly", "分钟", start, 1, date)
            if calories is not None:
                bucket["_calories"] = True
                kcal = calories / 1000.0
                bucket["calories_kcal"] += kcal
                _merge_hourly(hourly, "calories_hourly", "千卡", start, kcal, date)
            if distance is not None:
                bucket["_distance"] = True
                bucket["distance_m"] += distance

        heart_rate = _integer(item.get("heart_rate"), 250, 20)
        if heart_rate is not None:
            heart_count += 1
            _extreme(bucket, "hr", heart_rate)
            bucket["hr_sum"] += heart_rate
            bucket["hr_count"] += 1
            if start >= bucket["_hr_last_ms"]:
                bucket["hr_last"] = heart_rate
                bucket["_hr_last_ms"] = start
            vitals[("heart_rate", start)] = {
                "metric": "heart_rate",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(heart_rate),
                "unit": "次/分",
            }

        resting_hr = _integer(item.get("resting_hr"), 220, 25)
        if resting_hr is not None:
            if start >= bucket["_hr_rest_last_ms"]:
                bucket["hr_rest"] = float(resting_hr)
                bucket["_hr_rest_last_ms"] = start
            vitals[("resting_hr", start)] = {
                "metric": "resting_hr",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(resting_hr),
                "unit": "bpm",
            }

        intensity = _integer(item.get("exercise_intensity"), 1)
        if intensity is not None:
            minute = start // 60_000 * 60_000
            vitals[("exercise_intensity", minute)] = {
                "metric": "exercise_intensity",
                "ts_ms": minute,
                "date": date,
                "ts_iso": _iso(minute),
                "value": intensity,
                "unit": "level",
            }

        spo2 = _integer(item.get("spo2"), 100, 50)
        if spo2 is not None:
            oxygen_count += 1
            _extreme(bucket, "spo2", spo2)
            bucket["spo2_sum"] += spo2
            bucket["spo2_count"] += 1
            bucket["spo2_last"] = spo2
            vitals[("spo2", start)] = {
                "metric": "spo2",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(spo2),
                "unit": "%",
            }

    for item in raw_stress:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        end = _valid_ms(item.get("end_ms"), now_ms)
        score = _integer(item.get("score"), 100, 1)
        if start is None or end is None or end <= start or score is None:
            continue
        date = _date(start)
        bucket = _daily_bucket(daily, date)
        stress_count += 1
        _extreme(bucket, "stress", score)
        bucket["stress_sum"] += score
        bucket["stress_count"] += 1
        bucket["stress_last"] = score
        vitals[("stress", start)] = {
            "metric": "stress",
            "ts_ms": start,
            "date": date,
            "ts_iso": _iso(start),
            "value": float(score),
            "unit": "分",
        }

    for item in raw_emotion:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        end = _valid_ms(item.get("end_ms"), now_ms)
        status = _integer(item.get("status"), 3, 1)
        valence = _bounded_score(item.get("valence"), 0.0, 100.0)
        arousal = _bounded_score(item.get("arousal"), 0.0, 100.0)
        if (
            start is None
            or end is None
            or end < start
            or (status is None and valence is None and arousal is None)
        ):
            continue
        date = _date(start)
        # The emotion rows live in vitals_points, but the upstream split-daily
        # summary only exists when this import also refreshes a daily row for
        # the same date.  Ensure sparse emotion-only imports create that row so
        # upsert_batch can recompute the pleasant/peaceful/unpleasant counts.
        _daily_bucket(daily, date)
        emotion_count += 1
        values = (
            ("emotion_status", status, "level", 0),
            ("emotion_valence", valence, "score", 3),
            ("emotion_arousal", arousal, "score", 3),
        )
        for metric, value, unit, digits in values:
            if value is None:
                continue
            vitals[(metric, start)] = {
                "metric": metric,
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": round(float(value), digits) if digits else float(value),
                "unit": unit,
            }

    ring_limits = {
        "exercise_goal_min": (1, 1440, "分钟"), "active_goal_hours": (1, 24, "小时"),
        "ring_active_hours": (0, 24, "小时"), "step_goal": (1, 200000, "步"),
        "calorie_goal_mcal": (1000, 20_000_000, "mcal"),
    }
    for item in raw_dictionary:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        metric = item.get("metric")
        value = item.get("value")
        if (
            start is None
            or isinstance(value, bool)
            or not isinstance(value, (int, float))
            or not math.isfinite(float(value))
        ):
            continue
        date = _date(start)
        bucket = _daily_bucket(daily, date)
        if isinstance(metric, str) and metric in ring_limits:
            low, high, unit = ring_limits[metric]
            if low <= value <= high and value == int(value):
                vitals[(metric, start)] = dict(metric=metric, ts_ms=start, date=date, ts_iso=_iso(start),
                                               value=int(value), unit=unit)
                dictionary_count += 1
        elif metric == "moderate_high_min" and 0 <= value <= 1440 and value == int(value):
            dictionary_count += 1
            vitals[("exercise_ring_minutes", start)] = {
                "metric": "exercise_ring_minutes",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": int(value),
                "unit": "分钟",
            }
        elif metric == "hrv" and 1 <= value <= 200:
            hrv_count += 1
            dictionary_count += 1
            _extreme(bucket, "hrv", value)
            bucket["hrv_sum"] += value
            bucket["hrv_count"] += 1
            bucket["hrv_last"] = value
            vitals[("hrv_rmssd", start)] = {
                "metric": "hrv_rmssd",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(value),
                "unit": "毫秒",
            }
        elif metric == "skin_temperature" and 20 <= value <= 42:
            wrist_count += 1
            dictionary_count += 1
            vitals[("skin_temperature", start)] = {
                "metric": "skin_temperature",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(value),
                "unit": "°C",
            }
        elif metric == "body_temperature" and 34 <= value <= 42:
            body_temperature_count += 1
            dictionary_count += 1
            _extreme(bucket, "temp", value)
            bucket["temp_sum"] += value
            bucket["temp_count"] += 1
            bucket["temp_last"] = value
            vitals[("body_temperature", start)] = {
                "metric": "body_temperature",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(value),
                "unit": "°C",
            }
        elif metric == "altitude" and -1000 <= value <= 10000:
            alt_val = round(float(value), 1)
            altitude_count += 1
            dictionary_count += 1
            _extreme(bucket, "altitude", alt_val)
            bucket["altitude_sum"] += alt_val
            bucket["altitude_count"] += 1
            if start >= bucket["_altitude_last_ms"]:
                bucket["_altitude_last_ms"] = start
                bucket["altitude_last"] = alt_val
            vitals[("altitude", start)] = {
                "metric": "altitude",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": alt_val,
                "unit": "m",
            }
        elif metric == "emotion_status" and 1 <= round(float(value)) <= 3:
            emo_val = float(round(float(value)))
            _daily_bucket(daily, date)
            emotion_count += 1
            dictionary_count += 1
            vitals[("emotion_status", start)] = {
                "metric": "emotion_status",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": emo_val,
                "unit": "level",
            }
        elif metric in ("emotion_valence", "emotion_arousal") and 0 <= float(value) <= 100:
            score_val = round(float(value), 3)
            _daily_bucket(daily, date)
            dictionary_count += 1
            vitals[(metric, start)] = {
                "metric": metric,
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": score_val,
                "unit": "score",
            }
        elif metric == "osa_level" and 0 <= value <= 10 and value == int(value):
            osa_code = int(round(float(value)))
            osa_count += 1
            dictionary_count += 1
            vitals[("osa_level", start)] = {
                "metric": "osa_level",
                "ts_ms": start,
                "date": date,
                "ts_iso": _iso(start),
                "value": float(osa_code),
                "unit": "level",
            }

    for item in raw_glance_reports:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        raw_fields = item.get("fields")
        raw_times = item.get("timestamps")
        if start is None or not isinstance(raw_fields, dict) or not isinstance(raw_times, dict):
            continue
        clean_fields = {}
        for name, (low, high) in GLANCE_FIELD_RANGES.items():
            value = _bounded_score(raw_fields.get(name), low, high)
            if value is None:
                continue
            decimal_field = name in {"systolicPressure", "diastolicPressure"}
            if decimal_field or value.is_integer():
                clean_fields[name] = float(value) if decimal_field else int(value)
        clean_times = {}
        for name in GLANCE_TIMESTAMP_FIELDS:
            stamp = _bounded_score(raw_times.get(name), 946_684_800_000, now_ms + 86_400_000)
            if stamp is not None and stamp.is_integer():
                clean_times[name] = int(stamp)
        if not clean_fields and not clean_times:
            continue
        previous = glance_by_start.get(start, {})
        previous_fields = previous.get("fields", {})
        previous_fields.update(clean_fields)
        previous_times = previous.get("timestamps", {})
        previous_times.update(clean_times)
        glance_by_start[start] = {
            "start_ms": start,
            "fields": previous_fields,
            "timestamps": previous_times,
        }

        def add_glance_vital(metric: str, timestamp: int, value: float, unit: str):
            sample_date = _date(timestamp)
            bucket = _daily_bucket(daily, sample_date)
            vitals.setdefault((metric, timestamp), {
                "metric": metric,
                "ts_ms": timestamp,
                "date": sample_date,
                "ts_iso": _iso(timestamp),
                "value": float(value),
                "unit": unit,
            })
            return bucket

        heart_rate = clean_fields.get("averageHeartRate") or clean_fields.get("bpheartRate")
        if heart_rate is not None:
            bucket = add_glance_vital("heart_rate", start, heart_rate, "次/分")
            _extreme(bucket, "hr", heart_rate)
            bucket["hr_sum"] += heart_rate
            bucket["hr_count"] += 1
            if start >= bucket["_hr_last_ms"]:
                bucket["hr_last"] = heart_rate
                bucket["_hr_last_ms"] = start
        oxygen = clean_fields.get("bloodOxygen")
        if oxygen is not None:
            bucket = add_glance_vital("spo2", start, oxygen, "%")
            _extreme(bucket, "spo2", oxygen)
            bucket["spo2_sum"] += oxygen
            bucket["spo2_count"] += 1
            bucket["spo2_last"] = oxygen
        pressure = clean_fields.get("pressure")
        if pressure is not None:
            bucket = add_glance_vital("stress", start, pressure, "level")
            _extreme(bucket, "stress", pressure)
            bucket["stress_sum"] += pressure
            bucket["stress_count"] += 1
            bucket["stress_last"] = pressure
        hrv = clean_fields.get("heartRateVariability")
        hrv_at = clean_times.get("hrvTimestamp")
        if hrv is not None and hrv_at is not None:
            bucket = add_glance_vital("hrv_rmssd", hrv_at, hrv, "ms")
            _extreme(bucket, "hrv", hrv)
            bucket["hrv_sum"] += hrv
            bucket["hrv_count"] += 1
            bucket["hrv_last"] = hrv
        systolic = clean_fields.get("systolicPressure")
        if systolic is not None:
            add_glance_vital("blood_pressure_systolic", start, systolic, "mmHg")
        diastolic = clean_fields.get("diastolicPressure")
        if diastolic is not None:
            add_glance_vital("blood_pressure_diastolic", start, diastolic, "mmHg")
        apnea = clean_fields.get("sleepApneaGrade")
        apnea_at = clean_times.get("sleepApneaTimestamp")
        if apnea is not None and apnea_at is not None and 0 <= apnea <= 10:
            add_glance_vital("osa_level", apnea_at, apnea, "level")
            osa_count += 1

    glance_rows = [
        {
            "start_ms": start,
            "fields_json": json.dumps(item["fields"], separators=(",", ":")),
            "timestamps_json": json.dumps(item["timestamps"], separators=(",", ":")),
            "updated_at_ms": now_ms,
        }
        for start, item in sorted(glance_by_start.items())
    ]

    for item in raw_workouts:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        end = _valid_ms(item.get("end_ms"), now_ms)
        duration = item.get("duration_s")
        sport_id = _integer(item.get("sport_type_id"), 100000)
        distance = _integer(item.get("distance_m"), 10_000_000)
        calories = _integer(item.get("calories_kcal"), 1_000_000)
        steps = _integer(item.get("steps"), 200_000)
        if (
            start is None
            or end is None
            or end <= start
            or end - start > 2 * 86400_000
            or isinstance(duration, bool)
            or not isinstance(duration, (int, float))
            or not math.isfinite(float(duration))
            or duration <= 0
            or duration > (end - start) / 1000.0 + 1
        ):
            continue
        heart_samples: list[tuple[int, int]] = []
        raw_heart_samples = item.get("heart_rate_samples") or []
        remaining_heart_samples = (
            MAX_TOTAL_WORKOUT_HR_SAMPLES - workout_heart_rate_count
        )
        if (
            isinstance(raw_heart_samples, list)
            and len(raw_heart_samples) <= MAX_WORKOUT_HR_SAMPLES
            and remaining_heart_samples > 0
        ):
            by_time: dict[int, int] = {}
            for sample in raw_heart_samples:
                if len(by_time) >= remaining_heart_samples:
                    break
                if not isinstance(sample, dict):
                    continue
                sample_ms = _valid_ms(sample.get("start_ms"), now_ms)
                bpm = _integer(sample.get("bpm"), 250, 1)
                if (
                    sample_ms is None
                    or bpm is None
                    or sample_ms < start
                    or sample_ms > end
                ):
                    continue
                previous = by_time.get(sample_ms)
                if previous is not None and previous != bpm:
                    continue
                by_time[sample_ms] = bpm
            heart_samples = sorted(by_time.items())[:remaining_heart_samples]

        for sample_ms, bpm in heart_samples:
            key = ("heart_rate", sample_ms)
            if key in vitals:
                continue
            sample_date = _date(sample_ms)
            bucket = _daily_bucket(daily, sample_date)
            _extreme(bucket, "hr", bpm)
            bucket["hr_sum"] += bpm
            bucket["hr_count"] += 1
            if sample_ms >= bucket["_hr_last_ms"]:
                bucket["hr_last"] = bpm
                bucket["_hr_last_ms"] = sample_ms
            vitals[key] = {
                "metric": "heart_rate",
                "ts_ms": sample_ms,
                "date": sample_date,
                "ts_iso": _iso(sample_ms),
                "value": float(bpm),
                "unit": "次/分",
            }
        workout_heart_rate_count += len(heart_samples)
        if device_key:
            workout_heart_rows.extend((device_key, start, end, at, bpm) for at, bpm in heart_samples)
        if (
            device_key and item.get("heart_rate_complete") is True and isinstance(raw_heart_samples, list)
            and len(heart_samples) == len(raw_heart_samples)
        ):
            ready_workouts.append((device_key, start, end))
        heart_values = [bpm for _, bpm in heart_samples]
        splits = []
        raw_splits = item.get("splits")
        if isinstance(raw_splits, list) and len(raw_splits) <= 512:
            for segment in raw_splits:
                if not isinstance(segment, dict):
                    continue
                pace = _integer(segment.get("sp"), 7200, 1)
                length = _integer(segment.get("sd"), 10_000_000, 1)
                weight = _integer(segment.get("sw"), 10_000, 1)
                if pace and length:
                    weight = weight or 10_000
                    splits.append(dict(
                        sn=len(splits) + 1,
                        sp=pace,
                        sd=length,
                        st=round(pace * length / 100000, 2),
                        sw=weight,
                    ))
        cadence_samples: list[tuple[int, int]] = []
        raw_cadence_samples = item.get("cadence_samples") or []
        if (
            isinstance(raw_cadence_samples, list)
            and len(raw_cadence_samples) <= MAX_WORKOUT_HR_SAMPLES
        ):
            cad_by_time: dict[int, int] = {}
            for sample in raw_cadence_samples:
                if not isinstance(sample, dict):
                    continue
                sample_ms = _valid_ms(sample.get("start_ms"), now_ms)
                spm = _integer(sample.get("spm"), 400, 1)
                if (
                    sample_ms is None
                    or spm is None
                    or sample_ms < start
                    or sample_ms > end
                ):
                    continue
                cad_by_time.setdefault(sample_ms, spm)
            cadence_samples = sorted(cad_by_time.items())
        cadence_series = [
            [round((sample_ms - start) / 1000.0, 3), spm]
            for sample_ms, spm in cadence_samples
        ]
        cadence_values = [spm for _, spm in cadence_samples]
        cadence_avg_in = _integer(item.get("cadence_avg_spm"), 400, 1)
        cadence_best_in = _integer(item.get("cadence_best_spm"), 400, 1)
        is_jump_rope = sport_id == 283
        cadence_avg_val: float | None = float(cadence_avg_in) if cadence_avg_in is not None else None
        if cadence_avg_val is None and is_jump_rope and steps and steps > 0 and float(duration) > 0:
            est = round(steps * 60.0 / float(duration), 1)
            if 1.0 <= est <= 400.0:
                cadence_avg_val = est
        if cadence_avg_val is None and cadence_values:
            cadence_avg_val = round(sum(cadence_values) / len(cadence_values), 1)
        cadence_best_val: float | None = (
            float(max(cadence_values))
            if cadence_values
            else (float(cadence_best_in) if cadence_best_in is not None else None)
        )
        if (
            is_jump_rope
            and cadence_best_val is not None
            and cadence_avg_val is not None
            and cadence_best_val < cadence_avg_val
        ):
            cadence_best_val = None
        max_skipping_times = _integer(item.get("max_skipping_times"), 200_000, 1)
        stumbling_rope = _integer(item.get("stumbling_rope"), 100_000, 0)
        training_load = _integer(item.get("training_load"), 10_000, 1)
        recovery_time_min = _integer(item.get("recovery_time_min"), 20_000, 1)
        aerobic_te = item.get("aerobic_te")
        if isinstance(aerobic_te, bool) or not isinstance(aerobic_te, (int, float)) or not (0.1 <= float(aerobic_te) <= 10.0):
            aerobic_te = None
        else:
            aerobic_te = round(float(aerobic_te), 1)
        anaerobic_te = item.get("anaerobic_te")
        if isinstance(anaerobic_te, bool) or not isinstance(anaerobic_te, (int, float)) or not (0.1 <= float(anaerobic_te) <= 10.0):
            anaerobic_te = None
        else:
            anaerobic_te = round(float(anaerobic_te), 1)
        vo2max_val = item.get("vo2max")
        if isinstance(vo2max_val, bool) or not isinstance(vo2max_val, (int, float)) or not (10.0 <= float(vo2max_val) <= 100.0):
            vo2max_val = None
        else:
            vo2max_val = round(float(vo2max_val), 1)
        recovery_hr_series: list[list[int]] = []
        raw_rec_hr = item.get("recovery_heart_rates") or []
        if isinstance(raw_rec_hr, list) and len(raw_rec_hr) <= 120:
            for pt in raw_rec_hr:
                if not isinstance(pt, (list, tuple)) or len(pt) < 2:
                    continue
                rec_ms = _valid_ms(pt[0], now_ms + 300_000)
                rec_bpm = _integer(pt[1], 250, 1)
                if rec_ms is not None and rec_bpm is not None and end - 15_000 <= rec_ms <= end + 300_000:
                    recovery_hr_series.append([rec_ms, rec_bpm])
        gps_by_time: dict[int, tuple[float, float, float | None]] = {}
        raw_gps_points = item.get("gps_points") or []
        if (
            isinstance(raw_gps_points, list)
            and len(raw_gps_points) <= MAX_WORKOUT_GPS_POINTS
        ):
            for point in raw_gps_points:
                if (
                    not isinstance(point, (list, tuple))
                    or len(point) < 3
                ):
                    continue
                point_ms = _valid_ms(point[0], now_ms)
                latitude, longitude = point[1], point[2]
                if (
                    point_ms is None
                    or point_ms < start
                    or point_ms > end
                    or isinstance(latitude, bool)
                    or isinstance(longitude, bool)
                    or not isinstance(latitude, (int, float))
                    or not isinstance(longitude, (int, float))
                ):
                    continue
                latitude = float(latitude)
                longitude = float(longitude)
                if (
                    not math.isfinite(latitude)
                    or not math.isfinite(longitude)
                    or abs(latitude) >= 90
                    or abs(longitude) >= 180
                    or (latitude == 0 and longitude == 0)
                ):
                    continue
                altitude = _bounded_score(point[3], -500, 9000) if len(point) > 3 else None
                gps_by_time[point_ms] = (latitude, longitude, altitude)
        gps_points = sorted(gps_by_time.items())
        if len(gps_points) > MAX_WORKOUT_GPS_POINTS:
            step = (len(gps_points) - 1) / (MAX_WORKOUT_GPS_POINTS - 1)
            gps_points = [
                gps_points[int(round(index * step))]
                for index in range(MAX_WORKOUT_GPS_POINTS)
            ]
        heights = [point[2] for _, point in gps_points if point[2] is not None]
        low = _bounded_score(item.get("min_alti_m"), -500, 9000)
        high = _bounded_score(item.get("max_alti_m"), -500, 9000)
        track_points_gz = None
        if len(gps_points) >= 2:
            track_points = [
                [point_ms, latitude, longitude, altitude, None, None]
                for point_ms, (latitude, longitude, altitude) in gps_points
            ]
            track_points_gz = gzip.compress(
                json.dumps(
                    track_points,
                    ensure_ascii=False,
                    separators=(",", ":"),
                ).encode("utf-8"),
                mtime=0,
            )
            workout_gps_point_count += len(gps_points)
        dyn: dict[str, object] = {}
        if is_jump_rope:
            if steps is not None and steps > 0:
                dyn["skip_num"] = steps
            if cadence_avg_val is not None:
                dyn["skip_speed_avg"] = round(cadence_avg_val, 1)
            if cadence_best_val is not None:
                dyn["skip_speed_max"] = round(cadence_best_val, 1)
            if max_skipping_times is not None:
                dyn["max_skipping_times"] = max_skipping_times
            if stumbling_rope is not None:
                dyn["stumbling_rope"] = stumbling_rope
        if cadence_series:
            dyn["cadence_series"] = cadence_series
            workout_cadence_count += 1
        if training_load is not None:
            dyn["training_load"] = training_load
        if aerobic_te is not None:
            dyn["aerobic_te"] = aerobic_te
        if anaerobic_te is not None:
            dyn["anaerobic_te"] = anaerobic_te
        if recovery_time_min is not None:
            dyn["recovery_time_min"] = recovery_time_min
        if vo2max_val is not None:
            dyn["vo2max"] = vo2max_val
        if recovery_hr_series:
            dyn["recovery_hr_series"] = recovery_hr_series
        if not track_points_gz and len(heart_samples) >= 2:
            dyn["hr_series"] = [
                [round((sample_ms - start) / 1000.0, 1), bpm]
                for sample_ms, bpm in heart_samples
            ]
        workout_rows.append(
            {
                "start_ms": start,
                "end_ms": end,
                "date": _date(start),
                "start_iso": _iso(start),
                "end_iso": _iso(end),
                "duration_s": float(duration),
                "sport_type_id": sport_id,
                "sport_name": SPORT_NAMES.get(sport_id, f"运动({sport_id})"),
                "distance_m": float(distance) if distance is not None else None,
                "calories_kcal": float(calories) if calories is not None else None,
                "steps": steps,
                "hr_min": min(heart_values) if heart_values else None,
                "hr_avg": round(sum(heart_values) / len(heart_values), 1)
                if heart_values
                else None,
                "hr_max": max(heart_values) if heart_values else None,
                "pace_avg_s_per_km": round(sum(s["sp"] * s["sw"] for s in splits) /
                                           sum(s["sw"] for s in splits), 1) if splits else None,
                "pace_best_s_per_km": min((s["sp"] for s in splits), default=None),
                "cadence_avg_spm": cadence_avg_val,
                "cadence_best_spm": cadence_best_val,
                "elevation_gain_m": _bounded_score(item.get("elevation_gain_m"), 0, 50000),
                "elevation_loss_m": _bounded_score(item.get("elevation_loss_m"), 0, 50000),
                "max_alti_m": high if high is not None else max(heights, default=None),
                "min_alti_m": low if low is not None else min(heights, default=None),
                "avg_gct_ms": None,
                "has_gps": 1 if track_points_gz else 0,
                "gps_point_count": len(gps_points) if track_points_gz else 0,
                "splits_json": json.dumps(splits, separators=(",", ":")) if splits else None,
                "running_dynamics_json": json.dumps(dyn, ensure_ascii=False) if dyn else None,
                "track_points_gz": track_points_gz,
                "updated_at_ms": now_ms,
            }
        )

    for item in raw_ecg:
        if not isinstance(item, dict):
            continue
        start = _valid_ms(item.get("start_ms"), now_ms)
        end = _valid_ms(item.get("end_ms"), now_ms)
        avg_hr = _integer(item.get("avg_hr"), 250, 1)
        result_code = _integer(item.get("classification_code"), 128)
        version = item.get("source_version")
        encoded = item.get("waveform_gz_b64")
        if (
            start is None
            or end is None
            or end - start != 30_000
            or avg_hr is None
            or result_code not in (0, 1, 2, 4, 8, 16, 32, 64, 128)
            or not isinstance(version, str)
            or not re.fullmatch(r"[0-9A-Za-z._-]{0,64}", version)
            or not isinstance(encoded, str)
            or not encoded
            or len(encoded) > MAX_ECG_WAVEFORM_B64
        ):
            continue
        try:
            waveform = base64.b64decode(encoded, validate=True)
            decoded = decode_waveform(waveform)
        except (ValueError, OSError, EOFError):
            continue
        if len(decoded) != 15000 or start in ecg_by_start:
            continue
        row = {
            "start_ms": start,
            "end_ms": end,
            "date": _date(start),
            "start_iso": _iso(start),
            "classification": "华为手表心电记录",
            "classification_code": result_code,
            "avg_hr": avg_hr,
            "sample_rate_hz": 500,
            "duration_s": 30,
            "lead_count": 1,
            "symptoms_json": "[]",
            "meta_json": json.dumps(
                {
                    "source": "watch_independent_ecg_v0",
                    "source_version": version,
                    "source_result": result_code,
                },
                ensure_ascii=False,
                separators=(",", ":"),
            ),
            "device_name": "HUAWEI WATCH",
            "waveform_gz": waveform,
            "updated_at_ms": now_ms,
        }
        ecg_by_start[start] = row
    ecg_rows.extend(ecg_by_start.values())

    sleep_sessions = (
        _build_true_sleep_sessions(raw_true_sleep, now_ms, daily)
        if raw_true_sleep
        else _build_sleep_sessions(raw_sleep, now_ms, daily)
    )

    totals = payload.get("daily_totals")
    if isinstance(totals, dict):
        start = _valid_ms(totals.get("start_ms"), now_ms)
        if start is not None:
            date = _date(start)
            bucket = _daily_bucket(daily, date)
            steps = _integer(totals.get("steps"), 200_000)
            calories = _integer(totals.get("calories_kcal"), 100_000_000)
            distance = _integer(totals.get("distance_m"), 1_000_000)
            if steps is not None:
                bucket["steps"] = steps
                bucket["_steps"] = True
            if calories is not None:
                bucket["calories_kcal"] = calories
                bucket["_calories"] = True
            if distance is not None:
                bucket["distance_m"] = distance
                bucket["_distance"] = True

    daily_rows = []
    for date, bucket in sorted(daily.items()):
        row = {
            "date": date,
            "steps": int(bucket["steps"]) if bucket["_steps"] else None,
            "calories_kcal": round(bucket["calories_kcal"], 2)
            if bucket["_calories"]
            else None,
            "distance_m": round(bucket["distance_m"], 2)
            if bucket["_distance"]
            else None,
            "active_duration_s": int(bucket["active_duration_s"]) if bucket["_active_detail"] else None,
            "active_hours": len(bucket["active_hours"]) if bucket["_active_detail"] else None,
            "hr_min": bucket["hr_min"],
            "hr_avg": round(bucket["hr_sum"] / bucket["hr_count"], 1)
            if bucket["hr_count"]
            else None,
            "hr_max": bucket["hr_max"],
            "hr_last": bucket["hr_last"],
            "hr_rest": bucket["hr_rest"],
            "spo2_min": bucket["spo2_min"],
            "spo2_avg": round(bucket["spo2_sum"] / bucket["spo2_count"], 1)
            if bucket["spo2_count"]
            else None,
            "spo2_max": bucket["spo2_max"],
            "spo2_last": bucket["spo2_last"],
            "stress_min": bucket["stress_min"],
            "stress_avg": round(bucket["stress_sum"] / bucket["stress_count"], 1)
            if bucket["stress_count"]
            else None,
            "stress_max": bucket["stress_max"],
            "stress_last": bucket["stress_last"],
            "stress_count": bucket["stress_count"] or None,
            "hrv_min": bucket["hrv_min"],
            "hrv_avg": round(bucket["hrv_sum"] / bucket["hrv_count"], 1)
            if bucket["hrv_count"]
            else None,
            "hrv_max": bucket["hrv_max"],
            "hrv_last": bucket["hrv_last"],
            "temp_min": bucket["temp_min"],
            "temp_avg": round(bucket["temp_sum"] / bucket["temp_count"], 2)
            if bucket["temp_count"]
            else None,
            "temp_max": bucket["temp_max"],
            "temp_last": bucket["temp_last"],
            "altitude_min_m": bucket["altitude_min"],
            "altitude_avg_m": round(bucket["altitude_sum"] / bucket["altitude_count"], 1)
            if bucket["altitude_count"]
            else None,
            "altitude_max_m": bucket["altitude_max"],
            "altitude_last_m": bucket["altitude_last"],
            "sleep_total_min": round(bucket["sleep_total_min"], 1) or None,
            "sleep_deep_min": round(bucket["sleep_deep_min"], 1) or None,
            "sleep_light_min": round(bucket["sleep_light_min"], 1) or None,
            "sleep_rem_min": round(bucket["sleep_rem_min"], 1) or None,
            "sleep_awake_min": round(bucket["sleep_awake_min"], 1) or None,
            "sleep_nap_min": round(bucket["sleep_nap_min"], 1) or None,
            "sleep_score": round(bucket["sleep_score"], 1)
            if bucket["sleep_score"] is not None
            else None,
            "sleep_avg_hr": round(bucket["sleep_avg_hr"], 1)
            if bucket["sleep_avg_hr"] is not None
            else None,
            "sleep_avg_spo2": round(bucket["sleep_avg_spo2"], 1)
            if bucket["sleep_avg_spo2"] is not None
            else None,
            "sleep_avg_hrv": round(bucket["sleep_avg_hrv"], 1)
            if bucket["sleep_avg_hrv"] is not None
            else None,
            "sleep_avg_breath_rate": round(bucket["sleep_avg_breath_rate"], 1)
            if bucket["sleep_avg_breath_rate"] is not None
            else None,
        }
        details = bucket.get("sleep_details", {})
        for key in ("bed", "fall_asleep", "wakeup", "rising"):
            if key + "_ms" in details:
                row["sleep_" + key + "_iso"] = _iso(details[key + "_ms"])
        for key in ("efficiency", "latency_min", "snore_freq"):
            if key in details:
                row["sleep_" + key] = details[key]
        daily_rows.append(row)

    vital_rows = list(vitals.values()) + list(hourly.values())
    for row in vital_rows:
        row["updated_at_ms"] = now_ms
    for row in daily_rows:
        row["updated_at_ms"] = now_ms
    for row in sleep_sessions:
        row["updated_at_ms"] = now_ms

    payload_to_upsert = {
        "daily_summary": daily_rows,
        "sleep_sessions": sleep_sessions,
        "vitals_points": vital_rows,
        "glance_reports": glance_rows,
        "workouts": workout_rows,
        "ecg_records": ecg_rows,
        "sync_meta": {
            "watch_independent_last_sync_ms": str(now_ms),
            "watch_independent_source": "watch_independent_v1",
        },
        "synced_at_ms": now_ms,
        "watch_sync_checkpoints": checkpoints,
        "watch_activity_minutes": cached_activity,
        "watch_workout_heart_ready": ready_workouts,
        "watch_workout_heart_samples": workout_heart_rows,
        "watch_workout_backlog": workout_backlog,
        "watch_basic_sleep_only": bool(raw_sleep and not raw_true_sleep),
        "refresh_watch_vitals_days": {(row["date"], row["metric"]) for row in vitals.values()},
        "refresh_watch_sleep_days": {row["date"] for row in sleep_sessions},
    }
    with closing(open_health_db(database_path)) as connection:
        counts = upsert_batch(connection, payload_to_upsert)
        pulse_result = store_watch_pulse_arrhythmia(connection, payload, now_ms)

    dates = sorted({row["date"] for row in daily_rows})
    # Committed upserts, not newly inserted points. Overlapping windows can
    # rewrite the same key; count the normalized rows, never their values.
    stored = Counter(metric for metric, _ in vitals)
    stored.update({
        "activity": len(cached_activity),
        "daily_summary": counts["daily_summary"],
        "sleep_sessions": counts["sleep_sessions"],
        "workouts": counts["workouts"],
        "ecg": counts.get("ecg_records", 0),
        "pulse": pulse_result["records"],
        "checkpoints": len(checkpoints),
        "osa_backfilled": counts.get("osa_backfilled", 0),
        "sleep_details": sum(bool(s.get("watch_summary_json")) for s in sleep_sessions),
        "glance_reports": counts.get("glance_reports", 0),
        "workout_cadence": workout_cadence_count,
    })
    stored.update({
        "glance_heart_rate": sum(
            "averageHeartRate" in item["fields"] or "bpheartRate" in item["fields"]
            for item in glance_by_start.values()
        ),
        "glance_hrv": sum(
            "heartRateVariability" in item["fields"] and "hrvTimestamp" in item["timestamps"]
            for item in glance_by_start.values()
        ),
        "glance_spo2": sum("bloodOxygen" in item["fields"] for item in glance_by_start.values()),
        "glance_stress": sum("pressure" in item["fields"] for item in glance_by_start.values()),
        "glance_blood_pressure": sum(
            "systolicPressure" in item["fields"] or "diastolicPressure" in item["fields"]
            for item in glance_by_start.values()
        ),
        "glance_arrhythmia": sum("arrhythmiaTotal" in item["fields"] for item in glance_by_start.values()),
        "glance_sleep_apnea": sum(
            "sleepApneaGrade" in item["fields"] and "sleepApneaTimestamp" in item["timestamps"]
            for item in glance_by_start.values()
        ),
        "glance_heart_extra": sum(
            "heartType" in item["fields"] or "heartResult" in item["fields"]
            for item in glance_by_start.values()
        ),
    })
    result = {
        "counts": counts,
        "upserted": stored,
        "activity_samples": activity_count,
        "heart_samples": heart_count,
        "resting_samples": sum(metric == "resting_hr" for metric, _ in vitals),
        "ring_days": len({
            row["date"] for row in vitals.values()
            if row["metric"] in ("exercise_ring_minutes", "exercise_intensity")
        }),
        "oxygen_samples": oxygen_count,
        "sleep_segments": len(raw_sleep),
        "sleep_sessions": len(sleep_sessions),
        "stress_samples": stress_count,
        "dictionary_samples": dictionary_count,
        "hrv_samples": hrv_count,
        "wrist_temperature_samples": wrist_count,
        "body_temperature_samples": body_temperature_count,
        "altitude_samples": altitude_count,
        "emotion_samples": emotion_count,
        "osa_samples": osa_count,
        "workouts": len(workout_rows),
        "workout_cadence_samples": workout_cadence_count,
        "workout_heart_rate_samples": workout_heart_rate_count,
        "workout_gps_points": workout_gps_point_count,
        "ecg_records": len(ecg_rows),
        "glance_reports": len(glance_rows),
        "pulse_arrhythmia_records": pulse_result["records"],
        "pulse_arrhythmia_capability": pulse_result["capability"],
        "date_min": dates[0] if dates else None,
        "date_max": dates[-1] if dates else None,
    }
    return json.dumps(result, ensure_ascii=False, separators=(",", ":"))


def watch_health_sync_state(database_path, device_key, now_ms):
    """Read private checkpoint state; old HP schemas start with the normal bounded history read."""
    state = {"checks": {}, "saved_gps": [], "saved_workout_heart": [], "workout_backlog": []}
    if not Path(database_path).is_file() or not re.fullmatch(r"[0-9a-f]{64}", device_key):
        return json.dumps(state)
    with closing(open_health_db(database_path, readonly=True)) as connection:
        tables = {r[0] for r in connection.execute(
            """SELECT name FROM sqlite_master WHERE type='table' AND
               name IN ('watch_sync_checkpoints','workouts','watch_workout_heart_ready','watch_workout_backlog')"""
        )}
        if "watch_sync_checkpoints" in tables:
            state["checks"] = {
                stream: int(until) for stream, until in connection.execute(
                    "SELECT stream, checked_through_ms FROM watch_sync_checkpoints WHERE device_key = ?",
                    (device_key,),
                )
                if stream in CHECKPOINT_STREAMS and 0 < until <= now_ms
            }
        if "workouts" in tables:
            state["saved_gps"] = [list(row) for row in connection.execute(
                """SELECT start_ms, end_ms FROM workouts
                WHERE start_ms >= ? AND gps_point_count >= 2 AND track_points_gz IS NOT NULL
                ORDER BY start_ms DESC LIMIT 500""",
                (now_ms - 90 * 86_400_000,),
            )]
        if "watch_workout_heart_ready" in tables:
            if "workouts" in tables:
                state["saved_workout_heart"] = [list(row) for row in connection.execute(
                    """SELECT r.start_ms, r.end_ms FROM watch_workout_heart_ready r
                    LEFT JOIN workouts w ON w.start_ms = r.start_ms AND w.end_ms = r.end_ms
                    WHERE r.device_key = ? AND r.start_ms >= ?
                      AND NOT (
                          w.sport_type_id = 283
                          AND r.start_ms >= ?
                          AND (
                              w.running_dynamics_json IS NULL
                              OR (
                                  w.running_dynamics_json NOT LIKE '%"cadence_series"%'
                                  AND w.running_dynamics_json NOT LIKE '%"hr_series"%'
                              )
                          )
                      )
                    ORDER BY r.start_ms DESC LIMIT 500""",
                    (device_key, now_ms - 90 * 86_400_000, now_ms - 30 * 86_400_000),
                )]
            else:
                state["saved_workout_heart"] = [list(row) for row in connection.execute(
                    """SELECT start_ms, end_ms FROM watch_workout_heart_ready
                    WHERE device_key = ? AND start_ms >= ? ORDER BY start_ms DESC LIMIT 500""",
                    (device_key, now_ms - 90 * 86_400_000),
                )]
        if "watch_workout_backlog" in tables:
            state["workout_backlog"] = [dict(row) for row in connection.execute(
                """SELECT start_ms,end_ms,number,page_count,next_page,needs_gps,retry_at_ms,failures
                FROM watch_workout_backlog WHERE device_key = ? AND end_ms >= ?
                ORDER BY retry_at_ms, start_ms LIMIT 500""",
                (device_key, now_ms - 90 * 86_400_000),
            )]
    return json.dumps(state)


def _merge_hourly(
    hourly: dict[tuple[str, int], dict],
    metric: str,
    unit: str,
    start_ms: int,
    value: float | int,
    date: str,
) -> None:
    hour = _hour_ms(start_ms)
    key = (metric, hour)
    row = hourly.get(key)
    if row is None:
        row = {
            "metric": metric,
            "ts_ms": hour,
            "date": date,
            "ts_iso": _iso(hour),
            "value": 0.0,
            "unit": unit,
        }
        hourly[key] = row
    row["value"] += value
