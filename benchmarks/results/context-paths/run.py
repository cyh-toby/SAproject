"""Measure both Java CLIs on the fixed public corpus. Never invoke a target main."""
import argparse
import csv
import hashlib
import random
import re
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
BUILD = ROOT / "build/context-external"
BOUND = "MAX_CALL_DEPTH=4  MAX_TOTAL_LOOP_ITERATIONS=7  MAX_THREAD_DEPTH=3  MAX_THREADS=16"
MODES = ("light", "shared")


def read(path):
    with path.open(encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f, delimiter="," if path.suffix == ".csv" else "\t"))


def classpath(row, classes):
    common = {"CalFuzzer src": "calfuzzer", "JPF examples": "jpf-core"}
    if classes:
        return classes / common.get(row["source"], row["id"])
    if row["source"] in common:
        return ROOT / "build/heap-external/classes" / common[row["source"]]
    return ROOT / "build/compare-all/run/classes" / row["id"]


def parse(msg, row):
    hits = re.findall(r"^(GLOBAL_BLOCKED|DEADLOCK|NO_DEADLOCK_WITHIN_BOUNDS|UNKNOWN)  (.+)$", msg, re.M)
    if len(hits) != 1 or row["entry"] not in hits[0][1]:
        raise ValueError(f"Expected one verdict for {row['id']}, got {hits}")
    state = hits[0][0]
    reason = re.search(r"^Reason: (.+)$", msg, re.M)
    timeout = state == "UNKNOWN" and "timeout after 30000 ms" in msg
    if not timeout and BOUND not in msg:
        raise ValueError(f"Unexpected bounds for {row['id']}")
    ring = re.search(r"^Cycle: (.+)$", msg, re.M)
    blocked = re.search(r"^Global blockage: all (\d+) live", msg, re.M)
    replay = "replay OK" in msg
    length = ring[1].count("-->") if ring else 0
    live = int(blocked[1]) if blocked else 0
    if ((state == "DEADLOCK") != (length > 0) or (state == "GLOBAL_BLOCKED") != (live > 0)
            or replay != bool(length + live)):
        raise ValueError(f"Inconsistent witness for {row['id']}")
    timing = re.search(r"analysis=([\d.]+)ms  SMT=([\d.]+)ms", msg)
    return dict(verdict=state, ring=length, blocked=live, replay="OK" if replay else "-",
                timeout=int(timeout), analysis_ms=timing[1] if timing else "-",
                smt_ms=timing[2] if timing else "-", reason=reason[1] if reason else "-")


def run(args, row, mode, order, tag):
    dest = args.out / tag / mode / row["id"]
    dest.mkdir(parents=True, exist_ok=True)
    cmd = ["java", "-Xmx512m", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
           "-Duser.language=en", "-Dfile.encoding=UTF-8",
           f"-Djava.library.path={ROOT}/analyzer/build/smt-native", "-jar", str(args.jar),
           "analyze", str(classpath(row, args.classes)), row["entry"], "--arg-count", row["argc"]]
    if mode == "shared":
        cmd.append("--shared")
    log = dest / "report.log"
    with log.open("wb") as stream:
        start = time.perf_counter_ns()
        subprocess.run(cmd, cwd=dest, stdout=stream, stderr=subprocess.STDOUT, check=True, timeout=50)
        wall_ms = round((time.perf_counter_ns() - start) / 1e6, 3)
    verdict = parse(log.read_text(encoding="utf-8"), row)
    return dict(id=row["id"], mode=mode, order=order, wall_ms=wall_ms, **verdict)


def measure(args, rows):
    if args.phase == "paired":
        rng = random.Random(731)
        for category in ("核心并发", "等待通知"):
            group = [r for r in rows if r["group"] == category]
            rng.shuffle(group)
            if category == "核心并发":
                for mode in MODES:
                    run(args, group[0], mode, 0, "warmup")
            for i, row in enumerate(group):
                for j, mode in enumerate(MODES if i % 2 == 0 else reversed(MODES)):
                    yield run(args, row, mode, j + 1, "paired")
    else:
        rows.sort(key=lambda r: (r["id"] != "cal-TestDeadlock6", r["group"] != "核心并发",
                                 r["group"] != "等待通知"))
        with ThreadPoolExecutor(max_workers=2) as pool:
            pending = [pool.submit(run, args, row, args.phase, "-", "coverage") for row in rows]
            for result in as_completed(pending):
                yield result.result()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=(*MODES, "paired"))
    parser.add_argument("--classes", type=Path, help="Root of bytecode directories produced by prepare.py")
    parser.add_argument("--jar", type=Path, default=ROOT / "analyzer/build/tai-e-deadlock.jar")
    parser.add_argument("--out", type=Path, default=BUILD)
    args = parser.parse_args()
    args.jar = args.jar.resolve()
    if args.classes:
        args.classes = args.classes.resolve()
    rows = read(HERE.parent / "cli-1929f9d/cases.csv")
    if len(rows) != 146 or len(set(r["id"] for r in rows)) != 146:
        raise ValueError("Expected the fixed 146-entry corpus")
    for r in rows:
        main_class = classpath(r, args.classes) / (r["entry"].replace(".", "/") + ".class")
        if not main_class.is_file():
            raise FileNotFoundError(main_class)
    args.out.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(args.jar.read_bytes()).hexdigest()
    print(args.phase, digest, flush=True)
    with (args.out / (args.phase + ".tsv")).open("w", encoding="utf-8", newline="") as f:
        for i, row in enumerate(measure(args, rows), start=1):
            if i == 1:
                w = csv.DictWriter(f, fieldnames=list(row), delimiter="\t", lineterminator="\n")
                w.writeheader()
            w.writerow(row)
            f.flush()
            if not i % 20 or row["timeout"]:
                print(i, row["id"], row["mode"], row["verdict"], flush=True)
    if i != (96 if args.phase == "paired" else 146) or hashlib.sha256(args.jar.read_bytes()).hexdigest() != digest:
        raise RuntimeError("Missing measurements or changed JAR")
    print("Done", i, flush=True)


if __name__ == "__main__":
    main()
