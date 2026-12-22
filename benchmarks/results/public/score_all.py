"""Read the 3-way logs, audit coverage, and score without dropping incomplete runs."""
import argparse
import csv
import json
import re
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
from statistics import median

from run import BUILD, HERE, ROOT, inputs, parse, read
from compare_all import (TOOLS, JVM, LIMIT, ELEVATORS, TRIPS, DATA_SHA, MONTE_CARLO,
                         plan, fixed_inputs, digest, arguments)
from compare import jpf_result, DEAD, BLOCKED, CLEAR

POSITIVE = {DEAD, BLOCKED, "CANDIDATE"}
NEGATIVE = {CLEAR, "NO_CANDIDATE"}
UNKNOWN = "UNKNOWN"
TABLES = {"public": HERE / "unified.tsv", "fixed": ROOT / "benchmarks/jpf/unified.tsv"}
SUMMARY = HERE.parent / "comparison.tsv"
ENVIRONMENT = HERE.parent / "comparison.json"


def require(test, context):
    if not test:
        raise ValueError(context)


def problem(code, text):
    if code == "TIMEOUT":
        return "timeout"
    if "OutOfMemoryError" in text or "out of memory" in text.lower():
        return "out_of_memory"
    if "StackOverflowError" in text:
        return "stack_overflow"
    error = re.search(r"^gov\.nasa\.jpf\.vm\.NoUncaughtExceptionsProperty\n([^\s:]+)", text, re.M)
    if error:
        return "exception:" + error[1]
    if code:
        return "exit_" + str(code)
    if "No first terminal trace" in text:
        return "no_terminal_trace"
    if re.search(r"constraints=[1-9]", text):
        return "search_constraint"
    if re.search(r"^states:.*\bend=0$", text, re.M):
        return "no_terminal_state"
    return "incomplete"


def collect(folder, row, order):
    key, entry = row["id"], row["entry"]
    values = arguments(row)
    record = dict(id=key, source=row["source"], entry=entry, inputs=",".join(values) or "-",
                  expected=row.get("expected", "-"))
    extra = dict(ring="-", blocked="-", replay="-", states="-", trace="-", candidates="-",
                 events="-", analysis_ms="-", smt_ms="-")
    timing, reasons = {}, {}
    classes = folder.parent / "inputs" / row["directory"]
    adapter = "expected" in row and (classes / f"Start{entry}.class").is_file()
    target = "Start" + entry if adapter else entry
    finished = {}
    paths = set()
    for tool in TOOLS:
        work = folder / tool
        meta = json.loads((work / "run.json").read_text(encoding="utf-8"))
        finished[tool] = (work / "run.json").stat().st_mtime_ns
        code, cmd = meta["exit"], meta["cmd"]
        require(cmd[:len(JVM)] == JVM, work)
        timing[tool + "_ms"] = meta["wall_ms"]
        if key in ELEVATORS:
            require((work / "1").read_bytes() == TRIPS, work)
        if key in MONTE_CARLO:
            require(digest(work / "Data/hitData") == DATA_SHA, work)
        text = (work / "report.log").read_text(encoding="utf-8", errors="replace")
        require("Cannot read the file" not in text and "FileNotFoundException" not in text, work)
        verdict, reason = UNKNOWN, "-"
        if tool == "analyzer":
            start = cmd.index("analyze")
            paths.add(cmd[start + 1])
            require(cmd[start + 2] == entry, work)
            require(("--arg-count" not in cmd) == adapter, work)
            if not adapter:
                require(cmd[cmd.index("--arg-count") + 1] == row["argc"], work)
            require(("--input" in cmd) == bool(values), work)
            if values:
                require(cmd[-2:] == ["--input", ",".join(f"{i}={v}" for i, v in enumerate(values))], work)
            if code == 0:
                result = parse(text, dict(row, argc=None if entry != target else row["argc"]), 4, 7)
                verdict, reason = result["verdict"], result["reason"]
                if values and not result["timeout"]:
                    bound = re.search(r"^Fixed arguments \(zero-based\): \{(.+)\}$", text, re.M)
                    require(bound and sorted(bound[1].split(", ")) == sorted(cmd[-1].split(",")), work)
                for k in ("ring", "blocked", "replay", "analysis_ms", "smt_ms"):
                    extra[k] = result[k]
                if verdict in POSITIVE and values:
                    require("\nInput values: " + " ".join(values) + "\n" in text, work)
        else:
            require(cmd[-len(values) - 1:] == [target, *values], work)
            if tool == "jpf":
                paths.add(next(arg.removeprefix("+classpath=") for arg in cmd if arg.startswith("+classpath=")))
            else:
                paths.add(cmd[cmd.index("GoodlockTrace") + 1])
            if tool == "jpf" and code == 0:
                verdict, extra["states"] = jpf_result(text, target, values)
            elif tool == "igoodlock" and code == 0:
                found = re.findall(r"^GOODLOCK\t(.+)$", text, re.M)
                if len(found) == 1:
                    name, verdict, cycles, trace, events, pending, ns = found[0].split("\t")
                    require(name == target, work)
                    extra["trace"], extra["events"] = trace, events
                    if verdict != UNKNOWN:
                        require(trace in ("NORMAL", "BLOCKED") and int(cycles) >= 0, work)
                        require((verdict == "CANDIDATE") == (int(cycles) > 0), work)
                        require(text.count("\nGL_EVT ") == int(events) and int(ns) >= 0, work)
                        extra["candidates"] = cycles
        if verdict == UNKNOWN and reason == "-":
            reason = problem(code, text)
        record[tool], reasons[tool + "_reason"] = verdict, reason
    require(len(paths) == 1 and paths.pop().endswith("/" + row["directory"]), key)
    require(tuple(sorted(TOOLS, key=finished.get)) == order, "Unexpected run order for " + key)
    return {**record, **extra, **timing, **reasons, "first": order[0]}


def check(records, items):
    require(len(records) == len(items) and {r["id"] for r in records} == set(items), "id coverage")
    first = {row["id"]: order[0] for row, order in plan(items)}
    for r in records:
        row = items[r["id"]]
        require(r["first"] == first[r["id"]] and r["source"] == row["source"] and r["entry"] == row["entry"]
                and r["inputs"] == (",".join(arguments(row)) or "-")
                and r["expected"] == row.get("expected", "-"), r["id"])
        if "expected" in row:
            require(row["expected"] in {DEAD, BLOCKED, CLEAR}, r)
        for tool, valid in (("analyzer", {DEAD, BLOCKED, CLEAR}), ("jpf", {DEAD, CLEAR}),
                            ("igoodlock", {"CANDIDATE", "NO_CANDIDATE"})):
            require(r[tool] in valid | {UNKNOWN} and float(r[tool + "_ms"]) > 0, r)
            require((r[tool] == UNKNOWN) == (r[tool + "_reason"] != "-"), r)
        require((r["analyzer"] in POSITIVE) == (r["replay"] == "OK"), r)
        require((r["analyzer"] == DEAD) == (r["ring"] != "-" and int(r["ring"]) > 0), r)
        require((r["analyzer"] == BLOCKED) == (r["blocked"] != "-" and int(r["blocked"]) > 0), r)
        if r["igoodlock"] != UNKNOWN:
            require(r["trace"] in ("NORMAL", "BLOCKED")
                    and int(r["events"]) >= 0 and int(r["candidates"]) >= 0
                    and (r["igoodlock"] == "CANDIDATE") == (int(r["candidates"]) > 0), r)
        else:
            require(r["candidates"] == "-", r)
        if r["jpf"] != UNKNOWN:
            require(int(r["states"]) > 0, r)


def ratio(n, d):
    if not d:
        return "-"
    return str((Decimal(100 * n) / d).quantize(Decimal("0.1"), rounding=ROUND_HALF_UP))


def report(dataset, rows):
    reference = "jpf" if dataset == "public" else "expected"
    scored = [r for r in rows if r[reference] != UNKNOWN]
    yes = [r for r in scored if r[reference] in POSITIVE]
    for tool in TOOLS:
        status = Counter(r[tool] for r in rows)
        times = [float(r[tool + "_ms"]) for r in rows]
        pos = sum(status[k] for k in POSITIVE)
        n = len(rows)
        u = status[UNKNOWN]
        stats = dict(dataset=dataset, tool=tool, total=n, positive=pos, negative=n-u-pos, unknown=u,
                     timeouts=sum("timeout" in r[tool + "_reason"] for r in rows),
                     completion_pct=ratio(n-u, n), median_ms=round(median(times), 3),
                     total_s=round(sum(times)/1000, 3))
        # JPF cannot evaluate itself. Unknown predictions on reference positives
        # count against recall, but are distinct from explicit negatives.
        tp = sum(r[tool] in POSITIVE for r in yes)
        fp = sum(r[tool] in POSITIVE and r[reference] in NEGATIVE for r in scored)
        missed = sum(r[tool] in NEGATIVE for r in yes)
        by_ref = dict(reference=reference, labeled=len(scored), labeled_positive=len(yes),
                      tp=tp, fp=fp, negative_on_positive=missed, unknown_on_positive=len(yes)-tp-missed,
                      unscored_positive=pos-tp-fp, precision_pct=ratio(tp,tp+fp), recall_pct=ratio(tp,len(yes)))
        if tool == reference:
            by_ref = dict.fromkeys(by_ref, "-")
        yield {**stats, **by_ref}


def emit(dest, rows):
    with dest.open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, list(rows[0]), delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Check the committed TSVs without raw logs")
    parser.add_argument("--dataset", choices=TABLES, help="Regenerate a single detail table only")
    parser.add_argument("--public-dir", type=Path, default=BUILD / "paired")
    parser.add_argument("--fixed-dir", type=Path, default=BUILD / "fixed")
    opts = parser.parse_args()
    summaries = []
    environments = json.loads(ENVIRONMENT.read_text(encoding="utf-8")) if opts.check else {}
    for name, dest in TABLES.items():
        if opts.dataset and opts.dataset != name:
            continue
        items = inputs() if name == "public" else fixed_inputs()
        if not opts.check:
            base = opts.public_dir if name == "public" else opts.fixed_dir
            environments[name] = json.loads((base / "environment.json").read_text(encoding="utf-8"))
            data = {row["id"]: collect(base / row["id"], row, order) for row, order in plan(items)}
            records = [data[k] for k in items]
        else:
            records = read(dest)
        env = environments[name]
        require(env["timeout"] == LIMIT and env["flags"] == JVM and env["seed"] == 731
                and env["trips"] == TRIPS.decode("ascii"), "Measurement configuration")
        check(records, items)
        if not opts.check:
            emit(dest, records)
        for stat in report(name, records):
            print(name, stat["tool"], stat["positive"], stat["negative"], stat["unknown"],
                  stat["completion_pct"], stat["precision_pct"], stat["recall_pct"])
            summaries.append({k: str(v) for k, v in stat.items()})
    if not opts.dataset:
        require(all(environments["public"][k] == environments["fixed"][k]
                    for k in ("jar", "references", "jvm")), "Different tools or JVM across suites")
        if opts.check:
            require(read(SUMMARY) == summaries, "Stored metrics differ from per-case records")
        else:
            emit(SUMMARY, summaries)
            ENVIRONMENT.write_text(json.dumps(environments, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
