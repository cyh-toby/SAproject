"""Cold, serial, paired comparison. Each process gets the same time limit and JVM flags."""
import argparse
import hashlib
import json
import os
import random
import subprocess
import sys
import time
from pathlib import Path

from run import BUILD, ROOT, inputs, read

sys.path.insert(0, str(ROOT / "benchmarks/jpf"))
from compare import SUITES, catalog

TOOLS = ("analyzer", "jpf", "igoodlock")
# Same module settings as the pinned jpf-core Gradle tests (Random's peer uses Unsafe).
JVM = ["java", "-Xmx512m", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
       "-Duser.language=en", "-Dfile.encoding=UTF-8",
       "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
       "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
       "--add-opens=java.base/java.lang=ALL-UNNAMED",
       "--add-opens=java.base/java.util=ALL-UNNAMED"]
# Both elevator programs take a file name, so use a decimal name representable by all tools.
ELEVATORS = {"cal-TestDeadlock5", "jd-other40"}
MONTE_CARLO = {"jd-other43", "jd-other44"}
DATA_SHA = "1662a83fc0a8f9b0d7f9767e237198263204e64db7ad520954def2c79421e8c0"
TRIPS = b"3 2\n1 1 3\n2 3 1\n0\n"
LIMIT = 30


def arguments(row):
    if "values" in row:
        return row["values"]
    if row["id"] in ELEVATORS:
        return ["1"]
    if row["id"] == "jd-other48":
        return ["1", "2"]  # one iteration with two workers
    return []


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def directory_hash(path):
    h = hashlib.sha256()
    for p in sorted(path.rglob("*.class"), key=lambda f: f.relative_to(path).as_posix()):
        h.update(p.relative_to(path).as_posix().encode() + b"\0" + bytes.fromhex(digest(p)))
    return h.hexdigest()


def fixed_inputs(classes=None):
    """Keep the existing fixed-input labels. The only generated code is an argument adapter."""
    rows = {}
    seen = set()
    for suite in SUITES:
        stored = read(ROOT / "benchmarks/jpf" / (("results" if suite == "java" else suite) + ".tsv"))
        if classes is not None:
            cases = catalog(classes / suite, suite)
            keys = ("class", "inputs", "expected")
            if [[r[k] for k in keys] for r in stored] != [[r[k] for k in keys] for r in cases]:
                raise ValueError("Catalog differs from stored labels: " + suite)
        for i, case in enumerate(stored):
            name, values = case["class"], case["inputs"]
            if (name, values) in seen:
                raise ValueError((name, values))
            seen.add((name, values))
            args = [] if values == "-" else values.split(",")
            key = f"{suite}-{i:03}"
            folder = suite + "/targets"
            adapter = classes is not None and (classes / folder / f"Start{name}.class").is_file()
            rows[key] = dict(id=key, source=suite, entry=name, directory=folder, values=args,
                             expected=case["expected"], argc=str(len(args)), adapter=adapter)
    if len(rows) != 292:
        raise ValueError("Expected 292 distinct input pairs")
    return rows


def plan(corpus):
    rows = list(corpus.values())
    random.Random(731).shuffle(rows)
    for i, row in enumerate(rows):
        offset = i % len(TOOLS)
        yield row, TOOLS[offset:] + TOOLS[:offset]


def command(args, row, tool):
    path = (args.classes / row["directory"]).as_posix()
    entry = row["entry"]
    values = arguments(row)
    ref = args.references
    if tool == "analyzer":
        cmd = JVM + [f"-Djava.library.path={ROOT}/analyzer/build/smt-native",
                     "-jar", str(args.jar), "analyze", path, entry]
        if not row.get("adapter"):
            cmd.extend(["--arg-count", row["argc"]])
        if values:
            cmd.extend(["--input", ",".join(f"{i}={v}" for i, v in enumerate(values))])
        return cmd
    if row.get("adapter"):
        entry = "Start" + entry
    host = str(ref / "build/main")
    models = (ref / "build/classes").as_posix()
    opts = ["+site=" + (ref / "site.properties").as_posix(),
            "+jpf-core.classpath=" + models + ";" + models + "/modules"]
    if tool == "jpf":
        return JVM + ["-cp", host, "gov.nasa.jpf.JPF", *opts, "+classpath=" + path, entry, *values]
    return JVM + ["-Djavato.deadlock.cycle.length=0", "-cp", str(ref / "igoodlock") + os.pathsep + host,
                  "GoodlockTrace", path, *opts, entry, *values]


def trial(args, row, tool, folder):
    work = args.out / folder / tool
    cmd = command(args, row, tool)
    receipt = work / "run.json"
    if receipt.exists():
        if json.loads(receipt.read_text(encoding="utf-8"))["cmd"] != cmd:
            raise ValueError("Command changed: " + str(receipt))
        return
    work.mkdir(exist_ok=True, parents=True)
    if row["id"] in ELEVATORS:
        (work / "1").write_bytes(TRIPS)
    if row["id"] in MONTE_CARLO:
        (work / "Data").mkdir(exist_ok=True)
        (work / "Data/hitData").write_bytes((args.references / "hitData").read_bytes())
    with (work / "report.log").open("wb") as stream:
        t0 = time.perf_counter_ns()
        try:
            code = subprocess.run(cmd, cwd=work, timeout=LIMIT, stdout=stream, stderr=subprocess.STDOUT).returncode
        except subprocess.TimeoutExpired:
            code = "TIMEOUT"
        ms = round((time.perf_counter_ns() - t0) / 1e6, 3)
    data = dict(cmd=cmd, exit=code, wall_ms=ms)
    tmp = work / "run.tmp"
    tmp.write_text(json.dumps(data), encoding="utf-8")
    tmp.replace(receipt)
    print(folder, tool, code, ms, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--fixed", action="store_true", help="Run the separate labeled suite of 292 inputs")
    parser.add_argument("--jar", type=Path, default=ROOT / "analyzer/build/tai-e-deadlock.jar")
    parser.add_argument("--classes", type=Path, default=BUILD / "inputs/classes", help="Public program classes")
    parser.add_argument("--references", type=Path, default=BUILD / "references")
    args = parser.parse_args()
    if args.out is None:
        args.out = BUILD / ("fixed" if args.fixed else "paired")
    for attr, path in vars(args).items():
        if isinstance(path, Path):
            setattr(args, attr, path.resolve())
    if args.fixed:
        args.classes = args.out / "inputs"
    rows = fixed_inputs(args.classes) if args.fixed else inputs()
    if digest(args.references / "hitData") != DATA_SHA:
        raise ValueError("Unexpected hitData file")
    for row in rows.values():
        if not (args.classes / row["directory"] / (row["entry"].replace(".", "/") + ".class")).is_file():
            raise FileNotFoundError(row["id"])
        if len(arguments(row)) != int(row["argc"]):
            raise ValueError(row["id"])
    for item in ["site.properties", "build/main/gov/nasa/jpf/JPF.class", "igoodlock/GoodlockTrace.class"]:
        if not (args.references / item).is_file():
            raise FileNotFoundError(item)
    args.out.mkdir(exist_ok=True, parents=True)
    meta = dict(jvm=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines(),
                jar=digest(args.jar), classes=directory_hash(args.classes), references=directory_hash(args.references),
                timeout=LIMIT, flags=JVM, trips=TRIPS.decode("ascii"), seed=731)
    info = args.out / "environment.json"
    if info.exists() and json.loads(info.read_text(encoding="utf-8")) != meta:
        raise ValueError("Measurement environment changed. Choose a new --out directory.")
    info.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    for tool in TOOLS:
        trial(args, rows["java-000" if args.fixed else "jd-classic"], tool, "warmup")
    for row, order in plan(rows):
        for tool in order:
            trial(args, row, tool, row["id"])
    if digest(args.jar) != meta["jar"] or directory_hash(args.classes) != meta["classes"] or directory_hash(args.references) != meta["references"]:
        raise RuntimeError("Artifacts changed during the run")
    print("COMPLETE", len(rows), len(TOOLS))


if __name__ == "__main__":
    main()
