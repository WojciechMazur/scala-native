#!/usr/bin/env python3 -I
"""Markdown comparison of two result sets: compare.py <base> <new> [more...]
Each name refers to results/<name>*.json; several files of one name (rounds) are averaged."""
import glob, json, math, os, sys

here = os.path.dirname(os.path.abspath(__file__))

spread = {}

def load(name):
    acc = {}
    for path in sorted(glob.glob(os.path.join(here, "results", name + "*.json"))):
        for row in json.load(open(path)):
            bench = row["benchmark"].removeprefix("ehbench.")
            acc.setdefault(bench, []).append(row["primaryMetric"]["score"])
    global spread
    spread[name] = {b: (max(v) - min(v)) / min(v) for b, v in acc.items()}
    # MIN=1 compares the fastest round of each benchmark, which is less sensitive to machine load
    if os.environ.get("MIN"):
        return {b: min(v) for b, v in acc.items()}
    return {b: sum(v) / len(v) for b, v in acc.items()}

names = sys.argv[1:]
data = [load(n) for n in names]
benches = sorted(set().union(*[d.keys() for d in data]))
print("| Benchmark (ns/op) | " + " | ".join(names) + " | " + " | ".join(f"{names[0]} / {n}" for n in names[1:]) + " |")
print("|---|" + "---:|" * (2 * len(names) - 1))
ratios = [[] for _ in names[1:]]
for b in benches:
    row = [b] + [f"{d[b]:.1f}" if b in d else "–" for d in data]
    for i, d in enumerate(data[1:]):
        if b in d and b in data[0]:
            r = data[0][b] / d[b]
            ratios[i].append(r)
            row.append(f"{r:.2f}x")
        else:
            row.append("–")
    print("| " + " | ".join(row) + " |")
for n, rs in zip(names[1:], ratios):
    if rs:
        print(f"\nGeometric mean speedup of {n} over {names[0]}: {math.exp(sum(map(math.log, rs)) / len(rs)):.2f}x ({len(rs)} benchmarks)")

print("\nSpread between rounds, (max - min) / min:")
for n in names:
    worst = sorted(spread[n].items(), key=lambda kv: -kv[1])[:3]
    med = sorted(spread[n].values())[len(spread[n]) // 2] if spread[n] else 0
    print(f"- {n}: median {med:.0%}, worst " + ", ".join(f"{b} {v:.0%}" for b, v in worst))
