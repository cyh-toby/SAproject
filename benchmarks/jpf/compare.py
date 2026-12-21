"""Compare each concrete catalog input on the same Java class files with JPF and Tai-e."""

import argparse
import csv
import hashlib
import os
import re
import subprocess
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
REV = "6964d9b27065a778b988ebf619e8c66b9a797ec5"  # jpf-core java-17
DEAD = "DEADLOCK"
BLOCKED = "GLOBAL_BLOCKED"
CLEAR = "NO_DEADLOCK_WITHIN_BOUNDS"
SUITES = ("java", "shared", "heap", "wait", "paired", "protocols", "routing")

# Each control uses the positive example's triggering input. Then falsify
# individual predicates in the positive example while preserving the others.
SHARED_DEMOS = [
    ("FlagOrder", "73,-31", DEAD),
    ("FlagAfterLock", "73,-31", CLEAR),
    ("FlagOrder", "73,-30", CLEAR),
    ("FlagOrder", "72,-30", CLEAR),
    ("ReadyJoin", "17,18", DEAD),
    ("ReadyAfterJoin", "17,18", CLEAR),
    ("ReadyJoin", "16,18", CLEAR),
    ("ReadyJoin", "17,19", CLEAR),
    ("ArrayJoin", "42", DEAD),
    ("ArrayOverwrite", "42", CLEAR),
    ("ArrayJoin", "41", CLEAR),
]


def javac(cwd, dest, sources, *options):
    dest.mkdir(exist_ok=True, parents=True)
    # Windows has a command-line length limit. Source paths are relative to cwd.
    listing = dest / "sources.txt"
    listing.write_text("".join(f'"{file.as_posix()}"\n' for file in sorted(sources)), encoding="utf-8")
    subprocess.run(["javac", "-J-XX:TieredStopAtLevel=1", "-J-Duser.language=en",
                    "-g", "-proc:none", "-encoding", "UTF-8",
                    "-d", dest, *options, "@" + str(listing)], cwd=cwd, check=True)


def build_jpf(repo, work):
    """Build the host and model classes from pinned Git objects, without Gradle plugins or tests."""
    archive = work / "core.zip"
    areas = ["src/main", "src/peers", "src/annotations", "src/classes"]
    subprocess.run(["git", "-C", repo, "archive", "--format=zip", "-o", archive, REV,
                    "jpf.properties", *areas], check=True)
    with zipfile.ZipFile(archive) as z:
        z.extractall(work)
    host, model = work / "build/main", work / "build/classes"

    def files(*roots):
        return [p.relative_to(work) for root in roots for p in (work / root).rglob("*.java")]

    javac(work, host, files(*areas[:3]),
          "--add-exports", "java.base/jdk.internal.access=ALL-UNNAMED",
          "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED")
    # Match the upstream gradle/source-sets.gradle module layout.
    options = ["--add-exports", "java.base/sun.net.www.protocol.http=ALL-UNNAMED",
               "--add-reads", "java.base=ALL-UNNAMED"]
    for module in ("java.base", "java.logging", "java.xml"):
        options += ["--patch-module", f"{module}=src/classes/modules/{module}"]
    javac(work, model, files("src/classes/gov", "src/classes/org"), "-cp", host, *options)
    javac(work, model / "modules", files("src/classes/modules"),
          "-cp", os.pathsep.join((str(host), str(model))), "--module-source-path",
          "src/classes/modules", *options)
    # Do not use ~/.jpf or any installed JPF extensions.
    (work / "site.properties").write_text("jpf-core = ${config_path}\n", encoding="ascii")


def catalog(work, suite):
    cases = ROOT / "benchmarks" / suite

    def rows(name):
        with (cases / name).open(encoding="utf-8") as f:
            return list(csv.DictReader(f, delimiter="\t"))

    if suite == "shared":
        fixed = [{"class": name, "inputs": inputs, "expected": expected,
                  "cycle": 2 if expected == DEAD else 0}
                 for name, inputs, expected in SHARED_DEMOS]
        entries = [{"class": name} for name in dict.fromkeys(row["class"] for row in fixed)]
    else:
        fixed, entries = rows("fixed.tsv"), rows("cases.tsv")
    arities = {row["class"]: len(row["inputs"].split(",")) for row in fixed}
    sources, adapters, zero = [], [], []
    for row in entries:
        name = row["class"]
        file = Path(name + ".java")
        sources.append(file)
        if re.search(r"\bmain\s*\(\s*String\s*\[\s*]", (cases / file).read_text(encoding="utf-8")):
            if name not in arities:
                zero.append(row)
        else:
            # The JPF VM starts at main(String[]). Only adapt its calling convention.
            args = ", ".join(f"Integer.parseInt(a[{i}])" for i in range(arities[name]))
            adapters.append(f"class Start{name} {{ public static void main(String[] a) throws Exception "
                            f"{{ {name}.main({args}); }} }}")
    if suite not in ("java", "shared") and (not fixed or zero or adapters):
        raise ValueError(f"Expected concrete inputs for each standard {suite} benchmark entry")
    if suite == "java" and (not fixed or not zero):
        raise ValueError("Expected both fixed-input and argument-free benchmark cases")
    javac(cases, work / "targets", sources, "--release", "17")
    if adapters:
        (work / "Adapters.java").write_text("\n".join(adapters), encoding="utf-8")
        javac(work, work / "targets", [Path("Adapters.java")], "-cp", "targets", "--release", "17")
    return zero + fixed


def execute(tool, work, out, timeout, commands, options, entry):
    # Re-enter each tool's normal CLI, with one host JVM for each tool.
    listing = work / (tool + ".args")
    listing.write_text("".join("\t".join(row) + "\n" for row in commands), encoding="utf-8")
    log = out / (tool + ".log")
    failed = [""] * len(commands)
    try:
        run = subprocess.run(["java", "-XX:TieredStopAtLevel=1", "-Xmx512m", "-Duser.language=en",
                              *options, "Batch", entry, listing], cwd=work,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             text=True, encoding="utf-8", errors="replace", timeout=timeout)
    except subprocess.TimeoutExpired as error:
        output = error.stdout or b""
        if isinstance(output, bytes):
            output = output.decode("utf-8", errors="replace")
        log.write_text(output + "\nbatch timeout\n", encoding="utf-8")
        return failed
    log.write_text(run.stdout, encoding="utf-8")
    reports = re.split(r"^=== INPUT [0-9]+ ===$", run.stdout, flags=re.M)[1:]
    return reports if run.returncode == 0 and len(reports) == len(commands) else failed


def jpf_result(report, target, values):
    # JPF also exits with code zero for uncaught exceptions and incomplete searches.
    args = ",".join(f'"{value}"' for value in values)
    states = re.search(r"^states:\s+new=(\d+),visited=\d+,backtracked=\d+,end=(\d+)", report, re.M)
    if (f"\n{target}.main({args})\n" not in report or "search finished:" not in report
            or not re.search(r"^search:\s+maxDepth=\d+,constraints=0$", report, re.M)
            or not states or int(states[1]) < 1):
        return "UNKNOWN", "-"
    if re.search(r'^error #1: gov\.nasa\.jpf\.vm\.NotDeadlockedProperty "deadlock encountered:', report, re.M):
        return DEAD, states[1]
    if "\nno errors detected\n" in report and int(states[2]) > 0 and "\nerror #" not in report:
        return CLEAR, states[1]
    return "UNKNOWN", states[1]


def taie_result(report, name, values, cycle, check_read, allow_blocked):
    verdict = re.search(r"^(DEADLOCK|GLOBAL_BLOCKED|NO_DEADLOCK_WITHIN_BOUNDS)  <(\w+): void main\(", report, re.M)
    if not verdict or verdict[2] != name:
        return "UNKNOWN"
    if "Java heap  memory=SC  arrays=smashed" not in report:
        return "UNKNOWN"
    if verdict[1] in (DEAD, BLOCKED):
        if ("replay OK" not in report
                or check_read and not re.search(r"\bREAD e\d+ .* from e\d+\b", report)
                or values and "\nInput values: " + " ".join(values) + "\n" not in report):
            return "INVALID_WITNESS"
        ring = re.search(r"^Cycle: (.*)$", report, re.M)
        if verdict[1] == DEAD:
            if not ring or ring[1].count("--> T") != int(cycle):
                return "INVALID_WITNESS"
        elif not allow_blocked or ring or int(cycle) or "Global blockage:" not in report:
            return "INVALID_WITNESS"
    return verdict[1]


def compare(core, work, out, timeout, suite):
    lib = ROOT / "analyzer/build/install/analyzer/lib"
    failures = 0
    queries = catalog(work, suite)
    check_read = suite in ("shared", "heap", "routing")
    allow_blocked = suite in ("wait", "protocols")
    jpf_commands, taie_commands, targets = [], [], []
    for row in queries:
        name, inputs = row["class"], row["inputs"]
        values = [] if inputs == "-" else inputs.split(",")
        adapter = (work / "targets" / f"Start{name}.class").exists()
        target = "Start" + name if adapter else name
        targets.append((target, values))
        jpf_commands.append([f"+site={core / 'site.properties'}", "+jpf-core.classpath=build/classes;build/classes/modules",
                             "+classpath=targets", target, *values])
        cli = ["analyze", "targets", name]
        if not adapter:
            cli += ["--arg-count", str(len(values))]
        if values:
            cli += ["--input", ",".join(f"{j}={v}" for j, v in enumerate(values))]
        taie_commands.append(cli)
    batch = str(core / "batch") + os.pathsep
    jpf_options = ["-cp", batch + str(core / "build/main")]
    taie_options = [f"-Djava.library.path={lib}", "-cp", batch + str(lib / "*")]
    jpf = execute("jpf", work, out, timeout, jpf_commands, jpf_options, "gov.nasa.jpf.JPF")
    taie = execute("taie", work, out, timeout, taie_commands, taie_options, "deadlock.Main")
    with (out / "results.tsv").open("w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f, delimiter="\t", lineterminator="\n")
        writer.writerow(["class", "inputs", "expected", "jpf", "taie", "jpf_new_states", "match"])
        for i, row in enumerate(queries):
            name, inputs = row["class"], row["inputs"]
            target, values = targets[i]
            jp, states = jpf_result(jpf[i], target, values)
            ta = taie_result(taie[i], name, values, row["cycle"], check_read, allow_blocked)
            # JPF's NotDeadlockedProperty reports both kinds of stalled VM
            # as deadlock. The analyzer must still classify the witness exactly.
            expected = row["expected"]
            expected_jpf = DEAD if allow_blocked and expected == BLOCKED else expected
            match = ta == expected and jp == expected_jpf and jp in (DEAD, CLEAR)
            failures += not match
            writer.writerow([name, inputs, row["expected"], jp, ta, states, str(match).lower()])
            f.flush()
            print(name, inputs, jp, ta, "OK" if match else "FAIL", flush=True)
    print(f"{suite}: {len(queries)} concrete queries, {failures} disagreements or incomplete checks")
    return failures != 0


def summarize(output, digest):
    seen = set()
    with (output / "jpf.tsv").open("w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f, delimiter="\t", lineterminator="\n")
        writer.writerow(["suite", "count", "agreement", "expected_match", "deadlock",
                         "clear", "blocked", "states", "sha256"])
        for suite in SUITES:
            with (output / suite / "results.tsv").open(encoding="utf-8") as raw:
                rows = list(csv.DictReader(raw, delimiter="\t"))
            for row in rows:
                key = row["class"], row["inputs"]
                if key in seen:
                    raise ValueError(f"Duplicate input in {suite}: {key}")
                seen.add(key)
            verdicts = [r["taie"] for r in rows]
            states = sum(int(r["jpf_new_states"]) for r in rows if r["jpf_new_states"] != "-")
            writer.writerow([suite, len(rows), sum(r["match"] == "true" for r in rows),
                             sum(r["taie"] == r["expected"] for r in rows), verdicts.count(DEAD),
                             verdicts.count(CLEAR), verdicts.count(BLOCKED), states, digest])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jpf", type=Path, required=True, help=f"Local jpf-core repo containing {REV}")
    suites = parser.add_mutually_exclusive_group()
    parser.set_defaults(suite="java")
    for suite in SUITES[1:]:
        flag = "memory" if suite == "shared" else suite
        suites.add_argument("--" + flag, action="store_const", dest="suite", const=suite,
                            help=f"Check benchmarks/{suite}")
    suites.add_argument("--all", action="store_const", dest="suite", const="all",
                        help="Check each suite once and write a combined jpf.tsv")
    parser.add_argument("--jobs", type=int, default=1, help="Concurrent suites with --all")
    parser.add_argument("--out", type=Path, help="Override the per-suite report directory")
    parser.add_argument("--timeout", type=int, default=300, help="Per-tool timeout in seconds")
    args = parser.parse_args()
    jar = ROOT / "analyzer/build/install/analyzer/lib/analyzer.jar"
    if not jar.is_file():
        parser.error("Build :analyzer:installDist first")
    digest = hashlib.sha256(jar.read_bytes()).hexdigest()
    suite = "jpf" if args.suite == "java" else "jpf-" + args.suite
    output = (args.out or ROOT / "analyzer/build/benchmarks" / suite).resolve()
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as tmp:
        core = Path(tmp)
        build_jpf(args.jpf.resolve(), core)
        javac(Path(__file__).resolve().parent, core / "batch", [Path("Batch.java")])

        def run(name):
            work = core / name
            work.mkdir()
            out = output / name if args.suite == "all" else output
            out.mkdir(exist_ok=True)
            return compare(core, work, out, args.timeout, name)

        if args.suite == "all":
            with ThreadPoolExecutor(max_workers=args.jobs) as pool:
                # The largest suite runs first so smaller suites can finish alongside it.
                failures = list(pool.map(run, sorted(SUITES, key=lambda name: name != "routing")))
            if hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
                raise RuntimeError("Analyzer changed during the run")
            summarize(output, digest)
            raise SystemExit(int(any(failures)))
        raise SystemExit(int(run(args.suite)))
