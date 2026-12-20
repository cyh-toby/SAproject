"""Diagnose both TwinWake inputs independently of compare.py's verdict comparison."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

from compare import ROOT, REV, build_jpf, javac, jpf_result


def audit(repo, out):
    suite = ROOT / "benchmarks" / "protocols"
    here = Path(__file__).resolve().parent
    jvm = ["java", "-Xmx512m", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
           "-Duser.language=en", "-Dfile.encoding=UTF-8"]
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out) as tmp:
        work = Path(tmp)
        target = work / "targets"
        javac(suite, target, [Path("TwinWake.java")], "--release", "17")
        javac(here, work / "observer", [Path("TwinWakeAudit.java")], "-cp", target, "--release", "17")
        # Only the known TwinWake fixture is executed directly,
        # inside daemon groups in an isolated, time-limited JVM.
        live = subprocess.run([*jvm, "-cp", os.pathsep.join(["observer", "targets"]),
                               "TwinWakeAudit", "500"], cwd=work, check=True,
                              stdout=subprocess.PIPE, text=True, timeout=60)
        print(live.stdout, end="")
        build_jpf(repo, work)
        javac(here, work / "listener", [Path("NotifyAudit.java")], "-cp", work / "build/main")
        print("JPF", REV)
        for value in ["12", "13"]:
            proc = subprocess.run([*jvm, "-cp", os.pathsep.join(["listener", "build/main"]),
                                   "gov.nasa.jpf.JPF", "+site=site.properties",
                                   "+jpf-core.classpath=build/classes;build/classes/modules",
                                   "+classpath=targets", "+listener=NotifyAudit", "TwinWake", value],
                                  cwd=work, check=True, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, text=True, timeout=30)
            (out / f"TwinWake-{value}.log").write_text(proc.stdout, encoding="utf-8")
            events = [s for s in proc.stdout.splitlines() if s.startswith("AUDIT ")]
            verdict, states = jpf_result(proc.stdout, "TwinWake", [value])
            if not events or verdict == "UNKNOWN":
                raise RuntimeError("Incomplete listener run for input " + value)
            print(f"input={value} verdict={verdict} states={states}")
            print(*events, sep="\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jpf", required=True, type=Path)
    args = parser.parse_args()
    audit(args.jpf.resolve(), ROOT / "analyzer/build/benchmarks/jpf-notify-audit")
