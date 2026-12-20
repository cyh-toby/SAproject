"""Validate the coverage and timing reports separately and summarize the paired runs."""
import argparse
from collections import Counter
import csv
from pathlib import Path
from statistics import median
from run import BUILD, HERE, MODES, read


def index(data, keys):
    result = {(r["id"], r["mode"]): r for r in data}
    if set(result) != keys or len(data) != len(keys):
        raise ValueError("Unexpected, repeated or missing measurements")
    return result


def save(path, rows):
    with path.open("w", encoding="utf-8", newline="") as out:
        writer = csv.DictWriter(out, fieldnames=list(rows[0]), delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def combine(raw):
    light, shared = raw["light"], raw["shared"]
    return dict(id=light["id"], light=light["verdict"], shared=shared["verdict"],
                light_replay="True" if light["replay"] == "OK" else "-",
                shared_replay="True" if shared["replay"] == "OK" else "-",
                light_ring=light["ring"], shared_ring=shared["ring"], shared_blocked=shared["blocked"],
                timeout=",".join(m for m in MODES if raw[m]["timeout"] == "1") or "-")


def timing(ids, paired, group):
    ms = {m: [float(paired[k, m]["wall_ms"]) for k in ids] for m in MODES}
    wins = sum(a < b for a, b in zip(ms["light"], ms["shared"]))
    ties = sum(a == b for a, b in zip(ms["light"], ms["shared"]))
    print(group, "wall faster light", wins, "shared", len(ids) - wins - ties, "ties", ties)
    for m in MODES:
        rows = [paired[k, m] for k in ids]
        if Counter(r["order"] for r in rows) != {"1": len(ids) // 2, "2": len(ids) // 2}:
            raise ValueError(f"Unbalanced order for {m}")
        for metric in ("wall_ms", "analysis_ms", "smt_ms"):
            vals = [float(r[metric]) for r in rows if r[metric] != "-"]
            yield dict(group=group, mode=m, metric=metric, entries=len(rows), measured=len(vals),
                       conclusive=sum(r["verdict"] != "UNKNOWN" for r in rows),
                       median_ms=round(median(vals), 4) if vals else "-",
                       sum_ms=round(sum(vals), 3) if vals else "-")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=BUILD)
    dest = parser.parse_args().out
    cases = {r["id"]: r for r in read(HERE.parent / "cli-1929f9d/cases.csv")}
    old = {r["id"]: r for r in read(HERE.parent / "default-7.tsv")}
    all_rows = index(read(dest / "light.tsv") + read(dest / "shared.tsv"),
                     {(k, m) for k in cases for m in MODES})
    results = [combine({m: all_rows[k, m] for m in MODES}) for k in cases]
    groups = {group: [k for k in cases if cases[k]["group"] == label]
              for group, label in (("core", "核心并发"), ("wait", "等待通知"))}
    pairs = read(dest / "paired.tsv")
    serial = index(pairs, {(k, m) for ids in groups.values() for k in ids for m in MODES})
    for m in MODES:
        overlap = [r for r in results if r[m] != "UNKNOWN"
                   and cases[r["id"]]["jpf"] in ("DEADLOCK", "NO_DEADLOCK_WITHIN_BOUNDS")]
        agree = sum(("DEADLOCK" if r[m] == "GLOBAL_BLOCKED" else r[m]) == cases[r["id"]]["jpf"]
                    for r in overlap)
        print(m, Counter(r[m] for r in results), "archived JPF overlap", agree, "/", len(overlap))
        for r in results:
            k = r["id"]
            fields = [m, m + "_ring"] + (["shared_blocked"] if m == "shared" else [])
            for field in fields:
                if r[field] != old[k][field]:
                    print(k, field, "coverage vs prior", r[field], old[k][field])
            if (k, m) in serial and serial[k, m]["verdict"] != r[m]:
                print(k, m, "coverage vs serial", r[m], serial[k, m]["verdict"])
        if any(serial[k, m]["verdict"] != cases[k]["jpf"] or
               all_rows[k, m]["verdict"] != cases[k]["jpf"] for k in groups["core"]):
            print("Core verdict changed, inspect per-case logs")
    save(dest / "cases.tsv", results)
    save(dest / "timing.tsv", [s for group, ids in groups.items() for s in timing(ids, serial, group)])


if __name__ == "__main__":
    main()
