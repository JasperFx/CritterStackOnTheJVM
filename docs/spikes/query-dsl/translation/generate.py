#!/usr/bin/env python3
"""Writes ../LINQ_TRANSLATION.md, the translation table of the query DSL spike (#28).

Every Kotlin and Java form in the table is read from a source file the build compiles, and every statement from what
the two shape tests printed, so the table cannot say what the code does not do:

    ./gradlew :marten:test --tests '*LinqShapesTests' :marten-javac-it:test --tests '*PlainJavaLinqShapesTests'
    python3 docs/spikes/query-dsl/translation/generate.py            # writes the table
    python3 docs/spikes/query-dsl/translation/generate.py --check    # fails if the committed table is not current

Inputs: shapes.tsv (the C# shapes), facts.tsv (the 214 facts and the shapes each is made of), the two shape
catalogues, the query catalogue compared with Marten, and the two result files of the shape tests.
"""
import re
import sys
from collections import OrderedDict
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
KOTLIN = ROOT / "marten/src/test/kotlin/net/jasperfx/marten/query/shapes/LinqShapes.kt"
JAVA = ROOT / "marten-javac-it/src/test/java/plainjava/PlainJavaLinqShapes.java"
CATALOGUE = ROOT / "marten/src/testFixtures/kotlin/net/jasperfx/marten/testing/queries/QueryFixtures.kt"
KOTLIN_RESULTS = [ROOT / "build/spike-results/query-dsl-shapes-kotlin.md"]
JAVA_RESULTS = [ROOT / "build/spike-results/query-dsl-shapes-java.md", ROOT / "marten-javac-it/build/spike-results/query-dsl-shapes-java.md"]
TARGET = HERE.parent / "LINQ_TRANSLATION.md"

STATES = {"built": "BUILT", "outside": "OUTSIDE_SLICE", "proposed": "PROPOSED"}
GROUPS = OrderedDict([
    ("Where", "Comparisons, null tests and boolean logic"), ("String", "Strings"), ("Collection", "Child collections"),
    ("Date", "Dates and times"), ("Order", "Ordering and paging"), ("Select", "Projections"),
    ("Aggregate", "Terminal operators and aggregates"), ("GroupBy", "Grouping"), ("Join", "Joins"),
])
problems = []


def rows(path):
    return [line.split("\t") for line in path.read_text().splitlines() if line and not line.startswith("#")]


def kotlin_shapes():
    found = OrderedDict()
    for line in KOTLIN.read_text().splitlines():
        m = re.match(r'\s*(built|outside|proposed)\("([A-Z]\d\d)"\) \{ (.*) \},$', line)
        if m:
            found[m.group(2)] = (STATES[m.group(1)], m.group(3))
    return found


def java_shapes():
    found = OrderedDict()
    for line in JAVA.read_text().splitlines():
        m = re.match(r'\s*(built|outside|proposed)\("([A-Z]\d\d)", q -> (.*?)\),?$', line)
        if m:
            code = re.sub(r"\bq\.(targets|orders|customers)\b", r"\1", m.group(3))
            found[m.group(2)] = (STATES[m.group(1)], code)
    return found


def results(candidates):
    for path in candidates:
        if path.exists():
            return {c[0]: (c[1], c[2]) for c in (line.split("\t") for line in path.read_text().splitlines() if line)}
    sys.exit("run the two shape tests first; no result file at " + " or ".join(str(p.relative_to(ROOT)) for p in candidates))


shapes = OrderedDict((c[0], c) for c in rows(HERE / "shapes.tsv"))
facts = rows(HERE / "facts.tsv")
kotlin, java = kotlin_shapes(), java_shapes()
kotlin_ran, java_ran = results(KOTLIN_RESULTS), results(JAVA_RESULTS)
catalogue = CATALOGUE.read_text()

# ---------------------------------------------------------------- the checks

for sid, c in shapes.items():
    if len(c) != 5:
        problems.append(f"{sid}: {len(c)} columns in shapes.tsv")
    if sid.startswith("N"):
        continue
    if sid not in kotlin:
        problems.append(f"{sid}: no Kotlin line")
        continue
    if sid not in java and "Kotlin only" not in c[4]:
        problems.append(f"{sid}: no Java line")
    if sid in java and java[sid][0] != kotlin[sid][0]:
        problems.append(f"{sid}: Kotlin says {kotlin[sid][0]} and Java {java[sid][0]}")
    if kotlin_ran.get(sid, ("",))[0] != kotlin[sid][0]:
        problems.append(f"{sid}: the Kotlin test printed {kotlin_ran.get(sid)}")
    if sid in java and java_ran.get(sid, ("",))[0] != java[sid][0]:
        problems.append(f"{sid}: the Java test printed {java_ran.get(sid)}")
    if sid in java and sid in kotlin_ran and sid in java_ran and kotlin[sid][0] != "PROPOSED" and kotlin_ran[sid] != java_ran[sid]:
        problems.append(f"{sid}: Kotlin gives {kotlin_ran[sid]} and Java {java_ran[sid]}")
    for name in [] if c[3] == "-" else c[3].split(","):
        if f'"{name}"' not in catalogue:
            problems.append(f"{sid}: no catalogue query named {name}")
    if c[3] != "-" and kotlin[sid][0] != "BUILT":
        problems.append(f"{sid}: compared with Marten and not built")
for sid in list(kotlin) + list(java):
    if sid not in shapes:
        problems.append(f"{sid}: in a shape catalogue and not in shapes.tsv")
used = set()
for suite, number, name, cases, ids in facts:
    for sid in ids.split(","):
        used.add(sid)
        if sid not in shapes:
            problems.append(f"{suite} {name}: no shape {sid}")
for sid in shapes:
    if sid not in used:
        problems.append(f"{sid}: no fact is made of it")


def state_of(sid):
    return shapes[sid][3] if sid.startswith("N") else kotlin[sid][0]


def fact_state(ids):
    states = {state_of(sid) for sid in ids.split(",")}
    real = states & {"BUILT", "OUTSIDE_SLICE", "PROPOSED", "proposed"}
    if not real:
        return "none"
    return "slice" if real == {"BUILT"} else "proposed"


# ---------------------------------------------------------------- the table

def code(text, language):
    return f"```{language}\n{text}\n```"


def state_words(sid):
    state, compared = kotlin[sid][0], shapes[sid][3]
    if state == "BUILT":
        return "**Built**, compared with Marten 10.7.0 (" + ", ".join(f"`{n}`" for n in compared.split(",")) + ")" if compared != "-" \
            else "**Built**, not compared with Marten"
    if state == "OUTSIDE_SLICE":
        return "**Outside the slice**: the call is the built one and the slice's compiler refuses it (" + kotlin_ran[sid][1] + ")"
    return "**Proposed**, not built"


out = []
w = out.append
count = lambda state: sum(1 for sid in shapes if not sid.startswith("N") and kotlin[sid][0] == state)
compared = sum(1 for sid in shapes if not sid.startswith("N") and shapes[sid][3] != "-")
none = sum(1 for sid in shapes if sid.startswith("N"))
w("# The LINQ compliance suites in the JVM's query API")
w("")
w("*Generated by `translation/generate.py`; do not edit. Every Kotlin and Java form below is a line of a source file")
w("the build compiles (`LinqShapes.kt` in marten's tests, `PlainJavaLinqShapes.java` in `marten-javac-it`, javac alone),")
w("and every statement is what that line wrote when its test ran.*")
w("")
w("The nine shared `Linq*Compliance` suites of JasperFx.Events.ComplianceTests (v3.38.1) hold **214 facts** (`[Fact]` and")
w("`[Theory]` methods; 27 of them are theories, with 383 cases between them). Their queries are made of")
w(f"**{len(shapes)} shapes**: {len(shapes) - none} that have a JVM form and {none} that have none. This document gives each shape in C#, in")
w("Kotlin and in Java, and then each fact with the shapes it is made of.")
w("")
w("## How to read it")
w("")
w("A shape with a JVM form is in one of three states, and a test holds each to its state (`LinqShapesTests`,")
w("`PlainJavaLinqShapesTests`):")
w("")
w(f"- **Built** ({count('BUILT')} shapes, {compared} of them compared with Marten): in the spike's slice. The line builds a statement, shown")
w("  under it. \"Compared with Marten 10.7.0\" names the queries of the 99-query catalogue that give the whole")
w("  statement Marten gives, and the same rows on both runtimes (`QueryDslInteropTests`). A built shape that is not")
w("  compared builds a statement nobody has set beside Marten's yet *(its equality is inferred)*.")
w(f"- **Outside the slice** ({count('OUTSIDE_SLICE')}): the call is one the built API has, on a kind of member or in a combination the slice's")
w("  compiler does not take yet. It compiles and is refused when the statement is built.")
w(f"- **Proposed** ({count('PROPOSED')}): a call the spike proposes and did not build. It is in the API as a member marked")
w("  `@ProposedQueryApi`, which Kotlin callers must opt in to, and it is refused at the call. So the form shown")
w("  compiles from both languages, and its types are checked, but **nothing about its SQL is settled or measured**.")
w("")
w("In the forms, `targets`, `orders` and `customers` are queries (`session.query<Doc>()`, `Queries.query(session,")
w("Doc.class)`); in the Java file they are fields of the lambda's parameter, written `q.targets`. The Java forms name")
w("a record's accessor (`Doc::number`); a bean's getter is named the same way (`Doc::getNumber`).")
w("")
w("## What the facts need")
w("")
w("A fact is counted under the least ready of its shapes: \"on the slice\" when every shape with a JVM form is built,")
w("\"proposed API\" when at least one is proposed or outside the slice, and \"nothing to port\" when the fact is only")
w("about something the JVM cannot write (a query Marten must refuse, which here does not compile).")
w("")
w("| Suite | Facts | On the slice | Need the proposed API | Nothing to port | Of all: a part has no JVM form |")
w("|---|---|---|---|---|---|")
totals = [0, 0, 0, 0, 0]
by_suite = OrderedDict()
for f in facts:
    by_suite.setdefault(f[0], []).append(f)
for suite, fs in by_suite.items():
    states = [fact_state(f[4]) for f in fs]
    absent = sum(1 for f in fs if any(state_of(s) == "absent" for s in f[4].split(",")))
    line = [len(fs), states.count("slice"), states.count("proposed"), states.count("none"), absent]
    totals = [a + b for a, b in zip(totals, line)]
    w(f"| `{suite}` | " + " | ".join(str(n) for n in line) + " |")
w("| **Total** | " + " | ".join(f"**{n}**" for n in totals) + " |")
w("")
w("Marten's own compliance fixture (`MartenDocumentComplianceFixture` at V10.7.0) sets every LINQ capability flag")
w("except `SupportsLinqLast` and `SupportsDistinctByOnDocuments`: shapes A06 and P08 are ones Marten itself refuses.")
w("")
for group, title in GROUPS.items():
    w(f"## {title}")
    w("")
    for sid, c in shapes.items():
        if c[1] != group:
            continue
        w(f"### {sid}")
        w("")
        w(f"C#: {c[2]}")
        w("")
        w(code(kotlin[sid][1], "kotlin"))
        w("")
        if sid in java:
            w(code(java[sid][1], "java"))
            w("")
        w(state_words(sid) + ".")
        if kotlin[sid][0] == "BUILT":
            w("")
            w(code(kotlin_ran[sid][1], "sql"))
        if c[4]:
            w("")
            w(c[4] + ("" if c[4].endswith(".") else "."))
        w("")
w("## Shapes with no JVM form")
w("")
KINDS = {
    "spelling": "Another spelling", "rewrite": "Written in another order", "refused": "Cannot be written",
    "absent": "Nothing stands in", "proposed": "To be refused when built",
}
w("| Id | C# shape | Kind | Why, and what stands in |")
w("|---|---|---|---|")
for sid, c in shapes.items():
    if sid.startswith("N"):
        w(f"| {sid} | {c[2].replace('|', chr(92) + '|')} | {KINDS[c[3]]} | {c[4].replace('|', chr(92) + '|')} |")
w("")
w("\"Another spelling\" and \"written in another order\" lose nothing: the same rows come back from a query written the")
w("JVM's way. \"Cannot be written\" is a query Marten refuses when it runs; the facts that assert the refusal have")
w("nothing to assert on the JVM, where the query does not compile. \"Nothing stands in\" is the short list of what a")
w("port of these suites leaves out or changes.")
w("")
w("## The facts")
w("")
w("Each fact with the shapes its queries are made of. A theory is one row, with its number of cases. State: **slice**")
w("(every shape with a JVM form is built), **proposed** (at least one is proposed or outside the slice), **none**")
w("(nothing to port).")
w("")
for suite, fs in by_suite.items():
    w(f"### `{suite}` ({len(fs)} facts)")
    w("")
    w("| # | Fact | Shapes | State |")
    w("|---|---|---|---|")
    for _, number, name, cases, ids in fs:
        w(f"| {number} | `{name}`" + (f" ({cases} cases)" if cases else "") + f" | {ids.replace(',', ', ')} | {fact_state(ids)} |")
    w("")

if problems:
    sys.exit("\n".join(problems))
text = "\n".join(out).rstrip() + "\n"
if "--check" in sys.argv:
    if not TARGET.exists() or TARGET.read_text() != text:
        sys.exit("LINQ_TRANSLATION.md is not current: run generate.py")
    print(f"LINQ_TRANSLATION.md is current: {len(shapes)} shapes, {len(facts)} facts")
else:
    TARGET.write_text(text)
    print(f"wrote {TARGET.relative_to(ROOT)}: {len(shapes)} shapes, {len(facts)} facts")
