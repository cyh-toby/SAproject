"""Compile the public entries from four pre-fetched repositories, without running them."""
import argparse
from collections import defaultdict
from io import BytesIO
import os
from pathlib import Path
import subprocess
import tarfile

from run import BUILD, HERE, read

INPUTS = {
    "Java-Deadlocks": ("Java-Deadlocks", "a6a24359e7a337c870400dfa3a7bf000e399f062", []),
    "CalFuzzer tests": ("calfuzzer", "4cab1bc162faf17e950027937071a3c19c318a9b",
                        ["test/benchmarks/testcases", "src/benchmarks", "lib/junit-4.7.jar",
                         "classes/javato/cbreakpoints/RaceBreakpoint2.class",
                         "classes/javato/activetesting/deterministicscheduler/ApproxDeterministicScheduler.class"]),
    "UCLA": ("baseline", "9bebeb7fed14dcd6ea384e0d45fd3a5d26485e91", ["src"]),
    "JPF examples": ("jpf-core", "c517709377c52fc91f04544fa8e3c2eaed9b3341", ["src/examples"]),
}
COMMON = {"CalFuzzer src": "calfuzzer", "JPF examples": "jpf-core"}


def extract(repo, revision, names, destination):
    data = subprocess.check_output(["git", "-C", repo, "archive", revision, *names])
    with tarfile.open(fileobj=BytesIO(data)) as archive:
        for item in archive:
            if not item.isfile() or not item.name.endswith((".java", ".jar", ".class")):
                continue
            target = destination / item.name
            if not target.resolve().is_relative_to(destination.resolve()):
                raise ValueError(item.name)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.extractfile(item).read())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repos", type=Path, help="Directory containing Java-Deadlocks, calfuzzer, baseline and jpf-core")
    parser.add_argument("--work", type=Path, default=BUILD / "inputs", help="New directory for sources and classes")
    args = parser.parse_args()
    args.work.mkdir(parents=True)
    roots = {}
    for suite, (repo, rev, names) in INPUTS.items():
        roots[suite] = args.work / "src" / repo
        extract(args.repos / repo, rev, names, roots[suite])
    roots["CalFuzzer src"] = roots["CalFuzzer tests"]
    jobs = defaultdict(list)
    for row in read(HERE.parent / "cli-1929f9d/cases.csv"):
        suite = row["source"]
        sources = row["source_paths"].split("|")
        root = roots[suite]
        folder = {"CalFuzzer tests": "test", "JPF examples": "src/examples"}.get(suite, "src")
        if suite == "Java-Deadlocks":
            folder = sources[0].split("/src/")[0] + "/src"
        jobs[(COMMON.get(suite, row["id"]), root / folder)].extend(root / s for s in sources)
    for (key, sourcepath), files in jobs.items():
        target = args.work / "classes" / key
        target.mkdir(parents=True)
        # Match the archived shared classpath, including unused CalFuzzer examples.
        if key == "calfuzzer":
            extra = sourcepath / "benchmarks/jpf_test_cases/replicatedcasestudies"
            files.extend(extra / name for name in ("IntSrcAbs.java", "SignsSrcAbs.java", "SrcAbs.java"))
        cp = [str(target)]
        if key in {"cal-CyclicDemo", "cal-TestRace12"}:
            cp.extend(str(roots["CalFuzzer tests"] / p) for p in ("classes", "lib/junit-4.7.jar"))
        subprocess.run(["javac", "-J-XX:TieredStopAtLevel=1", "-J-XX:ActiveProcessorCount=2",
                        "-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                        "-cp", os.pathsep.join(cp), "-sourcepath", sourcepath, "-d", target, *files], check=True)
    print("Classes in", args.work / "classes")


if __name__ == "__main__":
    main()
