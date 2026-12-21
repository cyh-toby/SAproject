"""Run the talk on the project's public Java CLI. Never execute the example programs."""
import argparse
import re
import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "analyzer/build"
OUT = ROOT / "build/talk/demos"
CLEAR = "NO_DEADLOCK_WITHIN_BOUNDS"
# Source, fixed inputs, expected status, witness arguments, cycle length.
MAIN = [
    ("analyzer/src/test/pku/NumericArgs.java", "", "DEADLOCK", "17 18", 2),
    ("benchmarks/shared/ReadyJoin.java", "", "DEADLOCK", "17 18", 2),
    ("benchmarks/shared/ReadyAfterJoin.java", "", CLEAR, "", 0),
    ("benchmarks/wait/MesaRetry.java", "", "GLOBAL_BLOCKED", "73", 0),
]
EXTRA = [
    ("benchmarks/paired/RecursiveTriangle.java", "0=23", "DEADLOCK", "23 -9", 3),
    ("benchmarks/paired/RecursiveFold.java", "0=23,1=-9", CLEAR, "", 0),
    ("benchmarks/protocols/ReacquireTrio.java", "", "DEADLOCK", "56", 3),
    ("benchmarks/routing/VersionedRoute.java", "0=0,1=6,2=1", CLEAR, "", 0),
    ("benchmarks/routing/VersionedRoute.java", "0=0,1=6,2=2", "DEADLOCK", "0 6 2", 2),
]


def run(index, example):
    source, fixed, want, inputs, cycle = example
    name = Path(source).stem
    report = OUT / f"{index:02}-{name}.txt"
    cli = ["analyze", source]
    if fixed:
        cli.extend(["--input", fixed])
    print(f"\n{index:02}   {name}   {fixed or 'symbolic'}", flush=True)
    cmd = ["java", "-Dfile.encoding=UTF-8", "-XX:TieredStopAtLevel=1",
           "-Djava.library.path=analyzer/build/smt-native", "-jar", "analyzer/build/tai-e-deadlock.jar", *cli]
    proc = subprocess.run(cmd, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          encoding="utf-8", errors="replace", timeout=45)
    match = re.search(r"^(DEADLOCK|GLOBAL_BLOCKED|NO_DEADLOCK_WITHIN_BOUNDS|UNKNOWN)  ", proc.stdout, re.M)
    text = proc.stdout[match.start():] if match else proc.stdout
    report.write_text(text, encoding="utf8")
    ok = proc.returncode == 0 and match and match[1] == want and f"<{name}: void main(" in text
    if inputs:
        ok = ok and f"Input values: {inputs}" in text.splitlines() and "replay OK" in text
    if cycle:
        ok = ok and text.count("--> T") == cycle and "Cycle: " in text
    if want == "GLOBAL_BLOCKED":
        ok = ok and "still awaiting notification" in text and "REACQUIRE(" in text and " -> woke " in text
    if name == "ReadyJoin":
        write = re.search(r"T0  WRITE.*? (e\d+) .*ready.* = 1 ", text)
        read = re.search(r"T1  READ.*ready.* = 1 from (e\d+) ", text)
        ok = ok and write and read and write[1] == read[1] and "--join-->" in text
    if not ok:
        raise SystemExit(f"Unexpected report for {name}. Inspect {report}\n{text[-800:]}")
    print("     " + match[1])
    for line in text.splitlines():
        if line.startswith(("Input values:", "Cycle:", "Global blockage:")):
            print("     " + line)
        if name == "ReadyJoin" and "ready" in line and re.search(r"\b(READ|WRITE)\b", line):
            print("     " + line.split("  <")[0].strip())
        if name == "MesaRetry" and re.search(r"\b(WAIT|NOTIFY|REACQUIRE)\(", line):
            print("     " + line.split("  <")[0].strip())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--all", action="store_true", help="Also run the five extra examples.")
    args = parser.parse_args()
    if not shutil.which("java") or not (BUILD / "tai-e-deadlock.jar").is_file():
        parser.error("Use a JDK 17 on PATH and run the Gradle :analyzer:fatJar task first.")
    OUT.mkdir(parents=True, exist_ok=True)
    examples = MAIN + (EXTRA if args.all else [])
    for index, example in enumerate(examples, 1):
        run(index, example)
    print(f"\nVerified {len(examples)} reports in {OUT}")
