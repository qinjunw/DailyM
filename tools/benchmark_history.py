"""Compare DailyM history queries on synthetic recordings in an in-memory SQLite database."""

import json
import re
import sqlite3
import subprocess
import time
from pathlib import Path
from statistics import median


ROOT = Path(__file__).resolve().parents[1]
DAO = Path("app/src/main/java/com/percontext/app/data/db/RecordDao.kt")
BASELINE = "v0.1.3-community"
DAY_MS = 86_400_000
MONTH_END = 31 * DAY_MS
TRANSCRIPT = "记" * 300
RUNS = 11


def query(source, method):
    pattern = r'"""([^"]+)"""\s*,?\s*\)\s*fun\s+' + method + r"\("
    match = re.search(pattern, source)
    if not match:
        raise ValueError(f"Cannot find the SQL for {method} in {DAO}")
    return match[1]


def load_schema(db):
    schemas = ROOT / "app/schemas/com.percontext.app.data.db.PerContextDatabase"
    schema = max(schemas.glob("*.json"), key=lambda path: int(path.stem))
    for entity in json.loads(schema.read_text(encoding="utf-8"))["database"]["entities"]:
        for definition in [entity, *entity.get("indices", [])]:
            db.execute(definition["createSql"].replace("${TABLE_NAME}", entity["tableName"]))
    return schema.stem


def populate(db, start, total):
    for index in range(start, total):
        recorded = index * (DAY_MS // 10)
        db.execute(
            """INSERT INTO records (id, createdAtMillis, durationMillis, audioPath, audioCodec,
               recordStatus, transcriptStatus, contextStatus) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            (str(index), recorded, 60_000, "sample", "AAC", "RECORDED", "SUCCEEDED", "NOT_REQUESTED"),
        )
        db.execute(
            """INSERT INTO transcripts (id, recordId, rawText, language, provider, model,
               createdAtMillis, updatedAtMillis) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            (f"t{index}", str(index), TRANSCRIPT, "zh", "local", "test", recorded, recorded),
        )
    db.commit()


def measure(db, label, sql, **arguments):
    rows = db.execute(sql, arguments).fetchall()
    elapsed = []
    for _ in range(RUNS):
        start = time.perf_counter_ns()
        db.execute(sql, arguments).fetchall()
        elapsed.append((time.perf_counter_ns() - start) / 1_000_000)
    print(f"  {label:10} {len(rows):>5} rows  {median(elapsed):>7.3f} ms")
    return rows


def main():
    previous = subprocess.check_output(
        ["git", "show", f"{BASELINE}:{DAO.as_posix()}"], cwd=ROOT, encoding="utf-8"
    )
    current = (ROOT / DAO).read_text(encoding="utf-8")
    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    print(f"SQLite {sqlite3.sqlite_version}, schema {load_schema(db)}, January 1970 UTC")
    print(f"Median of {RUNS} warm in-memory queries including Python fetchall")
    count = 0
    for total in (310, 3650, 10000):
        populate(db, count, total)
        count = total
        print(f"{total} recordings, 10 per day, {len(TRANSCRIPT)} characters per clip")
        old = measure(db, BASELINE, query(previous, "observeAllWithTranscripts"))
        month = measure(db, "calendar", query(current, "observeSummaries"), startMillis=0, endExclusiveMillis=MONTH_END)
        recent = measure(db, "timeline", query(current, "observeRecent"), limit=30)
        assert len(old) == total and len(month) == 310 and len(recent) == 30
        assert [row["id"] for row in recent] == [row["id"] for row in old[:30]]
        assert recent[0]["totalCount"] == total
        assert [tuple(row) for row in month] == [
            (row["id"], row["createdAtMillis"], row["durationMillis"], row["transcriptStatus"])
            for row in old if row["createdAtMillis"] < MONTH_END
        ]
        for rows in (month, recent):
            assert {"transcriptText", "rawText"}.isdisjoint(rows[0].keys())
        size = sum(len(row["transcriptText"].encode()) for row in old)
        print(f"  Transcript bytes read before {size}, calendar 0, first page 0")
    db.close()


if __name__ == "__main__":
    main()
