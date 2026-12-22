"""Measure full tool calls in reused JVMs; check each call against its isolated result."""
import argparse
import json
import os
import random
import re
import subprocess
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
from statistics import median
from types import SimpleNamespace

from run import ROOT, BUILD, HERE, inputs, parse, read
from compare_all import TOOLS, arguments, command, fixed_inputs
from score_all import TABLES, emit, require
from compare import jpf_result

DETAIL = HERE / "reused.tsv"
SUMMARY = HERE.parent / "reused.tsv"
ENTRY = {"analyzer": "deadlock.Main$Worker", "jpf": "gov.nasa.jpf.JPF", "igoodlock": "GoodlockTrace"}


def cohort(dataset):
    rows = read(TABLES[dataset])
    # Select by verdict only, before looking at any timings. Keep iGoodlock's
    # incomplete first trace in the sample so all tools receive identical inputs.
    if dataset == "public":
        rows = [r for r in rows if "UNKNOWN" not in (r["analyzer"], r["jpf"])]
    ref = {r["id"]: r for r in rows}
    require(len(rows) == len(ref) == {"public": 97, "fixed": 292}[dataset], dataset)
    return ref


def order(ref):
    keys = list(ref)
    random.Random(731).shuffle(keys)
    return keys + keys + list(reversed(keys))


def launch(tool, rows, seq, classes, probe, folder):
    args = SimpleNamespace(jar=ROOT / "analyzer/build/tai-e-deadlock.jar",
                           references=BUILD / "references", classes=classes)
    listing = folder / "commands.tsv"
    common = None
    lines = []
    for key in seq:
        cmd = command(args, rows[key], tool)
        if tool == "analyzer":
            # The public CLI forks a new worker per invocation to enforce its deadline.
            # Enter the same analysis worker directly and guard the batch externally.
            i = cmd.index("-jar")
            vm = cmd[:i] + ["-cp", str(probe) + os.pathsep + cmd[i + 1]]
            argv = cmd[i + 2:]
        else:
            i = cmd.index(ENTRY[tool])
            vm = cmd[:i - 1] + [str(probe) + os.pathsep + cmd[i - 1]]
            argv = (["+listener=JpfClock"] if tool == "jpf" else []) + cmd[i + 1:]
        require(common is None or common == vm, key)
        common = vm
        lines.append("\t".join([key, *argv]))
    return common + ["TimedCalls", ENTRY[tool], str(listing)], "\n".join(lines) + "\n"


def verify(tool, key, report, row, expected):
    if tool == "analyzer":
        info = parse(report, dict(row, argc=None if row.get("adapter") else row["argc"]), 4, 7)
        require((info["verdict"], info["replay"]) == (expected[tool], expected["replay"]), key)
        values = arguments(row)
        if values:
            bound = re.search(r"^Fixed arguments \(zero-based\): \{(.+)\}$", report, re.M)
            require(bound and sorted(bound[1].split(", ")) ==
                    sorted(f"{i}={v}" for i, v in enumerate(values)), key)
    else:
        name = ("Start" if row.get("adapter") else "") + row["entry"]
        if tool == "jpf":
            require(jpf_result(report, name, arguments(row)) ==
                    (expected[tool], expected["states"]), key)
        else:
            result = re.findall(r"^GOODLOCK\t(.+)$", report, re.M)
            require(len(result) == 1, key)
            target, verdict, count, trace, events, _, _ = result[0].split("\t")
            require((target, verdict, trace, events) ==
                    (name, expected[tool], expected["trace"], expected["events"]), key)
            if verdict != "UNKNOWN":
                require(count == expected["candidates"], key)


def measure(base, dataset, ref, collect):
    classes = BUILD / ("inputs/classes" if dataset == "public" else "fixed/inputs")
    if dataset == "public":
        rows = inputs()
    elif not collect:
        rows = fixed_inputs(classes)
    else:
        rows = fixed_inputs()
        for row in rows.values():
            row["adapter"] = (classes / row["directory"] / ("Start" + row["entry"] + ".class")).is_file()
    seq = order(ref)
    result = {key: dict(dataset=dataset, id=key) for key in ref}
    for tool in TOOLS:
        group = base / "runs" / f"warm{len(ref)}"
        folder = group / tool
        if collect and tool == "analyzer" and not folder.exists():
            folder = group / "worker"
        cmd, listing = launch(tool, rows, seq, classes, base / "classes", folder)
        if not collect:
            folder.mkdir(parents=True)
            print("Running", dataset, tool, flush=True)
            (folder / "commands.tsv").write_text(listing, encoding="utf-8")
            with (folder / "report.log").open("wb") as out:
                subprocess.run(cmd, cwd=folder, stdout=out, stderr=subprocess.STDOUT, timeout=480, check=True)
            (folder / "run.json").write_text(json.dumps(dict(command=cmd, exit=0)), encoding="utf-8")
        meta = json.loads((folder / "run.json").read_text(encoding="utf-8"))
        require(meta["command"] == cmd and meta.get("exit", 0) == 0, folder)
        require((folder / "commands.tsv").read_text(encoding="utf-8") == listing, folder)
        log = (folder / "report.log").read_text(encoding="utf-8", errors="replace")
        parts = re.findall(r"^PROBE_START (\S+)\n(.*?)^PROBE_END \1 (\d+)$", log, re.M | re.S)
        require([key for key, _, _ in parts] == seq, folder)
        for i, (key, report, ns) in enumerate(parts):
            verify(tool, key, report, rows[key], ref[key])
            phase = i // len(ref)
            if phase:
                result[key][f"{tool}_{phase}_ns"] = ns
    return list(result.values())


def summary(dataset, ref, data):
    require([r["id"] for r in data] == list(ref), dataset)
    for tool in TOOLS:
        pairs = [(int(r[f"{tool}_1_ns"]), int(r[f"{tool}_2_ns"])) for r in data]
        require(all(min(pair) > 0 for pair in pairs), tool)
        ms = median(Decimal(a + b) / 2_000_000 for a, b in pairs)
        yield dict(dataset=dataset, tool=tool, entries=str(len(data)),
                   unknown=str(sum(r[tool] == "UNKNOWN" for r in ref.values())),
                   median_ms=str(ms.quantize(Decimal("0.1"), rounding=ROUND_HALF_UP)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    opts = parser.add_mutually_exclusive_group()
    opts.add_argument("--check", action="store_true", help="Recompute from the committed timings")
    opts.add_argument("--collect", action="store_true", help="Validate completed batches and extract times")
    parser.add_argument("--work", type=Path, default=BUILD / "reused")
    args = parser.parse_args()
    base = args.work.resolve()
    if not args.check and not args.collect:
        (base / "classes").mkdir(parents=True)
        subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8",
                        "-cp", BUILD / "references/build/main", "-d", base / "classes",
                        HERE / "TimedCalls.java", HERE / "JpfClock.java"], check=True)

    stored = read(DETAIL) if args.check else []
    details, stats = [], []
    for dataset in TABLES:
        ref = cohort(dataset)
        data = ([r for r in stored if r["dataset"] == dataset] if args.check
                else measure(base, dataset, ref, args.collect))
        details.extend(data)
        stats.extend(summary(dataset, ref, data))
    if args.check:
        require(stored == details and read(SUMMARY) == stats, "Inconsistent reused JVM timings")
    else:
        emit(DETAIL, details)
        emit(SUMMARY, stats)
    for s in stats:
        print(s["dataset"], s["tool"], s["entries"], "inputs, median", s["median_ms"], "ms")


if __name__ == "__main__":
    main()
