"""Recompute talk figures from the tables in the repository and optionally a fresh Gradle run."""
import argparse
import csv
import statistics
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BENCH = ROOT / "benchmarks"
PUBLIC = BENCH / "results" / "cli-1929f9d"
CONTEXT = BENCH / "results" / "context-paths"
BUILD = ROOT / "analyzer/build"
CYCLE, STOP, CLEAR = "DEADLOCK", "GLOBAL_BLOCKED", "NO_DEADLOCK_WITHIN_BOUNDS"


def read(path):
    with path.open(encoding="utf-8-sig") as stream:
        return list(csv.DictReader(stream, delimiter="," if path.suffix == ".csv" else "\t"))


def check(condition, label):
    if not condition:
        raise ValueError("Check failed: " + label)


def default_results(by_id):
    rows = read(BENCH / "results/default-7.tsv")
    check(len(rows) == len(by_id) and {r["id"] for r in rows} == by_id.keys(), "default entry IDs")
    check([(r["id"], r["timeout"]) for r in rows if r["timeout"] != "-"] == [
        ("cal-src-Philo", "shared")], "default timeouts")
    for mode, overlap in (("light", 62), ("shared", 72)):
        counts = Counter(r[mode] for r in rows)
        expected = {CYCLE: 35, CLEAR: 52, "UNKNOWN": 59} if mode == "light" else {
            CYCLE: 35, STOP: 6, CLEAR: 61, "UNKNOWN": 44}
        check(counts == expected, mode + " default counts")
        common, changed = 0, set()
        for r in rows:
            base = by_id[r["id"]]
            verdict = r[mode]
            check((int(r[mode + "_ring"]) > 0) == (verdict == CYCLE), r["id"])
            check(r[mode + "_replay"] == ("True" if verdict in (CYCLE, STOP) else "-"), r["id"])
            if base["group"] == "核心并发":
                check(verdict == base["jpf"], mode + " core " + r["id"])
            if base["jpf"] in (CYCLE, CLEAR) and verdict != "UNKNOWN":
                check((verdict == CLEAR) == (base["jpf"] == CLEAR), r["id"])
                common += 1
            if verdict != base[mode]:
                check(base[mode] == CYCLE and verdict == CLEAR, r["id"])
                changed.add(r["id"])
        check(common == overlap, mode + " default overlap")
        check(changed == {"jd-simple", "jd-standalone", "jd-dynamic", "jpf-example-DiningPhil"},
              mode + " default vs expanded")
        print(mode, "budget 7", dict(counts), "core 40/40, JPF overlap", common)
    check(all((int(r["shared_blocked"]) > 0) == (r["shared"] == STOP) for r in rows), "blockage")
    check(all(r["light"] == "UNKNOWN" or r["light"] == r["shared"] for r in rows), "default retained")


def context_results(by_id):
    """Check the new run independently of the two historical configurations."""
    rows = read(CONTEXT / "cases.tsv")
    check(len(rows) == len(by_id) and {r["id"] for r in rows} == by_id.keys(), "context entries")
    core = {k for k, r in by_id.items() if r["group"] == "核心并发"}
    measured = core | {k for k, r in by_id.items() if r["group"] == "等待通知"}
    timings = read(CONTEXT / "paired.tsv")
    keys = {(k, m) for k in measured for m in ("light", "shared")}
    check(len(timings) == 96 and {(r["id"], r["mode"]) for r in timings} == keys, "paired run")
    for mode in ("light", "shared"):
        overlap = 0
        for row in rows:
            key, verdict = row["id"], row[mode]
            check(verdict in (CYCLE, CLEAR, STOP, "UNKNOWN"), key)
            check((int(row[mode + "_ring"]) > 0) == (verdict == CYCLE), key)
            check(row[mode + "_replay"] == ("True" if verdict in (CYCLE, STOP) else "-"), key)
            if mode == "shared":
                check((int(row["shared_blocked"]) > 0) == (verdict == STOP), key)
            label = by_id[key]["jpf"]
            if key in core:
                check(verdict == label, "context core " + key)
            if verdict != "UNKNOWN" and label in (CYCLE, CLEAR):
                check((verdict == CLEAR) == (label == CLEAR), "context JPF " + key)
                overlap += 1
        serial = [r for r in timings if r["id"] in core and r["mode"] == mode]
        check(all(r["verdict"] == by_id[r["id"]]["jpf"] for r in serial), "serial core")
        print("context", mode, dict(Counter(r[mode] for r in rows)), "JPF overlap", overlap,
              "core median ms", statistics.median(float(r["wall_ms"]) for r in serial))

    wide = read(BENCH / "results/context-expanded.tsv")
    check(len(wide) == len({(r["id"], r["mode"]) for r in wide}) == 300, "expanded")
    for row in wide:
        if row["id"] in by_id:
            check(row["previous"] == by_id[row["id"]][row["mode"]], "expanded reference")
        check(row["verdict"] == row["previous"], row["id"])
    print("Expanded comparisons", len(wide))


def path_measurements():
    rows = read(BENCH / "paths/context-timings.tsv")
    keys = {(int(r["paths_per_worker"]), r["revision"], int(r["run"])) for r in rows}
    check(len(rows) == len(keys) == 18, "path timing rows")
    for size in (16, 36, 100):
        for revision in ("previous", "current"):
            group = [r for r in rows if int(r["paths_per_worker"]) == size and r["revision"] == revision]
            check({int(r["run"]) for r in group} == {1, 2, 3}, "path timing repetitions")
            if revision == "current":
                check(all(r["verdict"] == CLEAR and size <= int(r["seeds"]) < 2 * size for r in group),
                      "merged input coverage")
            print("paths", size, revision, Counter(r["verdict"] for r in group),
                  "median ms", statistics.median(float(r["wall_ms"]) for r in group))


def public():
    rows = read(PUBLIC / "cases.csv")
    check(len(rows) == len({r["id"] for r in rows}) == 146, "entry count")
    by_id = {r["id"]: r for r in rows}
    core = [r for r in rows if r["group"] == "核心并发"]
    check(len(core) == 40, "core")
    tested = [r for r in rows if r["jpf"] != "-"]
    labeled = [r for r in tested if r["jpf"] in (CYCLE, CLEAR)]
    check(len(tested) == 80 and len(labeled) == 76, "JPF coverage")
    check(Counter(r["jpf"] for r in core) == {CYCLE: 34, CLEAR: 6}, "core labels")
    default_results(by_id)
    context_results(by_id)
    for mode in ("light", "shared"):
        counts = Counter(r[mode] for r in rows)
        concluded = [r for r in labeled if r[mode] != "UNKNOWN"]
        check(all((r[mode] == CLEAR) == (r["jpf"] == CLEAR) for r in concluded), mode + " overlap")
        check(all(r[mode + "_replay"] == "True" for r in rows if r[mode] in (CYCLE, STOP)), mode + " replay")
        check(all(r[mode] == r["jpf"] for r in core), mode + " core")
        check([r["id"] for r in core if r[mode + "_default"] != r["jpf"]] == ["cal-TestDeadlock6"],
              mode + " historical budget 4")
        print(mode, "budget 12", dict(counts), "overlap", len(concluded), "out of", len(labeled))
    check(all(r["light"] == "UNKNOWN" or r["light"] == r["shared"] for r in rows), "retained verdicts")
    check(sum(r["shared"] != r["light"] for r in rows) == 15, "new conclusions")
    diffs = {r["id"] for r in core if (r["igoodlock"] == "CANDIDATE") != (r["jpf"] == CYCLE)}
    check(diffs == {"jd-serial", "jd-arrayJoin", "jd-joinSelf", "jd-lockJoin"}, "candidate discrepancies")
    paired = read(PUBLIC / "paired.tsv")
    check(len(paired) == len({(r["id"], r["tool"]) for r in paired}) == 144, "timing records")
    for r in paired:
        base = by_id[r["id"]]
        check(r["verdict"] == base[r["tool"]] and r["wall_ms"] == base[r["tool"] + "_serial_ms"], r["id"])
    for mode in ("jpf", "light", "shared"):
        values = [float(r[mode + "_serial_ms"]) / 1000 for r in core]
        print(f"core {mode}: median {statistics.median(values):.3f}s, sum {sum(values):.3f}s")


def differential(fresh):
    seen, mismatches, total = set(), [], 0
    summaries = {r["suite"]: r for r in read(BENCH / "results/context-jpf.tsv")}
    for suite in ("results", "shared", "heap", "wait", "paired", "paired-shared", "protocols", "routing"):
        rows = read(BENCH / "jpf" / (suite + ".tsv"))
        item = summaries["java" if suite == "results" else suite]
        check(len(rows) == int(item["count"]) == int(item["retained"]), suite + " context results")
        check(sum(int(r["jpf_new_states"]) for r in rows) == int(item["states"]), suite + " JPF states")
        check(sum(r["match"] == "true" for r in rows) == int(item["agreement"]), suite + " agreement")
        if fresh:
            folder = "jpf" if suite == "results" else "jpf-" + suite
            check(rows == read(BUILD / "benchmarks" / folder / "results.tsv"), suite + " new vs stored")
        total += len(rows)
        for r in rows:
            key = (r["class"], r["inputs"])
            seen.add(key)
            check(r["taie"] == r["expected"], str(key))
            expected_jpf = CYCLE if r["expected"] == STOP else r["expected"]
            agree = expected_jpf == r["jpf"]
            check(str(agree).lower() == r["match"], str(key))
            if not agree:
                mismatches.append((key, r["jpf"], r["taie"]))
    print("JPF comparisons", total, "unique inputs", len(seen), "disagreements", mismatches)
    # Audit the published discrepancy, without changing compare.py's strict exit status.
    check(mismatches == [(("TwinWake", "13"), CYCLE, CLEAR)], "published JPF difference changed")
    check(total == 318 and len(seen) == 292, "JPF counts")


def regression():
    reports = [ET.parse(f).getroot() for f in (BUILD / "test-results/test").glob("TEST-*.xml")]
    check(all(not int(r.get(k, "0")) for r in reports for k in ("failures", "errors", "skipped")), "JUnit")
    sizes = {r.get("name").split(".")[-1]: int(r.get("tests")) for r in reports}
    check(sizes["LocalPathTest"] >= 13 and sizes["ContextPathTest"] >= 14, "thread path cases")
    check((sizes["PairedCorrectnessTest"], sizes["ProtocolCorrectnessTest"], sizes["VersionedRouteTest"])
          == (132, 24, 6), "new JUnit cases")
    print("JUnit", sum(int(r.get("tests")) for r in reports))
    total = 0
    for folder in ("java", "shared-regression", "shared"):
        names = ("shared", "array") if folder == "shared" else ("java", "jacontebe", "generated")
        for name in names:
            rows = read(BUILD / "benchmarks" / folder / (name + ".tsv"))
            check(all(r["expected"] == r["actual"] and r["verified"] == "true" for r in rows), name)
            total += len(rows)
    check(total == 5558, "standard corpus size")
    print("Checked regression queries", total)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build", action="store_true", help="Also verify the default Gradle test and benchmark outputs")
    parser.add_argument("--jpf", action="store_true", help="Compare all eight fresh JPF tables with stored results")
    args = parser.parse_args()
    public()
    path_measurements()
    differential(args.jpf)
    if args.build:
        regression()
