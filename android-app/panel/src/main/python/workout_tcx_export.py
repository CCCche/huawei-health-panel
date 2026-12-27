"""Batch export HP workouts into a ZIP of standard Garmin TCX v2 files."""

from __future__ import annotations

from bisect import bisect_left
from contextlib import closing, nullcontext
import datetime as dt
import gzip
import json
import math
from pathlib import Path
import sqlite3
import xml.etree.ElementTree as ET
import zipfile

NS_TCX = "http://schemas.garmin.com/xmlschemas/TrainingCenterDatabase/v2"


def _num(value, default=None):
    if value is None:
        return default
    try:
        f = float(value)
    except (TypeError, ValueError):
        return default
    return f if math.isfinite(f) else default


def _iso_utc(ms: float | int) -> str:
    return dt.datetime.fromtimestamp(ms / 1000.0, tz=dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _sport_attr(sport_name: str) -> str:
    name = (sport_name or "").lower()
    if "骑" in name or "单车" in name or "bike" in name or "cycl" in name:
        return "Biking"
    if "跑" in name or "run" in name:
        return "Running"
    return "Other"


def _safe_filename(name: str) -> str:
    cleaned = "".join("_" if ch in '/\\:*?"<>|\n\r\t' else ch for ch in (name or "").strip())
    return cleaned.strip(". ") or "Workout"


def _clean_points(raw_points) -> list[tuple]:
    """Normalize [t_ms, lat, lon, ele, hr, cad] tuples sorted by timestamp without duplicates."""
    if not isinstance(raw_points, list):
        return []
    cleaned = []
    for item in raw_points:
        if not isinstance(item, (list, tuple)) or len(item) < 1:
            continue
        t = _num(item[0])
        if t is None or t <= 0:
            continue
        lat = _num(item[1]) if len(item) > 1 else None
        lon = _num(item[2]) if len(item) > 2 else None
        ele = _num(item[3]) if len(item) > 3 else None
        hr = _num(item[4]) if len(item) > 4 else None
        cad = _num(item[5]) if len(item) > 5 else None
        valid_pos = (
            lat is not None
            and lon is not None
            and abs(lat) <= 90.0
            and abs(lon) <= 180.0
            and not (abs(lat) < 1e-6 and abs(lon) < 1e-6)
        )
        cleaned.append((int(round(t)), lat if valid_pos else None, lon if valid_pos else None, ele, hr, cad))
    cleaned.sort(key=lambda p: p[0])
    result = []
    seen_t = set()
    for p in cleaned:
        if p[0] in seen_t:
            continue
        seen_t.add(p[0])
        result.append(p)
    return result


def _parse_dynamics_series(start_ms: float, raw_dyn) -> tuple[list[tuple[int, float]], list[tuple[int, float]]]:
    """Extract sorted (t_ms, hr) and (t_ms, cadence) series from running_dynamics_json."""
    if not raw_dyn:
        return [], []
    if isinstance(raw_dyn, str):
        try:
            dyn = json.loads(raw_dyn)
        except Exception:
            return [], []
    elif isinstance(raw_dyn, dict):
        dyn = raw_dyn
    else:
        return [], []
    if not isinstance(dyn, dict):
        return [], []

    def _extract(series, max_val: float) -> list[tuple[int, float]]:
        if not isinstance(series, list):
            return []
        by_t: dict[int, float] = {}
        for item in series:
            if not isinstance(item, (list, tuple)) or len(item) < 2:
                continue
            el_s = _num(item[0])
            val = _num(item[1])
            if el_s is None or el_s < 0 or val is None or val <= 0 or val > max_val:
                continue
            t_ms = int(round(start_ms + el_s * 1000.0))
            if t_ms > 0:
                by_t[t_ms] = val
        return sorted(by_t.items())

    return _extract(dyn.get("hr_series"), 255.0), _extract(dyn.get("cadence_series"), 254.0)


def _nearest_val(ts_list: list[int], val_list: list[float], target_ms: int, max_gap_ms: int = 15_000) -> float | None:
    if not ts_list:
        return None
    idx = bisect_left(ts_list, target_ms)
    best_val = None
    best_gap = max_gap_ms + 1
    for cand in (idx - 1, idx):
        if 0 <= cand < len(ts_list):
            gap = abs(ts_list[cand] - target_ms)
            if gap < best_gap:
                best_gap = gap
                best_val = val_list[cand]
    return best_val


def _resolve_points(row: dict, raw_points, fallback_hr: list[tuple[int, float]] | None = None) -> list[tuple]:
    """Combine GPS track points with running_dynamics_json / vitals_points HR & cadence."""
    start_ms = _num(row.get("start_ms"), 0) or 0
    points = _clean_points(raw_points)
    dyn_hr, dyn_cad = _parse_dynamics_series(start_ms, row.get("running_dynamics_json"))
    hr_pairs = dyn_hr if dyn_hr else [
        (int(round(t)), float(v))
        for t, v in (fallback_hr or [])
        if _num(t) and _num(v) and 0 < float(v) <= 255.0
    ]
    hr_pairs.sort(key=lambda pair: pair[0])

    if points:
        need_hr = bool(hr_pairs) and not any(p[4] is not None and p[4] > 0 for p in points)
        need_cad = bool(dyn_cad) and not any(p[5] is not None and p[5] > 0 for p in points)
        if not need_hr and not need_cad:
            return points
        hr_ts = [p[0] for p in hr_pairs] if need_hr else []
        hr_vs = [p[1] for p in hr_pairs] if need_hr else []
        cad_ts = [p[0] for p in dyn_cad] if need_cad else []
        cad_vs = [p[1] for p in dyn_cad] if need_cad else []
        enriched = []
        for t_ms, lat, lon, ele, hr, cad in points:
            if need_hr and (hr is None or hr <= 0):
                hr = _nearest_val(hr_ts, hr_vs, t_ms)
            if need_cad and (cad is None or cad <= 0):
                cad = _nearest_val(cad_ts, cad_vs, t_ms)
            enriched.append((t_ms, lat, lon, ele, hr, cad))
        return enriched

    if not hr_pairs and not dyn_cad:
        return []

    merged: dict[int, list] = {}
    for t_ms, hr in hr_pairs:
        merged[t_ms] = [t_ms, None, None, None, hr, None]
    for t_ms, cad in dyn_cad:
        entry = merged.get(t_ms)
        if entry is None:
            merged[t_ms] = [t_ms, None, None, None, None, cad]
        else:
            entry[5] = cad
    return [tuple(merged[t_ms]) for t_ms in sorted(merged)]


def _heart_rate_element(parent, tag: str, value) -> None:
    if value is None or value <= 0:
        return
    bpm = max(1, min(255, int(round(value))))
    hr_el = ET.SubElement(parent, tag)
    ET.SubElement(hr_el, "Value").text = str(bpm)


def _build_activity_tcx_xml(row: dict, points: list[tuple]) -> bytes:
    start_ms = _num(row.get("start_ms"), 0) or 0
    end_ms = _num(row.get("end_ms"), start_ms) or start_ms
    duration_s = _num(row.get("duration_s"))
    if duration_s is None or duration_s <= 0:
        duration_s = max(0.0, (end_ms - start_ms) / 1000.0)
    distance_m = max(0.0, _num(row.get("distance_m"), 0.0) or 0.0)
    calories = min(65535, max(0, int(round(_num(row.get("calories_kcal"), 0.0) or 0.0))))
    hr_avg = _num(row.get("hr_avg"))
    hr_max = _num(row.get("hr_max"))
    sport_name = (row.get("sport_name") or "Workout").strip()

    root = ET.Element("TrainingCenterDatabase", {"xmlns": NS_TCX})
    activities = ET.SubElement(root, "Activities")
    activity = ET.SubElement(activities, "Activity", {"Sport": _sport_attr(sport_name)})
    ET.SubElement(activity, "Id").text = _iso_utc(start_ms)

    lap = ET.SubElement(activity, "Lap", {"StartTime": _iso_utc(start_ms)})
    ET.SubElement(lap, "TotalTimeSeconds").text = f"{duration_s:.1f}"
    ET.SubElement(lap, "DistanceMeters").text = f"{distance_m:.1f}"
    ET.SubElement(lap, "Calories").text = str(calories)
    _heart_rate_element(lap, "AverageHeartRateBpm", hr_avg)
    _heart_rate_element(lap, "MaximumHeartRateBpm", hr_max)
    ET.SubElement(lap, "Intensity").text = "Active"
    ET.SubElement(lap, "TriggerMethod").text = "Manual"

    if points:
        track = ET.SubElement(lap, "Track")
        for t_ms, lat, lon, ele, hr, cad in points:
            tp = ET.SubElement(track, "Trackpoint")
            ET.SubElement(tp, "Time").text = _iso_utc(t_ms)
            if lat is not None and lon is not None:
                pos = ET.SubElement(tp, "Position")
                ET.SubElement(pos, "LatitudeDegrees").text = f"{lat:.6f}"
                ET.SubElement(pos, "LongitudeDegrees").text = f"{lon:.6f}"
            if ele is not None:
                ET.SubElement(tp, "AltitudeMeters").text = f"{ele:.1f}"
            _heart_rate_element(tp, "HeartRateBpm", hr)
            if cad is not None and 0 < cad <= 254:
                ET.SubElement(tp, "Cadence").text = str(int(round(cad)))

    if sport_name:
        ET.SubElement(activity, "Notes").text = sport_name

    ET.indent(root, space="  ")
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def build_activity_tcx(row: dict, raw_points, *, fallback_hr: list[tuple[int, float]] | None = None) -> bytes:
    """Build one TCX Activity document. Works with or without GPS track points."""
    points = _resolve_points(row, raw_points, fallback_hr=fallback_hr)
    return _build_activity_tcx_xml(row, points)


def _decode_track(blob) -> list:
    if not blob:
        return []
    try:
        return json.loads(gzip.decompress(blob).decode("utf-8"))
    except Exception:
        return []


def _load_workouts_and_hr(db_path: str, db_lock=None) -> tuple[list[dict], dict[int, list[tuple[int, float]]]]:
    path = Path(db_path)
    lock_ctx = db_lock if db_lock is not None else nullcontext()
    with lock_ctx:
        if not path.is_file():
            return [], {}
        uri = path.resolve().as_uri() + "?mode=ro"
        with closing(sqlite3.connect(uri, uri=True, check_same_thread=False)) as con:
            con.execute("PRAGMA busy_timeout = 5000;")
            tables = {
                r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")
            }
            if "workouts" not in tables:
                return [], {}
            existing_cols = {r[1] for r in con.execute("PRAGMA table_info(workouts)")}
            want_cols = [
                "start_ms", "end_ms", "duration_s", "sport_name", "distance_m",
                "calories_kcal", "hr_avg", "hr_max", "track_points_gz",
            ]
            if "running_dynamics_json" in existing_cols:
                want_cols.append("running_dynamics_json")
            cur = con.execute(
                f"SELECT {', '.join(want_cols)} FROM workouts ORDER BY start_ms ASC"
            )
            cols = [d[0] for d in cur.description]
            rows = [dict(zip(cols, r)) for r in cur.fetchall()]

            fallback_hr_by_start: dict[int, list[tuple[int, float]]] = {}
            if rows and "vitals_points" in tables:
                for row in rows:
                    start_ms = _num(row.get("start_ms"))
                    end_ms = _num(row.get("end_ms"))
                    if start_ms is None or end_ms is None or end_ms <= start_ms:
                        continue
                    dyn_raw = row.get("running_dynamics_json") or ""
                    if isinstance(dyn_raw, str) and '"hr_series"' in dyn_raw:
                        continue
                    pts = con.execute(
                        "SELECT ts_ms, value FROM vitals_points "
                        "WHERE metric = 'heart_rate' AND ts_ms >= ? AND ts_ms <= ? "
                        "ORDER BY ts_ms ASC",
                        (int(start_ms), int(end_ms)),
                    ).fetchall()
                    if pts:
                        fallback_hr_by_start[int(start_ms)] = [
                            (int(ts), float(val)) for ts, val in pts if val is not None and val > 0
                        ]
            return rows, fallback_hr_by_start


def export_workouts_tcx_zip(db_path: str, out_zip_path: str, *, db_lock=None) -> str:
    """Export all workouts into out_zip_path. Returns JSON stats string for the Kotlin caller."""
    rows, fallback_hr_by_start = _load_workouts_and_hr(db_path, db_lock=db_lock)

    tmp_path = Path(out_zip_path)
    if tmp_path.exists():
        tmp_path.unlink()

    if not rows:
        return json.dumps(
            {"count": 0, "with_track": 0, "without_track": 0},
            ensure_ascii=False,
        )

    count = 0
    with_track = 0
    without_track = 0
    used_names: set[str] = set()

    with zipfile.ZipFile(out_zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for row in rows:
            raw = _decode_track(row.get("track_points_gz"))
            start_ms = int(round(_num(row.get("start_ms"), 0) or 0))
            fallback_hr = fallback_hr_by_start.get(start_ms)
            points = _resolve_points(row, raw, fallback_hr=fallback_hr)
            try:
                xml_bytes = _build_activity_tcx_xml(row, points)
            except Exception:
                continue
            local_dt = dt.datetime.fromtimestamp(start_ms / 1000.0).strftime("%Y-%m-%d_%H-%M")
            base = _safe_filename(f"{local_dt}_{row.get('sport_name') or 'Workout'}")[:110]
            fname = f"{base}.tcx"
            suffix = 2
            while fname.lower() in used_names:
                fname = f"{base}_{suffix}.tcx"
                suffix += 1
            used_names.add(fname.lower())
            zf.writestr(fname, xml_bytes)
            count += 1
            if any(p[1] is not None and p[2] is not None for p in points):
                with_track += 1
            else:
                without_track += 1

    if count == 0 and tmp_path.exists():
        tmp_path.unlink()

    return json.dumps(
        {"count": count, "with_track": with_track, "without_track": without_track},
        ensure_ascii=False,
    )
