"""Run the Java analyzer on the public corpus, without invoking any target main."""
import argparse
import csv
import hashlib
import random
import re
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
BUILD = ROOT / "build/public"
COMMON = {"CalFuzzer src": "calfuzzer", "JPF examples": "jpf-core"}
GROUPS = {"core": "核心并发", "wait": "等待通知"}
PHASES = ("cases", "expanded", "checks", "serial")
EXTRA = ("m2", "m3", "m3_1", "m4")
# Change a single limit at a time, including the two recursive stress cases.
CHECKS = [
    ("cal-src-BoundedBuffer", 4, 4), ("cal-src-BoundedBuffer", 4, 7),
    ("cal-src-Philo", 4, 7), ("cal-TestDeadlock6", 4, 6), ("cal-TestDeadlock6", 4, 7),
    ("jd-dynamic", 10, 12), ("jd-dynamic", 4, 12), ("jd-dynamic", 10, 7),
    ("jd-simple", 4, 12),
    ("jd-standalone", 10, 12), ("jd-standalone", 4, 12), ("jd-standalone", 10, 7),
    ("jpf-example-DiningPhil", 4, 12),
]


def read(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def inputs():
    data = read(HERE / "inputs.tsv")
    rows = {r["id"]: dict(r, directory=COMMON.get(r["source"], r["id"])) for r in data}
    if len(data) != 146 or len(rows) != 146:
        raise ValueError("Expected the 146 unique main entries")
    return rows


def jobs(rows, phase):
    if phase == "checks":
        for key, depth, iterations in CHECKS:
            yield rows[key], depth, iterations
    elif phase == "serial":
        randomizer = random.Random(731)
        for category in GROUPS.values():
            group = [r for r in rows.values() if r["group"] == category]
            randomizer.shuffle(group)
            for row in group:
                yield row, 4, 7
    elif phase == "expanded":
        for row in rows.values():
            yield row, int(row["max_call_depth"]), 12
        source = rows["jd-other19"]
        for method in EXTRA:
            entry = f"<{source['entry']}: void {method}()>"
            yield dict(source, id="jd-" + method, entry=entry, argc=None), 4, 12
    else:
        for row in rows.values():
            yield row, 4, 7


def parse(msg, row, depth, iterations):
    hits = re.findall(r"^(GLOBAL_BLOCKED|DEADLOCK|NO_DEADLOCK_WITHIN_BOUNDS|UNKNOWN)  (.+)$", msg, re.M)
    if len(hits) != 1 or row["entry"] not in hits[0][1]:
        raise ValueError(f"Expected one verdict for {row['id']}, got {hits}")
    state = hits[0][0]
    reason = re.search(r"^Reason: (.+)$", msg, re.M)
    timeout = state == "UNKNOWN" and "timeout after 30000 ms" in msg
    bounds = (f"MAX_CALL_DEPTH={depth}  MAX_TOTAL_LOOP_ITERATIONS={iterations}  "
              "MAX_THREAD_DEPTH=3  MAX_THREADS=16")
    if not timeout and bounds not in msg:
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
    if timing and "Java heap  memory=SC  arrays=smashed" not in msg:
        raise ValueError(f"Missing SC heap report for {row['id']}")
    if timing and row["argc"] is not None and f"Decimal int argument count={row['argc']}" not in msg:
        raise ValueError(f"Unexpected argument count for {row['id']}")
    return dict(verdict=state, ring=length, blocked=live, replay="OK" if replay else "-",
                timeout=int(timeout), analysis_ms=timing[1] if timing else "-",
                smt_ms=timing[2] if timing else "-", reason=reason[1] if reason else "-")


def run(args, job, warmup=False):
    row, depth, iterations = job
    tag = "warmup" if warmup else args.phase
    dest = args.out / tag / f"{row['id']}-{depth}-{iterations}"
    dest.mkdir(parents=True, exist_ok=True)
    cmd = ["java", "-Xmx512m", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
           "-Duser.language=en", "-Dfile.encoding=UTF-8",
           f"-Djava.library.path={ROOT}/analyzer/build/smt-native", "-jar", str(args.jar),
           "analyze", str(args.classes / row["directory"]), row["entry"]]
    if row["argc"] is not None:
        cmd.extend(["--arg-count", row["argc"]])
    if args.phase in ("expanded", "checks"):
        cmd.extend(["--max-iterations", str(iterations), "--max-call-depth", str(depth)])
    log = dest / "report.log"
    with log.open("wb") as stream:
        start = time.perf_counter_ns()
        subprocess.run(cmd, cwd=dest, stdout=stream, stderr=subprocess.STDOUT, check=True, timeout=50)
        wall_ms = round((time.perf_counter_ns() - start) / 1e6, 3)
    verdict = parse(log.read_text(encoding="utf-8"), row, depth, iterations)
    return dict(id=row["id"], depth=depth, iterations=iterations, wall_ms=wall_ms, **verdict)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=PHASES)
    parser.add_argument("--classes", type=Path, default=BUILD / "inputs/classes")
    parser.add_argument("--jar", type=Path, default=ROOT / "analyzer/build/tai-e-deadlock.jar")
    parser.add_argument("--out", type=Path, default=BUILD)
    parser.add_argument("--workers", type=int, default=2, help="Parallelism for cases and expanded")
    args = parser.parse_args()
    args.jar = args.jar.resolve()
    args.classes = args.classes.resolve()
    rows = inputs()
    for r in rows.values():
        main_class = args.classes / r["directory"] / (r["entry"].replace(".", "/") + ".class")
        if not main_class.is_file():
            raise FileNotFoundError(main_class)
    args.out.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(args.jar.read_bytes()).hexdigest()
    print(args.phase, digest, flush=True)
    tasks = list(jobs(rows, args.phase))
    if args.phase == "serial":
        run(args, tasks[0], warmup=True)
    workers = args.workers if args.phase in ("cases", "expanded") else 1
    temp = args.out / (args.phase + ".tmp")
    with ThreadPoolExecutor(max_workers=workers) as pool, temp.open("w", encoding="utf-8", newline="") as f:
        for i, row in enumerate(pool.map(lambda job: run(args, job), tasks), start=1):
            if i == 1:
                writer = csv.DictWriter(f, fieldnames=list(row), delimiter="\t", lineterminator="\n")
                writer.writeheader()
            writer.writerow(row)
            f.flush()
            if not i % 20 or row["timeout"]:
                print(i, row["id"], row["verdict"], flush=True)
    if hashlib.sha256(args.jar.read_bytes()).hexdigest() != digest:
        raise RuntimeError("JAR changed during measurement")
    temp.replace(args.out / (args.phase + ".tsv"))
    print("Done", i, flush=True)


if __name__ == "__main__":
    main()
