"""Validate native Java benchmark output and export deterministic result tables."""
import argparse
import csv
from collections import Counter, defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
BUILD = HERE.parent / "analyzer/build/benchmarks"
DEAD, CLEAR, GAP = "DEADLOCK", "NO_DEADLOCK_WITHIN_BOUNDS", "UNKNOWN"


def read(path):
    with path.open(encoding="utf-8", newline="") as stream:
        yield from csv.DictReader(stream, delimiter="\t")


def write(path, header, rows):
    with path.open("w", encoding="utf-8", newline="") as stream:
        out = csv.writer(stream, delimiter="\t", lineterminator="\n")
        out.writerow(header.split())
        out.writerows(rows)


def check(condition, message):
    if not condition:
        raise ValueError(str(message))


def validate_manifest(group, actual):
    planned = {}
    for filename in ("cases.tsv", "fixed.tsv"):
        for row in read(HERE / group / filename):
            key = row["class"], row["inputs"] if filename == "fixed.tsv" else "entry"
            check(key not in planned, key)
            planned[key] = row
    check(set(actual) == set(planned), (group, set(actual) ^ set(planned)))
    for key, row in actual.items():
        label = planned[key]
        check((row["expected"], row["cycle"]) == (label["expected"], label["cycle"]), key)
        values = label.get("inputs", "-")
        if values != "-" and row["actual"] == DEAD:
            check(values == row["inputs"], key)


def compare_schedules(out, extra):
    counts = defaultdict(Counter)
    for group in ("java", "jacontebe", "generated"):
        queries = {}
        for row in read(BUILD / "java" / (group + ".tsv")):
            name, family = row["class"], row["family"]
            key = name, row["query"]
            check(key not in queries and row["verified"] == "true" and not row["reason"], key)
            check(row["actual"] == row["expected"] and row["actual"] in (DEAD, CLEAR), key)
            check((row["actual"] == DEAD) == (int(row["cycle"]) > 0), key)
            check(int(row["merges"]) >= 0, key)
            queries[key] = row
            kind = "entry" if key[1] == "entry" else "fixed"
            counts[group, family][kind, row["actual"]] += 1
            if group == "generated":
                check(int(row["states"]) > 0, key)
                if kind == "entry":
                    counts[group, family]["states"] += int(row["states"])
                elif row["actual"] == DEAD:
                    check(row["inputs"] == key[1], key)
        if group != "generated":
            validate_manifest(group, queries)
            continue
        # Every conditional entry has one fixed check for each feasible truth assignment.
        by_name = defaultdict(list)
        for (name, query), row in queries.items():
            if query != "entry":
                by_name[name].append(row)
        entries = {name: row for (name, q), row in queries.items() if q == "entry"}
        check(len(entries) == 1454 + extra and len(queries) == 2248 + extra, "Incomplete generated corpus")
        check(by_name.keys() <= entries.keys(), "Missing symbolic entry")
        for name, row in entries.items():
            parts = by_name[name]
            family = row["family"]
            expected = (2 if family == "guard" or family.endswith("-EXCLUSIVE") else
                        4 if family.startswith(("pair-", "join-")) else 0)
            check(len(parts) == expected, name)
            if parts:
                check(any(p["actual"] == DEAD for p in parts) == (row["actual"] == DEAD), name)
                check(sum(int(p["states"]) for p in parts) == int(row["states"]), name)
    counts["total", "all"] = sum(counts.values(), Counter())
    write(out / "java-schedules.tsv",
          "group family entries deadlock no_cycle fixed_deadlock fixed_no_cycle bfs_states",
          ([*key, c["entry", DEAD] + c["entry", CLEAR], c["entry", DEAD], c["entry", CLEAR],
            c["fixed", DEAD], c["fixed", CLEAR], c["states"]] for key, c in sorted(counts.items())))
    print("Java entry and fixed-input queries:", counts["total", "all"])


def compare_loops(out, modes, all_budgets):
    default_budget = 7
    table = []
    detail = []
    reference = {}
    scope = "all" if all_budgets else "default"
    for mode in modes:
        todo = {(f"p{i}", x, b) for i in range(371) for x in range(-3, 7) for b in range(default_budget + 1)}
        counts = Counter()
        per_budget = defaultdict(Counter)
        for row in read(BUILD / f"java-loops-{mode}-{scope}/results.tsv"):
            key = row["method"], int(row["x"]), int(row["budget"])
            todo.remove(key)
            check(row["jvm"] == reference.setdefault(key, row["jvm"]), ("JVM trace mismatch", key))
            same = row["comparison"] == "match"
            check(same or (mode == "raw" and row["comparison"] == "unknown"), key)
            check(row["fixed"] == row["symbolic"], key)
            check(row["fixed"] == row["jvm"] if same else "?" in row["fixed"], key)
            counts[row["comparison"]] += 1
            expected = DEAD if "J" in row["jvm"] else CLEAR
            check(row["expected"] == expected, key)
            if all_budgets or key[2] == default_budget:
                check(row["actual"] == (expected if same else GAP), key)
                per_budget[key[2]][row["actual"]] += 1
            else:
                check(row["actual"] == "-", key)
        check(not todo, f"Missing {len(todo)} {mode} points")
        for budget, results in sorted(per_budget.items()):
            detail.append([mode, budget, results[DEAD], results[CLEAR], results[GAP]])
        last = per_budget[default_budget]
        table.append([mode, counts["match"], counts["unknown"], last[DEAD], last[CLEAR], last[GAP]])
    if all_budgets:
        write(out / "java-loops-all.tsv", "mode budget smt_deadlock smt_no_cycle smt_unknown", detail)
    write(out / "java-loops.tsv", "mode exact_traces unknown_traces smt_deadlock smt_no_cycle smt_unknown", table)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=BUILD / "java-summary")
    parser.add_argument("--extra", type=int, default=128, help="Random suffix length from -PbenchExtra")
    parser.add_argument("--loops", nargs="+", choices=["raw", "marked"])
    parser.add_argument("--all-budgets", action="store_true", help="Read -PloopMode=all and export every budget")
    args = parser.parse_args()
    if args.all_budgets and not args.loops:
        parser.error("--all-budgets requires --loops")
    args.out.mkdir(parents=True, exist_ok=True)
    compare_schedules(args.out, args.extra)
    if args.loops:
        compare_loops(args.out, args.loops, args.all_budgets)
    print("Checked tables in", args.out)
