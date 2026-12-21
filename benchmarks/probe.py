"""Compile original, pinned Java samples without running their code or build scripts.

Uses local Git object stores (no checkout needed), JDK 17, and the Tai-e launcher.
Each class directory is isolated: two cases have the same fully qualified name.
"""

import argparse
import csv
import hashlib
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JD = "a6a24359e7a337c870400dfa3a7bf000e399f062"
JPF = "c517709377c52fc91f04544fa8e3c2eaed9b3341"
OLD = "ZZZ Old Stuff/UseCases/src/com/laneve/test/"
SAMPLES = [
    ("classic", "ClassicDeadlock/src/deadlockExamples/ClassicDeadlock.java"),
    ("chord", "ChordSimpleDeadlockExample/src/deadlockExamples/ChordSimpleDeadlockExample.java"),
    ("arrayJoin", "ArrayOfThreadsAndJoins/src/deadlockExamples/Program.java"),
    ("arrayLoop", "ArrayOfThreadsAndLoops/src/deadlockExamples/Program.java"),
    ("network", "BuildNetwork/src/deadlockExamples/BuildNetwork.java"),
    ("threeForks", "Philosophers3/src/deadlockExamples/Philosopher.java"),
    ("startInside", "ThreadCrazyness/src/deadlockExamples/Test.java"),
    ("lockJoin", OLD + "deadlocks/LockJoin.java"),
    ("classLock", OLD + "deadlocks/SynchStaticMethod.java"),
    ("guard", OLD + "noDeadlocks/GuardedLocks.java"),
    ("serial", OLD + "noDeadlocks/MayNotHappenInParallel.java"),
    ("phases", "[PaperExamples]/Bug1/src/BasicDeadlock.java"),
    ("reentrant", OLD + "noDeadlocks/Reentrance.java"),
    ("joinSelf", OLD + "deadlocks/JoinSelf.java"),
    ("sixForks", "src/examples/DiningPhil.java"),
]


def analyze_lab(jar, work, source, owner, method, budget):
    """Run the course launcher on the untouched source under its package name."""
    root = work / "src"
    file = root.joinpath(*owner.split(".")).with_suffix(".java")
    file.parent.mkdir(parents=True)
    file.write_bytes(source)
    report = work / "report.txt"
    options = f"deadlock=max-iterations:{budget}"
    if method.startswith("main("):
        # Preserve the published empty-command-line scenario, including JPF's default fork count.
        options += ";arg-count:0"
    else:
        options += ";entry:" + method.removesuffix("()")
    result = subprocess.run(["java", "-Djava.library.path=" + str(jar.parent / "smt-native"),
                             "-jar", str(jar), "-cp", str(root), "-m", owner, "-a", options,
                             "--output", str(report)], cwd=work, capture_output=True,
                            text=True, errors="replace", timeout=120)
    if result.returncode or not report.exists():
        raise RuntimeError(result.stdout + result.stderr)
    lines = report.read_text(encoding="utf-8").splitlines()
    status, entry = lines[0].split("  ", 1)
    if entry != f"<{owner}: void {method}>" or f"MAX_TOTAL_LOOP_ITERATIONS={budget} " not in lines[1]:
        raise RuntimeError("Wrong entry or budget: " + str(lines[:2]))
    reason = next((s[8:] for s in lines if s.startswith("Reason: ")), "-")
    cycle = next((s.count("--> T") for s in lines if s.startswith("Cycle: ")), 0)
    if status == "DEADLOCK" and (not cycle or not any("replay OK" in s for s in lines)):
        raise RuntimeError("Missing cycle or replay for " + entry)
    return status, cycle, reason


def probe(args, work, out):
    for key, path in SAMPLES:
        repo, sha = (args.jpf, JPF) if key == "sixForks" else (args.jd, JD)
        raw = subprocess.check_output(["git", "-C", str(repo), "show", sha + ":" + path])
        source = raw.decode("utf-8")
        owner = Path(path).stem
        package = re.search(r"^package\s+([\w.]+);", source, re.M)
        if package:
            owner = package[1] + "." + owner
        method = "m4()" if key == "startInside" else "main(java.lang.String[])"
        status, size, reason = analyze_lab(args.lab_jar.resolve(), work / key, raw,
                                           owner, method, args.max_iterations)
        print(key, status, size, reason, flush=True)
        out.writerow([key, sha, path, hashlib.sha256(raw).hexdigest(), f"<{owner}: void {method}>",
                      args.max_iterations, status, size, reason])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jd", required=True, type=Path, help="Local abelunibo/Java-Deadlocks repo")
    parser.add_argument("--jpf", required=True, type=Path, help="Local javapathfinder/jpf-core repo")
    parser.add_argument("--lab-jar", type=Path, default=ROOT / "analyzer/build/tai-e-deadlock.jar")
    parser.add_argument("--max-iterations", type=int, default=12, help="Loop bound for DiningPhil with six forks")
    parser.add_argument("--out", type=Path, default=ROOT / "analyzer/build/benchmarks/java-upstream.tsv")
    options = parser.parse_args()
    options.out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=options.out.parent.resolve()) as tmp, \
            options.out.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow(["id", "revision", "path", "original_sha256", "entry",
                         "max_iterations", "status", "cycle_size", "reason"])
        probe(options, Path(tmp), writer)
