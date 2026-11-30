"""Indexed summaries and on-demand previews for decrypted vascular research."""
import calendar
from contextlib import ExitStack, closing
from datetime import date, datetime, time, timedelta
from functools import lru_cache
import hashlib
from io import BytesIO
import json
from pathlib import Path
import sqlite3
import struct
from uuid import uuid4
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from research_records import clean, timestamp

METRIC = "research_vascular"
LOCAL_NAME = "research-vascular.sqlite"
SECTIONS = ("measurements", "daily", "pressure", "raw", "signals")
SCOPES = {"D": 1, "W": 7, "M": 30, "6M": 6, "Y": 12}
TABLES = {
    "DETECT_RESULT": ("measurements", "TIME", dict(pwv="VELOCITY", systolic="SYSTOLIC",
                      pulse="PULSE", vascular_age="VASCULAR_AGE", hrv="HRV")),
    "DAY_DETECT": ("daily", "TIME", dict(min="MIN", avg="AVG", max="MAX", count="NUMBER", code="TYPE")),
    "BLOOD_PRESSURE": ("pressure", "TIME", dict(systolic="SYSTOLIC")),
    "DETECT_ORIGINAL": ("raw", "TIME_STAMP", dict(ecg="ECG_DATA", ppg="PPG_DATA")),
    "ECG_BEAN": ("signals", "TIME", dict(ecg="ECG_DATA")),
    "PPG_BEAN": ("signals", "TIME", dict(ppg="PPG_DATA")),
}
SCHEMA = (
    "CREATE TABLE IF NOT EXISTS vascular_meta(key TEXT PRIMARY KEY,value TEXT NOT NULL)",
    """CREATE TABLE IF NOT EXISTS vascular_sources(
       id TEXT PRIMARY KEY,kind TEXT NOT NULL,updated_ms INTEGER NOT NULL)""",
    """CREATE TABLE IF NOT EXISTS vascular_records(
       id TEXT PRIMARY KEY,source_id TEXT NOT NULL REFERENCES vascular_sources(id),
       section TEXT NOT NULL,time_ms INTEGER,pwv REAL,fields_json TEXT NOT NULL)""",
    """CREATE INDEX IF NOT EXISTS vascular_by_time ON vascular_records(source_id,section,time_ms,id)""",
    """CREATE TABLE IF NOT EXISTS vascular_signals(
       record_id TEXT NOT NULL REFERENCES vascular_records(id),type TEXT NOT NULL,
       status TEXT NOT NULL,points_json TEXT,PRIMARY KEY(record_id,type))""",
)


def dumps(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)


def digest(value):
    return hashlib.sha256(dumps(value).encode()).hexdigest()


def signal(raw):
    if raw is None or raw == "":
        return "absent", None, None
    try:
        values = json.loads(raw)
        if not isinstance(values, list) or not 0 < len(values) <= 60000 or any(clean(v) is None for v in values):
            raise ValueError
    except (TypeError, ValueError, UnicodeError):
        return "invalid", None, None
    stride = (len(values) + 59) // 60 if len(values) > 120 else 1
    points = []
    for start in range(0, len(values), stride):
        bucket = range(start, min(start + stride, len(values)))
        extremes = {min(bucket, key=values.__getitem__), max(bucket, key=values.__getitem__)}
        points.extend((i, values[i]) for i in sorted(extremes))
    return "ok", len(values), dumps(points)


def reference_rows(path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        try:
            rows = db.execute("SELECT AGE,LOWER_LIMIT,STANDARD_LIMIT,HEIGHT_LIMIT FROM PWVDATA ORDER BY AGE")
            return [tuple(row) for row in rows if type(row[0]) is int and 18 <= row[0] <= 120
                    and all(clean(v) is not None for v in row[1:]) and 0 < row[1] <= row[2] <= row[3]]
        except sqlite3.DatabaseError:
            return []


def age_at(birth, when):
    if not birth or when is None:
        return None
    try:
        measured = datetime.fromtimestamp(when / 1000).date()
        if len(birth) == 7:
            born = date.fromisoformat(birth + "-01")
            if measured.month == born.month:
                return None
        else:
            born = date.fromisoformat(birth)
        age = measured.year - born.year - ((measured.month, measured.day) < (born.month, born.day))
        return age if 18 <= age <= 120 else None
    except (TypeError, ValueError, OverflowError):
        return None


def extract(path, location):
    if location == "local":
        namespace = "local-slot"
    else:
        with path.open("rb") as file:
            namespace = hashlib.file_digest(file, "sha256").hexdigest()
    records, signals, sources = [], [], {}
    primary, candidates = {}, {}
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        try:
            birthdays = dict(db.execute("SELECT ACCOUNT_ID,BIRTH_DATE FROM USER_INFO_BEAN"))
        except sqlite3.DatabaseError:
            birthdays = {}
        for table, (section, time_col, fields) in TABLES.items():
            columns = {row[1].upper() for row in db.execute(f'PRAGMA table_info("{table}")')}
            if not columns:
                continue
            try:
                db.execute(f'SELECT rowid FROM "{table}" LIMIT 0')
                row_id = "rowid"
            except sqlite3.DatabaseError:
                row_id = "NULL"
            names = [time_col, "ACCOUNT_ID", *fields.values()]
            projection = ",".join(f'"{name}"' if name in columns else "NULL" for name in names)
            for number, raw_time, account, *values in db.execute(f'SELECT {row_id},{projection} FROM "{table}"'):
                when = timestamp(raw_time)
                verified_account = isinstance(account, (int, str)) and account not in ("", 0, "0")
                source = digest([location, namespace, digest(account) if verified_account else None])
                sources[source] = location if verified_account else "unknown"
                if section in ("signals", "raw"):
                    previews = {kind: signal(value) for kind, value in zip(fields, values)}
                    data = {kind + "_count": item[1] for kind, item in previews.items() if item[1] is not None}
                    if section == "signals":
                        kind, item = next(iter(previews.items()))
                        data = {"signal_type": kind}
                        if item[1] is not None:
                            data["sample_count"] = item[1]
                else:
                    previews = {}
                    data = {key: value for key, raw in zip(fields, values)
                            if (value := clean(raw)) is not None and (value > 0 or key in ("code", "count"))}
                if section == "measurements" and verified_account:
                    age = age_at(birthdays.get(account), when)
                    if age is not None:
                        data["age"] = age
                identity = digest([source, table, number if number is not None else [when, data, previews]])
                record = (identity, source, section, when, data.get("pwv"), dumps(data))
                key = (source, when)
                if section == "measurements" and verified_account and when is not None:
                    primary.setdefault(key, set()).add(identity)
                if section == "signals" and verified_account and when is not None:
                    candidates.setdefault((key, kind), {})[identity] = (record, item)
                    continue
                records.append(record)
                signals.extend((identity, kind, status, points) for kind, (status, _, points) in previews.items())
    for (key, kind), choices in candidates.items():
        owners = primary.get(key, set())
        if len(choices) == len(owners) == 1:
            _, (status, _, points) = next(iter(choices.values()))
            signals.append((next(iter(owners)), kind, status, points))
        else:
            for record, (status, _, points) in choices.values():
                records.append(record)
                signals.append((record[0], kind, status, points))
    return sources, records, signals


def meta(db, key):
    row = db.execute("SELECT value FROM vascular_meta WHERE key=?", (key,)).fetchone()
    return row[0] if row else None


def indexed(db):
    return bool(db.execute("SELECT 1 FROM sqlite_master WHERE name='vascular_meta'").fetchone()) and meta(db, "schema") == "1"


def write(db, datasets, *, replace=False, legacy=None, deterministic=False, references=None):
    db.execute("PRAGMA foreign_keys=ON")
    for statement in SCHEMA:
        db.execute(statement)
    if meta(db, "schema") not in (None, "1"):
        for table in ("vascular_signals", "vascular_records", "vascular_sources", "vascular_meta"):
            db.execute(f"DROP TABLE {table}")
        for statement in SCHEMA:
            db.execute(statement)
    db.execute("INSERT OR IGNORE INTO vascular_meta VALUES ('schema','1')")
    if legacy is not None:
        db.execute("INSERT OR IGNORE INTO vascular_meta VALUES ('legacy',?)", (legacy,))
    changed = False
    for sources, records, signals in datasets:
        fingerprint = digest([sources, sorted(records), sorted(signals)])
        key = "fingerprint:" + digest(sorted(sources))
        if meta(db, key) == fingerprint:
            continue
        if replace:
            db.execute("DELETE FROM vascular_signals")
            db.execute("DELETE FROM vascular_records")
            db.execute("DELETE FROM vascular_sources")
            db.execute("DELETE FROM vascular_meta WHERE key LIKE 'fingerprint:%'")
        now = int(datetime.now().timestamp() * 1000)
        db.executemany("INSERT OR IGNORE INTO vascular_sources VALUES (?,?,?)",
                       [(source, kind, now) for source, kind in sources.items()])
        db.executemany("INSERT INTO vascular_records VALUES (?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET source_id=excluded.source_id,section=excluded.section,time_ms=excluded.time_ms,pwv=excluded.pwv,fields_json=excluded.fields_json", records)
        db.executemany("INSERT OR REPLACE INTO vascular_signals VALUES (?,?,?,?)", signals)
        db.execute("INSERT OR REPLACE INTO vascular_meta VALUES (?,?)", (key, fingerprint))
        changed = True
    for source, rows in (references or {}).items():
        key = "reference:" + source
        value = dumps(rows)
        if meta(db, key) != value:
            db.execute("INSERT OR REPLACE INTO vascular_meta VALUES (?,?)", (key, value))
            changed = True
    if changed:
        revision = digest([tuple(row) for row in db.execute(
            "SELECT key,value FROM vascular_meta WHERE key LIKE 'fingerprint:%' ORDER BY key")]) if deterministic else uuid4().hex
        db.execute("INSERT OR REPLACE INTO vascular_meta VALUES ('revision',?)", (revision,))
    return changed


def refresh(source, index_path):
    import tempfile
    data = extract(source, "local")
    references = dict.fromkeys(data[0], reference_rows(source))
    try:
        with closing(sqlite3.connect(index_path)) as db, db:
            return write(db, [data], replace=True, references=references)
    except sqlite3.DatabaseError:
        with tempfile.TemporaryDirectory(dir=index_path.parent) as directory:
            staging = Path(directory) / LOCAL_NAME
            with closing(sqlite3.connect(staging)) as db, db:
                changed = write(db, [data], replace=True, references=references)
                if db.execute("PRAGMA quick_check").fetchone()[0] != "ok":
                    raise sqlite3.DatabaseError("vascular index integrity check failed")
            staging.replace(index_path)
            return changed


def legacy_index(db, payload, kind):
    source = digest(["legacy", kind])
    records = []
    for key, section in (("samples", "measurements"), ("pressure", "pressure"),
                         ("vascular_ecg", "signals"), ("vascular_ppg", "signals")):
        for row in payload.get(key, []):
            when = timestamp(row.get("time"))
            pwv = clean(row.get("value")) if section == "measurements" else None
            fields = {"pwv": pwv, "systolic": clean(row.get("systolic")), "pulse": clean(row.get("heart_rate")),
                      "vascular_age": clean(row.get("vascular_age"))}
            if section == "pressure":
                fields = {"systolic": clean(row.get("value"))}
            elif section == "signals":
                fields = {"signal_type": key.removeprefix("vascular_")}
            identity = digest([source, key, row.get("record_id"), when, fields])
            records.append((identity, source, section, when, pwv,
                            dumps({k: v for k, v in fields.items() if v is not None})))
    if records:
        write(db, [({source: kind}, records, [])], deterministic=True)


@lru_cache(maxsize=32)
def timezone_for(name):
    try:
        return ZoneInfo(name)
    except ZoneInfoNotFoundError:
        # Android stores its TZif records in a system-owned indexed container.
        for path in ("/apex/com.android.tzdata/etc/tz/tzdata", "/system/usr/share/zoneinfo/tzdata"):
            try:
                with open(path, "rb") as database:
                    header = database.read(24)
                    if len(header) != 24 or not header.startswith(b"tzdata"):
                        continue
                    index, start, end = struct.unpack(">III", header[12:])
                    if not 24 <= index <= start <= end or (start - index) % 52:
                        continue
                    database.seek(index)
                    for _ in range((start - index) // 52):
                        entry = database.read(52)
                        if len(entry) != 52:
                            break
                        if entry[:40].partition(b"\0")[0] != name.encode():
                            continue
                        offset, size, _ = struct.unpack(">III", entry[40:])
                        if offset + size > end - start:
                            break
                        database.seek(start + offset)
                        return ZoneInfo.from_file(BytesIO(database.read(size)), key=name)
            except (OSError, ValueError, struct.error):
                continue
        if name in ("UTC", "Etc/UTC"):
            from datetime import timezone
            return timezone.utc
        raise


def window(scope, end, zone):
    if scope in ("6M", "Y"):
        month_index = end.year * 12 + end.month - 1 - SCOPES[scope]
        year, month = divmod(month_index, 12)
        end_previous = date(year, month + 1, min(end.day, calendar.monthrange(year, month + 1)[1]))
        first = end_previous + timedelta(days=1)
    else:
        first = end - timedelta(days=SCOPES[scope] - 1)
    return tuple(int(datetime.combine(day, time.min, zone).timestamp() * 1000)
                 for day in (first, end + timedelta(days=1)))


def point(row):
    return {"id": row[0], "time_ms": row[1], "pwv": row[2]} if row else None


def bounded_points(db, sql, args, start, end, latest):
    count = db.execute("SELECT count(*) FROM vascular_records " + sql, args).fetchone()[0]
    if count <= 180:
        rows = db.execute("SELECT id,time_ms,pwv FROM vascular_records " + sql + " ORDER BY time_ms,id", args)
        return [point(row) for row in rows]
    rows = db.execute("""WITH buckets AS (
        SELECT id,time_ms,pwv, CAST((time_ms-?)*89.0/? AS INTEGER) AS bucket
        FROM vascular_records """ + sql + """),
        extremes AS (SELECT *,row_number() OVER (PARTITION BY bucket ORDER BY pwv,time_ms,id) AS lo,
        row_number() OVER (PARTITION BY bucket ORDER BY pwv DESC,time_ms,id) AS hi FROM buckets)
        SELECT id,time_ms,pwv FROM extremes WHERE lo=1 OR hi=1""", (start, end - start, *args))
    output = {row[0]: point(row) for row in rows}
    output[latest["id"]] = latest
    return sorted(output.values(), key=lambda row: (row["time_ms"], row["id"]))


def request(database, archive, args):
    with ExitStack() as stack:
        sources = {}
        revisions = []
        root = Path(database).parent
        for index, location in ((root / LOCAL_NAME, "local"), (archive, "legacy")):
            db = None
            payload = {}
            if index.is_file():
                try:
                    native = stack.enter_context(closing(sqlite3.connect(index.resolve().as_uri() + "?mode=ro", uri=True)))
                    native.execute("BEGIN")
                    if indexed(native):
                        db = native
                        if location == "legacy":
                            payload = json.loads(meta(native, "legacy") or "{}")
                    elif location == "legacy":
                        row = native.execute("SELECT payload FROM imported_research WHERE metric=?", (METRIC,)).fetchone()
                        payload = json.loads(row[0]) if row else {}
                except (sqlite3.DatabaseError, ValueError):
                    db = None
            snapshot = root / "research-summary.json"
            if db is None and location == "local" and snapshot.is_file():
                payload = json.loads(snapshot.read_text()).get(METRIC, {})
            legacy = stack.enter_context(closing(sqlite3.connect(":memory:"))) if payload else None
            if legacy is not None:
                legacy_index(legacy, payload, location)
            for con in (db, legacy):
                if con is None or not indexed(con):
                    continue
                revisions.append(meta(con, "revision"))
                for sid, kind, modified in con.execute("SELECT * FROM vascular_sources"):
                    if con is legacy:
                        modified = 0
                    last = con.execute("""SELECT max(time_ms) FROM vascular_records
                                          WHERE source_id=? AND section='measurements' AND pwv>0""", (sid,)).fetchone()[0]
                    sources[sid] = (con, kind, modified, last)
        revision = digest(revisions)
        original_sources = sources
        if args("source") == "all":
            if args("section") == "waveform":
                if args("revision") != revision:
                    return 409, {"error": "记录已更新"}
                identifier = args("id")
                for sid, (con, _, _, _) in sources.items():
                    if con.execute("SELECT 1 FROM vascular_records WHERE source_id=? AND id=?",
                                   (sid, identifier)).fetchone():
                        return query(sources, revision, lambda key, default=None: sid if key == "source" else args(key, default))
                return 404, {"error": "记录不存在"}
            combined, last = combined_index(sources, revision)
            sources = {"all": (combined, "combined", 0, last)}
        status, result = query(sources, revision, args)
        if status == 200 and not args("section"):
            result["peer_reference"] = peer_reference(original_sources, result.get("latest"))
        return status, result


def peer_reference(sources, latest):
    fallback = None
    for sid, (db, _, _, _) in sources.items():
        table = meta(db, "reference:" + sid)
        if not table:
            continue
        rows = json.loads(table)
        if not rows:
            continue
        fallback = rows
        if latest is None:
            continue
        record = db.execute("SELECT fields_json FROM vascular_records WHERE id=? AND source_id=?",
                            (latest["id"], sid)).fetchone()
        if record:
            age = json.loads(record[0]).get("age")
            if age not in {row[0] for row in rows}:
                age = None
            return {"curves": rows, "measurement": {"age": age, "pwv": latest["pwv"]} if age is not None else None}
    return {"curves": fallback, "measurement": None} if fallback else None


_combined_cache = None


def combined_index(sources, revision):
    """Cache only metadata and signal presence, keeping waveform payloads in their source."""
    global _combined_cache
    if _combined_cache is not None and _combined_cache[0] == revision:
        return _combined_cache[1:]
    db = sqlite3.connect(":memory:", check_same_thread=False)
    measured = set()
    last = None
    with db:
        for statement in SCHEMA:
            db.execute(statement)
        db.execute("INSERT INTO vascular_sources VALUES ('all','combined',0)")
        for sid, (con, kind, _, _) in sorted(sources.items(), key=lambda item: item[1][1] == "legacy"):
            for identifier, section, when, pwv, fields in con.execute(
                    "SELECT id,section,time_ms,pwv,fields_json FROM vascular_records WHERE source_id=?", (sid,)):
                key = when, pwv
                if section == "measurements" and when is not None and pwv is not None:
                    if kind == "legacy" and key in measured:
                        continue
                    if kind != "legacy":
                        measured.add(key)
                    last = when if last is None else max(last, when)
                db.execute("INSERT INTO vascular_records VALUES (?,'all',?,?,?,?)",
                           (identifier, section, when, pwv, fields))
            db.executemany("INSERT INTO vascular_signals VALUES (?,?,?,NULL)", (
                tuple(row) for row in con.execute("""SELECT s.record_id,s.type,s.status FROM vascular_signals s
                    JOIN vascular_records r ON r.id=s.record_id WHERE r.source_id=?""", (sid,))))
    if _combined_cache is not None:
        _combined_cache[1].close()
    _combined_cache = revision, db, last
    return db, last


def query(sources, revision, args):
    section = args("section")
    selected = args("source")
    scope = args("scope", None if section else "W")
    if scope is not None and scope not in SCOPES:
        raise ValueError("无效周期")
    try:
        zone = timezone_for(args("tz", "UTC"))
        end_text = args("end")
        end = date.fromisoformat(end_text) if end_text else None
        if end and (end.isoformat() != end_text or not 1901 <= end.year < 9999):
            raise ValueError
    except (ZoneInfoNotFoundError, ValueError, UnicodeError):
        raise ValueError("无效日期或时区") from None
    order = sorted(sources, key=lambda sid: (sources[sid][1] != "local", -sources[sid][2], sid))
    labels = {"local": "本机", "imported": "异机导入", "unknown": "账号未知", "legacy": "旧导入，来源未验证", "combined": "全部记录"}
    counts = {}
    catalog = []
    for sid in order:
        _, kind, _, last = sources[sid]
        counts[kind] = counts.get(kind, 0) + 1
        label = labels[kind]
        if kind in ("local", "imported", "unknown") and (kind == "imported" or sum(sources[k][1] == kind for k in order) > 1):
            label += " " + str(counts[kind])
        catalog.append({"id": sid, "label": label, "has_pwv": last is not None and kind != "unknown",
                        "last_day": datetime.fromtimestamp(last / 1000, zone).date().isoformat() if last else None})
    if section and args("revision") != revision:
        return 409, {"error": "记录已更新"}
    if selected and selected not in sources:
        return 404, {"error": "来源不存在"}
    selected = selected or next((row["id"] for row in catalog if row["has_pwv"]), None)
    base = {"metric": METRIC, "revision": revision, "sources": catalog, "source": selected,
            "scope": scope, "end": None, "window_start_ms": None, "window_end_ms": None,
            "latest": None, "previous": None, "delta": None, "points": []}
    if selected is None:
        return (404, {"error": "来源不存在"}) if section else (200, base)
    db, kind, _, latest_time = sources[selected]
    if end is None and latest_time is not None:
        end = datetime.fromtimestamp(latest_time / 1000, zone).date()
    bounds = window(scope, end, zone) if scope and end else None
    if section == "waveform":
        identifier = args("id")
        if not identifier:
            raise ValueError("缺少记录编号")
        if not db.execute("SELECT 1 FROM vascular_records WHERE source_id=? AND id=?", (selected, identifier)).fetchone():
            return 404, {"error": "记录不存在"}
        signals = [{"type": type_, "status": status, "points": json.loads(points) if points else []}
                   for type_, status, points in db.execute(
                       "SELECT type,status,points_json FROM vascular_signals WHERE record_id=? ORDER BY type", (identifier,))]
        statuses = {row["status"] for row in signals}
        return 200, {"revision": revision, "signals": signals,
                     "status": "ok" if "ok" in statuses else "invalid" if "invalid" in statuses else "absent"}
    if section:
        if section not in SECTIONS or (scope and section != "measurements"):
            raise ValueError("无效记录分组")
        offset = int(args("offset", "0"))
        if offset < 0:
            raise ValueError("无效分页位置")
        if scope and bounds is None:
            return 200, {"revision": revision, "records": [], "next_offset": None}
        where = " WHERE r.source_id=? AND r.section=?"
        params = (selected, section)
        if bounds:
            where += " AND r.time_ms>=? AND r.time_ms<?"
            params += bounds
        rows = db.execute("""SELECT id,time_ms,fields_json,EXISTS(SELECT 1 FROM vascular_signals s
                              WHERE s.record_id=r.id AND s.status!='absent') FROM vascular_records r"""
                          + where + " ORDER BY time_ms DESC,id DESC LIMIT 31 OFFSET ?", (*params, offset)).fetchall()
        return 200, {"revision": revision, "records": [
            {"id": i, "time_ms": t, "fields": json.loads(f), "has_waveform": bool(s)} for i, t, f, s in rows[:30]],
            "next_offset": offset + 30 if len(rows) > 30 else None}
    if not bounds:
        return 200, base
    start, stop = bounds
    clause = " WHERE source_id=? AND section='measurements' AND pwv>0"
    in_window = clause + " AND time_ms>=? AND time_ms<?"
    params = (selected, start, stop)
    select = "SELECT id,time_ms,pwv FROM vascular_records"
    latest = point(db.execute(select + in_window + " ORDER BY time_ms DESC,id DESC LIMIT 1", params).fetchone())
    previous = None
    if latest and kind != "unknown":
        previous = point(db.execute(select + clause + " AND time_ms<? ORDER BY time_ms DESC,id DESC LIMIT 1",
                                    (selected, latest["time_ms"])).fetchone())
    total, minimum, maximum = db.execute("SELECT count(*),min(pwv),max(pwv) FROM vascular_records" + in_window,
                                        params).fetchone()
    return 200, {**base, "count": total, "minimum": minimum, "maximum": maximum, "end": end.isoformat(), "window_start_ms": start, "window_end_ms": stop,
                 "latest": latest, "previous": previous, "delta": latest["pwv"] - previous["pwv"] if previous else None,
                 "points": bounded_points(db, in_window, params, start, stop, latest) if latest else []}
