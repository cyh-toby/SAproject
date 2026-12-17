"""Check sharedBenchmark + sharedRegression reports and emit stable, timing-free counts."""

import csv
from collections import defaultdict
from pathlib import Path
from statistics import median

BASE = Path(__file__).resolve().parents[1] / "analyzer/build/benchmarks"
CYCLE, SAFE = "DEADLOCK", "NO_DEADLOCK_WITHIN_BOUNDS"


def load(path):
    with path.open(encoding="utf-8", newline="") as stream:
        rows = list(csv.DictReader(stream, delimiter="\t"))
    index = {}
    for row in rows:
        key = row["class"], row["query"]
        if (key in index or row["verified"] != "true" or row["expected"] != row["actual"]
                or row["actual"] not in (CYCLE, SAFE) or (int(row["cycle"]) > 0) != (row["actual"] == CYCLE)):
            raise ValueError(f"Unverified or duplicate result in {path}: {row}")
        index[key] = row
    if not rows:
        raise ValueError(f"Empty report {path}")
    return index


def main():
    groups = defaultdict(list)
    for name, count in (("shared", 172), ("array", 32)):
        entries = load(BASE / "shared" / (name + ".tsv"))
        classes = {cls for cls, _ in entries}
        queries = ("entry", "0", "73" if name == "shared" else "1")
        if len(classes) != count or set(entries) != {(cls, q) for cls in classes for q in queries}:
            raise ValueError(f"Incomplete {name} matrix. Run :analyzer:sharedBenchmark")
        for row in entries.values():
            groups[name, row["family"]].append(row)

    for name in ("java", "jacontebe", "generated"):
        entries = load(BASE / "shared-regression" / (name + ".tsv"))
        baseline = load(BASE / "java" / (name + ".tsv"))
        if entries.keys() != baseline.keys():
            raise ValueError(f"Different {name} queries. Run both tasks with the same benchSeed and benchExtra")
        for key, row in entries.items():
            if row["actual"] != baseline[key]["actual"]:
                raise ValueError(f"Verdict mismatch between modes for {key}")
            groups["regression", name].append(row)

    dest = BASE / "shared/summary.tsv"
    with dest.open("w", encoding="utf-8", newline="") as out:
        writer = csv.writer(out, delimiter="\t", lineterminator="\n")
        writer.writerow(["suite", "family", "programs", "queries", "deadlock", "safe_within_bounds", "verified"])
        for (suite, family), rows in sorted(groups.items()):
            hits = sum(r["actual"] == CYCLE for r in rows)
            verified = sum(r["verified"] == "true" for r in rows)
            writer.writerow([suite, family, len({r["class"] for r in rows}), len(rows),
                             hits, len(rows) - hits, verified])
    for suite in ("shared", "array", "regression"):
        rows = [r for (s, _), batch in groups.items() if s == suite for r in batch]
        ms = sorted(int(r["analysis_us"]) / 1000 for r in rows)
        print(f"{suite}: {len(rows)} verified, {sum(r['actual'] == CYCLE for r in rows)} deadlocks, "
              f"median {median(ms):.1f} ms, p95 {ms[int(0.95 * len(ms))]:.1f} ms")
    print(dest)


if __name__ == "__main__":
    main()
