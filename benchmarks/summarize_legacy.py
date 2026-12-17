"""Check archived Sync benchmark matrices and produce small, reviewable TSV snapshots."""

import argparse
import csv
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RESULTS = ROOT / "analyzer/build/benchmarks"
POS, NEG, UNKNOWN = "DEADLOCK", "NO_DEADLOCK_WITHIN_BOUNDS", "UNKNOWN"


def read(path):
    with path.open(encoding="utf-8", newline="") as f:
        yield from csv.DictReader(f, delimiter="\t")


def write(path, fields, rows):
    with path.open("w", encoding="utf-8", newline="") as f:
        out = csv.writer(f, delimiter="\t", lineterminator="\n")
        out.writerow(fields.split())
        for row in rows:
            out.writerow(["-" if v == "" else v for v in row])


def require(condition, description):
    if not condition:
        raise ValueError(description)


def schedules(src, out, extra):
    specs = {(r["origin"], r["method"], r["input"]): int(r["cycle"])
             for r in read(ROOT / "benchmarks/catalog.tsv")}
    keys = set(specs)
    keys.update((group, method, "symbolic") for group, method, x in specs
                if method in ("relay", "adjacent", "switched", "incompatible", "stripes", "neighbors"))
    named = []
    for r in read(src / "catalog.tsv"):
        key = r["origin"], r["method"], r["input"]
        keys.remove(key)
        size = int(r["cycle_size"] or 0)
        require(r["expected"] == r["actual"] == (POS if size else NEG), key)
        require(key not in specs or specs[key] == size, key)
        named.append([*key, r["expected"], r["actual"], r["checked_states"], r["threads"],
                      r["events"], r["witness_input"], size])
    require(not keys, f"Missing named probes: {keys}")
    write(out / "named.tsv", "origin method input expected actual states threads events witness_input cycle_size",
          sorted(named))

    groups = defaultdict(Counter)
    entries = set()
    for r in read(src / "schedules.tsv"):
        key = r["entry"]
        require(key not in entries and r["verified"] == "true" and not r["reason"], key)
        entries.add(key)
        require(r["expected"] == r["actual"] and r["actual"] in (POS, NEG), key)
        require((r["actual"] == POS) == bool(r["cycle_size"]), key)
        stats = groups[r["family"]]
        stats[r["actual"]] += 1
        stats["states"] += int(r["states"])
        for arm in ("le0", "gt0"):
            expected = r[arm + "_expected"]
            require(expected == r[arm + "_actual"], key)
            if r["family"] == "guard":
                require(expected in (POS, NEG), key)
                stats["fixed_" + expected] += 1
    require(sum(g[POS] + g[NEG] for f, g in groups.items() if f != "random") == 1186,
            "Missing systematically generated cases")
    require(len(entries) == 1186 + extra, f"Expected {extra} additional random cases")
    groups["total"] = sum(groups.values(), Counter())
    write(out / "schedules.tsv", "family entries deadlock no_cycle states extra_fixed_deadlock extra_fixed_no_cycle",
          ([name, g[POS] + g[NEG], g[POS], g[NEG], g["states"], g["fixed_" + POS], g["fixed_" + NEG]]
           for name, g in sorted(groups.items())))


def loops(paths, out):
    table = defaultdict(Counter)
    reference = {}
    before = {}
    changes = defaultdict(Counter)
    errors = {}
    matrix = {(f"p{i:03}", str(x), str(b)) for i in range(371) for x in range(-3, 7) for b in range(7)}
    for name, path in paths.items():
        todo = matrix.copy()
        for r in read(path):
            key = r["method"], r["x"], r["budget"]
            todo.remove(key)
            ground = r["jvm"], r["expected"]
            require(reference.setdefault(key, ground) == ground, f"Changed JVM oracle for {key}")
            expected, actual = r["expected"], r["solver"]
            require(expected in (POS, NEG) and actual in (POS, NEG, UNKNOWN), f"Incomplete solver data {key}")
            if actual == UNKNOWN:
                result = "unknown"
            elif actual == expected:
                result = "match"
            else:
                result = "false_positive" if actual == POS else "false_negative"
            require(result == r["verdict"], key)
            if name != "baseline":
                require(result == "match" or (name == "raw" and result == "unknown"), (name, key, result))
                for field in ("fixed", "symbolic"):
                    require((r[field] == r["jvm"] and r[field + "_diff"] == "exact") or
                            (result == "unknown" and r[field + "_diff"] == "unknown"), (name, key, field))
            for b in (r["budget"], "all"):
                g = table[name, b]
                g[expected, actual] += 1
                g["fixed"] += int(r["fixed"] == r["jvm"])
                g["symbolic"] += int(r["symbolic"] == r["jvm"])
                if name == "raw" and before:
                    changes[b][before[key], result] += 1
            if name == "baseline":
                before[key] = result
                if result.startswith("false") and r["budget"] == "4":
                    errors[key] = [*key, r["jvm"], r["fixed"], expected]
            if key in errors:
                errors[key].append(actual)
        require(not todo, f"{name} is missing {len(todo)} points")
    write(out / "loops.tsv", "version budget tp tn fp fn unknown_positive unknown_negative exact_fixed exact_symbolic",
          ([name, b, g[POS, POS], g[NEG, NEG], g[NEG, POS], g[POS, NEG], g[POS, UNKNOWN],
            g[NEG, UNKNOWN], g["fixed"], g["symbolic"]] for (name, b), g in sorted(table.items())))
    if before:
        write(out / "transitions.tsv", "budget baseline raw_correct raw_unknown",
              ([b, prev, g[prev, "match"], g[prev, "unknown"]] for b, g in sorted(changes.items())
               for prev in ("match", "false_positive", "false_negative", "unknown")))
        write(out / "errors-budget4.tsv", "method x budget jvm baseline_trace expected baseline raw marked",
              sorted(errors.values()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--schedules", type=Path, default=RESULTS / "schedules")
    parser.add_argument("--extra", type=int, default=128, help="Expected random suffix size (benchExtra)")
    parser.add_argument("--baseline", type=Path, help="Optional pre-fix loop results.tsv")
    parser.add_argument("--raw", type=Path, default=RESULTS / "loops-raw-all/results.tsv")
    parser.add_argument("--marked", type=Path, default=RESULTS / "loops-marked-all/results.tsv")
    parser.add_argument("--out", type=Path, default=RESULTS / "summary")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    schedules(args.schedules, args.out, args.extra)
    sources = {"baseline": args.baseline} if args.baseline else {}
    loops({**sources, "raw": args.raw, "marked": args.marked}, args.out)
    print("Checked benchmark tables in", args.out)
