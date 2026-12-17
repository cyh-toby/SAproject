"""Check compatibility of the 16 resource-deadlock drivers in a pinned JaConTeBe mirror.

Never execute the upstream drivers, their scripts, or their annotation processors.
The JDK 17 analysis does not reproduce a JDK 6/7 runtime or modified boot classes.
"""

import argparse
import csv
import hashlib
import io
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


REVISION = "f21807d0b075d37ba6b4bbd3800d2578f01550e8"
ROOT = Path(__file__).resolve().parents[2]
DRIVERS = {
    "dbcp": ("Dbcp65", "Dbcp270"),
    "derby": ("org.apache.derby.impl.services.reflect.Derby764", "Derby4129",
              "org.apache.derby.impl.store.raw.data.Derby5447", "Derby5560"),
    "groovy": ("Groovy4736",),
    "jdk6": ("Test6492872", "Test6582568", "Test6588239", "Test6927486",
             "Test6934356", "Test6977738"),
    "jdk7": ("Test7122142", "Test8010939"),
    "log4j": ("com.main.Test41214",),
}


def analyze(work, jar, project, driver, source, libs):
    classes = work / "classes"
    classes.mkdir(parents=True)
    # The old OpenJDK tests include internal APIs absent in javac's --release 8 view.
    cmd = ["javac", "-proc:none", "-g", "-source", "8", "-target", "8", "-encoding", "UTF-8",
           "-sourcepath", str(project / "src"), "-classpath", os.pathsep.join(map(str, libs)),
           "-d", str(classes), str(source)]
    subprocess.run(cmd, cwd=work, check=True, timeout=90)
    if driver.endswith(".Derby764"):
        return "NO_MAIN", "JUnit instance test"
    report = work / "report.txt"
    cmd = ["java", "-Djava.library.path=" + str(jar.parent / "smt-native"),
           "-jar", str(jar), "-acp", str(classes)]
    for lib in libs:
        cmd.extend(["-cp", str(lib)])
    cmd.extend(["-m", driver, "-a", "deadlock=arg-count:0", "--output", str(report)])
    run = subprocess.run(cmd, cwd=work, capture_output=True, text=True, errors="replace", timeout=120)
    if run.returncode or not report.exists():
        raise RuntimeError(run.stdout + run.stderr)
    lines = report.read_text(encoding="utf-8").splitlines()
    status, entry = lines[0].split("  ", 1)
    if entry != f"<{driver}: void main(java.lang.String[])>":
        raise RuntimeError("Unexpected entry " + entry)
    if status == "DEADLOCK" and not any("replay OK" in line for line in lines):
        raise RuntimeError("Missing replay " + entry)
    return status, next((line[8:] for line in lines if line.startswith("Reason: ")), "-")


def probe(repo, jar, out):
    archive = subprocess.check_output(["git", "-C", str(repo), "archive", "--format=zip",
                                       REVISION, "*.jar", "*.java"])
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent) as tmp, \
            out.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow(["project", "entry_class", "source_sha256", "status", "reason"])
        root = Path(tmp) / "jacontebe"
        with zipfile.ZipFile(io.BytesIO(archive)) as files:
            files.extractall(tmp)
        for name, drivers in DRIVERS.items():
            project = root / name
            jars = "log4j-1.2.13.jar" if name == "log4j" else "*.jar"
            libs = sorted((project / "lib").glob(jars)) + sorted((root / "lib").glob("*.jar"))
            for driver in drivers:
                source = (project / "src").joinpath(*driver.split(".")).with_suffix(".java")
                digest = hashlib.sha256(source.read_bytes()).hexdigest()
                status, reason = analyze(Path(tmp) / driver, jar, project, driver, source, libs)
                print(driver, status, reason, flush=True)
                writer.writerow([name, driver, digest, status, reason])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo", type=Path, help="Local ChopinLi-cp/JaConTeBe_TSVD repository")
    parser.add_argument("--jar", type=Path, default=ROOT / "analyzer/build/tai-e-deadlock.jar")
    parser.add_argument("--out", type=Path, default=ROOT / "analyzer/build/benchmarks/jacontebe.tsv")
    args = parser.parse_args()
    probe(args.repo.resolve(), args.jar.resolve(), args.out.resolve())
