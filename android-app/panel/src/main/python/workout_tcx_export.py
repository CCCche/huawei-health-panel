"""Batch export HP workouts into a ZIP of standard Garmin TCX 1.1/2 files."""

from __future__ import annotations

import datetime as dt
import gzip
import json
import math
from pathlib import Path
import sqlite3
import xml.etree.ElementTree as ET
import zipfile

NS_TCX = "http://schemas.garmin.com/xmlschemas/TrainingCenterDatabase/v2"

ET.register_namespace("", NS_TCX)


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


def _heart_rate_element(parent, tag: str, value) -> None:
    if value is None or value <= 0:
        return
    hr_el = ET.SubElement(parent, f"{{{NS_TCX}}}{tag}")
    ET.SubElement(hr_el, f"{{{NS_TCX}}}Value").text = str(int(round(min(value, 300))))


def build_activity_tcx(row: dict, raw_points) -> bytes:
    """Build one TCX Activity document. Works with or without GPS track points."""
    start_ms = _num(row.get("start_ms"), 0) or 0
    end_ms = _num(row.get("end_ms"), start_ms) or start_ms
    duration_s = _num(row.get("duration_s"))
    if duration_s is None or duration_s <= 0:
        duration_s = max(0.0, (end_ms - start_ms) / 1000.0)
    distance_m = max(0.0, _num(row.get("distance_m"), 0.0) or 0.0)
    calories = max(0, int(round(_num(row.get("calories_kcal"), 0.0) or 0.0)))
    hr_avg = _num(row.get("hr_avg"))
    hr_max = _num(row.get("hr_max"))
    sport_name = (row.get("sport_name") or "Workout").strip()

    root = ET.Element(f"{{{NS_TCX}}}TrainingCenterDatabase")
    activities = ET.SubElement(root, f"{{{NS_TCX}}}Activities")
    activity = ET.SubElement(activities, f"{{{NS_TCX}}}Activity", {"Sport": _sport_attr(sport_name)})
    ET.SubElement(activity, f"{{{NS_TCX}}}Id").text = _iso_utc(start_ms)

    lap = ET.SubElement(activity, f"{{{NS_TCX}}}Lap", {"StartTime": _iso_utc(start_ms)})
    ET.SubElement(lap, f"{{{NS_TCX}}}TotalTimeSeconds").text = f"{duration_s:.1f}"
    ET.SubElement(lap, f"{{{NS_TCX}}}DistanceMeters").text = f"{distance_m:.1f}"
    ET.SubElement(lap, f"{{{NS_TCX}}}Calories").text = str(calories)
    _heart_rate_element(lap, "AverageHeartRateBpm", hr_avg)
    _heart_rate_element(lap, "MaximumHeartRateBpm", hr_max)
    ET.SubElement(lap, f"{{{NS_TCX}}}Intensity").text = "Active"
    ET.SubElement(lap, f"{{{NS_TCX}}}TriggerMethod").text = "Manual"

    points = _clean_points(raw_points)
    if points:
        track = ET.SubElement(lap, f"{{{NS_TCX}}}Track")
        for t_ms, lat, lon, ele, hr, cad in points:
            tp = ET.SubElement(track, f"{{{NS_TCX}}}Trackpoint")
            ET.SubElement(tp, f"{{{NS_TCX}}}Time").text = _iso_utc(t_ms)
            if lat is not None and lon is not None:
                pos = ET.SubElement(tp, f"{{{NS_TCX}}}Position")
                ET.SubElement(pos, f"{{{NS_TCX}}}LatitudeDegrees").text = f"{lat:.6f}"
                ET.SubElement(pos, f"{{{NS_TCX}}}LongitudeDegrees").text = f"{lon:.6f}"
            if ele is not None:
                ET.SubElement(tp, f"{{{NS_TCX}}}AltitudeMeters").text = f"{ele:.1f}"
            _heart_rate_element(tp, "HeartRateBpm", hr)
            if cad is not None and 0 < cad <= 255:
                ET.SubElement(tp, f"{{{NS_TCX}}}Cadence").text = str(int(round(cad)))

    ET.indent(root, space="  ")
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def _decode_track(blob) -> list:
    if not blob:
        return []
    try:
        return json.loads(gzip.decompress(blob).decode("utf-8"))
    except Exception:
        return []


def export_workouts_tcx_zip(db_path: str, out_zip_path: str) -> str:
    """Export all workouts into out_zip_path. Returns JSON stats string for the Kotlin caller."""
    uri = "file:" + str(Path(db_path)).replace("\\", "/") + "?mode=ro"
    con = sqlite3.connect(uri, uri=True)
    try:
        cur = con.execute(
            "SELECT start_ms, end_ms, duration_s, sport_name, distance_m, calories_kcal, "
            "hr_avg, hr_max, track_points_gz FROM workouts ORDER BY start_ms ASC"
        )
        cols = [d[0] for d in cur.description]
        rows = [dict(zip(cols, r)) for r in cur.fetchall()]
    finally:
        con.close()

    count = 0
    with_track = 0
    without_track = 0
    used_names = set()
    tmp_path = Path(out_zip_path)
    if tmp_path.exists():
        tmp_path.unlink()

    with zipfile.ZipFile(out_zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for row in rows:
            raw = _decode_track(row.get("track_points_gz"))
            try:
                xml_bytes = build_activity_tcx(row, raw)
            except Exception:
                continue
            local_dt = dt.datetime.fromtimestamp((row["start_ms"] or 0) / 1000.0).strftime("%Y-%m-%d_%H-%M")
            base = _safe_filename(f"{local_dt}_{row.get('sport_name') or 'Workout'}")[:110]
            fname = f"{base}.tcx"
            suffix = 2
            while fname.lower() in used_names:
                fname = f"{base}_{suffix}.tcx"
                suffix += 1
            used_names.add(fname.lower())
            zf.writestr(fname, xml_bytes)
            count += 1
            if raw:
                with_track += 1
            else:
                without_track += 1

    return json.dumps(
        {"count": count, "with_track": with_track, "without_track": without_track},
        ensure_ascii=False,
    )
