#!/usr/bin/env python3
"""
The compliance ledger (issue #23): every fact in JasperFx.Events.ComplianceTests, with its state on the JVM.

    python3 tools/compliance_ledger.py <path to a JasperFx/jasperfx checkout> [--check] [--audit]

It reads the C# suites under src/JasperFx.Events.ComplianceTests/Suites and this repository's tests, and writes
docs/marten/COMPLIANCE_LEDGER.md. One row per C# fact (a theory counts once). A fact is:

  ported        a JUnit method of the same name exists in a test class named after the C# class that declares it
  deferred      not ported yet; the row names the build-plan node (and its issue, once filed) that owns it
  out of scope  never ported; the row says why
  adapted       covered by a JVM test under another name; the row names it

Who owns a deferred fact is worked out, not typed in. A suite belongs to a node (docs/marten/ledger/suites.tsv).
The script then reads what each fact uses (the async daemon, archiving, DCB tags, the query model and so on: FEATURES
below) and moves the fact to the latest node, in the order of docs/marten/ledger/nodes.tsv, that provides something it
uses. docs/marten/ledger/facts.tsv holds the exceptions. Those files, and the fixture axes and capability notes beside
them, are described in docs/marten/ledger/README.md.

A suite that JasperFx added after the pinned release, and that a node ports all the same, is a line of
docs/marten/ledger/ahead.tsv: its facts are read from the tag that line names (git show, nothing is checked out) and
listed in a section of their own. The pin and the counts above do not move.

--check exits 1 when a fact has no state, a ledger line matches nothing or names an unknown node, a ported fact's
"waits" marker names an unknown node, or the fixture has an axis with no line. --audit prints, for every fact that
left its suite's node, the source line that moved it: read it before trusting a new JasperFx release's ledger.
"""
import csv, glob, os, re, subprocess, sys
from collections import Counter, defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LEDGER_DIR = os.path.join(ROOT, "docs", "marten", "ledger")
OUTPUT = os.path.join(ROOT, "docs", "marten", "COMPLIANCE_LEDGER.md")
SUITE_ROOTS = ("EventStoreComplianceSuite", "DocumentStorageComplianceSuite", "LinqComplianceSuite")

# feature -> (the node that provides it, what the ledger calls it, the C# that shows a fact uses it).
# "event:" and "doc:" limit a feature to suites on the event-store or the document fixture.
FEATURES = [
    ("live-aggregation", "aggregation-live-inline", "live aggregation",
     r"AggregateStreamAsync|AggregateStreamToLastKnown"),
    ("inline-snapshot", "aggregation-live-inline", "an inline snapshot", r"SnapshotLifecycle\.Inline"),
    ("fetch", "fetch-for-writing", "the fetch-for-writing family",
     r"\bFetchForWriting(?!ByTags)|FetchForExclusiveWriting|FetchManyForWriting|\bFetchLatest|ProjectLatest|"
     r"WriteToAggregate|WriteExclusivelyToAggregate"),
    ("event:event-tenancy", "event-conjoined-tenancy", "conjoined event tenancy",
     r"ConjoinedEventTenancy\s*=\s*true|\bForTenant\(|\bOpenSession\(\s*(?:Tenant\w*|\"[^\"]*\"|ComplianceTenants\.\w+)\s*\)|"
     r"OpenReadOnlyEventStore\(\s*[^)\s]|QueryStreamStates\(\s*[^)\s]|QueryStreamStatesForAllTenants|"
     r"TenantId\s*=(?!=)"),
    ("dcb-tags", "dcb-core", "DCB tags",
     r"RegisterTagType|RegisterStreamIdentityTagType|\bTagWith|TagEventsBy|AutoDiscoverTagTypes|\.WithTag\(|"
     r"AppendTaggedEventAsync|EventTagQuery|TagValues|TagConditions"),
    ("tag-query", "dcb-core", "a tag query or a boundary fetch",
     r"FetchForWritingByTags|QueryByTags|AggregateByTags|EventsExist|FetchTagValuesAsync|IncludeTags"),
    ("doc:doc-tenancy", "documents-versioning-metadata", "conjoined document tenancy",
     r"LightweightSession\(\s*[^)\s]|\bQuerySession\(\s*[^)\s]|ConjoinedTenancy|MultiTenanted"),
    ("doc-write", "documents-core", "a document written through the session",
     r"\bStoreDocument\(|\.Store\(|\.StoreObjects\(|\.Insert\(new|\.DeleteWhere"),
    ("doc-query", "query-where-order", "the document query model",
     r"\.Query<\w[\w<>, ]*>\(|\bQueryAsync<|\bShouldMatchLinqToObjects|\bShouldBeRefusedAsync|DeleteWhere|"
     r"UndoDeleteWhere|HardDeleteWhere"),
    ("event-linq", "event-linq-queries", "an event queryable",
     r"QueryRawEventsAsync|QueryStreamStates|QueryEventData|AggregateEventsToAsync|AggregateEventsToManyAsync"),
    ("projection", "inline-projections", "a projection other than a single-stream snapshot", r"\bAddProjection\("),
    ("async", "daemon-core", "the async daemon",
     r"StartDaemonAsync|StartCoordinatorHostAsync|WaitForNonStaleProjectionDataAsync|Lifecycle\.Async\b|"
     r"WaitForProjectionsAsync|RunProjectionScenarioAsync|CreateProjectionScenario"),
    ("skipping", "daemon-errors", "event skipping", r"MarkEventsAsSkippedAsync|EnableEventSkipping"),
    ("rebuild", "rebuilds", "a projection rebuild",
     r"RebuildProjectionAsync|RebuildSingleStreamAsync|RebuildSingleTagAsync|PrepareForRebuildsAsync"),
    ("subscription", "subscriptions-side-effects", "a subscription", r"(?<!Tracker)\.Subscribe\("),
    ("side-effects", "subscriptions-side-effects", "projection side effects", r"UseMessageOutbox|RaiseSideEffects"),
    ("composite", "subscriptions-side-effects", "a composite projection", r"AddCompositeProjection"),
    ("tag-predicates", "dcb-queries-projections", "the has-tag operator or assignTagWhere",
     r"HasTagFilter|AssignTagWhere"),
    ("tag-projection", "dcb-queries-projections", "a tag-identified projection", r"AddSingleTagProjection"),
    ("natural-key", "natural-keys", "natural keys", r"NaturalKey"),
    ("archiving", "stream-lifecycle", "stream archiving", r"\bArchiveStream\(|UnArchiveStream\(|new Archived\("),
    ("tombstone", "stream-lifecycle", "stream tombstoning", r"TombstoneStream"),
    ("compacting", "stream-lifecycle", "stream compacting", r"CompactStream"),
    ("masking", "stream-lifecycle", "event data masking", r"ApplyEventDataMaskingAsync|AddMaskingRule"),
    ("upcasting", "stream-lifecycle", "upcasting", r"\.Upcast\("),
    ("event:multi-database", "partitioning-tenancy", "tenant databases or tenant partitions",
     r"AssignTenantToDatabase|TenantPartitionedEvents\s*=\s*true"),
    ("event:explorer", "diagnostics-explorer", "the event store explorer",
     r"GetRecentStreamsAsync|GetStreamMetadataAsync|EventStore\.ReadStreamAsync\("),
    ("binary", "binary-serialization", "binary serialization", r"BinarySerializer"),
]
ASYNC_ROW = re.compile(r"InlineData\([^)]*Lifecycle\.Async\b")

CLASS = re.compile(r"(?:^|\n)[ \t]*(?:(?:public|internal|private|protected)[ \t]+)"
                   r"(?:(?:sealed|abstract|partial|static)[ \t]+)*class[ \t]+(\w+)")
MEMBER = re.compile(r"^[ \t]*(?:(?:public|private|protected|internal|static|async|override|virtual|abstract|sealed|new|"
                    r"readonly)[ \t]+)+([\w<>\[\]?,.() ]+?)[ \t]+(\w+)(?:<[^>\n(]+>)?\s*(\(|=>|=|\{|;)", re.M)
TEST_ATTR = re.compile(r"^[ \t]*\[(Fact|Theory)\b", re.M)
REQUIRES = re.compile(r"\[RequiresCapability\((?:nameof\([\w<>,. ]*?\.)?\"?(\w+)\"?\)?\)\]")
JVM_METHOD = re.compile(r"fun\s+`?([A-Za-z_][A-Za-z0-9_]*)`?\s*\(|\bvoid\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(")
JVM_CLASS = re.compile(r"\bclass\s+(\w+)")
AXIS = re.compile(r"public\s+virtual\s+[\w?<>.]+\s+(\w+Axis)\b")
WAITS = re.compile(r"//\s*compliance-ledger:\s*waits\s+([\w-]+)\s*:?\s*(.*)")


def blank(text):
    return "".join(ch if ch == "\n" else " " for ch in text)


def strip(src):
    """The source with comments and the contents of string and char literals blanked, offsets unchanged."""
    out, i, n = [], 0, len(src)
    while i < n:
        two = src[i:i + 2]
        if two == "//":
            j = src.find("\n", i)
            j = n if j < 0 else j
        elif two == "/*":
            j = src.find("*/", i + 2)
            j = n if j < 0 else j + 2
        elif re.match(r'\$*"""', src[i:i + 6]):
            start = src.find('"""', i)
            j = src.find('"""', start + 3)
            j = n if j < 0 else j + 3
        elif re.match(r'[@$]{0,2}"', src[i:i + 3]):
            head = re.match(r'[@$]*"', src[i:]).group(0)
            j = i + len(head)
            while j < n:
                if "@" in head:
                    if src[j] == '"':
                        if src[j + 1:j + 2] != '"':
                            break
                        j += 1
                elif src[j] == "\\":
                    j += 1
                elif src[j] in '"\n':
                    break
                j += 1
            j += 1
            out.append('"' + blank(src[i + 1:j - 1]) + '"')
            i = j
            continue
        elif src[i] == "'" and re.match(r"'(\\.|[^\\'\n])'", src[i:i + 4]):
            j = i + len(re.match(r"'(\\.|[^\\'\n])'", src[i:i + 4]).group(0))
        else:
            out.append(src[i])
            i += 1
            continue
        out.append(blank(src[i:j]))
        i = j
    return "".join(out)


def block_end(clean, k):
    """The offset that ends the declaration whose body starts at or after k: a brace block or an expression."""
    while clean[k] not in "{;" and clean[k:k + 2] != "=>":
        k += 1
    depth, e = 0, k
    if clean[k] == "{":
        while True:
            depth += {"{": 1, "}": -1}.get(clean[e], 0)
            if depth == 0:
                return e
            e += 1
    while e < len(clean) - 1 and not (clean[e] == ";" and depth == 0):
        depth += {"(": 1, "{": 1, "[": 1, ")": -1, "}": -1, "]": -1}.get(clean[e], 0)
        e += 1
    return e


class Suite:
    """One C# file: its classes, the members a fact can reach, and its facts."""

    def __init__(self, path):
        self.name = os.path.basename(path)[:-3]
        self.src = open(path, encoding="utf-8").read()
        self.clean = clean = strip(self.src)
        self.classes = {}  # name -> dict(base, requires, start, end)
        for m in CLASS.finditer(clean):
            head_end = m.end()
            while clean[head_end] not in "{;":
                head_end += 1
            base = re.search(r":\s*(\w+)", clean[m.end():head_end])
            before = self.src[max(0, m.start() - 400):m.start() + 1]
            req = REQUIRES.search(before.rsplit("}", 1)[-1])
            end = block_end(clean, head_end) if clean[head_end] == "{" else head_end
            known = self.classes.get(m.group(1))
            self.classes[m.group(1)] = dict(base=base.group(1) if base else (known or {}).get("base"),
                                           requires=req.group(1) if req else None, start=m.start(), end=end)
        self.members = []  # (class, name, text, is fact)
        self.facts = []
        fact_spans = []
        for m in TEST_ATTR.finditer(clean):
            sig = MEMBER.search(clean, m.end())
            while clean[sig.start():sig.end()].lstrip().startswith("["):
                sig = MEMBER.search(clean, sig.end())
            end = block_end(clean, sig.end() - len(sig.group(3)))
            attrs = self.src[m.start():sig.start()]
            fact_spans.append((m.start(), end))
            self.facts.append(dict(suite=self.name, cls=self.class_at(m.start()), name=sig.group(2),
                                   theory=m.group(1) == "Theory", rows=len(re.findall(r"\[(?:InlineData|MemberData)", attrs)),
                                   async_row=bool(ASYNC_ROW.search(attrs)) and len(re.findall(r"\[InlineData", attrs)) > 1,
                                   body=clean[sig.start():end + 1]))
        for m in MEMBER.finditer(clean):
            kind = m.group(1).strip().split(" ")[-1]
            if kind in ("class", "record", "struct", "interface", "enum", "return", "await", "new", "using", "event"):
                continue
            if any(a <= m.start() <= b for a, b in fact_spans):
                continue
            end = m.end() if m.group(3) == ";" else block_end(clean, m.end() - len(m.group(3)))
            self.members.append((self.class_at(m.start()), m.group(2), clean[m.start():end + 1]))

    def class_at(self, offset):
        inside = [(c["start"], n) for n, c in self.classes.items() if c["start"] <= offset <= c["end"]]
        return max(inside)[1] if inside else None

    def chain(self, cls, classes):
        out = []
        while cls in classes and cls not in out:
            out.append(cls)
            cls = classes[cls]["base"]
        return out, cls

    def is_suite(self, cls, classes):
        return self.chain(cls, classes)[1] in SUITE_ROOTS

    def leaves(self, cls, classes):
        below = [n for n in classes if n != cls and cls in self.chain(n, classes)[0]]
        leaves = [n for n in below if not any(o != n and n in self.chain(o, classes)[0] for o in below)]
        return sorted(leaves, key=lambda n: classes[n]["start"]) or [cls]


def read_suites(jasperfx):
    folder = os.path.join(jasperfx, "src", "JasperFx.Events.ComplianceTests", "Suites")
    files = sorted(glob.glob(os.path.join(folder, "*.cs")))
    if not files:
        sys.exit(f"no suites under {folder}: pass the root of a JasperFx/jasperfx checkout")
    suites = [Suite(f) for f in files]
    version = "unknown"
    props = os.path.join(jasperfx, "Directory.Build.props")
    if os.path.exists(props):
        m = re.search(r"<JasperFxVersion>([^<]+)<", open(props, encoding="utf-8").read())
        version = m.group(1) if m else version
    axes = set()
    for f in glob.glob(os.path.join(os.path.dirname(folder), "*.cs")):
        axes |= set(AXIS.findall(strip(open(f, encoding="utf-8").read())))
    return suites, version, axes


def analyse(suites):
    """Every fact with what it uses, per leaf class it runs under."""
    by_stem = defaultdict(list)
    for s in suites:
        by_stem[s.name.split(".")[0]].append(s)
    compiled = [(key, node, label, re.compile(rx)) for key, node, label, rx in FEATURES]
    facts = []
    for s in suites:
        family = by_stem[s.name.split(".")[0]]  # a partial class's other files
        classes = {}
        for f in family:
            for n, c in f.classes.items():
                classes[n] = dict(c, base=c["base"] or classes.get(n, {}).get("base"))
        members = [m for f in family for m in f.members]
        document_side = any(s.chain(c, classes)[1] in SUITE_ROOTS[1:] for c in classes)

        def used(text, name=""):
            found = {}
            if "tenant" in name:  # a helper that opens a tenant's session hides the tenant from the patterns
                found["doc-tenancy" if document_side else "event-tenancy"] = (
                    "documents-versioning-metadata" if document_side else "event-conjoined-tenancy",
                    "conjoined document tenancy" if document_side else "conjoined event tenancy", "(the fact's name)")
            for key, node, label, rx in compiled:
                side, _, plain = key.rpartition(":")
                if (side == "event" and document_side) or (side == "doc" and not document_side):
                    continue
                m = rx.search(text)
                if m:
                    line = text[text.rfind("\n", 0, m.start()) + 1:text.find("\n", m.end())]
                    found[plain] = (node, label, " ".join(line.split())[:140])
            return found

        def reach(text, scope, seen):
            parts = [text]
            for name in set(re.findall(r"\b[A-Za-z_]\w*\b", text)) - seen:
                bodies = [t for c, n, t in members if n == name and (c in scope or not s.is_suite(c, classes))]
                if bodies:
                    seen.add(name)
                    parts += [reach(b, scope, seen) for b in bodies]
            return "\n".join(parts)

        for fact in s.facts:
            cells = []
            for leaf in s.leaves(fact["cls"], classes):
                chain = s.chain(leaf, classes)[0]
                below = chain[:chain.index(fact["cls"])] if fact["cls"] in chain else []
                text = reach(fact["body"], set(chain), {fact["name"], "Configuration"})
                text += "\n" + "\n".join(t for c, n, t in members if c in below)
                gates = set(re.findall(r"\bSupports\w+", text))
                gates |= {classes[c]["requires"] for c in chain if classes[c]["requires"]}
                cells.append(dict(leaf=leaf, uses=used(text, fact["name"]), gates=gates))
            config = reach("Configuration", set(s.chain(fact["cls"], classes)[0]), {fact["name"]})
            facts.append(dict(fact, cells=cells, config=used(config)))
    return facts


def read_tsv(name, width):
    rows = []
    path = os.path.join(LEDGER_DIR, name)
    for n, row in enumerate(csv.reader(open(path, encoding="utf-8"), delimiter="\t", quoting=csv.QUOTE_NONE), 1):
        if not row or not row[0].strip() or row[0].startswith("#"):
            continue
        if len(row) < width:
            sys.exit(f"{path}:{n}: expected {width} tab-separated fields, got {len(row)}")
        rows.append([x.strip() for x in row[:width]] + [f"{name}:{n}"])
    return rows


def jvm_tests():
    """class name -> {method name: (file, waits markers)}, and every test class name, from this repository."""
    methods, classes = defaultdict(dict), set()
    for f in glob.glob(os.path.join(ROOT, "*", "src", "test", "**", "*.*"), recursive=True):
        if not f.endswith((".kt", ".java")):
            continue
        text = open(f, encoding="utf-8").read()
        names = set(JVM_CLASS.findall(text))
        classes |= names
        for m in JVM_METHOD.finditer(text):
            above = []  # the comments and annotations directly over the method
            for line in reversed(text[:m.start()].split("\n")[:-1]):
                if not line.strip().startswith(("//", "@", "*", "/*")):
                    break
                above.append(line)
            waits = [w.groups() for line in reversed(above) for w in WAITS.finditer(line)]
            for c in names:
                methods[c][m.group(1) or m.group(2)] = (os.path.relpath(f, ROOT), waits)
    return methods, classes


AHEAD_FACT = re.compile(r"\[(?:Fact|Theory)[^\]]*\](?:\s*\[[^\]]*\])*\s*public\s+(?:async\s+)?[\w<>.]+\s+(\w+)\s*\(")


def read_ahead(jasperfx, methods, nodes, problems):
    """The suites of ahead.tsv: each one's facts at the tag its line names, and whether this repository ports them."""
    ahead = []
    if not os.path.exists(os.path.join(LEDGER_DIR, "ahead.tsv")):
        return ahead
    for suite, tag, node, note, where in read_tsv("ahead.tsv", 4):
        if node not in nodes:
            problems.append(f"{where}: unknown node {node}")
        path = f"src/JasperFx.Events.ComplianceTests/Suites/{suite}.cs"
        shown = subprocess.run(["git", "-C", jasperfx, "show", f"{tag}:{path}"], capture_output=True, text=True)
        if shown.returncode != 0:
            problems.append(f"{where}: {path} cannot be read at {tag} in the JasperFx checkout (is the tag fetched?)")
            continue
        facts = AHEAD_FACT.findall(shown.stdout)
        ported = methods.get(suite, {})
        rows = [(name, ported[name][0] if name in ported else None) for name in facts]
        problems += [f"{where}: {suite}.{name} at {tag} is not ported" for name, file in rows if file is None]
        if not facts:
            problems.append(f"{where}: no fact found in {path} at {tag}")
        ahead.append(dict(suite=suite, tag=tag, node=node, note=note, rows=rows))
    return ahead


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) != 1:
        sys.exit(__doc__)
    suites, version, axis_members = read_suites(args[0])
    facts = analyse(suites)
    problems = []

    nodes, order = {}, []
    for node, issue, depends, title, where in read_tsv("nodes.tsv", 4):
        nodes[node] = dict(issue=issue, depends=[d for d in depends.split(",") if d and d != "-"], title=title)
        order.append(node)
    for node, n in nodes.items():
        problems += [f"nodes.tsv: {node} depends on unknown node {d}" for d in n["depends"] if d not in nodes]
        problems += [f"nodes.tsv: {node} is listed before {d}, which it depends on" for d in n["depends"]
                     if d in nodes and order.index(d) > order.index(node)]

    def upstream(node, seen=None):
        seen = set() if seen is None else seen
        for d in nodes[node]["depends"]:
            if d in nodes and d not in seen:
                seen.add(d)
                upstream(d, seen)
        return seen

    def link(node):
        issue = nodes.get(node, {}).get("issue", "")
        return f"`{node}`" + (f" ([#{issue}](https://github.com/JasperFx/CritterStackOnTheJVM/issues/{issue}))"
                              if issue and issue != "-" else "")

    suite_node, used_lines = {}, set()
    for suite, node, plan_node, note, where in read_tsv("suites.tsv", 4):
        suite_node[suite] = dict(node=node, plan=plan_node if plan_node not in ("", "-") else node, note=note, where=where)
        problems += [f"{where}: unknown node {x}" for x in (node, suite_node[suite]["plan"]) if x not in nodes]
    overrides = {}
    for suite, fact, status, owner, detail, where in read_tsv("facts.tsv", 5):
        if status not in ("deferred", "out-of-scope", "adapted", "keep", "note"):
            sys.exit(f"{where}: status must be deferred, keep, note, out-of-scope or adapted, not {status!r}")
        if status == "deferred" and owner not in nodes:
            problems.append(f"{where}: unknown node {owner}")
        overrides[(suite, fact)] = (status, owner, detail, where)
    capabilities = {c: (note, where) for c, note, where in read_tsv("capabilities.tsv", 2)}
    axes = read_tsv("axes.tsv", 5)
    for axis, value, state, owner, note, where in axes:
        if axis != "-" and axis not in axis_members:
            problems.append(f"{where}: the fixture has no axis member {axis}")
        if state not in ("deferred", "out-of-scope", "runs"):
            sys.exit(f"{where}: state must be runs, deferred or out-of-scope, not {state!r}")
        if state == "deferred" and owner not in nodes:
            problems.append(f"{where}: unknown node {owner}")
    problems += [f"axes.tsv: the fixture's {a} has no line" for a in sorted(axis_members - {a[0] for a in axes})]

    methods, jvm_classes = jvm_tests()
    rank = {n: i for i, n in enumerate(order)}
    rows, moved, order_only = [], [], defaultdict(set)

    def settle(home, uses):
        """The latest node among the suite's and the ones that provide what the fact uses, and why it moved."""
        owner, why = home, []
        for key, (node, label, line) in sorted(uses.items(), key=lambda kv: rank.get(kv[1][0], -1)):
            if node in nodes and node != home and node not in upstream(home):
                why.append((node, label, line))
                if rank[node] > rank[owner]:
                    owner = node
        return owner, why

    for fact in facts:
        suite = fact["suite"]
        row = dict(fact, state="UNACCOUNTED", owner="", detail="", notes=[], why=[])
        rows.append(row)
        if fact["theory"]:
            row["notes"].append(f"theory, {fact['rows']} rows" if fact["rows"] else "theory")
        if suite not in suite_node or suite_node[suite]["node"] not in nodes:
            continue
        home = suite_node[suite]["node"]
        used_lines.add(suite_node[suite]["where"])
        cells = [dict(c, **dict(zip(("owner", "why"), settle(home, c["uses"])))) for c in fact["cells"]]
        first = min(cells, key=lambda c: rank[c["owner"]])
        hit = overrides.get((suite, fact["name"])) or overrides.get((suite, "*"))
        if hit:
            used_lines.add(hit[3])
        if hit and hit[0] in ("deferred", "keep"):
            first = dict(first, owner=hit[1] if hit[0] == "deferred" else home, why=[], said=hit[2])
            cells = [dict(c, owner=first["owner"], why=[]) if c["owner"] == cells[0]["owner"] else c for c in cells]
        gates = sorted(set.intersection(*[c["gates"] for c in cells]))
        if gates:
            row["notes"].append("gated by " + ", ".join(f"`{g}`" for g in gates))
        for g in gates:
            if g in capabilities:
                row["notes"].append(capabilities[g][0])
                used_lines.add(capabilities[g][1])
        if hit and hit[0] == "note":
            row["notes"].append(" ".join(x for x in hit[1:3] if x and x != "-"))
        waiting = []
        for c in cells:
            if rank[c["owner"]] > rank[first["owner"]]:
                waiting.append((c["leaf"], c["owner"], c["why"]))
        if fact["async_row"] and "async" not in first["uses"]:
            waiting.append(("its Async row", "daemon-core", []))
        elif fact["async_row"] and first["owner"] != home and all(w[0] == "daemon-core" for w in first["why"]) \
                and not (hit and hit[0] in ("deferred", "keep")):
            # only the Async row needs the daemon: the other rows stay with the suite's node
            first = dict(first, owner=home, why=[])
            waiting.append(("its Async row", "daemon-core", []))
        row.update(owner=first["owner"], why=first["why"], home=home)
        declared = methods.get(fact["cls"], {}).get(fact["name"]) or methods.get(suite, {}).get(fact["name"])
        if hit and hit[0] == "out-of-scope":
            row.update(state="out of scope", detail=hit[1] + (" " + hit[2] if hit[2] else ""))
        elif hit and hit[0] == "adapted":
            row.update(state="adapted", detail=hit[1] + (" " + hit[2] if hit[2] else ""))
        elif declared:
            row.update(state="ported", detail=declared[0])
            leaves = [c["leaf"] for c in cells if c["leaf"] != fact["cls"] and c["leaf"] not in jvm_classes]
            row["notes"] += [f"not yet under `{leaf}`" for leaf in leaves]
            for node, text in declared[1]:
                row["notes"].append(f"waits for {link(node)}" + (f": {text}" if text else ""))
                if node not in nodes:
                    problems.append(f"{declared[0]}: {fact['name']} waits for unknown node {node}")
        else:
            row["state"] = "deferred"
            if first.get("said"):
                row["notes"].append(first["said"])
            for node, label, line in first["why"]:
                if node != first["owner"] and node not in upstream(first["owner"]):
                    order_only[(first["owner"], node)].add(f"{suite}.{fact['name']}: {line}")
            if first["owner"] != home:
                moved.append(row)
            if first["owner"] != home and first["why"]:
                row["notes"].append("uses " + ", ".join(dict.fromkeys(label for _, label, _ in first["why"])))
            for what, node, why in waiting:
                what = what if what.startswith("its ") else f"`{what}`"
                row["notes"].append(f"{what} waits for {link(node)}")
    for suite, s in suite_node.items():
        if s["where"] not in used_lines:
            problems.append(f"{s['where']}: no suite named {suite}")
    for (suite, fact), o in overrides.items():
        if o[3] not in used_lines:
            problems.append(f"{o[3]}: no fact {suite}.{fact}")
    problems += [f"{where}: no fact is gated by {c}" for c, (_, where) in capabilities.items() if where not in used_lines]
    problems += [f"{r['suite']}.{r['name']}: no state (add the suite to suites.tsv)" for r in rows if r["state"] == "UNACCOUNTED"]

    ahead = read_ahead(args[0], methods, nodes, problems)
    write(rows, suites, version, nodes, order, suite_node, link, order_only, upstream, axes, ahead)
    states = Counter(r["state"] for r in rows)
    print(f"JasperFx {version}: {len(suites)} suites, {len(rows)} facts: " + ", ".join(f"{k} {v}" for k, v in sorted(states.items())))
    for a in ahead:
        print(f"ahead of the pin, {a['suite']} at {a['tag']}: {len(a['rows'])} facts, {sum(1 for _, f in a['rows'] if f)} ported")
    print(f"{len(moved)} deferred facts left their suite's node; {len(order_only)} orderings the plan has no edge for")
    if "--audit" in sys.argv:
        for r in moved:
            print(f"{r['suite']}.{r['name']}: {r['home']} -> {r['owner']}")
            for node, label, line in r["why"]:
                print(f"    {label} ({node}): {line}")
        for (owner, node), names in sorted(order_only.items()):
            print(f"{owner} has no edge to {node}:")
            for name in sorted(names):
                print(f"    {name}")
    for p in problems:
        print("PROBLEM", p)
    if "--check" in sys.argv and problems:
        sys.exit(1)


def write(rows, suites, version, nodes, order, suite_node, link, order_only, upstream, axes, ahead=()):
    out = ["# Compliance ledger", "",
           f"Every fact in JasperFx.Events.ComplianceTests at JasperFx {version} ({len(suites)} suites, {len(rows)} facts),",
           "and its state on the JVM. Generated by `tools/compliance_ledger.py` from the C# suites and this repository's",
           "tests; edit `docs/marten/ledger/*.tsv`, not this file. A theory counts once. The conventions for porting a",
           "suite are in [COMPLIANCE_PORTING.md](COMPLIANCE_PORTING.md).", "",
           "- **ported**: a JUnit method of the same name exists in a test class named after the C# class.",
           "- **deferred**: not ported yet. The owner is the build-plan node that ports it (and its issue, once filed).",
           "- **out of scope**: never ported, with the reason.",
           "- **adapted**: covered by a JVM test under another name.", "",
           "A suite belongs to a node. A fact leaves its suite's node when it uses something a later node provides (its",
           "row then says what), so a node's count below is what it really has to port.", ""]
    states = ["ported", "adapted", "deferred", "out of scope", "UNACCOUNTED"]
    by_node = defaultdict(Counter)
    plan_count = Counter()
    for r in rows:
        by_node[r["owner"] or "-"][r["state"]] += 1
        if r["suite"] in suite_node:
            plan_count[suite_node[r["suite"]]["plan"]] += 1
    total = Counter(r["state"] for r in rows)
    out += ["## By node", "", "| Node | Plan assigned | Ported | Adapted | Deferred | Out of scope | Owns |", "|---|---|---|---|---|---|---|"]
    for node in order:
        c = by_node.get(node, Counter())
        if not sum(c.values()) and not plan_count[node]:
            continue
        out.append(f"| {link(node)} | {plan_count[node]} | {c['ported']} | {c['adapted']} | {c['deferred']} | {c['out of scope']} | {sum(c.values())} |")
    out.append(f"| **Total** | {sum(plan_count.values())} | {total['ported']} | {total['adapted']} | {total['deferred']} | {total['out of scope']} | {len(rows)} |")
    if total["UNACCOUNTED"]:
        out += ["", f"**{total['UNACCOUNTED']} facts have no state.**"]

    out += ["", "## Suites whose facts are not all on the plan's node", "",
            "| Suite | Plan's node | Facts | Where the ledger puts them |", "|---|---|---|---|"]
    by_suite = defaultdict(list)
    for r in rows:
        by_suite[r["suite"]].append(r)
    for suite in sorted(by_suite):
        if suite not in suite_node:
            continue
        plan = suite_node[suite]["plan"]
        owners = Counter(r["owner"] if r["state"] != "out of scope" else "out of scope" for r in by_suite[suite])
        if set(owners) != {plan}:
            spread = ", ".join((f"`{n}`" if n in nodes else n) + f" {c}" for n, c in sorted(owners.items(), key=lambda kv: -kv[1]))
            out.append(f"| `{suite}` | `{plan}` | {len(by_suite[suite])} | {spread} |")

    if order_only:
        out += ["", "## Orderings the plan has no edge for", "",
                "A fact here is owned by a node that does not depend, directly or through other nodes, on a node that",
                "provides something the fact uses. The plan's milestone order covers each today; an edge would make it",
                "hold if the order changes.", "", "| Owner | Also needs | Facts |", "|---|---|---|"]
        for (owner, node), names in sorted(order_only.items(), key=lambda kv: (order.index(kv[0][0]), order.index(kv[0][1]))):
            out.append(f"| `{owner}` | `{node}` | {len(names)} |")

    out += ["", "## Fixture axes", "",
            "An axis runs existing suites a second time under another store configuration and adds no fact, so it",
            "has no row below. The owner's scope decisions that are axes, or that no shared fact tests, are here.", "",
            "| Axis | Value | State | Owner or reason | Notes |", "|---|---|---|---|---|"]
    for axis, value, state, owner, note, _ in axes:
        out.append(f"| {'' if axis == '-' else f'`{axis}`'} | {value} | {state.replace('-', ' ')} | {link(owner) if state == 'deferred' else owner} | {note} |")

    for suite in sorted(by_suite):
        facts = by_suite[suite]
        s = suite_node.get(suite, {})
        head = f"## {suite}"
        out += ["", head, ""]
        if s:
            line = f"Node: {link(s['node'])}."
            if s["plan"] != s["node"]:
                line += f" The plan assigned it to `{s['plan']}`."
            if s["note"]:
                line += " " + s["note"]
            config = {label: node for node, label, _ in facts[0]["config"].values()
                      if node in nodes and node != s["node"] and node not in upstream(s["node"])}
            if config:
                line += " Its shared configuration also registers " + ", ".join(
                    f"{label} (`{node}`)" for label, node in sorted(config.items())) + \
                    ": register only what the ported facts use."
            out += [line, ""]
        out += ["| Fact | State | Owner, where or why | Notes |", "|---|---|---|---|"]
        for r in facts:
            name = f"`{r['name']}`" + (f" (in `{r['cls']}`)" if r["cls"] != suite.split(".")[0] else "")
            where = link(r["owner"]) if r["state"] == "deferred" else r["detail"].replace("|", "/")
            out.append(f"| {name} | {r['state']} | {where} | {'; '.join(n.rstrip('.') for n in r['notes']).replace('|', '/')} |")
    if ahead:
        out += ["", "## Suites ported ahead of the pin", "",
                f"These suites are not in JasperFx {version}, the release every count above is taken at. Each was added by a",
                "later release and is ported at the tag named here; the pin and the counts above do not move with them.",
                "The lines are in `docs/marten/ledger/ahead.tsv`."]
        for a in ahead:
            done = sum(1 for _, f in a["rows"] if f)
            out += ["", f"### {a['suite']}", "",
                    f"At JasperFx tag `{a['tag']}`: {len(a['rows'])} facts, {done} ported. Node: {link(a['node'])}. {a['note']}".rstrip(), "",
                    "| Fact | State | Where |", "|---|---|---|"]
            out += [f"| `{name}` | {'ported' if f else 'not ported'} | {f'`{f}`' if f else ''} |" for name, f in a["rows"]]
    os.makedirs(os.path.dirname(OUTPUT), exist_ok=True)
    open(OUTPUT, "w", encoding="utf-8").write("\n".join(out) + "\n")


if __name__ == "__main__":
    main()
