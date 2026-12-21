"""Measure guarded Java expansion on two independently branching workers."""
import argparse
import csv
from pathlib import Path
import re
import subprocess
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
BUILD = ROOT / "analyzer/build"


def measure(jar, folder, entry, name):
    cmd = ["java", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2", "-Xmx512m",
           "-Dfile.encoding=UTF-8", f"-Djava.library.path={BUILD}/smt-native",
           "-jar", str(jar), "analyze", "classes", entry]
    start = time.perf_counter_ns()
    result = subprocess.run(cmd, cwd=folder, capture_output=True, check=True, timeout=50)
    elapsed = round((time.perf_counter_ns() - start) / 1e6, 3)
    msg = result.stdout.decode("utf8")
    (folder / (name + ".log")).write_text(msg, encoding="utf8")
    status = re.search(r"^(NO_DEADLOCK_WITHIN_BOUNDS)  ", msg, re.M)
    if not status:
        raise ValueError(msg)
    if "MAX_TOTAL_LOOP_ITERATIONS=7 " not in msg:
        raise ValueError(msg)
    merges = re.search(r"Guarded merges=(\d+)", msg)[1]
    events = re.search(r"events=(\d+)", msg)[1]
    stats = re.search(r"analysis=([\d.]+)ms  SMT=([\d.]+)ms", msg)
    return status[1], events, merges, elapsed, stats[1], stats[2]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "build/context-timing")
    args = parser.parse_args()
    jar = BUILD / "tai-e-deadlock.jar"
    args.out.mkdir(parents=True, exist_ok=True)
    with (args.out / "timings.tsv").open("w", newline="", encoding="utf8") as out:
        w = csv.writer(out, delimiter="\t", lineterminator="\n")
        w.writerow(["program", "paths_per_worker", "run", "verdict",
                    "events", "merges", "wall_ms", "analysis_ms", "smt_ms"])
        for size in (16, 100, 36):
            folder = args.out / str(size)
            folder.mkdir(exist_ok=True)
            entry = "ContextGrid" if size == 36 else "IndependentPaths"
            source = (HERE / (entry + ".java")).read_text(encoding="utf8")
            if size == 16:
                source = re.sub(r" +case [3-8]: return [3-8];\n", "", source)
                source = source.replace("default: return 9;", "default: return 3;")
            (folder / (entry + ".java")).write_text(source, encoding="utf8")
            subprocess.run(["javac", "--release", "17", "-g", "-d", "classes", entry + ".java"],
                           cwd=folder, check=True)
            for i in range(1, 4):
                data = measure(jar, folder, entry, f"run-{i}")
                print(size, i, *data, flush=True)
                w.writerow([entry, size, i, *data])
                out.flush()


if __name__ == "__main__":
    main()
