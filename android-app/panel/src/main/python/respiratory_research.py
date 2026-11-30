"""Account-scoped projections and paging for already readable respiratory data."""
from bisect import bisect_left
from contextlib import closing
from datetime import date, datetime
import hashlib
import json
from pathlib import Path
import sqlite3
from threading import RLock

from research_records import BREATH, MAIN, clean, signal_preview, timestamp
from vascular_research import SCOPES, digest, dumps, timezone_for, window

METRIC = "research_breath"
KEY = "respiratory_v2"
GROUPS = ("reports", "nightly_assessments", "active_tests", "nights", "respiratory_detail",
          "oxygen_detail", "rr_detail", "temperature_detail", "sleep_detail")
RAW = {
    "RESP_RATE_DATA": ("respiratory_detail", "START_TIME_STAMP", {
        "sample_count": "RESP_RATE_DATA_LEN", "preview": "RESP_RATE_DATA_ARR"}),
    "SPO2_DATA_BEAN": ("oxygen_detail", "START_TIME_STAMP", {
        "sample_count": "SPO2_DATA_LEN", "preview": "SPO2_DATA_ARR"}),
    "RRI_DATA_BEAN": ("rr_detail", "START_TIME_STAMP", {
        "sample_count": "RRI_DATA_LEN", "preview": "RRI_DATA_ARR"}),
    "TEMP_DATA_BEAN": ("temperature_detail", "START_TIME_STAMP", {
        "skin_c": "SKIN_TEMPERATURE", "body_c": "BODY_TEMPERATURE", "ambient_c": "AMBIENT_TEMPERATURE"}),
    "SLEEP_DATA": ("sleep_detail", "START_TIME", {"end_ms": "END_TIME", "device_code": "END_TYPE"}),
}


def table(db, name, required, optional=()):
    cols = {r[1].upper() for r in db.execute(f'PRAGMA table_info("{name}")')}
    if not set(required) <= cols:
        return None
    names = tuple(required) + tuple(optional)
    sql = ",".join(f'"{key}"' if key in cols else "NULL" for key in names)
    return (dict(zip(names, row)) for row in db.execute(f'SELECT {sql} FROM "{name}"'))


def positive(value):
    number = clean(value)
    return number if number is not None and number > 0 else None


def account(value):
    return value.strip() if isinstance(value, str) and value.strip() else None


def linked_id(value):
    return value if isinstance(value, (int, str)) and value not in (0, "", "0") else None


def ordered(rows):
    unique = {}
    def rank(row):
        return (-(row.get("updated_ms") or 0), -sum(value is not None for value in row.values()), dumps(row))
    for row in rows:
        identifier = row["id"]
        if identifier not in unique or rank(row) < rank(unique[identifier]):
            unique[identifier] = row
    return sorted(unique.values(), key=lambda row: (row["time_ms"], row["id"]))


def extract(source, location):
    breath, main = source / BREATH, source / MAIN
    output, states = {}, {}
    report_rows, event_owners = [], {}
    if not (breath.is_file() or main.is_file()):
        return output, states
    namespace = "local"
    if location == "imported":
        with (breath if breath.is_file() else main).open("rb") as file:
            namespace = hashlib.file_digest(file, "sha256").hexdigest()

    def partition(owner):
        return output.setdefault(digest([location, namespace, owner]), {})

    def row(group, owner, origin, key, when, fields):
        if owner and when is not None:
            identity = digest([location, namespace, owner, origin, key if key is not None else [when, fields]])
            partition(owner).setdefault(group, []).append({"id": identity, "time_ms": when, **fields})

    def open_db(path):
        return closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True))

    if main.is_file():
        try:
            with open_db(main) as db:
                reports = table(db, "t_huawei_research_measurement_result",
                                ("PROJECT_CODE", "HEALTH_CODE", "TIME_STAMP", "RECORD"), ("_ID",))
                states["main"] = "ok" if reports is not None else "failed"
                for data in reports or ():
                    if data["PROJECT_CODE"] != "ziqypapk":
                        continue
                    try:
                        record = json.loads(data["RECORD"] or "{}")
                    except (ValueError, TypeError):
                        record = {}
                    if not isinstance(record, dict):
                        record = {}
                    title, caption = record.get("typeName"), record.get("caption")
                    report_rows.append((account(data["HEALTH_CODE"]), linked_id(data["_ID"]),
                                        timestamp(data["TIME_STAMP"]), {"title": title if isinstance(title, str) else None,
                                        "caption": caption.strip() if isinstance(caption, str) and caption.strip() else None}))
        except sqlite3.DatabaseError:
            states["main"] = "failed"

    if breath.is_file():
        associations, nights = {}, {}
        try:
            with open_db(breath) as db:
                states["plugin"] = "ok"
                for name, prefix, metric in (("RESP_RATE_RESULT", "RESP", "respiration"),
                                             ("TEMP_DATA_RESULT", "TEMP", "temperature")):
                    readings = table(db, name, ("HEALTH_CODE", "SLEEP_START_TIME", "SLEEP_END_TIME",
                                               "AVE_" + prefix),
                                     ("MIN_" + prefix, "MAX_" + prefix, "DATA_UNIQUE_ID", "LAST_UPDATE_TIME"))
                    if readings is None:
                        states["plugin"] = "failed"
                    for data in readings or ():
                        owner = account(data["HEALTH_CODE"])
                        start, end = map(timestamp, (data["SLEEP_START_TIME"], data["SLEEP_END_TIME"]))
                        source_id = linked_id(data["DATA_UNIQUE_ID"])
                        if owner and source_id is not None and name == "RESP_RATE_RESULT":
                            associations.setdefault(source_id, set()).add(owner)
                        avg = positive(data["AVE_" + prefix])
                        if not (owner and start and end and start < end and avg is not None):
                            continue
                        lo, hi = map(positive, (data["MIN_" + prefix], data["MAX_" + prefix]))
                        if lo is None or hi is None or not lo <= avg <= hi:
                            lo = hi = None
                        observed = {"min": lo, "max": hi, "avg": avg}
                        version = timestamp(data["LAST_UPDATE_TIME"]) or 0
                        group = nights.setdefault((owner, start, end), {})
                        new = (version, lo is not None, dumps(observed), observed)
                        old = group.get(metric)
                        if old is None or new[:2] > old[:2] or (new[:2] == old[:2] and new[2] < old[2]):
                            group[metric] = new
                for (owner, start, end), values in nights.items():
                    row("nights", owner, "night", [start, end], end,
                        {"start_ms": start, "end_ms": end, "updated_ms": max(item[0] for item in values.values()) or None,
                         **{key: values[key][3] if key in values else None for key in ("respiration", "temperature")}})

                def attributable(value):
                    owners = associations.get(linked_id(value), ())
                    return next(iter(owners)) if len(owners) == 1 else None

                keys = dict(pulmonary_code="SHOW_PULM_FUNC_LEVEL", infection_code="SHOW_RESP_RISK_LEVEL",
                            copd_code="SHOW_COPD_RISK_LEVEL", trend_code="SHOW_RESP_TREND_LEVEL",
                            trend_score="SHOW_RESP_TREND_SCORE")
                for data in table(db, "ALGORITHM_RESULT", ("END_TIMESTAMP", "DATA_UNIQUE_ID"), tuple(keys.values())) or ():
                    owner = attributable(data["DATA_UNIQUE_ID"])
                    when = timestamp(data["END_TIMESTAMP"])
                    if owner and when:
                        event_owners.setdefault(when, set()).add(owner)
                    row("nightly_assessments", owner, "algorithm",
                        linked_id(data["DATA_UNIQUE_ID"]), when,
                        {key: clean(data[column]) for key, column in keys.items()})
                for data in table(db, "INITIATIVE_TEST_RESULT", ("HEALTH_CODE", "TIMESTAMP"),
                                  ("MEASURE_TIMESTAMP", "DATA_UNIQUE_ID", "RESP_RATE")) or ():
                    owner = account(data["HEALTH_CODE"])
                    event_time = timestamp(data["TIMESTAMP"])
                    if owner and event_time:
                        event_owners.setdefault(event_time, set()).add(owner)
                    row("active_tests", owner, "active", linked_id(data["DATA_UNIQUE_ID"]),
                        timestamp(data["MEASURE_TIMESTAMP"]) or timestamp(data["TIMESTAMP"]),
                        {"respiratory_rate": positive(data["RESP_RATE"])})
                for name, (group, when_column, columns) in RAW.items():
                    for data in table(db, name, (when_column,), ("DATA_UNIQUE_ID", "HEALTH_CODE", *columns.values())) or ():
                        owner = account(data["HEALTH_CODE"]) or attributable(data["DATA_UNIQUE_ID"])
                        when = timestamp(data[when_column])
                        fields = {key: signal_preview(data[value]) if key == "preview" else
                                  timestamp(data[value]) if key == "end_ms" else
                                  clean(data[value]) if key == "device_code" else positive(data[value])
                                  for key, value in columns.items()}
                        if group == "sleep_detail":
                            if not (when and fields["end_ms"] and when < fields["end_ms"]):
                                continue
                            fields["start_ms"] = when
                        row(group, owner, name, linked_id(data["DATA_UNIQUE_ID"]), when, fields)
        except sqlite3.DatabaseError:
            states["plugin"] = "failed"

    # The two app databases can namespace account identifiers differently.
    # Only map aliases supported by repeated exact report-event timestamps.
    evidence = {}
    reverse = {}
    for owner, _, when, _ in report_rows:
        candidates = event_owners.get(when, ())
        if owner and len(candidates) == 1:
            target = next(iter(candidates))
            evidence.setdefault(owner, {}).setdefault(target, set()).add(when)
            reverse.setdefault(target, set()).add(owner)
    aliases = {}
    if states.get("plugin") == "ok":
        for owner, matches in evidence.items():
            if len(matches) == 1:
                target, timestamps = next(iter(matches.items()))
                if len(timestamps) >= 2 and len(reverse[target]) == 1:
                    aliases[owner] = target
    for owner, key, when, fields in report_rows:
        row("reports", aliases.get(owner, owner), "report", key, when, fields)

    allowed = {"reports"} if states.get("main") == "ok" else set()
    if states.get("plugin") == "ok":
        allowed.update(set(GROUPS) - {"reports"})
    return {key: {name: ordered(value) for name, value in bundle.items() if name in allowed}
            for key, bundle in output.items() if allowed.intersection(bundle)}, states


def merge(previous, incoming):
    return {**previous, **{key: {**previous.get(key, {}), **value} for key, value in incoming.items()}}


def legacy(data):
    nights = []
    for row in data.get("samples", []):
        when, avg = timestamp(row.get("time")), positive(row.get("value"))
        if when and avg is not None:
            lo, hi = positive(row.get("min")), positive(row.get("max"))
            if lo is None or hi is None or not lo <= avg <= hi:
                lo = hi = None
            nights.append({"id": digest(["legacy", when, avg, lo, hi]), "time_ms": when, "start_ms": None,
                           "end_ms": when, "respiration": {"min": lo, "max": hi, "avg": avg}, "temperature": None})
    reports = []
    for row in data.get("reports", []):
        when = timestamp(row.get("time"))
        if when:
            reports.append({"id": digest(["legacy-report", row]), "time_ms": when,
                            "title": row.get("title"), "caption": row.get("result")})
    return {"nights": ordered(nights), "reports": ordered(reports)}


def select(local, archived):
    for key in ("nights", "reports"):
        candidates = []
        for order, side in enumerate((local, archived)):
            for identity, data in side.get(KEY, {}).items():
                rows = data.get(key, [])
                times = [row["time_ms"] for row in rows if key != "reports" or row.get("caption")]
                if times:
                    candidates.append((order if key == "nights" else 0, -max(times), order, identity, data))
        if candidates:
            chosen = min(candidates, key=lambda value: value[:4])
            return chosen[2], chosen[-1]
    for side_index, side in enumerate((local, archived)):
        fallback = legacy(side) if not side.get(KEY) else {}
        if any(fallback.values()):
            return side_index, fallback
    return None, {}


_cache_lock = RLock()
_cache = {}
_generation = 0


def invalidate(database, *, imported_only=False):
    global _generation
    _generation += 1
    entry = _cache.get(str(database))
    if entry is not None:
        entry["archived"] = None
        if not imported_only:
            entry["local"] = None
        entry["signature"] = None


def file_state(path):
    try:
        stat = path.stat()
        return stat.st_ino, stat.st_mtime_ns, stat.st_size
    except FileNotFoundError:
        return None


def read_snapshot(database, archive, lock):
    root = Path(database).parent
    path = root / "research-summary.json"
    health = root / "respiratory-refresh.json"
    key = str(database)
    def signature():
        return tuple(file_state(item) for item in (path, archive, Path(str(archive) + "-wal"), health))
    with _cache_lock:
        for _ in range(2):
            with lock:
                current = signature()
                generation = _generation
                entry = _cache.setdefault(key, {})
                if entry.get("signature") == current:
                    return entry["result"]
                sides = {}
                errors = set()
                for name, file in (("local", path), ("archived", archive)):
                    try:
                        if not file.exists():
                            sides[name] = None
                        elif name == "local":
                            sides[name] = file.read_text(encoding="utf-8")
                        else:
                            with closing(sqlite3.connect(file.resolve().as_uri() + "?mode=ro", uri=True)) as db:
                                found = db.execute("SELECT 1 FROM sqlite_master WHERE name='imported_research'").fetchone()
                                record = db.execute("SELECT payload FROM imported_research WHERE metric=?", (METRIC,)).fetchone() if found else None
                                sides[name] = record[0] if record else None
                    except (OSError, sqlite3.DatabaseError):
                        errors.add(name)
                try:
                    health_state = json.loads(health.read_text()) if health.is_file() else {}
                except (OSError, ValueError):
                    health_state = {}
                previous = {name: entry.get(name) for name in ("local", "archived")}
            for name, raw in sides.items():
                try:
                    data = json.loads(raw) if raw is not None else {}
                    if name == "local":
                        data = data.get(METRIC, {})
                    previous[name] = data
                except (ValueError, AttributeError):
                    errors.add(name)
            side_index, selected = select(previous["local"] or {}, previous["archived"] or {})
            revision = digest([2, previous["local"], previous["archived"]])
            status = "fresh"
            native_failed = any(value.get("state") == "failed" for value in health_state.values())
            if errors or native_failed:
                relevant_failed = (side_index == 0 and ("local" in errors or native_failed)
                                   or side_index == 1 and "archived" in errors)
                status = "stale" if relevant_failed and not any(sides.get(name) for name in sides
                             if name != ("local" if side_index == 0 else "archived")) else "partial"
            if errors and not any(previous.values()):
                return 500, {"error": "暂时无法读取呼吸研究数据"}
            active_file = current[side_index] if side_index is not None else None
            last_success = round(active_file[1] / 1e6) if active_file else None
            health_success = [value.get("last_success_ms") for value in health_state.values() if value.get("last_success_ms")]
            if health_success and side_index == 0:
                last_success = max(health_success)
            indexed = {name: (rows, [row["time_ms"] for row in rows]) for name, rows in selected.items()}
            latest = next((row for row in reversed(selected.get("reports", [])) if row.get("caption")), None)
            result = (200, (revision, {"state": status, "last_success_ms": last_success}, indexed, latest))
            with lock:
                if generation != _generation or current != signature():
                    continue
                entry.update(previous, signature=None if errors else current, result=result)
                return result
    return 409, {"error": "记录已更新"}


def request(database, archive, args, lock):
    code, snapshot = read_snapshot(database, archive, lock)
    if code != 200:
        return code, snapshot
    revision, freshness, groups, latest = snapshot
    section, scope, raw_end = args("section"), args("scope"), args("end")
    known = (set(GROUPS) - {"nightly_assessments"}) | {"statistics"}
    if ((section and section not in known) or (scope and scope not in SCOPES)
        or (section and bool(scope) != bool(raw_end)) or (section and not args("revision"))):
        raise ValueError("无效的呼吸研究查询")
    offset = int(args("offset", "0"))
    if offset < 0:
        raise ValueError("无效分页位置")
    if section and args("revision") != revision:
        return 409, {"error": "记录已更新"}
    try:
        zone = timezone_for(args("tz", "UTC"))
    except KeyError:
        raise ValueError("无效时区") from None
    nights = groups.get("nights", ([], []))[0]
    anchor = nights[-1]["time_ms"] if nights else latest["time_ms"] if latest else None
    end = date.fromisoformat(raw_end) if raw_end else (datetime.fromtimestamp(anchor / 1000, zone).date()
                                                        if anchor else datetime.now(zone).date())
    if (raw_end and end.isoformat() != raw_end) or not 1901 <= end.year <= 9998:
        raise ValueError("无效日期")
    bounds = window(scope or "W", end, zone) if not section or scope else None

    def filtered(name):
        rows, times = groups.get(name, ([], []))
        return rows, bisect_left(times, bounds[0]) if bounds else 0, bisect_left(times, bounds[1]) if bounds else len(rows)

    base = {"revision": revision, "freshness": freshness}
    if section == "statistics":
        _, first, last = filtered("nightly_assessments")
        return 200, {**base, "records": [], "next_offset": None,
                     "counts": {"low": 0, "medium": 0, "high": 0}, "unknown_count": last - first}
    if section:
        rows, first, last = filtered(section)
        limit = max(first, last - offset)
        page = [{k: v for k, v in row.items() if k not in ("updated_ms", "body_c")}
                for row in reversed(rows[max(first, limit - 30):limit])]
        return 200, {**base, "records": page, "next_offset": offset + 30 if limit - first > 30 else None}
    rows, first, last = filtered("nights")
    night = {k: v for k, v in rows[last - 1].items() if k != "updated_ms"} if last > first else None
    if latest:
        reports = groups.get("reports", ([], []))[0]
        latest = {**latest, "newer_unknown": bool(reports and reports[-1]["time_ms"] > latest["time_ms"]), "labels": {}}
    return 200, {**base, "metric": METRIC, "scope": scope or "W", "end": end.isoformat(),
                 "latest_assessment": latest, "risk_points": [], "night": night}
