#!/usr/bin/env python3
"""Attribute a whole-JVM async-profiler alloc profile to the command path: only stacks that pass through
CommandPipeline.handle, split by the outermost interesting frame below it. Usage: alloc_attribution_spring.py file"""
import sys, collections
buckets = [("PublishIncomingEventsBeforeCommit.beforeSaveChanges", "Modulith: publishEvent (multicaster, serialization, publication insert)"),
           ("SpringEventSink.publish", "Modulith: publishEvent (the same, in the profile kept from spike 2)"),
           ("JdbcEventPublicationRepository", "Modulith: JDBC repository"),
           ("getTransaction", "Spring: begin (getTransaction)"),
           ("AbstractPlatformTransactionManager.commit", "Spring: commit (synchronizations, doCommit)"),
           ("CommandPipeline.load", "store: load composite"),
           ("BatchExecutor.executePage", "store: append composite (pgJDBC)"),
           ("buildAppend", "store: build the append"),
           ("Accounts", "test decider (state, regex, JSON strings)")]
tot = collections.Counter(); total = 0; leaves = collections.Counter()
for line in open(sys.argv[1]):
    stack, _, n = line.rstrip().rpartition(" ")
    if "CommandPipeline.handle" not in stack: continue
    n = int(n); total += n
    frames = stack.split(";")
    i = next(k for k, f in enumerate(frames) if "CommandPipeline.handle" in f)
    below = ";".join(frames[i:])
    b = next((name for key, name in buckets if key in below), "other on the command path")
    tot[b] += n
    if b.startswith("Modulith"): leaves[(frames[-2].split("(")[0], frames[-1])] += n
print(f"samples on the command path: {total}")
for b, n in tot.most_common(): print(f"  {100.0*n/total:5.1f}%  {b}")
print("top Modulith allocation sites:")
for (site, leaf), n in leaves.most_common(12): print(f"  {100.0*n/total:5.1f}%  {site} -> {leaf}")
