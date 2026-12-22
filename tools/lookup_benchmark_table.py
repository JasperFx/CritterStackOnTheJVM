#!/usr/bin/env python3
"""Markdown tables from the lookup benchmark's JMH results (issue #27).

    ./gradlew :spikes:jmh -Pjmh.includes=Lookup -Pjmh.resultsFile=build/lookup.json
    python3 tools/lookup_benchmark_table.py spikes/build/lookup.json [more.json ...]

One table per benchmark class: a row per candidate, a column pair per size (ns/op with JMH's 99.9% error, and bytes
allocated per operation from -prof gc). For the lookup benchmarks a third figure is the time less the `baseline` row,
which is the cost of the structure alone.
"""
import json
import sys
from collections import defaultdict

TITLES = {
    "ClassKeyLookupBenchmark": "Lookup by `Class`",
    "StringKeyLookupBenchmark": "Lookup by `String`",
    "LookupWriteBenchmark": "Add one entry and take it out again",
}


def main(paths):
    rows = defaultdict(dict)  # class -> (method, size) -> (score, error, alloc)
    for path in paths:
        with open(path) as f:
            for r in json.load(f):
                cls, method = r["benchmark"].rsplit(".", 2)[-2:]
                size = int(r["params"]["size"])
                metric = r["primaryMetric"]
                alloc = r.get("secondaryMetrics", {}).get("gc.alloc.rate.norm", {}).get("score")
                rows[cls][(method, size)] = (metric["score"], metric["scoreError"], alloc)

    for cls in TITLES:
        if cls not in rows:
            continue
        data = rows[cls]
        sizes = sorted({size for _, size in data})
        methods = sorted({m for m, _ in data}, key=lambda m: (m != "baseline", data[(m, sizes[-1])][0]))
        has_baseline = any(m == "baseline" for m in methods)
        print(f"### {TITLES[cls]}\n")
        header = "| Candidate |" + "".join(f" {s} entries: ns/op | B/op |" for s in sizes)
        print(header)
        print("|---|" + "---:|---:|" * len(sizes))
        for m in methods:
            line = f"| `{m}` |"
            for s in sizes:
                score, error, alloc = data[(m, s)]
                cell = f"{score:.2f} ± {error:.2f}"
                if has_baseline and m != "baseline":
                    cell += f" ({score - data[('baseline', s)][0]:.2f})"
                line += f" {cell} | {'n/a' if alloc is None else format(alloc, '.0f')} |"
            print(line)
        print()


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    main(sys.argv[1:])
