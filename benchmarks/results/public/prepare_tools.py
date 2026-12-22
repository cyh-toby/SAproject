"""Build the two reference tools from pinned sources, without changing the target classes."""
import argparse
import hashlib
import subprocess
import sys
from pathlib import Path

from run import BUILD, HERE, ROOT
from prepare import extract, INPUTS

sys.path.insert(0, str(ROOT / "benchmarks/jpf"))
from compare import build_jpf, REV


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jpf", type=Path, help=f"Local jpf-core clone containing {REV}")
    parser.add_argument("calfuzzer", type=Path)
    parser.add_argument("java_deadlocks", type=Path)
    parser.add_argument("--work", type=Path, default=BUILD / "references")
    args = parser.parse_args()
    work = args.work.resolve()
    work.mkdir(parents=True)
    # The Monte Carlo benchmarks catch file errors and can otherwise exit before starting work.
    data = subprocess.check_output(["git", "-C", args.java_deadlocks, "show",
                                    INPUTS["Java-Deadlocks"][1] + ":[Modified JGrande Projects]/montecarlo/Data/hitData"])
    (work / "hitData").write_bytes(data)
    build_jpf(args.jpf.resolve(), work)
    sources = {}
    for line in (HERE / "igoodlock.sha256").read_text(encoding="ascii").splitlines():
        digest, name = line.split()
        sources[name] = digest
    upstream = work / "calfuzzer"
    extract(args.calfuzzer.resolve(), INPUTS["CalFuzzer tests"][1], list(sources), upstream)
    selected = []
    for name, digest in sources.items():
        path = upstream / name
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise ValueError(name)
        if path.name != "IGoodlockAnalysis.java":
            selected.append(path)
    subprocess.run(["javac", "-J-XX:TieredStopAtLevel=1", "-J-XX:ActiveProcessorCount=2",
                    "-g", "-proc:none", "-encoding", "UTF-8", "--release", "17",
                    "-cp", work / "build/main", "-d", work / "igoodlock",
                    HERE / "GoodlockTrace.java", *selected], check=True)
    print("Prepared", work, "JPF", REV, "CalFuzzer", INPUTS["CalFuzzer tests"][1])


if __name__ == "__main__":
    main()
