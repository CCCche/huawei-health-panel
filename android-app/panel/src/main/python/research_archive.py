"""Import normalized records from user-selected, already decrypted exports."""
from contextlib import closing
from datetime import timedelta, timezone
import json
from pathlib import Path
import sqlite3
import tempfile
import time
from zipfile import ZipFile

from db import open_health_db, upsert_batch
from health_import import extract_ecg
from research_records import APNEA, PROJECTIONS, VASCULAR
import vascular_research as vascular

ARCHIVE_DB = "research-imported.sqlite"
HEALTH_ENTRY = "huawei-health/hihealth_003.sqlite"
MAX_DATABASE_BYTES = 1024 ** 3


def archive_path(database):
    return Path(database).with_name(ARCHIVE_DB)


def merge_records(previous, incoming, *, mark_imported=False):
    merged = dict(previous)
    for key, value in incoming.items():
        if isinstance(value, list):
            records = {}
            for row in merged.get(key, []) + value:
                identity = json.dumps({k: v for k, v in row.items() if k != "origin"}, sort_keys=True)
                records.setdefault(identity, row)
            merged[key] = sorted(records.values(), key=lambda row: row.get("time", 0),
                                 reverse=key in ("reports", "ecg"))
        elif isinstance(value, dict):
            merged[key] = {**value, **merged.get(key, {})}
        else:
            merged[key] = value
    if mark_imported:
        for key, value in incoming.items():
            if isinstance(value, list):
                imported = {id(row) for row in value}
                merged[key] = [{**row, "origin": "异机导入"} if id(row) in imported else row
                               for row in merged[key]]
    return merged


def read_imported(database, metric, local):
    path = archive_path(database)
    if not path.is_file():
        return local
    with closing(open_health_db(path, readonly=True)) as db:
        if not db.execute("SELECT 1 FROM sqlite_master WHERE name='imported_research'").fetchone():
            return local
        row = db.execute("SELECT payload FROM imported_research WHERE metric=?", (metric,)).fetchone()
    if not row:
        return local
    return merge_records(local, json.loads(row[0]), mark_imported=True)


def prepare_archive(zip_path, prepared_path, offset_minutes):
    from research import convert_snapshot

    names = {f"huawei-research/{name}" for name in (*PROJECTIONS, APNEA)}
    records = {}
    datasets = []
    references = {}
    skipped = []
    ecg = []
    with tempfile.TemporaryDirectory(dir=Path(prepared_path).parent) as temp, ZipFile(zip_path) as archive:
        directory = Path(temp)
        seen = set()
        for entry in archive.infolist():
            name = entry.filename
            if name.startswith("huawei-research-unresolved/"):
                skipped.append(Path(name).name)
            if name not in names and name != HEALTH_ENTRY:
                continue
            if name in seen or entry.file_size > MAX_DATABASE_BYTES:
                raise ValueError("压缩包包含重复或过大的数据库")
            seen.add(name)
            destination = directory / Path(name).name
            try:
                with archive.open(entry) as source, destination.open("wb") as output:
                    if source.read(16) != b"SQLite format 3\0":
                        raise ValueError("未解密的数据库")
                    output.write(b"SQLite format 3\0")
                    remaining = entry.file_size - 16
                    while remaining > 0:
                        chunk = source.read(min(remaining, 1024 * 1024))
                        if not chunk:
                            raise ValueError("数据库文件不完整")
                        output.write(chunk)
                        remaining -= len(chunk)
                with closing(sqlite3.connect(destination.as_uri() + "?mode=ro", uri=True)) as db:
                    db.execute("SELECT count(*) FROM sqlite_master").fetchone()
                    if name == HEALTH_ENTRY:
                        tz = timezone(timedelta(minutes=offset_minutes))
                        ecg = extract_ecg(db, tz, int(time.time() * 1000))
            except (ValueError, sqlite3.DatabaseError):
                destination.unlink(missing_ok=True)
                skipped.append(Path(name).name)
        records = convert_snapshot(directory, location="imported")
        if (directory / VASCULAR).is_file():
            try:
                dataset = vascular.extract(directory / VASCULAR, "imported")
                datasets.append(dataset)
                references = dict.fromkeys(dataset[0], vascular.reference_rows(directory / VASCULAR))
            except (sqlite3.DatabaseError, ValueError):
                skipped.append(VASCULAR)
    if ecg:
        records["research_heart"]["ecg"] = [
            {"time": row["start_ms"], "value": row["avg_hr"], "id": -row["start_ms"],
             "waveform": row["waveform_gz"] is not None} for row in ecg
        ]
    counts = {metric: {key: len(value) for key, value in fields.items() if isinstance(value, list) and value}
              for metric, fields in records.items()}
    counts = {metric: fields for metric, fields in counts.items() if fields}
    if not counts:
        raise ValueError("压缩包没有可导入的研究记录")
    store(prepared_path, records, ecg, datasets, references)
    return json.dumps({"counts": counts, "skipped": skipped}, ensure_ascii=False)


def store(path, records, ecg, datasets=(), references=None):
    # Stage the full transaction in a separate database so original measurements
    # and imported waveforms can have the same timestamp.
    with closing(open_health_db(path)) as db, db:
        db.execute("CREATE TABLE IF NOT EXISTS imported_research(metric TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        if datasets:
            previous = db.execute("SELECT payload FROM imported_research WHERE metric=?", (vascular.METRIC,)).fetchone()
            vascular.write(db, datasets, legacy=previous[0] if previous else "{}", references=references)
        for metric, fields in records.items():
            if not fields:
                continue
            row = db.execute("SELECT payload FROM imported_research WHERE metric=?", (metric,)).fetchone()
            payload = merge_records(json.loads(row[0]) if row else {}, fields)
            if metric == "research_breath" and "respiratory_v2" in fields:
                previous = json.loads(row[0]) if row else {}
                payload["respiratory_v2"] = {**previous.get("respiratory_v2", {}), **fields["respiratory_v2"]}
            db.execute("INSERT OR REPLACE INTO imported_research VALUES (?, ?)",
                       (metric, json.dumps(payload, ensure_ascii=False, allow_nan=False)))
        if ecg:
            upsert_batch(db, {"ecg_records": ecg})


def commit_archive(database, prepared_path):
    from db import ECG_COLS
    with closing(open_health_db(prepared_path, readonly=True)) as staged:
        records = {metric: json.loads(payload) for metric, payload in staged.execute(
            "SELECT metric, payload FROM imported_research")}
        ecg = [dict(zip(ECG_COLS, row)) for row in staged.execute(
            "SELECT " + ", ".join(ECG_COLS) + " FROM ecg_records")]
        datasets = []
        references = {}
        if vascular.indexed(staged):
            sources = dict(staged.execute("SELECT id,kind FROM vascular_sources"))
            records_v2 = [tuple(row) for row in staged.execute("SELECT * FROM vascular_records")]
            signals = [tuple(row) for row in staged.execute("SELECT * FROM vascular_signals")]
            datasets.append((sources, records_v2, signals))
            references = {key.removeprefix("reference:"): json.loads(value) for key, value in staged.execute(
                "SELECT key,value FROM vascular_meta WHERE key LIKE 'reference:%'")}
    store(archive_path(database), records, ecg, datasets, references)
