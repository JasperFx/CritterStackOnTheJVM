#!/usr/bin/env python3
"""Write a job summary of JUnit XML results: counts per module and in total, then the failed tests.

Usage: test_summary.py "<title>"   (run from the repository root; appends to $GITHUB_STEP_SUMMARY, else prints)
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET

title = sys.argv[1] if len(sys.argv) > 1 else "Tests"
modules = {}
failures = []
for path in sorted(glob.glob("*/build/test-results/test/*.xml")):
    module = path.split("/", 1)[0]
    counts = modules.setdefault(module, {"tests": 0, "failed": 0, "skipped": 0, "time": 0.0})
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as e:
        failures.append((module, path, f"unreadable result file: {e}"))
        counts["failed"] += 1
        continue
    for suite in root.iter("testsuite"):
        counts["tests"] += int(suite.get("tests", 0))
        counts["failed"] += int(suite.get("failures", 0)) + int(suite.get("errors", 0))
        counts["skipped"] += int(suite.get("skipped", 0))
        counts["time"] += float(suite.get("time", 0) or 0)
        for case in suite.iter("testcase"):
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is not None:
                message = (problem.get("message") or problem.get("type") or "").strip().splitlines()
                failures.append((module, f"{case.get('classname')}.{case.get('name')}", message[0][:200] if message else ""))

total = {k: sum(m[k] for m in modules.values()) for k in ("tests", "failed", "skipped", "time")}
passed = total["tests"] - total["failed"] - total["skipped"]
icon = "❌" if total["failed"] else ("⚠️" if not total["tests"] else "✅")

lines = [f"### {icon} {title}", ""]
if not modules:
    lines.append("No test results were found (the build may have failed before any test ran).")
else:
    lines += ["| Module | Tests | Passed | Failed | Skipped | Time |", "|---|---:|---:|---:|---:|---:|"]
    for name, m in modules.items():
        lines.append(f"| `{name}` | {m['tests']} | {m['tests'] - m['failed'] - m['skipped']} | {m['failed']} | {m['skipped']} | {m['time']:.1f} s |")
    lines.append(f"| **Total** | **{total['tests']}** | **{passed}** | **{total['failed']}** | **{total['skipped']}** | **{total['time']:.1f} s** |")
if failures:
    lines += ["", "#### Failed", ""]
    for module, name, message in failures[:50]:
        lines.append(f"- `{module}` {name}: {message}")
    if len(failures) > 50:
        lines.append(f"- … and {len(failures) - 50} more (see the test-report artifact)")
lines.append("")

out = os.environ.get("GITHUB_STEP_SUMMARY")
if out:
    with open(out, "a", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
else:
    print("\n".join(lines))
