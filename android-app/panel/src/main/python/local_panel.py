"""Local adapter for the original dashboard endpoints. No network service is created."""

from contextlib import closing
import datetime as dt
import json
import logging
import os
from pathlib import Path
import sqlite3
import tempfile
from threading import RLock
from urllib.parse import parse_qs

from body_composition import get_body_composition_detail, get_body_composition_history
from dashboard_api import (
    export_workout_gpx, get_day_detail, get_metric_detail, get_overview, get_pro_insights,
    get_workout_detail_full, get_workouts_list,
)
from db import ECG_COLS, SUMMARY_METRICS, open_health_db, refresh_vital_summary, upsert_batch
from workout_tcx_export import export_workouts_tcx_zip as _export_workouts_tcx_zip
from watch_ecg import MAX_FILE_BYTES, SOURCE_META, parse_watch_ecg
from watch_health import import_watch_health as _import_watch_health
from watch_health import watch_health_sync_state
from watch_pulse_arrhythmia import watch_pulse_arrhythmia_sync_hint as _watch_pulse_arrhythmia_sync_hint
from research import (
    extract_sleep_apnea,
    get_research,
    pulse_arrhythmia_device,
    pulse_arrhythmia_local_device,
    pulse_arrhythmia_snapshot,
    update_summary,
)
from ecg import get_record, list_records
from research_archive import archive_path, commit_archive, prepare_archive
from research_records import VASCULAR
import vascular_research as vascular
import respiratory_research as respiratory
from health_import import (
    extract_body_composition, extract_daily_summary, extract_devices, extract_ecg,
    extract_local_arrhythmia, extract_pulse_arrhythmia, extract_sleep_sessions,
    extract_vitals, extract_workouts,
)

# _import_lock serializes background import_snapshot / clear_database calls;
# _db_lock only wraps brief read queries, incremental base copy, and final os.replace.
_import_lock = RLock()
_db_lock = RLock()

_optional_tables = {
    "hihealth_device": "_id deviceName model manufacturer firmwareVersion",
    "hihealth_stat_day": "date stat_type value modified_time _id",
    "sample_sequence": "start_time end_time type_id sub_type_id meta_data data modified_time merged",
    "sample_session_core": "start_time end_time type_id merged",
    "sample_point_health": "type_id start_time end_time value merged modified_time",
    "sample_point_health_stress": "type_id start_time value merged modified_time",
    "sample_point": "type_id start_time value merged",
}
_normalized_tables = {"daily_summary", "sleep_sessions", "workouts", "vitals_points"}
_temperature_source_meta = "huawei_temperature_dictionary_v1"
_source_modified_tables = (
    "hihealth_stat_day",
    "sample_point",
    "sample_point_health",
    "sample_point_health_stress",
    "sample_sequence",
    "sample_session",
    "sample_session_core",
)


def _get_max_source_modified_ms(con):
    max_ms = 0
    for tbl in _source_modified_tables:
        try:
            row = con.execute(f"SELECT MAX(modified_time) FROM {tbl};").fetchone()
            if row and row[0] is not None:
                max_ms = max(max_ms, int(row[0]))
        except sqlite3.OperationalError:
            continue
    return max_ms


def _prepare_incremental_base(database, temporary):
    """If a valid normalized DB exists, copy it as incremental base and return last_source_modified_ms."""
    with _db_lock:
        if not database.exists():
            return None
        try:
            with closing(open_health_db(database, readonly=True)) as existing:
                meta_row = existing.execute(
                    "SELECT value FROM sync_meta WHERE key = 'last_source_modified_ms';"
                ).fetchone()
                if not meta_row or not meta_row[0]:
                    return None
                last_mod = int(meta_row[0])
                if last_mod <= 0:
                    return None
                has_daily = existing.execute("SELECT 1 FROM daily_summary LIMIT 1").fetchone()
                has_body = existing.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='body_composition'"
                ).fetchone() and existing.execute("SELECT 1 FROM body_composition LIMIT 1").fetchone()
                if not (has_daily or has_body):
                    return None
                # A file copy omits committed watch records still in the WAL.
                with closing(sqlite3.connect(temporary)) as target:
                    existing.backup(target)
            return last_mod
        except (sqlite3.Error, ValueError, OSError):
            _remove_database(temporary)
            return None


def import_snapshot(
    source_path,
    database_path,
    offset_minutes,
    mode_label="本机导入",
    source_db_signature="",
    allow_incremental=True,
    cancel_path="",
):
    """Validate, normalize (incrementally when possible), and atomically replace the local DB."""
    source, database = Path(source_path), Path(database_path)
    cancel_marker = Path(cancel_path) if cancel_path else None

    def check_cancel():
        if cancel_marker is not None and cancel_marker.exists():
            raise RuntimeError("SYNC_CANCELLED")

    temporary = database.with_name("panel-import.sqlite")
    timezone = dt.timezone(dt.timedelta(minutes=int(offset_minutes)))
    now = dt.datetime.now(timezone)
    now_ms = int(now.timestamp() * 1000)

    with _import_lock:
        check_cancel()
        _remove_database(temporary)
        incremental = False
        daily_total = 0
        workouts_total = 0
        try:
            with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro", uri=True)) as source_db:
                source_db.row_factory = sqlite3.Row
                source_db.execute("PRAGMA trusted_schema=OFF")
                row = source_db.execute("PRAGMA quick_check(1)").fetchone()
                if not row or row[0] != "ok":
                    raise ValueError("数据库完整性检查失败，请选择完整快照")
                check_cancel()
                tables = {r[0] for r in source_db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
                if _normalized_tables <= tables:
                    with closing(sqlite3.connect(temporary)) as target:
                        source_db.backup(target)
                    check_cancel()
                    meta = {
                        "last_synced_iso": now.isoformat(timespec="seconds"),
                        "last_mode": str(mode_label or "本机导入"),
                    }
                    if source_db_signature:
                        meta["source_db_signature"] = str(source_db_signature)
                    with closing(open_health_db(temporary)) as target:
                        upsert_batch(target, {"sync_meta": meta})
                        daily_total = target.execute("SELECT COUNT(*) FROM daily_summary;").fetchone()[0]
                        workouts_total = target.execute("SELECT COUNT(*) FROM workouts;").fetchone()[0]
                        _finalize(target)
                    check_cancel()
                elif tables.intersection({"hihealth_stat_day", "sample_sequence", "sample_session_core", "sample_point_health"}):
                    for name, columns in _optional_tables.items():
                        if name not in tables:
                            empty = ", ".join(f"NULL AS {column}" for column in columns.split())
                            source_db.execute(f"CREATE TEMP VIEW {name} AS SELECT {empty} WHERE 0")

                    last_mod = _prepare_incremental_base(database, temporary) if allow_incremental else None
                    check_cancel()
                    if last_mod is None and database.exists():
                        # A full Huawei scan may follow independent watch sync.
                        # Keep prior history, but still scan the entire source.
                        with _db_lock, closing(open_health_db(database, readonly=True)) as existing:
                            if existing.execute("SELECT 1 FROM sync_meta WHERE key='watch_independent_source'").fetchone():
                                with closing(sqlite3.connect(temporary)) as target:
                                    existing.backup(target)
                    if last_mod is not None:
                        incremental = True
                        min_mod_ms = max(0, last_mod - 86400_000)
                        today_dt = now.replace(hour=0, minute=0, second=0, microsecond=0)
                        lb_default = today_dt - dt.timedelta(days=2)
                        lb_from_mod = dt.datetime.fromtimestamp(min_mod_ms / 1000.0, tz=timezone).replace(
                            hour=0, minute=0, second=0, microsecond=0
                        )
                        lb_dt = min(lb_default, lb_from_mod)
                        min_date_str = lb_dt.strftime("%Y-%m-%d")
                        window_start_ms = int(lb_dt.timestamp() * 1000)
                        hourly_start_ms = min(window_start_ms, min_mod_ms)
                    else:
                        min_date_str = None
                        window_start_ms = None
                        min_mod_ms = None
                        hourly_start_ms = None

                    max_mod_ms = _get_max_source_modified_ms(source_db)
                    meta = {
                        "last_synced_iso": now.isoformat(timespec="seconds"),
                        "last_mode": str(mode_label or "本机导入"),
                        "last_source_modified_ms": str(max_mod_ms),
                    }
                    if source_db_signature:
                        meta["source_db_signature"] = str(source_db_signature)

                    with closing(open_health_db(temporary)) as target:
                        body_since = min_mod_ms
                        if not target.execute("SELECT 1 FROM body_composition LIMIT 1").fetchone():
                            body_since = None
                        need_altitude_backfill = (
                            incremental
                            and target.execute(
                                "SELECT 1 FROM vitals_points WHERE metric='altitude' LIMIT 1"
                            ).fetchone() is None
                            and target.execute(
                                "SELECT 1 FROM daily_summary WHERE altitude_max_m IS NOT NULL LIMIT 1"
                            ).fetchone() is None
                        )
                        daily_since = None if need_altitude_backfill else min_date_str
                        vitals_since = None if need_altitude_backfill else min_mod_ms
                        workouts, workout_stats = extract_workouts(
                            source_db, timezone, now_ms, True, window_start_ms, min_mod_ms
                        )
                        check_cancel()
                        upsert_batch(target, {"workouts": workouts})
                        upsert_batch(target, {
                            "daily_summary": extract_daily_summary(
                                source_db, timezone, now_ms, daily_since, workout_stats
                            ),
                            "sleep_sessions": extract_sleep_sessions(
                                source_db, timezone, now_ms, window_start_ms
                            ),
                            "devices": extract_devices(source_db),
                            "body_composition": extract_body_composition(source_db, timezone, now_ms, body_since),
                            "sync_meta": meta,
                        })
                        backfill_temperature = incremental and not target.execute(
                            "SELECT 1 FROM sync_meta WHERE key = ?",
                            (_temperature_source_meta,),
                        ).fetchone()
                        vitals = extract_vitals(
                            source_db, timezone, now_ms, vitals_since,
                            None if need_altitude_backfill else hourly_start_ms,
                            backfill_temperature=backfill_temperature,
                        )
                        check_cancel()
                        upsert_batch(target, {"vitals_points": vitals,
                                              "ecg_records": extract_ecg(source_db, timezone, now_ms)})
                        check_cancel()
                        with target:
                            target.executemany("""
                                INSERT OR REPLACE INTO sleep_apnea_results(start_ms, end_ms, risk_code)
                                VALUES (?, ?, ?)
                            """, extract_sleep_apnea(source_db))
                            target.executemany("""
                                INSERT OR REPLACE INTO pulse_arrhythmia(start_ms, code, hr, detail_json)
                                VALUES (?, ?, ?, ?)
                            """, extract_pulse_arrhythmia(source_db))
                            target.executemany("""
                                INSERT OR REPLACE INTO pulse_arrhythmia_local(start_ms, code, hr, detail_json)
                                VALUES (?, ?, ?, ?)
                            """, extract_local_arrhythmia(source_db))
                        temperature_days = sorted({point["date"] for point in vitals
                                                   if point["metric"] in ("body_temperature", "skin_temperature")})
                        temperature_summary = []
                        for day in temperature_days:
                            points = [row[0] for row in target.execute(
                                "SELECT value FROM vitals_points WHERE metric='body_temperature' AND date=? ORDER BY ts_ms", (day,))]
                            summary = {"date": day}
                            if points:
                                summary.update(temp_min=min(points), temp_max=max(points),
                                               temp_avg=sum(points) / len(points), temp_last=points[-1])
                            temperature_summary.append(summary)
                        altitude_days = sorted({point["date"] for point in vitals
                                                if point["metric"] == "altitude"})
                        altitude_summary = []
                        for day in altitude_days:
                            points = [row[0] for row in target.execute(
                                "SELECT value FROM vitals_points WHERE metric='altitude' AND date=? ORDER BY ts_ms", (day,))]
                            if points:
                                altitude_summary.append({
                                    "date": day,
                                    "altitude_min_m": round(min(points), 1),
                                    "altitude_max_m": round(max(points), 1),
                                    "altitude_avg_m": round(sum(points) / len(points), 1),
                                    "altitude_last_m": round(points[-1], 1),
                                })
                        upsert_batch(target, {
                            "daily_summary": temperature_summary + altitude_summary,
                            "sync_meta": {_temperature_source_meta: "1"},
                            "synced_at_ms": now_ms,
                        })
                        daily_total = target.execute("SELECT COUNT(*) FROM daily_summary;").fetchone()[0]
                        workouts_total = target.execute("SELECT COUNT(*) FROM workouts;").fetchone()[0]
                        _finalize(target)
                    check_cancel()
                else:
                    raise ValueError("未识别到华为运动健康或面板数据库")

            check_cancel()
            with _db_lock:
                check_cancel()
                if database.exists():
                    with closing(open_health_db(temporary)) as target:
                        target.execute("ATTACH DATABASE ? AS existing", (str(database),))
                        if target.execute("SELECT 1 FROM existing.sqlite_master "
                                          "WHERE type='table' AND name='ecg_records'").fetchone():
                            columns = ", ".join(ECG_COLS)
                            with target:
                                target.execute(f"INSERT OR IGNORE INTO ecg_records ({columns}) "
                                               f"SELECT {columns} FROM existing.ecg_records "
                                               "WHERE meta_json = ? OR meta_json LIKE ? OR meta_json LIKE ?",
                                               (SOURCE_META, '{"source":"watch_ecg_file_v0"%',
                                                '{"source":"watch_independent_ecg_v0"%'))
                        target.execute("DETACH DATABASE existing")
                        _finalize(target)
                check_cancel()
                os.replace(temporary, database)
        finally:
            _remove_database(temporary)

    return json.dumps(
        {"daily": int(daily_total), "workouts": int(workouts_total), "incremental": incremental},
        ensure_ascii=False,
        separators=(",", ":"),
    )


def merge_watch_history(source_path, database_path, offset_minutes):
    """Normalize away from the live database. Only merge health rows, never device cursors."""
    source = Path(source_path).resolve()
    if source == Path(database_path).resolve():
        raise ValueError("不能将当前面板作为补全来源")
    with tempfile.TemporaryDirectory(dir=source.parent) as stage:
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as src:
            src.execute("PRAGMA trusted_schema=OFF")
            tables = {r[0] for r in src.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            if _normalized_tables <= tables:
                if src.execute("PRAGMA quick_check(1)").fetchone() != ("ok",):
                    raise ValueError("数据库完整性检查失败")
            else:
                normalized = Path(stage) / "history.sqlite"
                import_snapshot(source, normalized, offset_minutes, allow_incremental=False)
                source = normalized
        with _import_lock, _db_lock, closing(open_health_db(database_path)) as con:
            con.execute("PRAGMA trusted_schema=OFF")
            con.execute("ATTACH DATABASE ? AS history", (str(source),))
            with con:
                con.execute("BEGIN IMMEDIATE")
                result = _merge_history_rows(con)
        return json.dumps(result, separators=(",", ":"))


def _merge_history_rows(con):
    tables = {r[0] for r in con.execute("SELECT name FROM history.sqlite_master WHERE type='table'")}
    cumulative = {"steps", "calories_kcal", "distance_m", "active_duration_s",
                  "active_hours", "moderate_high_min"}
    changed = 0
    heart = 0
    for table in ("daily_summary", "sleep_sessions", "workouts", "vitals_points",
                  "body_composition", "sleep_apnea_results", "glance_reports", "pulse_arrhythmia",
                  "pulse_arrhythmia_local", "ecg_records"):
        if table not in tables:
            continue
        incoming = {r[1] for r in con.execute(f"PRAGMA history.table_info({table})")}
        # Only identifiers from our own schema enter SQL, including for older HP exports.
        schema = con.execute(f"PRAGMA main.table_info({table})").fetchall()
        columns = [r[1] for r in schema if r[1] in incoming]
        keys = [r[1] for r in schema if r[5]]
        if not set(keys).issubset(columns):
            raise ValueError("历史数据缺少主键")
        if table == "vitals_points":
            heart = con.execute("""
                SELECT count(*) FROM history.vitals_points h WHERE h.metric='heart_rate'
                  AND NOT EXISTS (SELECT 1 FROM main.vitals_points v
                                  WHERE v.metric=h.metric AND v.ts_ms=h.ts_ms)
            """).fetchone()[0]
        updates, differences = [], []
        for name in columns:
            if name in keys or name == "updated_at_ms" or table == "vitals_points":
                continue
            old, new = f"{table}.{name}", f"excluded.{name}"
            expr = f"coalesce({old}, {new})"
            if table == "daily_summary" and name in cumulative:
                expr = f"CASE WHEN {new} > {old} THEN {new} ELSE {expr} END"
            updates.append(f"{name}={expr}")
            differences.append(f"{old} IS NOT ({expr})")
        action = "NOTHING" if not updates else (
            "UPDATE SET " + ", ".join(updates) + " WHERE " + " OR ".join(differences)
        )
        names = ", ".join(columns)
        changed += con.execute(
            f"INSERT INTO main.{table} ({names}) SELECT {names} FROM history.{table} WHERE 1 "
            f"ON CONFLICT({', '.join(keys)}) DO {action}"
        ).rowcount
    # An incremental sync can deliver yesterday's points after its daily window has
    # moved on. Repair gaps even when this file only contains duplicate points.
    missing_hr = con.execute("""
        SELECT v.date, max(v.updated_at_ms) FROM main.vitals_points v
        LEFT JOIN main.daily_summary d ON d.date=v.date
        WHERE v.metric='heart_rate' AND
              (d.hr_min IS NULL OR d.hr_max IS NULL OR d.hr_avg IS NULL OR d.hr_last IS NULL)
        GROUP BY v.date
    """).fetchall()
    for day, updated in missing_hr:
        con.execute("INSERT OR IGNORE INTO daily_summary(date,updated_at_ms) VALUES (?,?)", (day, updated))
        refresh_vital_summary(con, day, "heart_rate")
    # Recalculate shared days from the union, including the watch's most recent point.
    if changed:
        con.execute("""INSERT OR IGNORE INTO daily_summary(date, updated_at_ms)
                       SELECT date, max(updated_at_ms) FROM history.vitals_points GROUP BY date""")
        for date, metric in con.execute("SELECT DISTINCT date, metric FROM history.vitals_points"):
            if metric in SUMMARY_METRICS:
                refresh_vital_summary(con, date, metric)
    return {"changed": changed + len(missing_hr), "heart_rate": heart}


def import_watch_ecg(source_path, database_path, offset_minutes):
    timezone = dt.timezone(dt.timedelta(minutes=int(offset_minutes)))
    now_ms = int(dt.datetime.now(timezone).timestamp() * 1000)
    with Path(source_path).open("rb") as source:
        rows = parse_watch_ecg(source.read(MAX_FILE_BYTES + 1), timezone, now_ms)
    with _import_lock, _db_lock, closing(open_health_db(database_path)) as target:
        columns = ", ".join(ECG_COLS)
        placeholders = ", ".join("?" for _ in ECG_COLS)
        with target:
            before = target.total_changes
            target.executemany(f"INSERT OR IGNORE INTO ecg_records ({columns}) VALUES ({placeholders})",
                               [tuple(row.get(col) for col in ECG_COLS) for row in rows])
            return target.total_changes - before


def import_watch_health(database_path, payload_json):
    with _import_lock, _db_lock:
        return _import_watch_health(database_path, payload_json)


def latest_watch_ecg_end_ms(database_path):
    """Return the latest end timestamp of an ECG that came from the paired watch."""
    path = Path(database_path)
    if not path.is_file():
        return 0
    with closing(open_health_db(path, readonly=True)) as connection:
        table = connection.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='ecg_records'"
        ).fetchone()
        if not table:
            return 0
        row = connection.execute(
            """
            SELECT MAX(end_ms) FROM ecg_records
            WHERE meta_json LIKE '{"source":"watch_independent_ecg_v0"%'
               OR meta_json LIKE '{"source":"watch_ecg_file_v0"%'
            """
        ).fetchone()
        return int(row[0] or 0)


def watch_pulse_arrhythmia_sync_hint(database_path, now_ms=0, device_key=""):
    """Return the bounded history or incremental window for the next watch connection."""
    return _watch_pulse_arrhythmia_sync_hint(str(database_path), now_ms, device_key)


def clear_database(database_path):
    with _import_lock:
        with _db_lock:
            database = Path(database_path)
            _remove_database(database)
            _remove_database(archive_path(database))
            _remove_database(database.with_name(vascular.LOCAL_NAME))
            database.with_name("research-summary.json").unlink(missing_ok=True)
            database.with_name("respiratory-refresh.json").unlink(missing_ok=True)
            respiratory.invalidate(database)


def update_research_summary(source, output, plugin_state="absent", main_state="absent"):
    from time import time
    import tempfile
    changed = False
    states = {"plugin": plugin_state, "main": main_state}
    with _import_lock, _db_lock:
        try:
            changed = update_summary(source, output, respiratory_state=states) if source else False
        except (OSError, ValueError, sqlite3.DatabaseError) as exc:
            logging.warning("Research summary: %s", type(exc).__name__)
        health = Path(output).with_name("respiratory-refresh.json")
        try:
            previous = json.loads(health.read_text()) if health.is_file() else {}
        except (OSError, ValueError):
            previous = {}
        state = {
            key: {"state": value, "last_success_ms": int(time() * 1000) if value == "ok" else
                  previous.get(key, {}).get("last_success_ms")}
            for key, value in states.items()
        }
        if state != previous:
            with tempfile.NamedTemporaryFile(dir=health.parent, delete=False, mode="w", encoding="utf-8") as out:
                staging = Path(out.name)
                try:
                    json.dump(state, out)
                    out.close()
                    staging.replace(health)
                finally:
                    staging.unlink(missing_ok=True)
            changed = changed or any(previous.get(key, {}).get("state") != value["state"] for key, value in state.items())
        path = Path(source) / VASCULAR
        if path.is_file():
            try:
                changed = vascular.refresh(path, Path(output).with_name(vascular.LOCAL_NAME)) or changed
            except (OSError, ValueError, sqlite3.DatabaseError) as exc:
                logging.warning("Vascular index: %s", type(exc).__name__)
    return changed


def prepare_research_archive(path, prepared, offset):
    return prepare_archive(path, prepared, offset)


def commit_research_archive(database, prepared):
    with _import_lock, _db_lock:
        commit_archive(database, prepared)
        respiratory.invalidate(database, imported_only=True)


def clear_research_archive(database):
    with _import_lock, _db_lock:
        _remove_database(archive_path(database))
        respiratory.invalidate(database, imported_only=True)


def _ecg_record(database, record_id):
    if record_id < 0:
        return {**get_record(archive_path(database), -record_id),
                "start_ms": -record_id, "archive_id": record_id}
    return get_record(database, record_id)


def _finalize(connection):
    connection.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchall()
    connection.execute("PRAGMA journal_mode=DELETE")


def _remove_database(path):
    for suffix in ("", "-wal", "-shm", "-journal"):
        Path(str(path) + suffix).unlink(missing_ok=True)


def _reply(status, data, mime="application/json", filename=""):
    body = json.dumps(data, ensure_ascii=False, separators=(",", ":")) if mime == "application/json" else data
    return json.dumps([status, mime, filename, body], ensure_ascii=False, separators=(",", ":"))


def request(database, path, query):
    args = parse_qs(query)

    def arg(key, default=None):
        return args.get(key, [default])[0]

    try:
        if path == "/api/v1/dashboard/research" and arg("type") == respiratory.METRIC and arg("view") == "respiratory-v2":
            status, payload = respiratory.request(database, archive_path(database), arg, _db_lock)
            return _reply(status, payload)
        with _db_lock:
            if path == "/api/v1/dashboard/research":
                if arg("view") == "vascular-v2" and arg("type") == vascular.METRIC:
                    status, result = vascular.request(database, archive_path(database), arg)
                    return _reply(status, result)
                return _reply(200, get_research(database, arg("type"), arg("section"), max(0, int(arg("offset", "0")))))
            if path == "/api/v1/dashboard/overview":
                return _reply(200, get_overview(database, int(arg("days", "30"))))
            if path == "/api/v1/dashboard/body-composition":
                limit = int(arg("limit", "60"))
                if arg("before") is not None:
                    return _reply(200, get_body_composition_history(database, int(arg("before")), limit))
                record_id = arg("id")
                return _reply(200, get_body_composition_detail(
                    database, int(record_id) if record_id is not None else None, limit,
                ))
            if path == "/api/v1/dashboard/insights":
                return _reply(200, get_pro_insights(database))
            if path == "/api/v1/dashboard/ecg.csv":
                record = _ecg_record(database, int(arg("id", "0")))
                hz = record["sample_rate_hz"]
                samples = record["waveform_mv"]
                if not samples or not hz:
                    raise KeyError("ECG waveform")
                body = "time_s,voltage_mv\n" + "".join(
                    f"{i / hz:.6f},{sample:.3f}\n" for i, sample in enumerate(samples))
                return _reply(200, body, "text/csv")
            if path == "/api/v1/dashboard/ecg":
                record_id = arg("id")
                if record_id is not None:
                    return _reply(200, _ecg_record(database, int(record_id)))
                return _reply(200, list_records(database, include_preview=True))
            if path == "/api/v1/dashboard/metric":
                metric = arg("type", "").strip().lower()
                detail = get_metric_detail(database, metric, scope=arg("scope", "W"), end_date=arg("end"))
                if metric == "heart_rate":
                    ecg = list_records(database, include_preview=True, limit=1)
                    detail["has_ecg"] = ecg["available"]
                    detail["latest_ecg"] = next(iter(ecg["records"]), None)
                    arrhythmia, arrhythmia_details, arrhythmia_source = pulse_arrhythmia_snapshot(database)
                    detail["pulse_arrhythmia"] = {
                        "detections": arrhythmia,
                        "details": arrhythmia_details,
                        "source": arrhythmia_source,
                        "device": (
                            pulse_arrhythmia_local_device(database)
                            if arrhythmia_source == "watch_independent_700004"
                            else pulse_arrhythmia_device(database)
                        ),
                    }
                return _reply(200, detail)
            if path == "/api/v1/dashboard/day":
                return _reply(200, get_day_detail(database, date_str=arg("date")))
            if path == "/api/v1/dashboard/workouts":
                return _reply(200, get_workouts_list(database, sport=arg("sport", ""), limit=int(arg("limit", "150"))))
            if path == "/api/v1/dashboard/workout":
                return _reply(200, get_workout_detail_full(database, int(arg("id", "0")), max_points=int(arg("max_points", "400"))))
            if path == "/api/v1/dashboard/workout.gpx":
                xml, filename = export_workout_gpx(database, int(arg("id", "0")))
                return _reply(200, xml, "application/gpx+xml", filename)
            return _reply(404, {"error": "此离线接口不存在"})
    except (FileNotFoundError, KeyError):
        return _reply(404, {"error": "本机没有对应的记录"})
    except ValueError as error:
        return _reply(400, {"error": str(error)})
    except sqlite3.Error:
        return _reply(500, {"error": "无法读取本机数据库"})


def export_panel_database(source, destination):
    """Export a consistent SQLite copy using the same lock as database replacement."""
    with _db_lock, closing(open_health_db(source, readonly=True)) as original:
        with closing(sqlite3.connect(destination)) as target:
            original.backup(target)
            target.execute("PRAGMA journal_mode=DELETE").fetchall()


def export_workouts_tcx_zip(db_path: str, out_zip_path: str) -> str:
    """Export all workouts to a TCX ZIP while synchronizing DB reads with _db_lock."""
    return _export_workouts_tcx_zip(db_path, out_zip_path, db_lock=_db_lock)



def verify_exported_sqlite(path):
    uri = Path(path).resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as con:
        if con.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise ValueError("Invalid SQLite snapshot")


def mcp_read(database, tool, arguments):
    from mcp_tools import read
    with _db_lock:
        return json.dumps(read(database, tool, json.loads(arguments)), ensure_ascii=False,
                          separators=(",", ":"), allow_nan=False)


def health_connect_export(database_path, since_ms=0):
    """Records shaped for Android Health Connect (see health_connect.py)."""
    from health_connect import export_records
    with _db_lock:
        return export_records(database_path, int(since_ms or 0))


def research_cipher_apk_range(apk):
    import struct
    import zipfile

    with zipfile.ZipFile(apk) as archive, open(apk, "rb") as stream:
        entry = archive.getinfo("lib/arm64-v8a/libsqlcipher.so")
        if entry.compress_type != zipfile.ZIP_STORED:
            return ""
        stream.seek(entry.header_offset + 26)
        name_size, extra_size = struct.unpack("<HH", stream.read(4))
        return f"{entry.header_offset + 30 + name_size + extra_size} {entry.file_size}"


def merge_plain_research_snapshot(source, target):
    with open(source, "rb") as stream:
        if stream.read(16) != b"SQLite format 3\x00":
            raise ValueError("加密库存在未合并日志")
    with closing(sqlite3.connect(source)) as src, closing(sqlite3.connect(target)) as dst:
        src.backup(dst)
    verify_exported_sqlite(target)
def training_profile(database):
    """Latest scale-derived hints (weight / height / body fat / age / gender) for the training-plan form."""
    out = {
        "ok": True, "weight_kg": None, "height_cm": None, "body_fat_pct": None,
        "age": None, "gender": None,
    }
    try:
        if not Path(database).is_file():
            return out
        with closing(open_health_db(database, readonly=True)) as con:
            table = con.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='body_composition'"
            ).fetchone()
            if table:
                row = con.execute(
                    "SELECT weight_kg, height_cm, body_fat_pct, age, gender FROM body_composition "
                    "ORDER BY start_ms DESC LIMIT 1"
                ).fetchone()
                if row:
                    out["weight_kg"] = row["weight_kg"]
                    out["height_cm"] = row["height_cm"]
                    out["body_fat_pct"] = row["body_fat_pct"]
                    out["age"] = row["age"]
                    if row["gender"] == 1:
                        out["gender"] = "male"
                    elif row["gender"] == 2:
                        out["gender"] = "female"
    except Exception:
        logging.exception("training_profile failed")
        out = {"ok": False}
    return out
