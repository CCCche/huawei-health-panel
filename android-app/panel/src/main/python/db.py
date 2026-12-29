"""Normalized SQLite storage and UPSERT/query helpers for Huawei Health MCP."""

from __future__ import annotations

import base64
import json
import sqlite3
from pathlib import Path
from typing import Any

BODY_COMP_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS body_composition (
    start_ms INTEGER PRIMARY KEY,
    date TEXT NOT NULL,
    ts_iso TEXT NOT NULL,
    weight_kg REAL NOT NULL,
    body_fat_pct REAL,
    bmi REAL,
    muscle_mass_kg REAL,
    skeletal_muscle_kg REAL,
    bmr_kcal REAL,
    water_mass_kg REAL,
    water_pct REAL,
    visceral_fat REAL,
    bone_salt_kg REAL,
    protein_pct REAL,
    protein_mass_kg REAL,
    body_score REAL,
    body_age REAL,
    heart_rate REAL,
    whr REAL,
    smi REAL,
    body_type INTEGER,
    body_shape INTEGER,
    scale_electrode_type INTEGER,
    gender INTEGER,
    age INTEGER,
    height_cm REAL,
    fat_left_arm_kg REAL,
    fat_right_arm_kg REAL,
    fat_trunk_kg REAL,
    fat_left_leg_kg REAL,
    fat_right_leg_kg REAL,
    muscle_left_arm_kg REAL,
    muscle_right_arm_kg REAL,
    muscle_trunk_kg REAL,
    muscle_left_leg_kg REAL,
    muscle_right_leg_kg REAL,
    updated_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_body_comp_date ON body_composition(date);
"""

HEALTH_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS daily_summary (
    date TEXT PRIMARY KEY,
    steps INTEGER,
    calories_kcal REAL,
    distance_m REAL,
    active_duration_s INTEGER,
    active_hours INTEGER,
    moderate_high_min INTEGER,
    exercise_goal_min INTEGER,
    active_goal_hours INTEGER,
    step_goal INTEGER,
    calorie_goal_kcal REAL,
    basal_metabolism_kcal REAL,
    hr_rest REAL,
    hr_min REAL,
    hr_avg REAL,
    hr_max REAL,
    hr_last REAL,
    hrv_min REAL,
    hrv_avg REAL,
    hrv_max REAL,
    hrv_last REAL,
    spo2_min REAL,
    spo2_avg REAL,
    spo2_max REAL,
    spo2_last REAL,
    stress_min REAL,
    stress_avg REAL,
    stress_max REAL,
    stress_last REAL,
    stress_count INTEGER,
    emotion_total_count INTEGER,
    emotion_peace_count INTEGER,
    emotion_pleasant_count INTEGER,
    emotion_unpleasant_count INTEGER,
    sleep_score REAL,
    sleep_total_min REAL,
    sleep_deep_min REAL,
    sleep_light_min REAL,
    sleep_rem_min REAL,
    sleep_awake_min REAL,
    sleep_nap_min REAL,
    sleep_efficiency REAL,
    sleep_latency_min REAL,
    sleep_fall_asleep_iso TEXT,
    sleep_wakeup_iso TEXT,
    sleep_bed_iso TEXT,
    sleep_rising_iso TEXT,
    sleep_avg_hr REAL,
    sleep_avg_hrv REAL,
    sleep_avg_spo2 REAL,
    sleep_avg_breath_rate REAL,
    sleep_snore_freq REAL,
    vo2max REAL,
    training_load REAL,
    running_index REAL,
    temp_min REAL,
    temp_avg REAL,
    temp_max REAL,
    temp_last REAL,
    skin_temp_baseline_delta REAL,
    altitude_min_m REAL,
    altitude_avg_m REAL,
    altitude_max_m REAL,
    altitude_last_m REAL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS sleep_sessions (
    start_ms INTEGER PRIMARY KEY,
    end_ms INTEGER NOT NULL,
    date TEXT NOT NULL,
    start_iso TEXT NOT NULL,
    end_iso TEXT NOT NULL,
    session_type TEXT NOT NULL,
    total_sleep_min REAL NOT NULL,
    deep_min REAL NOT NULL,
    light_min REAL NOT NULL,
    rem_min REAL NOT NULL,
    awake_min REAL NOT NULL,
    nap_min REAL NOT NULL,
    sleep_score REAL,
    sleep_latency_min REAL,
    avg_hr REAL,
    avg_hrv REAL,
    avg_breath_rate REAL,
    snore_freq REAL,
    deep_part_score REAL,
    baselines_json TEXT,
    watch_summary_json TEXT,
    stages_json TEXT,
    updated_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sleep_date ON sleep_sessions(date);

CREATE TABLE IF NOT EXISTS watch_sync_checkpoints (
    device_key TEXT NOT NULL,
    stream TEXT NOT NULL,
    checked_through_ms INTEGER NOT NULL,
    PRIMARY KEY (device_key, stream)
);

CREATE TABLE IF NOT EXISTS watch_pulse_sync_state (
    device_key TEXT PRIMARY KEY,
    state_json TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS watch_activity_minutes (
    device_key TEXT NOT NULL,
    ts_ms INTEGER NOT NULL,
    date TEXT NOT NULL,
    hour_ms INTEGER NOT NULL,
    hour_iso TEXT NOT NULL,
    steps INTEGER,
    calories_mcal INTEGER,
    distance_m INTEGER,
    PRIMARY KEY (device_key, ts_ms)
);
CREATE INDEX IF NOT EXISTS idx_watch_activity_day ON watch_activity_minutes(device_key, date, hour_ms);

CREATE TABLE IF NOT EXISTS watch_workout_heart_ready (
    device_key TEXT NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER NOT NULL,
    PRIMARY KEY (device_key, start_ms, end_ms)
);

CREATE TABLE IF NOT EXISTS watch_workout_backlog (
    device_key TEXT NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER NOT NULL,
    number INTEGER NOT NULL,
    page_count INTEGER NOT NULL,
    next_page INTEGER NOT NULL,
    needs_gps INTEGER NOT NULL,
    retry_at_ms INTEGER NOT NULL,
    failures INTEGER NOT NULL,
    PRIMARY KEY (device_key, start_ms, end_ms)
);

CREATE TABLE IF NOT EXISTS watch_workout_heart_samples (
    device_key TEXT NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER NOT NULL,
    sample_ms INTEGER NOT NULL,
    bpm INTEGER NOT NULL,
    PRIMARY KEY (device_key, start_ms, end_ms, sample_ms)
);

CREATE TABLE IF NOT EXISTS vitals_points (
    metric TEXT NOT NULL,
    ts_ms INTEGER NOT NULL,
    date TEXT NOT NULL,
    ts_iso TEXT NOT NULL,
    value REAL NOT NULL,
    unit TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    PRIMARY KEY (metric, ts_ms)
);
CREATE INDEX IF NOT EXISTS idx_vitals_date_metric ON vitals_points(date, metric);
CREATE INDEX IF NOT EXISTS idx_vitals_metric_ts ON vitals_points(metric, ts_ms);

CREATE TABLE IF NOT EXISTS workouts (
    start_ms INTEGER PRIMARY KEY,
    end_ms INTEGER NOT NULL,
    date TEXT NOT NULL,
    start_iso TEXT NOT NULL,
    end_iso TEXT NOT NULL,
    duration_s REAL NOT NULL,
    sport_type_id INTEGER,
    sport_name TEXT NOT NULL,
    distance_m REAL,
    calories_kcal REAL,
    steps INTEGER,
    hr_min INTEGER,
    hr_avg REAL,
    hr_max INTEGER,
    pace_avg_s_per_km REAL,
    pace_best_s_per_km REAL,
    cadence_avg_spm REAL,
    cadence_best_spm REAL,
    elevation_gain_m REAL,
    elevation_loss_m REAL,
    max_alti_m REAL,
    min_alti_m REAL,
    avg_gct_ms REAL,
    has_gps INTEGER NOT NULL DEFAULT 0,
    gps_point_count INTEGER NOT NULL DEFAULT 0,
    splits_json TEXT,
    running_dynamics_json TEXT,
    track_points_gz BLOB,
    updated_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workouts_date ON workouts(date);

CREATE TABLE IF NOT EXISTS devices (
    id INTEGER PRIMARY KEY,
    device_name TEXT,
    model TEXT,
    manufacturer TEXT,
    firmware_version TEXT
);

CREATE TABLE IF NOT EXISTS sleep_apnea_results (
    start_ms INTEGER PRIMARY KEY,
    end_ms INTEGER NOT NULL,
    risk_code INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS glance_reports (
    start_ms INTEGER PRIMARY KEY,
    fields_json TEXT NOT NULL,
    timestamps_json TEXT,
    updated_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_glance_report_start ON glance_reports(start_ms);

CREATE TABLE IF NOT EXISTS pulse_arrhythmia (
    start_ms INTEGER PRIMARY KEY,
    code INTEGER NOT NULL,
    hr REAL,
    detail_json TEXT
);

CREATE TABLE IF NOT EXISTS pulse_arrhythmia_local (
    start_ms INTEGER PRIMARY KEY,
    code INTEGER NOT NULL,
    hr REAL,
    detail_json TEXT
);

CREATE TABLE IF NOT EXISTS ecg_records (
    start_ms INTEGER PRIMARY KEY,
    end_ms INTEGER NOT NULL,
    date TEXT NOT NULL,
    start_iso TEXT NOT NULL,
    classification TEXT NOT NULL,
    classification_code INTEGER,
    avg_hr REAL,
    sample_rate_hz REAL,
    duration_s REAL,
    lead_count INTEGER NOT NULL DEFAULT 1,
    symptoms_json TEXT,
    meta_json TEXT,
    device_name TEXT,
    waveform_gz BLOB,
    updated_at_ms INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ecg_date ON ecg_records(date);

CREATE TABLE IF NOT EXISTS sync_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
""" + BODY_COMP_SCHEMA_SQL

BODY_COMP_COLS = [
    "start_ms", "date", "ts_iso", "weight_kg", "body_fat_pct", "bmi", "muscle_mass_kg",
    "skeletal_muscle_kg", "bmr_kcal", "water_mass_kg", "water_pct", "visceral_fat",
    "bone_salt_kg", "protein_pct", "protein_mass_kg", "body_score", "body_age",
    "heart_rate", "whr", "smi", "body_type", "body_shape", "scale_electrode_type",
    "gender", "age", "height_cm", "fat_left_arm_kg", "fat_right_arm_kg", "fat_trunk_kg",
    "fat_left_leg_kg", "fat_right_leg_kg", "muscle_left_arm_kg", "muscle_right_arm_kg",
    "muscle_trunk_kg", "muscle_left_leg_kg", "muscle_right_leg_kg", "updated_at_ms",
]

DAILY_COLS = [
    "date", "steps", "calories_kcal", "distance_m", "active_duration_s",
    "active_hours", "moderate_high_min", "exercise_goal_min", "active_goal_hours", "step_goal", "calorie_goal_kcal",
    "basal_metabolism_kcal", "hr_rest", "hr_min", "hr_avg", "hr_max",
    "hr_last", "hrv_min", "hrv_avg", "hrv_max", "hrv_last", "spo2_min",
    "spo2_avg", "spo2_max", "spo2_last", "stress_min", "stress_avg",
    "stress_max", "stress_last", "stress_count", "emotion_total_count",
    "emotion_peace_count", "emotion_pleasant_count", "emotion_unpleasant_count",
    "sleep_score", "sleep_total_min", "sleep_deep_min", "sleep_light_min",
    "sleep_rem_min", "sleep_awake_min", "sleep_nap_min", "sleep_efficiency",
    "sleep_latency_min", "sleep_fall_asleep_iso", "sleep_wakeup_iso",
    "sleep_bed_iso", "sleep_rising_iso", "sleep_avg_hr", "sleep_avg_hrv",
    "sleep_avg_spo2", "sleep_avg_breath_rate", "sleep_snore_freq",
    "vo2max", "training_load", "running_index",
    "temp_min", "temp_avg", "temp_max", "temp_last", "skin_temp_baseline_delta",
    "altitude_min_m", "altitude_avg_m", "altitude_max_m", "altitude_last_m",
    "updated_at_ms",
]

ECG_COLS = [
    "start_ms", "end_ms", "date", "start_iso", "classification", "classification_code",
    "avg_hr", "sample_rate_hz", "duration_s", "lead_count", "symptoms_json", "meta_json",
    "device_name", "waveform_gz", "updated_at_ms",
]

SLEEP_COLS = [
    "start_ms", "end_ms", "date", "start_iso", "end_iso", "session_type",
    "total_sleep_min", "deep_min", "light_min", "rem_min", "awake_min",
    "nap_min", "sleep_score", "sleep_latency_min", "avg_hr", "avg_hrv",
    "avg_breath_rate", "snore_freq", "deep_part_score", "baselines_json",
    "stages_json", "watch_summary_json", "updated_at_ms",
]

VITALS_COLS = ["metric", "ts_ms", "date", "ts_iso", "value", "unit", "updated_at_ms"]
GLANCE_COLS = ["start_ms", "fields_json", "timestamps_json", "updated_at_ms"]

WORKOUT_COLS = [
    "start_ms", "end_ms", "date", "start_iso", "end_iso", "duration_s",
    "sport_type_id", "sport_name", "distance_m", "calories_kcal", "steps",
    "hr_min", "hr_avg", "hr_max", "pace_avg_s_per_km", "pace_best_s_per_km",
    "cadence_avg_spm", "cadence_best_spm", "elevation_gain_m",
    "elevation_loss_m", "max_alti_m", "min_alti_m", "avg_gct_ms", "has_gps",
    "gps_point_count", "splits_json", "running_dynamics_json",
    "track_points_gz", "updated_at_ms",
]


def _configure_connection(con: sqlite3.Connection, readonly: bool = False) -> sqlite3.Connection:
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA busy_timeout = 5000;")
    if not readonly:
        con.execute("PRAGMA journal_mode = WAL;")
        con.execute("PRAGMA synchronous = NORMAL;")
    return con


def _migrate_schema(con: sqlite3.Connection) -> None:
    """Safely add newly introduced tables and nullable columns."""
    con.executescript(BODY_COMP_SCHEMA_SQL)
    existing = {r[1] for r in con.execute("PRAGMA table_info(daily_summary);").fetchall()}
    if not any(r[1] == "watch_summary_json" for r in con.execute("PRAGMA table_info(sleep_sessions)")):
        con.execute("ALTER TABLE sleep_sessions ADD COLUMN watch_summary_json TEXT")
    for col in ("exercise_goal_min", "active_goal_hours"):
        if col not in existing:
            con.execute(f"ALTER TABLE daily_summary ADD COLUMN {col} INTEGER")
    for col in ("vo2max", "training_load", "running_index", "temp_min", "temp_avg", "temp_max",
                "temp_last", "skin_temp_baseline_delta",
                "altitude_min_m", "altitude_avg_m", "altitude_max_m", "altitude_last_m"):
        if col not in existing:
            con.execute(f"ALTER TABLE daily_summary ADD COLUMN {col} REAL;")
    con.execute("UPDATE workouts SET sport_name = '跳绳' WHERE sport_type_id = 283 AND sport_name != '跳绳';")
    con.commit()


def open_health_db(db_path: str | Path, readonly: bool = False) -> sqlite3.Connection:
    """Open health SQLite database; initialize schema if writable."""
    path = Path(db_path)
    if readonly:
        if not path.exists():
            raise FileNotFoundError(f"Health database not found: {path}")
        con = sqlite3.connect(f"file:{path}?mode=ro", uri=True, check_same_thread=False)
        return _configure_connection(con, readonly=True)

    path.parent.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(str(path), check_same_thread=False)
    _configure_connection(con, readonly=False)
    con.executescript(HEALTH_SCHEMA_SQL)
    _migrate_schema(con)
    return con


def _build_upsert_sql(
    table: str,
    cols: list[str],
    pk_cols: list[str],
    coalesce_cols: set[str] | None = None,
    preserve_positive_cols: set[str] | None = None,
    cumulative_cols: tuple[str, ...] = (),
) -> str:
    placeholders = ",".join("?" for _ in cols)
    col_list = ",".join(cols)
    conflict_target = ",".join(pk_cols)
    coalesce_cols = coalesce_cols or set()
    preserve_positive_cols = preserve_positive_cols or set()
    updates = []
    for c in cols:
        if c in pk_cols:
            continue
        if c in cumulative_cols:
            updates.append(f"{c} = CASE WHEN {table}.{c} > excluded.{c} THEN {table}.{c} "
                           f"ELSE coalesce(excluded.{c}, {table}.{c}) END")
        elif c in preserve_positive_cols:
            updates.append(
                f"{c} = CASE WHEN excluded.{c} > 0 THEN excluded.{c} ELSE {table}.{c} END"
            )
        elif c in coalesce_cols:
            updates.append(f"{c} = COALESCE(excluded.{c}, {table}.{c})")
        else:
            updates.append(f"{c} = excluded.{c}")
    return (
        f"INSERT INTO {table} ({col_list}) VALUES ({placeholders}) "
        f"ON CONFLICT({conflict_target}) DO UPDATE SET {', '.join(updates)};"
    )


SUMMARY_METRICS = {
    "heart_rate": ("hr", "", 1), "spo2": ("spo2", "", 1), "stress": ("stress", "", 1),
    "hrv_rmssd": ("hrv", "", 1), "body_temperature": ("temp", "", 2),
    "altitude": ("altitude", "_m", 1),
}


def refresh_vital_summary(con, date, metric):
    if metric not in SUMMARY_METRICS:
        return
    prefix, suffix, digits = SUMMARY_METRICS[metric]
    summary = con.execute(
        """SELECT min(value), round(avg(value), ?), max(value), count(*),
                  (SELECT value FROM vitals_points WHERE date = ? AND metric = ?
                   ORDER BY ts_ms DESC LIMIT 1)
           FROM vitals_points WHERE date = ? AND metric = ?""",
        (digits, date, metric, date, metric),
    ).fetchone()
    if not summary[3]:
        return
    count_column = ", stress_count = ?" if metric == "stress" else ""
    values = [summary[0], summary[1], summary[2], summary[4]]
    if metric == "stress":
        values.append(summary[3])
    con.execute(
        f"""UPDATE daily_summary SET {prefix}_min{suffix} = ?, {prefix}_avg{suffix} = ?,
           {prefix}_max{suffix} = ?, {prefix}_last{suffix} = ?{count_column} WHERE date = ?""",
        (*values, date),
    )


def upsert_batch(con: sqlite3.Connection, payload: dict[str, Any]) -> dict[str, int]:
    """Idempotently upsert a sync payload into normalized tables in one transaction."""
    counts = {
        "daily_summary": 0,
        "sleep_sessions": 0,
        "vitals_points": 0,
        "workouts": 0,
        "devices": 0,
        "body_composition": 0,
        "glance_reports": 0,
    }
    now_ms = int(payload.get("synced_at_ms") or 0)

    with con:
        daily_rows = payload.get("daily_summary") or []
        if daily_rows:
            # Preserve existing non-null columns when partial updates arrive
            watch = "watch_activity_minutes" in payload
            cumulative = ("steps", "distance_m", "calories_kcal", "active_duration_s", "active_hours")
            sql = _build_upsert_sql(
                "daily_summary", DAILY_COLS, ["date"],
                coalesce_cols=set(DAILY_COLS) - {"date", "updated_at_ms"},
                cumulative_cols=cumulative if watch else (),
            )
            if watch:
                # Only accepted sleep sessions may change stage totals.
                stages = {"sleep_total_min", "sleep_deep_min", "sleep_light_min",
                          "sleep_rem_min", "sleep_awake_min", "sleep_nap_min"}
                daily_rows = [{k: v for k, v in row.items() if k not in stages} for row in daily_rows]
            vals = [tuple(row.get(c, now_ms if c == "updated_at_ms" else None) for c in DAILY_COLS) for row in daily_rows]
            con.executemany(sql, vals)
            counts["daily_summary"] = len(vals)

        sleep_rows = payload.get("sleep_sessions") or []
        if sleep_rows and payload.get("watch_basic_sleep_only"):
            # A failed or empty science-sleep fetch must not downgrade an already saved night.
            sleep_rows = [row for row in sleep_rows if row["session_type"] != "night" or not con.execute(
                """SELECT 1 FROM sleep_sessions
                   WHERE session_type = 'night' AND date IN (?, date(?, '+1 day'))
                     AND start_ms <= ? AND end_ms >= ?
                     AND (sleep_score IS NOT NULL OR rem_min > 0) LIMIT 1""",
                (row["date"], row["date"], row["start_ms"], row["end_ms"]),
            ).fetchone()]
        if sleep_rows:
            sql = _build_upsert_sql("sleep_sessions", SLEEP_COLS, ["start_ms"], coalesce_cols={
                "sleep_score", "sleep_latency_min", "avg_hr", "avg_hrv", "avg_breath_rate",
                "snore_freq", "deep_part_score", "baselines_json", "watch_summary_json",
            })
            vals = [tuple(row.get(c, now_ms if c == "updated_at_ms" else None) for c in SLEEP_COLS) for row in sleep_rows]
            con.executemany(sql, vals)
            counts["sleep_sessions"] = len(vals)

        vitals_rows = payload.get("vitals_points") or []
        if vitals_rows:
            sql = _build_upsert_sql("vitals_points", VITALS_COLS, ["metric", "ts_ms"])
            vals = [tuple(row.get(c, now_ms if c == "updated_at_ms" else None) for c in VITALS_COLS) for row in vitals_rows]
            con.executemany(sql, vals)
            counts["vitals_points"] = len(vals)

        glance_rows = payload.get("glance_reports") or []
        if glance_rows:
            sql = _build_upsert_sql(
                "glance_reports",
                GLANCE_COLS,
                ["start_ms"],
                coalesce_cols={"fields_json", "timestamps_json"},
            )
            vals = [
                tuple(row.get(c, now_ms if c == "updated_at_ms" else None) for c in GLANCE_COLS)
                for row in glance_rows
            ]
            con.executemany(sql, vals)
            counts["glance_reports"] = len(vals)

        if "watch_sync_checkpoints" in payload:
            # Older watch imports committed the OSA point but omitted the research
            # projection. Repair only absent keys, preserving imported time ranges.
            con.execute(
                """INSERT INTO sleep_apnea_results(start_ms, end_ms, risk_code)
                   SELECT ts_ms, ts_ms, CAST(value AS INTEGER) FROM vitals_points AS v
                   WHERE metric = 'osa_level' AND ts_ms > 0 AND value BETWEEN 0 AND 10
                     AND value = CAST(value AS INTEGER)
                     AND NOT EXISTS (SELECT 1 FROM sleep_apnea_results a WHERE a.start_ms = v.ts_ms)"""
            )
            counts["osa_backfilled"] = con.execute("SELECT changes()").fetchone()[0]

        watch_activity = payload.get("watch_activity_minutes") or []
        if watch_activity:
            con.executemany(
                """INSERT INTO watch_activity_minutes
                   (device_key, ts_ms, date, hour_ms, hour_iso, steps, calories_mcal, distance_m)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT(device_key, ts_ms) DO UPDATE SET
                       steps = coalesce(excluded.steps, watch_activity_minutes.steps),
                       calories_mcal = coalesce(excluded.calories_mcal, watch_activity_minutes.calories_mcal),
                       distance_m = coalesce(excluded.distance_m, watch_activity_minutes.distance_m)""",
                watch_activity,
            )
            for device_key, date in {(item[0], item[2]) for item in watch_activity}:
                totals = con.execute(
                    """SELECT sum(steps), round(sum(calories_mcal) / 1000.0, 2), sum(distance_m),
                              count(CASE WHEN steps > 0 THEN 1 END) * 60,
                              count(DISTINCT CASE WHEN steps > 0 THEN hour_ms END)
                       FROM watch_activity_minutes WHERE device_key = ? AND date = ?""",
                    (device_key, date),
                ).fetchone()
                # The first cached day may only cover the tail of a device history window.
                # Preserve previously stored totals that include uncached minutes.
                con.execute(
                    """UPDATE daily_summary SET
                           steps = max(coalesce(steps, ?), coalesce(?, steps)),
                           calories_kcal = max(coalesce(calories_kcal, ?), coalesce(?, calories_kcal)),
                           distance_m = max(coalesce(distance_m, ?), coalesce(?, distance_m))
                       WHERE date = ?""",
                    (totals[0], totals[0], totals[1], totals[1], totals[2], totals[2], date),
                )
                con.execute(
                    """UPDATE daily_summary SET active_duration_s = max(coalesce(active_duration_s, 0), ?),
                              active_hours = coalesce(
                                  (SELECT value FROM vitals_points WHERE metric='ring_active_hours'
                                   AND date=? ORDER BY ts_ms DESC LIMIT 1), max(coalesce(active_hours, 0), ?))
                       WHERE date = ?""",
                    (totals[3], date, totals[4], date),
                )
            for device_key, date, hour_ms, hour_iso in {(r[0], r[2], r[3], r[4]) for r in watch_activity}:
                steps, calories, active = con.execute(
                    """SELECT sum(steps), sum(calories_mcal) / 1000.0,
                              count(CASE WHEN steps > 0 THEN 1 END)
                       FROM watch_activity_minutes WHERE device_key = ? AND date = ? AND hour_ms = ?""",
                    (device_key, date, hour_ms),
                ).fetchone()
                for metric, value, unit in (
                    ("steps_hourly", steps, "步"),
                    ("calories_hourly", calories, "千卡"),
                    ("intensity_hourly", active, "分钟"),
                ):
                    if value is None:
                        continue
                    con.execute(
                        """INSERT INTO vitals_points (metric, ts_ms, date, ts_iso, value, unit, updated_at_ms)
                           VALUES (?, ?, ?, ?, ?, ?, ?)
                           ON CONFLICT(metric, ts_ms) DO UPDATE SET value = max(vitals_points.value, excluded.value),
                               updated_at_ms = excluded.updated_at_ms""",
                        (metric, hour_ms, date, hour_iso, value, unit, now_ms),
                    )
            for device_key in {r[0] for r in watch_activity}:
                con.execute(
                    "DELETE FROM watch_activity_minutes WHERE device_key = ? AND ts_ms < ?",
                    (device_key, now_ms - 14 * 86_400_000),
                )

        # Incremental payloads contain only the new or revised samples. Recompute touched
        # summaries from all saved points; traffic from an unrelated stream cannot zero a day.
        for date, metric in payload.get("refresh_watch_vitals_days") or ():
            ring_column = {"step_goal": "step_goal", "calorie_goal_mcal": "calorie_goal_kcal",
                           "exercise_goal_min": "exercise_goal_min", "active_goal_hours": "active_goal_hours",
                           "ring_active_hours": "active_hours"}.get(metric)
            if ring_column:
                con.execute(
                    f"""UPDATE daily_summary SET {ring_column} = (
                            SELECT value / ? FROM vitals_points WHERE metric=? AND date=?
                            ORDER BY ts_ms DESC LIMIT 1) WHERE date=?""",
                    (1000.0 if metric == "calorie_goal_mcal" else 1, metric, date, date),
                )
                continue
            if metric in ("exercise_intensity", "exercise_ring_minutes"):
                # A ring is a daily snapshot, often stamped at midnight. A later
                # interval must not stay hidden behind this morning's
                # zero. Never add the two totals: they cover overlapping minutes.
                ring = con.execute(
                    """SELECT value, updated_at_ms FROM vitals_points
                       WHERE date = ? AND metric = 'exercise_ring_minutes'
                       ORDER BY ts_ms DESC LIMIT 1""", (date,),
                ).fetchone()
                total, latest_active = con.execute(
                    """SELECT sum(value), max(CASE WHEN value = 1 THEN ts_ms END)
                       FROM vitals_points WHERE date = ? AND metric = 'exercise_intensity'""",
                    (date,),
                ).fetchone()
                if ring is not None:
                    newer_activity = latest_active is not None and ring[1] < now_ms and latest_active + 60_000 > ring[1]
                    total = max(ring[0], total) if newer_activity else ring[0]
                con.execute(
                    "UPDATE daily_summary SET moderate_high_min = ? WHERE date = ?", (total, date),
                )
                continue
            if metric == "resting_hr":
                rhr = con.execute(
                    """SELECT value FROM vitals_points
                       WHERE date = ? AND metric = 'resting_hr'
                       ORDER BY ts_ms DESC LIMIT 1""",
                    (date,),
                ).fetchone()
                if rhr and rhr[0] is not None:
                    con.execute(
                        "UPDATE daily_summary SET hr_rest = ? WHERE date = ?",
                        (round(float(rhr[0]), 1), date),
                    )
                continue
            if metric == "emotion_status":
                emo = con.execute(
                    """SELECT count(*),
                              sum(CASE WHEN round(value) = 2 THEN 1 ELSE 0 END),
                              sum(CASE WHEN round(value) = 3 THEN 1 ELSE 0 END),
                              sum(CASE WHEN round(value) = 1 THEN 1 ELSE 0 END)
                       FROM vitals_points WHERE date = ? AND metric = 'emotion_status'""",
                    (date,),
                ).fetchone()
                if emo and emo[0]:
                    con.execute(
                        """UPDATE daily_summary SET emotion_total_count = ?,
                           emotion_peace_count = ?, emotion_pleasant_count = ?,
                           emotion_unpleasant_count = ? WHERE date = ?""",
                        (emo[0], emo[1] or 0, emo[2] or 0, emo[3] or 0, date),
                    )
                continue
            refresh_vital_summary(con, date, metric)

        for date in {row["date"] for row in sleep_rows}.intersection(payload.get("refresh_watch_sleep_days") or ()):
            summary = con.execute(
                """SELECT sum(CASE WHEN session_type = 'night' THEN total_sleep_min END),
                          sum(CASE WHEN session_type = 'night' THEN deep_min END),
                          sum(CASE WHEN session_type = 'night' THEN light_min END),
                          sum(CASE WHEN session_type = 'night' THEN rem_min END),
                          sum(CASE WHEN session_type = 'night' THEN awake_min END),
                          sum(CASE WHEN session_type = 'nap' THEN nap_min END)
                   FROM sleep_sessions AS s
                   WHERE s.date = ? AND (s.session_type <> 'night' OR NOT EXISTS (
                       SELECT 1 FROM sleep_sessions AS covering
                       WHERE covering.date IN (s.date, date(s.date, '+1 day'))
                         AND covering.session_type = 'night'
                         AND covering.start_ms <= s.start_ms AND covering.end_ms >= s.end_ms
                         AND covering.total_sleep_min > s.total_sleep_min
                   ))""",
                (date,),
            ).fetchone()
            con.execute(
                """UPDATE daily_summary SET sleep_total_min = coalesce(?, sleep_total_min), sleep_deep_min = coalesce(?, sleep_deep_min), sleep_light_min = coalesce(?, sleep_light_min),
                   sleep_rem_min = coalesce(?, sleep_rem_min), sleep_awake_min = coalesce(?, sleep_awake_min), sleep_nap_min = coalesce(?, sleep_nap_min) WHERE date = ?""",
                (*summary, date),
            )

        ecg_rows = payload.get("ecg_records") or []
        if ecg_rows:
            sql = _build_upsert_sql("ecg_records", ECG_COLS, ["start_ms"])
            defaults = {"updated_at_ms": now_ms, "lead_count": 1}
            vals = [tuple(row.get(c, defaults.get(c)) for c in ECG_COLS) for row in ecg_rows]
            con.executemany(sql, vals)
            counts["ecg_records"] = len(vals)

        body_rows = payload.get("body_composition") or []
        if body_rows:
            sql = _build_upsert_sql("body_composition", BODY_COMP_COLS, ["start_ms"])
            vals = [tuple(row.get(c, now_ms if c == "updated_at_ms" else None) for c in BODY_COMP_COLS)
                    for row in body_rows]
            con.executemany(sql, vals)
            counts["body_composition"] = len(vals)

        workout_rows = payload.get("workouts") or []
        if workout_rows:
            start_ids = [row.get("start_ms") for row in workout_rows if row.get("start_ms") is not None]
            existing_dyn: dict[int, dict[str, Any]] = {}
            if start_ids:
                placeholders = ",".join("?" for _ in start_ids)
                for r in con.execute(
                    f"SELECT start_ms, running_dynamics_json FROM workouts WHERE start_ms IN ({placeholders});",
                    start_ids,
                ):
                    if r["running_dynamics_json"]:
                        try:
                            parsed = json.loads(r["running_dynamics_json"])
                            if isinstance(parsed, dict):
                                existing_dyn[int(r["start_ms"])] = parsed
                        except Exception:
                            pass
            sql = _build_upsert_sql(
                "workouts",
                WORKOUT_COLS,
                ["start_ms"],
                coalesce_cols={
                    "distance_m", "calories_kcal", "steps", "hr_min", "hr_avg",
                    "hr_max", "pace_avg_s_per_km", "pace_best_s_per_km",
                    "cadence_avg_spm", "cadence_best_spm", "elevation_gain_m",
                    "elevation_loss_m", "max_alti_m", "min_alti_m", "avg_gct_ms",
                    "splits_json", "running_dynamics_json", "track_points_gz",
                },
                preserve_positive_cols={"has_gps", "gps_point_count"},
            )
            vals = []
            for row in workout_rows:
                row_copy = dict(row)
                b64 = row_copy.pop("track_points_gz_b64", None)
                if b64 and not row_copy.get("track_points_gz"):
                    row_copy["track_points_gz"] = base64.b64decode(b64)
                st_ms = row_copy.get("start_ms")
                if st_ms is not None and int(st_ms) in existing_dyn and row_copy.get("running_dynamics_json"):
                    try:
                        incoming_dyn = json.loads(row_copy["running_dynamics_json"])
                        if isinstance(incoming_dyn, dict):
                            merged_dyn = dict(existing_dyn[int(st_ms)])
                            for k, v in incoming_dyn.items():
                                if v is not None and (not isinstance(v, list) or len(v) > 0):
                                    merged_dyn[k] = v
                            row_copy["running_dynamics_json"] = json.dumps(merged_dyn, ensure_ascii=False)
                    except Exception:
                        pass
                vals.append(tuple(row_copy.get(c, now_ms if c == "updated_at_ms" else None) for c in WORKOUT_COLS))
            con.executemany(sql, vals)
            counts["workouts"] = len(vals)

        device_rows = payload.get("devices") or []
        if device_rows:
            sql = _build_upsert_sql("devices", ["id", "device_name", "model", "manufacturer", "firmware_version"], ["id"])
            vals = [
                (
                    d.get("id"),
                    d.get("device_name"),
                    d.get("model"),
                    d.get("manufacturer"),
                    d.get("firmware_version"),
                )
                for d in device_rows
            ]
            con.executemany(sql, vals)
            counts["devices"] = len(vals)

        meta = payload.get("sync_meta") or {}
        if isinstance(meta, dict) and meta:
            con.executemany(
                "INSERT INTO sync_meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value;",
                [(str(k), str(v)) for k, v in meta.items()],
            )
        checkpoints = payload.get("watch_sync_checkpoints") or []
        if checkpoints:
            con.executemany(
                """INSERT INTO watch_sync_checkpoints (device_key, stream, checked_through_ms)
                VALUES (?, ?, ?)
                ON CONFLICT(device_key, stream) DO UPDATE SET
                    checked_through_ms = CASE WHEN excluded.stream = 'activity_backfill_oldest_v2'
                        THEN min(watch_sync_checkpoints.checked_through_ms, excluded.checked_through_ms)
                        ELSE excluded.checked_through_ms END""",
                checkpoints,
            )
        ready_workouts = payload.get("watch_workout_heart_ready") or []
        if ready_workouts:
            con.executemany(
                "INSERT OR IGNORE INTO watch_workout_heart_ready (device_key, start_ms, end_ms) VALUES (?, ?, ?)",
                ready_workouts,
            )
            for device_key in {r[0] for r in ready_workouts}:
                con.execute(
                    "DELETE FROM watch_workout_heart_ready WHERE device_key = ? AND start_ms < ?",
                    (device_key, now_ms - 90 * 86_400_000),
                )
        for row in payload.get("watch_workout_backlog") or ():
            device_key, start, end, number, count, next_page, needs_gps, retry, failures = row
            if next_page >= count and not needs_gps:
                con.execute(
                    "DELETE FROM watch_workout_backlog WHERE device_key = ? AND start_ms = ? AND end_ms = ?",
                    (device_key, start, end),
                )
            else:
                con.execute(
                    """INSERT INTO watch_workout_backlog
                       (device_key,start_ms,end_ms,number,page_count,next_page,needs_gps,retry_at_ms,failures)
                       VALUES (?,?,?,?,?,?,?,?,?)
                       ON CONFLICT(device_key,start_ms,end_ms) DO UPDATE SET number=excluded.number,
                       page_count=excluded.page_count,next_page=excluded.next_page,needs_gps=excluded.needs_gps,
                       retry_at_ms=excluded.retry_at_ms,failures=excluded.failures""",
                    row,
                )
        workout_heart = payload.get("watch_workout_heart_samples") or []
        if workout_heart:
            con.executemany(
                """INSERT INTO watch_workout_heart_samples (device_key,start_ms,end_ms,sample_ms,bpm)
                   VALUES (?,?,?,?,?) ON CONFLICT(device_key,start_ms,end_ms,sample_ms)
                   DO UPDATE SET bpm=excluded.bpm""",
                workout_heart,
            )
            for device_key, start, end in {row[:3] for row in workout_heart}:
                stats = con.execute(
                    """SELECT min(bpm), round(avg(bpm),1), max(bpm) FROM watch_workout_heart_samples
                       WHERE device_key=? AND start_ms=? AND end_ms=?""",
                    (device_key, start, end),
                ).fetchone()
                con.execute("UPDATE workouts SET hr_min=?, hr_avg=?, hr_max=? WHERE start_ms=? AND end_ms=?",
                            (*stats, start, end))
        for device_key in {r[0] for r in workout_heart} | {
            r[0] for r in payload.get("watch_workout_backlog") or ()
        }:
            cutoff = now_ms - 90 * 86_400_000
            con.execute("DELETE FROM watch_workout_backlog WHERE device_key=? AND end_ms < ?", (device_key, cutoff))
            con.execute("DELETE FROM watch_workout_heart_samples WHERE device_key=? AND end_ms < ?", (device_key, cutoff))

    return counts


def get_db_status(db_path: str | Path) -> dict[str, Any]:
    """Return non-sensitive health DB table counts, date coverage, and file size."""
    path = Path(db_path)
    if not path.exists():
        return {"exists": False}

    con = open_health_db(path, readonly=True)
    try:
        counts = {}
        for tbl in ("daily_summary", "sleep_sessions", "vitals_points", "workouts", "devices"):
            counts[tbl] = con.execute(f"SELECT COUNT(*) FROM {tbl};").fetchone()[0]

        date_range = con.execute("SELECT MIN(date) AS min_d, MAX(date) AS max_d FROM daily_summary;").fetchone()
        vitals_range = con.execute("SELECT MIN(date) AS min_d, MAX(date) AS max_d FROM vitals_points;").fetchone()
        meta = {r["key"]: r["value"] for r in con.execute("SELECT key, value FROM sync_meta;")}
        devices = [dict(r) for r in con.execute("SELECT id, device_name, model, manufacturer, firmware_version FROM devices ORDER BY id;")]
    finally:
        con.close()

    return {
        "exists": True,
        "db_size_bytes": path.stat().st_size,
        "db_size_mb": round(path.stat().st_size / (1024 * 1024), 2),
        "counts": counts,
        "daily_date_range": {"min": date_range["min_d"], "max": date_range["max_d"]},
        "vitals_date_range": {"min": vitals_range["min_d"], "max": vitals_range["max_d"]},
        "devices": devices,
        "sync_meta": meta,
    }
