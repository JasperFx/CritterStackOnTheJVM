#!/usr/bin/env python3
"""Attribute async-profiler `event=alloc` collapsed stacks to an owner: the innermost frame that belongs to
pgJDBC, HikariCP, the spike library, or the JMH harness. Usage: alloc_attribution.py collapsed-alloc.csv"""
import sys, collections
owners = [("org/postgresql", "pgJDBC"), ("org.postgresql", "pgJDBC"), ("com/zaxxer", "HikariCP"), ("com.zaxxer", "HikariCP"),
          ("critterstack/weasel", "spike library"), ("critterstack.weasel", "spike library"), ("critterstack/storage", "spike library"), ("critterstack.storage", "spike library"), ("critterstack/spikes", "spike library"), ("critterstack.spikes", "spike library"), ("marten/spike", "spike library"), ("marten.spike", "spike library"), ("org/openjdk/jmh", "JMH"), ("org.openjdk.jmh", "JMH")]
by_owner = collections.Counter(); by_site = collections.Counter(); total = 0
for line in open(sys.argv[1]):
    line = line.rstrip()
    if not line: continue
    stack, _, n = line.rpartition(" ")
    n = int(n); total += n
    frames = stack.split(";")
    leaf = frames[-1]
    owner, site = "JDK/other", frames[-2] if len(frames) > 1 else leaf
    for f in reversed(frames[:-1]):
        hit = next((o for k, o in owners if k in f), None)
        if hit:
            owner, site = hit, f
            break
    # The benchmark method itself is "spike library" only when the frame is not the benchmark class.
    if owner == "spike library" and "EndToEndBenchmark" in site: owner = "benchmark harness"
    by_owner[owner] += n
    by_site[(owner, site.split("(")[0], leaf)] += n
print(f"total weight {total}")
for o, n in by_owner.most_common(): print(f"  {o:18s} {100.0*n/total:5.1f}%")
print("top allocation sites:")
for (o, s, leaf), n in by_site.most_common(18): print(f"  {100.0*n/total:5.1f}%  {o:15s} {s}  -> {leaf}")
