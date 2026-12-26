#!/usr/bin/env python3
"""Markdown tables from the block benchmarks' JMH results (issue #52).

    ./gradlew :spikes:jmh -Pjmh.includes=BlockBenchmark -Pjmh.resultsFile=build/blocks.json
    python3 tools/block_benchmark_table.py spikes/build/blocks.json

One table per benchmark class: a row per candidate, and per shape the time with the lowest and highest mean of a fork,
and the bytes allocated per operation from -prof gc.
"""
import json
import statistics
import sys
from collections import defaultdict


def main(path):
    tables = defaultdict(lambda: defaultdict(dict))
    with open(path) as f:
        for r in json.load(f):
            cls, method = r["benchmark"].rsplit(".", 2)[-2:]
            params = r.get("params") or {}
            metric = r["primaryMetric"]
            forks = [statistics.mean(fork) for fork in metric["rawData"]]
            alloc = r["secondaryMetrics"]["gc.alloc.rate.norm"]["score"]
            shape = method if "work" not in params else f"work {params['work']}"
            tables[cls, metric["scoreUnit"]][params.get("on", method)][shape] = (metric["score"], min(forks), max(forks), alloc)
    for (cls, unit), rows in tables.items():
        shapes = sorted({shape for row in rows.values() for shape in row}, reverse=cls != "PageBlockBenchmark")
        print(f"### {cls}\n\n| Built on |" + "".join(f" {shape}: {unit} | forks | B/op |" for shape in shapes))
        print("|---|" + "---:|---:|---:|" * len(shapes))
        for name, row in sorted(rows.items(), key=lambda entry: min(cell[0] for cell in entry[1].values())):
            # A benchmark that failed has no result
            cells = ("{:.1f} | {:.1f} to {:.1f} | {:.0f}".format(*row[shape]) if shape in row else "failed | | " for shape in shapes)
            print(f"| `{name}` |" + "".join(f" {cell} |" for cell in cells))
        print()


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
