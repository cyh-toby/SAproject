"""Check the tables used in the talk and optionally compare freshly generated reports."""
import argparse
import csv
import statistics
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BENCH = ROOT / "benchmarks"
RESULTS = BENCH / "results"
PUBLIC = RESULTS / "public"
BUILD = ROOT / "analyzer/build"
CYCLE, STOP, CLEAR = "DEADLOCK", "GLOBAL_BLOCKED", "NO_DEADLOCK_WITHIN_BOUNDS"


def read(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def check(condition, label):
    if not condition:
        raise ValueError("Check failed: " + str(label))


def unified():
    # Recompute each row of comparison.tsv from the paired per-input records.
    subprocess.run([sys.executable, "-B", PUBLIC / "score_all.py", "--check"], check=True)
    subprocess.run([sys.executable, "-B", PUBLIC / "reuse.py", "--check"], check=True)
    rows = read(PUBLIC / "unified.tsv")
    check(Counter(r["analyzer"] for r in rows) ==
          {CYCLE: 35, STOP: 6, CLEAR: 62, "UNKNOWN": 43}, "public coverage chart")
    check(Counter(r["jpf"] for r in rows) == {CYCLE: 49, CLEAR: 65, "UNKNOWN": 32}, "public JPF")
    check(Counter(r["igoodlock"] for r in rows) ==
          {"CANDIDATE": 36, "NO_CANDIDATE": 86, "UNKNOWN": 24}, "public iGoodlock")
    both = [r for r in rows if "UNKNOWN" not in (r["analyzer"], r["jpf"])]
    check(len(both) == 97 and sum(r["analyzer"] != CLEAR for r in both) == 40, "public overlap")
    different = [r["id"] for r in both if (r["analyzer"] == CLEAR) != (r["jpf"] == CLEAR)]
    check(different == ["jpf-example-DiningPhil"], "public disagreement")
    check({r["id"] for r in rows if r["jpf"] == "UNKNOWN" and r["analyzer"] in (STOP, CYCLE)}
          == {"jd-three"}, "unscored witness")
    check({r["id"] for r in rows if r["jpf"] == "UNKNOWN" and r["igoodlock"] == "CANDIDATE"}
          == {"jd-simple"}, "unscored candidate")
    check({r["id"] for r in rows if r["jpf"] == CLEAR and r["igoodlock"] == "CANDIDATE"}
          == {"jd-serial", "ucla-NotADeadlock"}, "discordant public candidates")
    check(sum(r["jpf"] == CYCLE and r["igoodlock"] == "CANDIDATE" for r in rows) == 33,
          "public candidate hits")
    for source in sorted({item["source"] for item in rows}):
        print(source, Counter(r["analyzer"] for r in rows if r["source"] == source))


def archived_public():
    # Also check entry IDs, bounds, replay, timeouts and serial timing aggregates.
    subprocess.run([sys.executable, "-B", PUBLIC / "summarize.py", "--out", PUBLIC, "--check"],
                   check=True, stdout=subprocess.DEVNULL)
    inputs = {r["id"]: r for r in read(PUBLIC / "inputs.tsv")}
    current = {r["id"]: r["verdict"] for r in read(PUBLIC / "cases.tsv")}
    jpf = {r["id"]: r["verdict"] for r in read(PUBLIC / "jpf.tsv") if r["id"] in inputs}
    core = {key for key, item in inputs.items() if item["group"] == "核心并发"}
    check(len(inputs) == 146 and len(jpf) == 80 and len(core) == 40, "public corpus sizes")
    check(Counter(current.values()) == {CYCLE: 35, STOP: 6, CLEAR: 61, "UNKNOWN": 44}, "earlier run")
    check(Counter(jpf[k] for k in core) == {CYCLE: 34, CLEAR: 6}, "core labels")
    check(all(current[k] == jpf[k] for k in core), "core judgments")
    common = {k for k, v in jpf.items() if v in (CYCLE, CLEAR) and current[k] != "UNKNOWN"}
    check(Counter(jpf[k] for k in common) == {CYCLE: 38, CLEAR: 34}, "JPF overlap")
    check(all((current[k] == CLEAR) == (jpf[k] == CLEAR) for k in common), "public JPF agreement")
    check(sum(current[k] != "UNKNOWN" for k in jpf) == 76
          and sum(v in (CYCLE, CLEAR) for v in jpf.values()) == 76, "one-sided results")
    wide = {r["id"]: r for r in read(PUBLIC / "expanded.tsv")}
    changed = {k: int(wide[k]["ring"]) for k in current if wide[k]["verdict"] != current[k]}
    check(changed == {"jd-dynamic": 10, "jd-standalone": 10, "jd-simple": 12, "jpf-example-DiningPhil": 6},
          "additional rings with larger bounds")
    check(all(current[k] == CLEAR and wide[k]["verdict"] == CYCLE for k in changed), "increased coverage")
    check(Counter(wide[k]["verdict"] for k in wide.keys() - current.keys()) == {STOP: 2, CLEAR: 2},
          "additional method entries")
    different = {r["id"] for r in read(PUBLIC / "igoodlock.tsv")
                 if (r["status"] == "CANDIDATE") != (jpf[r["id"]] == CYCLE)}
    check(different == {"jd-serial", "jd-arrayJoin", "jd-joinSelf", "jd-lockJoin"}, "iGoodlock candidates")


def path_measurements():
    rows = read(RESULTS / "paths.tsv")
    check(len(rows) == 9, "path timing rows")
    for size in (16, 36, 100):
        group = [r for r in rows if int(r["paths_per_worker"]) == size]
        check({int(r["run"]) for r in group} == {1, 2, 3} and len(group) == 3, "path repetitions")
        name = "ContextGrid" if size == 36 else "IndependentPaths"
        check(all(r["program"] == name and r["verdict"] == CLEAR and int(r["merges"]) > 0 for r in group),
              (name, size))
        check(len({(r["events"], r["merges"]) for r in group}) == 1, "stable event graph")
        times = [statistics.median(float(r[k]) for r in group) for k in ("wall_ms", "analysis_ms", "smt_ms")]
        print(name, size, "events", group[0]["events"], "merges", group[0]["merges"], "median ms", *times)


def differential(fresh):
    paired = {(r["entry"], r["inputs"]): r for r in read(BENCH / "jpf/unified.tsv")}
    summaries = read(RESULTS / "jpf.tsv")
    suites = ("java", "shared", "heap", "wait", "paired", "protocols", "routing")
    check(len(summaries) == len(suites) and {r["suite"] for r in summaries} == set(suites), "JPF suites")
    check(len({r["sha256"] for r in summaries}) == 1, "same analyzer for all JPF suites")
    seen, mismatches = set(), []
    for summary in summaries:
        suite = summary["suite"]
        name = "results" if suite == "java" else suite
        rows = read(BENCH / "jpf" / (name + ".tsv"))
        check(len(rows) == int(summary["count"]) == int(summary["expected_match"]), suite + " count")
        check(sum(int(r["jpf_new_states"]) for r in rows) == int(summary["states"]), suite + " states")
        check(sum(r["match"] == "true" for r in rows) == int(summary["agreement"]), suite + " agreement")
        for key, status in (("deadlock", CYCLE), ("clear", CLEAR), ("blocked", STOP)):
            check(sum(r["taie"] == status for r in rows) == int(summary[key]), (suite, key))
        if fresh:
            check(rows == read(fresh / suite / "results.tsv"), suite + " new vs stored")
        for r in rows:
            key = r["class"], r["inputs"]
            check(key not in seen and r["taie"] == r["expected"], key)
            rerun = paired[key]
            check((rerun["source"], rerun["expected"], rerun["analyzer"], rerun["jpf"]) ==
                  (suite, r["expected"], r["taie"], r["jpf"]), ("fixed rerun", key))
            seen.add(key)
            verdict = CYCLE if r["taie"] == STOP else r["taie"]
            check(str(verdict == r["jpf"]).lower() == r["match"], key)
            if verdict != r["jpf"]:
                mismatches.append((key, r["jpf"], r["taie"]))
    # Keep the independently audited mismatch visible in both the tables and output.
    print("Concrete JPF comparisons", len(seen), "disagreements", mismatches)
    check(mismatches == [(("TwinWake", "13"), CYCLE, CLEAR)], "published JPF difference")
    check(len(seen) == 292 and paired.keys() == seen, "distinct program/input pairs")
    check(Counter(r["expected"] for r in paired.values()) == {CYCLE: 58, STOP: 11, CLEAR: 223},
          "fixed labels")
    check(Counter(r["igoodlock"] for r in paired.values()) == {"CANDIDATE": 16, "NO_CANDIDATE": 276},
          "fixed candidates")
    extra = [r["entry"] for r in paired.values() if r["igoodlock"] == "CANDIDATE" and r["expected"] == CLEAR]
    check(sorted(extra) == ["FlagAfterLock", "LoopSerial", "RotatedSerial"], "fixed false positives")
    check(sum(r["entry"] == "VersionedRoute" and r["expected"] == CYCLE and r["igoodlock"] == "NO_CANDIDATE"
              for r in paired.values()) == 24, "VersionedRoute join cycles")


def regression(fresh):
    totals = {}
    schedules = read(RESULTS / "java-schedules.tsv")
    columns = ("deadlock", "no_cycle", "fixed_deadlock", "fixed_no_cycle")
    counts = Counter()
    for r in schedules:
        if r["group"] == "total":
            continue
        check(int(r["entries"]) == int(r["deadlock"]) + int(r["no_cycle"]), r["family"])
        counts.update({k: int(r[k]) for k in columns})
    check(all(counts[k] == int(schedules[-1][k]) for k in columns), "Java schedule totals")
    totals["java"] = sum(counts.values()), counts["deadlock"] + counts["fixed_deadlock"]
    memory = read(RESULTS / "memory.tsv")
    for suite in ("memory", "array"):
        rows = [r for r in memory if r["suite"] == suite]
        for r in rows:
            check(int(r["verified"]) == int(r["queries"]) == int(r["programs"]) * 3
                  == int(r["deadlock"]) + int(r["safe_within_bounds"]), r["family"])
        totals[suite] = sum(int(r["queries"]) for r in rows), sum(int(r["deadlock"]) for r in rows)
    check(totals == {"java": (2473, 639), "memory": (516, 276), "array": (96, 50)}, "regression table")
    print("Native Java regression (queries, cycles)", totals)
    loops = read(RESULTS / "java-loops.tsv")
    check(len(loops) == 2 and {r["mode"] for r in loops} == {"raw", "marked"}, "loop modes")
    for r in loops:
        unknown = 3840 if r["mode"] == "raw" else 0
        check(int(r["unknown_traces"]) == unknown and int(r["exact_traces"]) == 29680 - unknown,
              "JVM loop traces")
        check(sum(int(r[k]) for k in ("smt_deadlock", "smt_no_cycle", "smt_unknown")) == 3710,
              "loop queries at ordinary budget 7")
    budgets = read(RESULTS / "java-loops-all.tsv")
    expected = {(mode, i) for mode in ("raw", "marked") for i in range(8)}
    metrics = ("smt_deadlock", "smt_no_cycle", "smt_unknown")
    for r in budgets:
        expected.remove((r["mode"], int(r["budget"])))
        check(sum(int(r[k]) for k in metrics) == 3710, "full loop queries")
        if r["mode"] == "marked":
            check(int(r["smt_unknown"]) == 0, "marked loop coverage")
        if r["budget"] == "7":
            match = next(row for row in loops if row["mode"] == r["mode"])
            check(all(r[k] == match[k] for k in metrics), "default budget agreement")
    check(not expected, "missing loop budgets")
    print("Loop SMT queries", len(budgets) * 3710)
    if not fresh:
        return
    reports = [ET.parse(f).getroot() for f in (BUILD / "test-results/test").glob("TEST-*.xml")]
    check(all(not int(r.get(k, "0")) for r in reports for k in ("failures", "errors", "skipped")), "JUnit")
    names = {r.get("name").split(".")[-1] for r in reports}
    check({"ContextPathTest", "GraphOptimizationTest", "PairedCorrectnessTest",
           "ProtocolCorrectnessTest", "VersionedRouteTest"} <= names, "JUnit suites")
    print("JUnit", sum(int(r.get("tests")) for r in reports))
    for suite, expected in totals.items():
        folder = "java" if suite == "java" else "memory"
        groups = ("java", "jacontebe", "generated") if suite == "java" else (suite,)
        rows = [r for name in groups for r in read(BUILD / "benchmarks" / folder / (name + ".tsv"))]
        check(all(r["expected"] == r["actual"] and r["verified"] == "true" for r in rows), suite)
        check((len(rows), sum(r["actual"] == CYCLE for r in rows)) == expected, suite + " new vs stored")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build", action="store_true", help="Also verify Gradle tests and benchmark outputs.")
    parser.add_argument("--jpf", type=Path, nargs="?", const=BUILD / "benchmarks/jpf-all",
                        help="Also compare a fresh compare.py --all output directory with the stored reports.")
    args = parser.parse_args()
    unified()
    path_measurements()
    differential(args.jpf)
    regression(args.build)
    archived_public()
    print("Archived subgroup and expanded-bound runs also verified.")
