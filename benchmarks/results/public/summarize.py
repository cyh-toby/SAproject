"""Validate public verdicts, compare with archived baselines and summarize serial timing."""
import argparse
from collections import Counter
import csv
from pathlib import Path
from statistics import median

from run import BUILD, EXTRA, GROUPS, HERE, PHASES, inputs, jobs, read

CLEAR = "NO_DEADLOCK_WITHIN_BOUNDS"
POSITIVE = {"DEADLOCK", "GLOBAL_BLOCKED"}


def validate(rows, phase, table):
    expected = [(r["id"], depth, loops) for r, depth, loops in jobs(rows, phase)]
    actual = [(r["id"], int(r["depth"]), int(r["iterations"])) for r in table]
    if actual != expected:
        raise ValueError(f"Unexpected entries, bounds or order in {phase}")
    for r in table:
        verdict = r["verdict"]
        ring, blocked = int(r["ring"]), int(r["blocked"])
        if (verdict not in POSITIVE | {CLEAR, "UNKNOWN"}
                or (verdict == "DEADLOCK") != (ring > 0)
                or (verdict == "GLOBAL_BLOCKED") != (blocked > 0)
                or r["replay"] != ("OK" if verdict in POSITIVE else "-")
                or r["timeout"] != str(int("timeout after 30000 ms" in r["reason"]))
                or (r["timeout"] == "1" and verdict != "UNKNOWN")
                or float(r["wall_ms"]) <= 0):
            raise ValueError(f"Invalid result in {phase}: {r}")
    print(phase, Counter(r["verdict"] for r in table))


def compare(rows, tables):
    jpf = read(HERE / "jpf.tsv")
    goodlock = read(HERE / "igoodlock.tsv")
    core = {k for k, r in rows.items() if r["group"] == GROUPS["core"]}
    extra = {"jd-" + name for name in EXTRA}
    expected = {k for k, r in rows.items() if r["group"] != "未测 JPF"} | extra
    if len(jpf) != 84 or {r["id"] for r in jpf} != expected:
        raise ValueError("Expected 80 archived JPF main entries and 4 extra methods")
    if len(goodlock) != 40 or {r["id"] for r in goodlock} != core:
        raise ValueError("Expected 40 archived iGoodlock results")
    print("iGoodlock", Counter(r["status"] for r in goodlock))
    reference = {r["id"]: r["verdict"] for r in jpf if r["verdict"] in ("DEADLOCK", CLEAR)}
    default = {r["id"]: r for r in tables["cases"]}
    for phase in ("cases", "expanded", "serial"):
        current = {r["id"]: r for r in tables[phase]}
        for group, keys in (("main", rows.keys()), ("core", core), ("extra", extra)):
            measured = {k: current[k]["verdict"] for k in current if k in keys}
            if not measured:
                continue
            overlap = [k for k, status in measured.items() if k in reference and status != "UNKNOWN"]
            diff = [k for k in overlap if (measured[k] in POSITIVE) != (reference[k] == "DEADLOCK")]
            print(phase, group, Counter(measured.values()), "JPF agreement", len(overlap) - len(diff),
                  "/", len(overlap), "differences", diff)
        if phase != "cases":
            for k in sorted(current.keys() & default.keys()):
                if any(current[k][field] != default[k][field] for field in ("verdict", "ring", "blocked")):
                    print(k, "default", default[k]["verdict"], phase, current[k]["verdict"])


def timing(rows, serial):
    for group, category in GROUPS.items():
        cases = [r for r in serial if rows[r["id"]]["group"] == category]
        if len(cases) != {"core": 40, "wait": 8}[group]:
            raise ValueError(f"Unexpected size of {group}")
        for metric in ("wall_ms", "analysis_ms", "smt_ms"):
            vals = [float(r[metric]) for r in cases if r[metric] != "-"]
            yield dict(group=group, metric=metric, entries=len(cases), measured=len(vals),
                       conclusive=sum(r["verdict"] != "UNKNOWN" for r in cases),
                       median_ms=round(median(vals), 4) if vals else "-",
                       sum_ms=round(sum(vals), 3) if vals else "-")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=BUILD, help="Directory containing the four CLI result files")
    parser.add_argument("--check", action="store_true", help="Check timing.tsv without overwriting it")
    args = parser.parse_args()
    rows = inputs()
    tables = {phase: read(args.out / (phase + ".tsv")) for phase in PHASES}
    for phase, table in tables.items():
        validate(rows, phase, table)
    compare(rows, tables)
    summary = list(timing(rows, tables["serial"]))
    path = args.out / "timing.tsv"
    if args.check:
        if read(path) != [{k: str(v) for k, v in r.items()} for r in summary]:
            raise ValueError("Inconsistent serial timing summary")
    else:
        with path.open("w", encoding="utf-8", newline="") as out:
            writer = csv.DictWriter(out, fieldnames=list(summary[0]), delimiter="\t", lineterminator="\n")
            writer.writeheader()
            writer.writerows(summary)


if __name__ == "__main__":
    main()
