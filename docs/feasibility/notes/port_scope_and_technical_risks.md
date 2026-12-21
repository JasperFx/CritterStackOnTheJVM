# Port scope and principal technical risks: Marten storage on Kotlin/JVM (as of 2026-11-25)

**How every local number was measured (applies to all tables below).**

- Snapshots read (read-only; no builds, no git state changes). The primary checkouts of Marten, Polecat and Fisher were far behind their remotes (`git -C <repo> rev-list --count HEAD..origin/HEAD` gave 492, 454 and 108), so the counts use existing local worktrees that sit on the release commits:
  - Marten `10.0.0-rc.3`: `marten` (commit `9a236db13`, equal to `origin/master`)
  - Polecat `6.0.0-rc.3` bump branch: `polecat` (`a5f6698`)
  - Fisher `2.0.0-rc.3`: `fisher` (`f42b8fc`, equal to `origin/HEAD`)
  - JasperFx `3.15.1`: `jasperfx` (3 commits behind origin's 3.16)
  - Weasel `10.0.0-rc.1` branch: `weasel` (11 commits behind origin)
  - Wolverine `7.0.0-rc.1` branch: `wolverine`
- **Files** = `find <dir> -name '*.cs' -not -path '*/bin/*' -not -path '*/obj/*' -not -path '*/Generated/*' -not -name '*.g.cs' | wc -l`.
- **Lines** = the same file set piped through `cat | awk`, counting every line. **Code lines** = lines that are not blank and do not start with `//` after trimming (so `///` XML doc comments are excluded too; block comments are not detected).
- **Tests** = `grep -rEc '^\s*\[(Fact|Theory)'` summed per project. This counts test methods, not executed cases: a `[Theory]` with ten rows counts once, and a compliance suite enrolled by an empty subclass counts zero in the enrolling project.
- Mechanism counts = `grep -rlE` (files) and `grep -rE | wc -l` (hits) over `*.cs`, excluding `bin`/`obj`.

---

## 1. Size by subsystem (Marten, its mandatory dependencies, and the test suites)

### Takeaway
`src/Marten` is about 124K lines (79K code lines) in 913 files, but it cannot run without roughly another 100K lines of JasperFx.Events, Weasel and JasperFx core, so the real closure to port is on the order of 150K code lines, specified by about 7,100 Marten test methods (245K lines in the nine main suites) plus 944 shared compliance facts. The LINQ provider and the event store (with its daemon, most of which lives in JasperFx.Events) are the two largest blocks.

### Cited Findings

**Table 1. `src/Marten` by subsystem (Marten 10.0.0-rc.3)**

| Subsystem | Path(s) under `src/Marten/` | Files | Lines | Code lines |
|---|---|---:|---:|---:|
| Event store and projections (without daemon) | `Events/` minus `Events/Daemon/` | 200 | 28,472 | 18,033 |
| Async daemon, Marten half (high-water, progression, batches) | `Events/Daemon/` | 31 | 6,682 | 4,438 |
| PostgreSQL event-storage dialect adapter | `EventStorage/` | 7 | 1,376 | 719 |
| LINQ provider | `Linq/` | 264 | 27,231 | 19,493 |
| Compiled queries | `Internal/CompiledQueries/` | 21 | 2,576 | 1,766 |
| Batched queries | `Services/BatchQuerying/` | 16 | 2,093 | 1,253 |
| Sessions / unit of work | `Internal/Sessions/` | 43 | 6,528 | 4,576 |
| Document storage, operations, closed-shape storage | rest of `Internal/` | 48 | 5,480 | 3,811 |
| Schema / DDL mapping, identity, indexes | `Schema/` (+ 532 lines of `.sql` in `Schema/SQL/*.sql` and `Schema/SchemaObjects.sql`) | 78 | 6,333 | 4,010 |
| Databases and multi-tenancy strategies | `Storage/` | 56 | 10,512 | 6,992 |
| Serialization, retries, other services | `Services/` minus `BatchQuerying` | 30 | 4,167 | 2,287 |
| Patching (client side; the work is in `mt_jsonb_*` SQL functions) | `Patching/` | 3 | 753 | 540 |
| Subscriptions (thin; the rest is in JasperFx.Events) | `Subscriptions/` | 3 | 92 | 58 |
| Public API and configuration (`StoreOptions`, `DocumentStore*`, `MartenRegistry`, DI extensions, diagnostics, event explorer) | 61 top-level `*.cs` | 61 | 18,300 | not measured |
| Other (`Exceptions`, `Util`, `TimescaleDB`, `Pagination`, `Metadata`, `Sessions`, `Properties`) | | 52 | 3,349 | 2,065 |
| **Total** | `src/Marten` | **913** | **123,944** | **79,415** |

- Sub-breakdown of `Events/` (lines): `Fetching/` 4,742 (FetchForWriting plans), `Projections/` 3,328, `Schema/` 2,546, `Operations/` 2,485, `Dcb/` 1,343, `Querying/` 825, `Rewriting/` 731, `Archiving/` 680, `TenantPartitioning/` 485, 50 direct files 10,468 (including `EventGraph*.cs` 1,744). Source: per-directory counts over `marten/src/Marten/Events/`.
- Sub-breakdown of `Linq/` (lines): `Parsing/` 9,207 (of which `Parsing/Methods/` 1,983 and `Parsing/Operators/` 1,305), `Members/` 5,624, `SqlGeneration/` 5,130, 20 direct files 3,778, `QueryHandlers/` 1,105, `Includes/` 845, `CursorPaging/` 606, `SoftDeletes/` 363. Three more LINQ API files sit at top level: `QueryableExtensions.cs` (1,002), `LinqExtensions.cs` (354), `LinqParsing.cs` (175). Source: `marten/src/Marten/Linq/`.
- "Codegen" is almost gone from Marten itself: `Internal/CodeGeneration/` is 4 files / 185 lines, and a grep for `GeneratedType|GeneratedMethod|ICodeFile|JasperFx\.CodeGeneration|RuntimeCompiler` finds 2 hits in all of `src/Marten` (a comment in `Internal/SecondaryStoreConfig.cs:94` and one `using` in `Linq/Members/ValueTypeMember.cs:9`). The build-time replacements are `src/Marten.SourceGenerator` (5 files / 795 lines, compiled queries) and `src/Marten.SourceGeneration` (2 files / 370 lines, type discovery). See section 3.

**Table 2. Dependencies Marten cannot work without**

| Library | Path | Files | Lines | Code lines | Needed by Marten 10? |
|---|---|---:|---:|---:|---|
| JasperFx.Events | `jasperfx/src/JasperFx.Events` | 390 | 55,938 | 28,733 | Yes, all of the model: `Daemon/` 17,562 lines, `Projections/` 6,818, `Aggregation/` 4,042, `CommandLine/` 3,844, `EventModeling/` 2,021, `Grouping/` 1,766, `Documents/` 1,611, `Vectors/` 1,109, `Tags/` 1,093, 75 direct files 10,381 |
| JasperFx.Events.SourceGenerator (Roslyn) | `jasperfx/src/JasperFx.Events.SourceGenerator` | 6 | 7,238 | 4,928 | Yes; bundled into the Marten package as an analyzer (`src/Marten/Marten.csproj:36-74`) |
| JasperFx (core) | `jasperfx/src/JasperFx` | 384 | 37,848 | 22,547 | Partly. `CodeGeneration/` (9,772 lines) is imported by 1 Marten file and `CommandLine/` (4,297) by 3; `Core/` (8,494), `Descriptors/` (6,601), `MultiTenancy/` (498) are used widely (192 files import `JasperFx.Core.Reflection`) |
| Weasel.Core | `weasel/src/Weasel.Core` | 112 | 14,866 | 7,373 | Yes (migrations 1,951 lines, multi-tenancy 1,777, identity, sequences) |
| Weasel.Postgresql | `weasel/src/Weasel.Postgresql` | 88 | 13,760 | 8,884 | Yes; imported by 303 Marten files. `Tables/` is 6,720 lines (table model and delta detection) |
| Weasel.Storage | `weasel/src/Weasel.Storage` | 171 | 16,027 | 8,346 | Yes; the shared closed-shape document storage (`ClosedShape/` 2,361) and event storage (`Events/` 3,910) |
| JasperFx.RuntimeCompiler (Roslyn at run time) | `jasperfx/src/JasperFx.RuntimeCompiler` | 8 | 731 | 481 | No longer referenced by Marten (`docs/migration-guide.md:1774`) |
| JasperFx.Events.InMemory (a complete in-memory store of the model) | `jasperfx/src/JasperFx.Events.InMemory` | 23 | 4,756 | 3,026 | No; useful as the smallest existing implementation of the contracts |

- Package references confirming the dependency set: `JasperFx`, `JasperFx.Events`, `JasperFx.Events.SourceGenerator`, `JasperFx.SourceGenerator`, `Microsoft.IO.RecyclableMemoryStream`, `Weasel.Postgresql`, `Weasel.Storage`, `Microsoft.Extensions.Hosting.Abstractions`. Source: `marten/src/Marten/Marten.csproj:31-47`. Pinned versions: JasperFx 3.16.0, Weasel 10.0.0, Npgsql 11.0.0 (`Directory.Packages.props:942-1320`).

**Table 3. Test suites (the de facto specification)**

| Suite | Path | Files | Lines | `[Fact]`/`[Theory]` methods |
|---|---|---:|---:|---:|
| EventSourcingTests | `src/EventSourcingTests` | 455 | 83,681 | 1,824 |
| LinqTests | `src/LinqTests` | 267 | 38,212 | 1,451 |
| DocumentDbTests | `src/DocumentDbTests` | 241 | 32,964 | 1,127 |
| CoreTests | `src/CoreTests` | 177 | 26,726 | 854 |
| DaemonTests | `src/DaemonTests` | 167 | 25,873 | 412 |
| TenantPartitionedEventsTests | `src/TenantPartitionedEventsTests` | 119 | 20,867 | 299 |
| ValueTypeTests (strong-typed ids) | `src/ValueTypeTests` | 27 | 5,138 | 290 |
| MultiTenancyTests | `src/MultiTenancyTests` | 32 | 8,290 | 238 |
| PatchingTests | `src/PatchingTests` | 13 | 3,432 | 124 |
| **Nine main suites** | | **1,498** | **245,183** | **6,619** |
| Sixteen smaller suites (AspNetCore 122, PgVector 88, ContainerScoped 65, EF Core 53, DaemonTests.ManualOnly 50, Stress 30, MemoryPack 23, SourceGenerator 19, CompiledQuery 18, TimescaleDB 13, others) | | | | 514 |
| **All Marten test projects** | | | | **about 7,130** |
| Shared harness | `src/Marten.Testing` | 100 | 8,190 | 8 |
| JasperFx.Events.ComplianceTests (cross-store, shipped as source) | `jasperfx/src/JasperFx.Events.ComplianceTests` | 100 | 38,207 | 944 |
| JasperFx EventTests (unit tests of the store-agnostic model) | `jasperfx/src/EventTests` | 263 | 59,220 | not counted |
| Weasel.Postgresql.Tests / Weasel.Core.Tests | `weasel/src` | 135 / 80 | 21,972 / 16,778 | not counted |

### Inferences
- Port closure, order of magnitude: Marten 79K code lines + JasperFx.Events 29K + Weasel.Storage 8K + Weasel.Postgresql 9K + Weasel.Core 7K + the part of JasperFx core Marten actually uses (roughly 13K once `CodeGeneration/` and `CommandLine/` are removed) + the projection source generator 5K gives **about 150K code lines** (about 235K raw lines). This is an addition of the measured figures above, not a measured dependency closure.
- Test code is about twice the size of product code in Marten (245K lines in the nine main suites against 124K), so translating the specification is a larger job than translating the implementation if it is done one-to-one.
- The split matters for sequencing: event store + daemon is about 35% of the closure (Marten `Events/` + `EventStorage/` + all of JasperFx.Events), LINQ + compiled + batched queries about 13% by code lines (22.5K of 150K), and schema management (Weasel.Postgresql + Weasel.Core + `Schema/`) about 13%.

### Gaps
- Code-line counts for the 61 top-level Marten files were not measured separately.
- Test counts are method counts; the executed case count (theory rows, `[SessionTypes]` expansions, compliance enrollments) is higher and was not measured, because that needs `--list-tests`, which requires a build (out of bounds for this read-only pass).
- The JasperFx core subset (13K) is an estimate from namespace-import counts (`grep '^using JasperFx...'` in `src/Marten`), not a reachability analysis.

---

## 2. Store-agnostic abstractions, what Polecat and Fisher show, and the compliance suite

### Takeaway
The event-sourcing model is already split from PostgreSQL: JasperFx.Events (56K lines) owns projections, aggregation, the daemon and the contracts, and Weasel.Storage owns the dialect-neutral storage, which is why Polecat (SQL Server) and Fisher (SQLite) are 61% and 54% of Marten's size and why Fisher reached release-candidate state in about 16 weeks. A Kotlin port gets none of that code for free, only the design and the tests: it has to re-create JasperFx.Events as well. There is a cross-store compliance suite (75 suite files, 944 facts) that is the natural behavioural specification, but it is C# source bound to the C# API, not a language-neutral artifact.

### Cited Findings

**What is shared**
- JasperFx.Events declares the cross-store contracts: `IEventStoreOperations`, `IQueryEventStore`, `IEventStore`, `IEventDatabase`, `IEventRegistry`, `IEventStream<T>`, `StreamAction`, `EventSlice`, `IProjectionDaemon` and the daemon itself (`JasperFxAsyncDaemon.cs`, `SubscriptionAgent.cs`, `AggregationRunner*.cs`, `ProjectionCoordinatorBase.cs`, `HighWater/`). Source: file listing of `jasperfx/src/JasperFx.Events/` and `jasperfx/src/JasperFx.Events/Daemon/`.
- The dialect-neutral half of event storage (storage hierarchy per append mode, descriptors, metadata binders, shared operations) lives in `Weasel.Storage/Events/`; each store supplies only an `IEventStoreSqlDialect` (`PostgresEventStoreDialect`, `SqlServerEventStoreDialect`, `SqliteEventStoreDialect`). Source: `marten/src/Marten/EventStorage/README.md:11-45,152-179`.
- Document storage is likewise shared: "Document storage is Weasel's closed-shape storage family (`Weasel.Storage`), the one Polecat and Fisher share". Source: `marten/docs/migration-guide.md:443-446`.
- A small store-agnostic *document* contract exists beside the event one: `JasperFx.Events/Documents/` (12 files, 1,611 lines: `IDocumentReadOperations`, `IDocumentWriteOperations`, `IDocumentSessionFactory`, `IMessageOutbox`, `IMessageBatch`, `IDbTransactionParticipant`). Source: `jasperfx/src/JasperFx.Events/Documents/`.
- What stays in Marten after the extraction: the PostgreSQL dialect, the `mt_quick_append_events` call sites (array parameters per column), the stream-state query, the PL/pgSQL function. Source: `EventStorage/README.md:32-41`.
- The LINQ provider is **not** shared. Each store has its own: Marten `Linq/` 27,231 lines, Polecat `Linq/` 14,173, Fisher `Linq/` 17,053. The compliance library states that "LINQ provider behavior is out of shared-compliance scope permanently, because the stores' query languages diverge structurally". Sources: directory counts; `jasperfx/src/JasperFx.Events.ComplianceTests/Suites/DocumentQueryCompliance.cs:17-21`.

**Table 4. The second and third implementations**

| | Marten (PostgreSQL) | Polecat (SQL Server) | Fisher (SQLite) |
|---|---:|---:|---:|
| Core library files / lines / code lines | 913 / 123,944 / 79,415 | 417 / 75,178 / 43,035 | 318 / 66,705 / 32,269 |
| Relative to Marten (lines) | 100% | 61% | 54% |
| `Events/` lines | 35,154 (+1,376 `EventStorage/`) | 17,872 | 11,824 |
| `Linq/` lines | 27,231 | 14,173 | 17,053 |
| `Storage/` lines | 10,512 | 12,615 | 13,493 |
| Test methods (`[Fact]`/`[Theory]`) | about 7,130 | about 4,830 (DocumentDb 1,945; EventSourcing 1,150; Linq 957; Daemon 416; MultiTenancy 176; AspNetCore 93; EF Core 81) | about 2,680 (`Fisher.Tests` 2,598 in 83,200 lines) |
| Shared packages referenced | JasperFx, JasperFx.Events, source generator, Weasel.Postgresql, Weasel.Storage | JasperFx, JasperFx.Events, source generator, Weasel.SqlServer, Weasel.Storage, Polly.Core | JasperFx, JasperFx.Events, source generator, Weasel.Sqlite, Weasel.Storage, Polly.Core |
| Wolverine integration project (lines) | `Wolverine.Marten` 10,105 | `Wolverine.Polecat` 7,168 | `Wolverine.Fisher` 6,919 |
| Development history (`git log`) | first commit 2015-10-12, 8,112 commits, 320 authors | substantive work from 2026-02 (2 commits in 2024-05, then 47 in 2026-02), 1,137 commits | first commit 2026-08-02, 624 commits to 2.0.0-rc.3 on 2026-11-24 |

Sources: counts over `polecat/src`, `fisher/src`, `wolverine/src/Persistence`; `Polecat.csproj:30-48`; `Fisher.csproj:24-41`; `git -C <repo> log --reverse --format=%ad | head -1`, `git rev-list --count HEAD`, `git log --format=%ad --date=format:%Y-%m | sort | uniq -c`.

**What the siblings left out (dated evidence; a 2026-09 gap analysis, so individual rows may since have closed)**
- Polecat gaps ranked by impact in that analysis: event upcasting, `Include()`, full-text search, `QueryStatistics`, compiled queries (declined at the time), `SelectMany` over child collections, several identity strategies, `BulkInsertEventsAsync`, test helpers, per-document schema DSL; also no Rich append mode ("QuickAppend-only"), no single-server multi-tenancy, no sharded tenancy, no row-level security, no `IDiagnostics`/`PreviewCommand`/explain. Source: `critter-parity/reports/03-polecat-gaps.md:38-103`.
- The same analysis found Polecat "far closer to parity" than its own stale gap document claimed, with document store "largely at parity", event store "near-total parity, one big hole" (upcasting), projections and daemon at parity. Source: same file, lines 57-85; `critter-parity/00-synthesis.md:28-29`.
- Fisher: "Fisher has no upcasting" (2026-09), its docs advertised three unimplemented child-collection LINQ forms, no `Include()`, and it is a single-writer, solo-daemon store by nature. Source: `00-synthesis.md:21,31-32`.
- Performance and correctness lessons from the two ports: "Polecat and Fisher ported Marten's shape but not its caches" (Polecat's daemon re-introduced a Marten bug that ran a full schema migration per projection batch); two real SQL-injection holes in Polecat mirrored fixed Marten holes; "the recurring shape is silent success" (rebuilds, masking passes and filters that reported completion while doing nothing). Source: `00-synthesis.md:40-41,53-55,84`.

**The compliance suite**
- `JasperFx.Events.ComplianceTests` is "shared behavioral compliance test suites for Critter Stack event stores — the same event sourcing expectations asserted against Marten (PostgreSQL), Polecat (SQL Server), and any future store built on `JasperFx.Events`". It "ships C# source, not a compiled assembly", because the source generator must run in each consuming assembly. Source: `jasperfx/src/JasperFx.Events.ComplianceTests/README.md:1-11`.
- Size: 75 suite files in `Suites/`, 944 `[Fact]`/`[Theory]` methods, 38,207 lines. About 60 suites are event-side (FetchForWriting, stream reads, live aggregation, snapshots across Inline/Async/Live, async daemon, rebuild and catch-up, dead letters, subscriptions, DCB tag queries and append conditions, archiving, tombstoning, compacting, masking, natural keys, conjoined tenancy, upcasting, side effects, composite projections); 12 are document-side (`DocumentSessionCompliance`, `DocumentLoadAndStoreCompliance`, `DocumentDeleteCompliance`, `SoftDeleteCompliance`, `DocumentMetadataCompliance`, `DocumentQueryCompliance`, `NumericRevisionCompliance`, `DocumentConjoinedTenancyCompliance`, and others). Source: listing of `Suites/`; README lines 428-482 and 777-795.
- Enrollment cost for a store on the event side: six global type aliases, one fixture closing `EventStoreComplianceFixture<TOperations, TQuerySession>`, three partial classes; then one empty subclass per suite. Capabilities a store lacks are skipped through `virtual bool Supports...` gates that are "meant to be temporary and tracked". The document side needs a fixture with three abstract members. Source: README lines 13-173, 368-372, 797-802.
- The suites are written to defeat vacuous passes. Examples: the write-cache suite asserts a nonzero hit count; the DCB suite sets `DisableWriteRetries` because a deadlock was being hidden by the default retry ("the only trace was 132 deadlocks in the Postgres log"); the coordinator suite has no skip flag at all. Source: README lines 181-187, 641-648, 716-725.
- Evidence that the suite drives a new store: Fisher's roadmap records the suite as "the destination", lists per-suite test counts, and notes "Eight of the ten event suites added since 2.39.5 went green on the version bump alone", attributed to "mirroring Polecat's internals", while also stating "Being green on all seventy-four is not the same as being feature-complete against Marten." Source: `fisher/ROADMAP.md:867-940`.
- The first document suites "passed on the first run" for Fisher, and "The binding cost four interface declarations, one partial class and one constraint widening". Source: same file, lines 917-930.

### Inferences
- Same-language reuse is what made the siblings cheap. Polecat and Fisher each wrote 67K to 75K lines and reused roughly 95K lines unchanged (JasperFx.Events 56K, Weasel.Storage 16K, Weasel.Core 15K, the projection source generator 7K) plus the Wolverine core and the compliance tests. A Kotlin port has to write the equivalent of both halves. A reasonable reading is that the *store-specific* half of a JVM PostgreSQL port would be closer to Polecat's 75K lines than to Marten's 124K if it accepts Polecat-like omissions, and the *model* half (JasperFx.Events) is an additional 30K to 56K lines of mostly database-free code.
- JasperFx.Events is the best first target for mechanical or AI-assisted translation: it is database-free, generic over `<TOperations, TQuerySession>`, and has a 59K-line unit-test project (`EventTests`) plus an in-memory store (4.8K lines) that can validate it without PostgreSQL.
- The compliance suite could become the basis of a language-neutral specification, but it is not one today. It is xUnit C# coupled to the shape of `IEventStoreOperations` and to source-generated aggregates. Two practical routes: (a) translate the suites to Kotlin (JUnit/Kotest) against the Kotlin API, keeping suite and fact names so coverage can be diffed against the C# suite list (the package contains a `ComplianceSuiteInventory.cs`, which was not read); (b) add a second, genuinely language-neutral layer that only PostgreSQL makes possible: because a JVM port would use the same tables and functions, **interoperability tests** can have .NET Marten write and the Kotlin port read (and the reverse) against one database and compare rows and aggregates. That is the nearest equivalent of the "byte-for-byte against a trusted implementation" technique cited in section 12.
- The README is itself a specification asset: it records *why* each fact exists and which silent failure it prevents, which is the information a porter needs most and a test body shows least.

### Gaps
- No current (post-September) gap list for Polecat or Fisher against Marten 10 was found; the cited analysis predates Polecat 6 and Fisher 2 release candidates.
- The README was read to line 805 of 1,201; the remainder (more of the document contract and later waves) was not read.
- Effort in person-time for Polecat and Fisher cannot be derived from git history; commit counts and dates are the only measure. Local file names (`stoat-agent-fisher-*.log`) suggest much of the Fisher work was done by coordinated AI agents, which was not verified.

---

## 3. The .NET-specific mechanisms the design depends on, and where they are used

### Takeaway
The largest .NET dependency is expression trees (LINQ plus the whole lambda-based configuration surface); runtime code generation, formerly the second, has been removed in Marten 9/10 in favour of hand-written generic storage, compiled delegates and Roslyn source generators. Everything else (Npgsql batching and COPY, async/await, DI and hosting, System.Text.Json) has a direct JVM counterpart, with one-round-trip heterogeneous batching on pgJDBC the item most in need of a spike.

### Cited Findings

**Table 5. Mechanism usage (files / hits)**

| Mechanism (grep pattern) | `src/Marten` | JasperFx.Events | Weasel.Storage + Postgresql + Core |
|---|---:|---:|---:|
| Expression trees (`System\.Linq\.Expressions\|Expression<`) | 178 / 528 | 11 / 58 | 10 / 28 |
| `ExpressionVisitor` | 17 / 27 | 0 | 0 |
| `IQueryable` | 141 / 490 | 6 / 34 | 0 |
| Compiled delegates (`LambdaBuilder\|FastExpressionCompiler\|\.CompileFast\|\.Compile\(\)`) | 105 / 244 | 7 / 14 | 23 / 55 |
| Open generic closing (`MakeGenericType\|MakeGenericMethod`) | 82 / 194 | 10 / 21 | 6 / 15 |
| Runtime codegen model (`GeneratedType\|GeneratedMethod\|ICodeFile\|JasperFx\.CodeGeneration`) | 2 / 2 | 1 / 1 | 0 |
| AOT/trimming annotations | 8 / 15 | 44 / 115 | 22 / 90 |
| `NpgsqlBatch` | 18 / 64 | 0 | 3 / 13 |
| Binary COPY (`BeginBinaryImport\|NpgsqlBinaryImporter`) | 7 / 23 | 0 | 0 |
| `NpgsqlDataSource` | 19 / 108 | 1 / 1 | 12 / 44 |
| `Multiplexing` | 0 | 0 | 2 / 2 |
| LISTEN/NOTIFY | 3 / 13 | 3 / 3 | 0 |
| Advisory locks (`pg_advisory\|AdvisoryLock`) | 10 / 36 | 4 / 22 | 3 / 52 |
| `IAsyncEnumerable` | 11 / 36 | 1 / 6 | 0 |
| `async Task\|async ValueTask` | 199 / 744 | 91 / 336 | 100 / 275 |
| `CancellationToken` | 282 / 1,384 | 142 / 743 | 122 / 453 |
| DI (`IServiceCollection\|IServiceProvider`) | 15 / 101 | 15 / 48 | 0 |
| Hosting (`IHostedService\|BackgroundService`) | 2 / 15 | 1 / 2 | 0 |
| `System\.Text\.Json\|JsonSerializer` | 23 / 146 | 22 / 58 | 9 / 31 |
| `Newtonsoft` (in core; the integration is the separate `Marten.Newtonsoft`, 1,306 lines) | 16 / 40 | 1 / 1 | 4 / 4 |
| Dataflow blocks / channels | 5 / 7 | 11 / 26 | 0 |
| Polly | 11 / 66 | 10 / 28 | 0 |
| Strong-typed id handling (`StronglyTyped\|ValueTypeInfo\|StrongTypedId`) | 25 / 66 | 14 / 48 | 3 / 19 |
| C# `record` declarations | 33 / 47 | 66 / 98 | 17 / 22 |

- **Expression trees are not only LINQ.** `Expression<` appears 72 times under `Linq/` and at least as often elsewhere: `MartenRegistry.cs` (72 hits: the per-document configuration DSL such as indexes, duplicated fields, foreign keys), `Services/BatchQuerying/BatchedQueryableIncludeBuilder.cs` (39), `Patching/PatchExpression.cs` (28), `Linq/Includes/MartenQueryableIncludeBuilder.cs` (24), `MartenServiceCollectionExtensions.cs` (15). Source: `grep -rcE 'Expression<'` over `src/Marten`.
- **Runtime code generation is gone.** "Marten no longer compiles C# at runtime and no longer depends on `JasperFx.RuntimeCompiler`." Replacements: document storage is hand-written closed-shape classes; event appends are hand-written per append mode; event reads use per-column read delegates; compiled queries use `Marten.SourceGenerator` at build time "with a reflection-based fallback"; `AddMartenStore<T>()` uses a `System.Reflection.Emit` proxy. Source: `marten/docs/migration-guide.md:1772-1783`.
- The closed-shape design composes about 24 storage variants with about 6 identity strategies instead of generating a class per document type; member access uses "FEC-compiled delegates" (`LambdaBuilder`) built once per `(TDoc, TId)`. Source: `src/Marten/Internal/ClosedShape/README.md:12-33,59-84`.
- **Convention-based projection methods need a build-time generator.** "A projection that uses `Apply`, `Create` or `ShouldDelete` methods needs its generated dispatcher, unless it overrides `Evolve`, `EvolveAsync`, `DetermineAction` or `DetermineActionAsync` itself. Without one, `DocumentStore.For()` throws `InvalidProjectionException: No source-generated dispatcher found`." Lambda registration (`ProjectEvent<T>(...)`) was removed because "the source generator can only find handlers declared as methods, and Marten 9 has no runtime fallback". Source: `docs/migration-guide.md:1813-1887`.
- **Npgsql batching is the unit-of-work transport.** `NpgsqlBatch` is used in 18 Marten files; the quick-append path binds "one `NpgsqlDbType.Array | …` parameter per column" and reads back a `long[]`. Source: grep counts; `src/Marten/EventStorage/README.md:38,78-83`.
- **LISTEN/NOTIFY is optional.** It is an opt-in wake-up for the high-water agent (`Events/IEventStoreOptions.cs:220`, `Events/Daemon/HighWater/PostgresqlListenWakeup.cs`, `Events/Operations/NotifyEventAppendedOperation.cs:25` which issues `pg_notify` through a `DO` block). Polling is the default path.
- **Serialization.** "Marten uses System.Text.Json by default and no longer depends on Newtonsoft.Json." Source: `docs/migration-guide.md:1767-1770`. Upcasting is shared code: `jasperfx/src/JasperFx.Events/Upcasting/` (6 files, 650 lines) plus `src/Marten/Services/Json/Transformations/`.
- **Synchronous data access was removed** in Marten 9/10 ("removes synchronous data access", `docs/migration-guide.md:1597`), so the reference implementation is async-only.
- **Event type names** are derived from CLR type names (`eventType.Name.ToTableAlias()` for non-generic types), and the events table also stores the .NET type name. Source: `jasperfx/src/JasperFx.Events/EventTypeExtensions.cs:38-50`.

### Inferences
- Mapping, mechanism by mechanism:
  - *Expression-tree configuration* (`Index(x => x.Name)`, `Duplicate(...)`, `ForeignKey(...)`, `Patch(x => x.Prop)`): Kotlin property references (`User::name`, nested paths) cover this completely and are idiomatic. Low risk.
  - *LINQ queries*: no equivalent; see section 7.
  - *Compiled delegates and closed generics*: `MethodHandle`s or plain Kotlin lambdas, with reified generics/`KClass` tokens for the closed-shape classes. JVM type erasure means `DocumentStorage<TDoc, TId>` cannot specialise on value-type ids the way .NET generics do; boxing costs are the only consequence. Low risk.
  - *Roslyn source generators*: KSP is the like-for-like tool for the projection dispatcher, because finding `apply(event, state)` signatures needs declarations only. But Kotlin's sealed hierarchies and exhaustive `when` make an explicit `evolve(state, event)` function the idiomatic form, and Marten already treats an explicit `Evolve` override as needing no generator. A first release can ship with explicit `evolve` only and zero code generation.
  - *Records and immutability*: Kotlin data classes map well, but Marten assigns identities and metadata (version, tenant, timestamps) by **setter** on the document. With `val` properties the port needs `copy()`-based or constructor-based assignment, or must require client-assigned ids. This is a design decision that touches every storage variant; medium risk, low cost if decided early.
  - *Strong-typed ids*: Kotlin `@JvmInline value class` is a direct fit; serializers need explicit support (as `ValueTypeTests`, 290 test methods, suggests on the .NET side).
  - *DI/hosting*: Spring `@Configuration`/auto-configuration and `SmartLifecycle` for the daemon. Low risk.
  - *Dataflow blocks/channels in the daemon*: Kotlin coroutines channels or `java.util.concurrent` executors. Medium risk only because the daemon is timing-sensitive, not because of missing primitives.
- The removal of runtime codegen in Marten 10 is the single most favourable recent change for a port: the reference design to translate is now ordinary generic classes and SQL builders rather than a Roslyn-emitted assembly per document type.

### Gaps
- Whether pgJDBC can send Marten's heterogeneous, parameterised unit-of-work batch (different statements, some returning result sets) in one network round trip was not established from documentation; see section 9.
- No measurement was made of how much of JasperFx.Events' daemon depends on TPL Dataflow semantics specifically.

---

## 4. PostgreSQL-side assets that carry over unchanged

### Takeaway
The schema, functions and concurrency protocol are fully reusable and are small in volume (well under 5% of the code) but encode the hardest-won invariants; over 90% of Marten is client-side machinery that must be rewritten. Keeping the SQL design byte-compatible also buys cross-runtime interoperability and lets .NET Marten act as an oracle.

### Cited Findings
- Table and object definitions (as C# table models over Weasel) live in `src/Marten/Events/Schema/` (26 files, 2,546 lines): `EventsTable.cs` (276), `StreamsTable.cs` (143), `EventProgressionTable.cs` (107), `EventTagTable.cs` (96), `DcbTagVersionTable.cs` (81), plus `NaturalKeyTable.cs`, `ProjectionFloorTable.cs`, `ParkedIdentitiesTable.cs`, `EventRangeMarkTable.cs`, `SliceIndexTable.cs`, `StreamIdentityEnforcementTable.cs`, `PerTenantEventSequences.cs`, `EventProgressionSkippingTable.cs`.
- The append function is PL/pgSQL generated from configuration: `CREATE OR REPLACE FUNCTION mt_quick_append_events(stream, stream_type, tenantid, event_ids uuid[], event_types varchar[], dotnet_types varchar[], bodies jsonb[], bdatas bytea[] …) … LANGUAGE plpgsql`, drawing `seq := nextval('<schema>.mt_events_sequence')` per event, with a per-tenant sequence variant. Source: `src/Marten/Events/Schema/QuickAppendEventFunction.cs:127-160,243,331` (346 lines).
- Static SQL shipped as embedded resources: 23 files in `src/Marten/Schema/SQL/` (HiLo `mt_get_next_hi.sql`, progression `mt_mark_event_progression.sql`, `mt_mark_progression_with_skip.sql`, the patching family `mt_jsonb_append/copy/duplicate/increment/insert/move/patch/remove*.sql`, n-gram search `mt_grams_*.sql`, immutable date helpers) plus `Schema/SchemaObjects.sql`; 532 lines in total (`wc -l Schema/SQL/* Schema/SchemaObjects.sql`).
- Gap detection is plain SQL over `mt_events.seq_id` using `lead(seq_id) over (order by seq_id)` to find the first gap, and the sequence's `last_value` for the ceiling. Source: `src/Marten/Events/Daemon/HighWater/GapDetector.cs:45-52`, `HighWaterStatisticsDetector.cs:101-119`.
- The client-side logic around that SQL is substantial: `HighWaterDetector.cs` 1,459 lines, `LateEventRecovery.cs` 387, `GapLivenessProbe.cs` 240, `PostgresqlListenWakeup.cs` 217, `OpenHighWaterSkips.cs` 139. Source: `wc -l` over `src/Marten/Events/Daemon/HighWater/`.
- Advisory locks are used for daemon leadership and exclusive stream access (`pg_advisory_xact_lock` in `weasel/src/Weasel.Postgresql/AdvisoryLockExtensions.cs:20`), tenant provisioning (`src/Marten/Schema/TenantProvisioningLock.cs:26-108`, polling `pg_try_advisory_lock`), sharded tenancy (`src/Marten/Storage/ShardedTenancy.cs:464-1116`) and startup activation (`src/Marten/Services/MartenActivator.cs:62`).
- DCB tag storage has two layouts, tag tables and hstore (`src/Marten/Events/Dcb/TagTablesDcbQueryFragment.cs`, `HStoreDcbQueryFragment.cs`), with version-bump and assertion operations (`DcbTagVersionBumpOperation.cs`, `DcbTagVersionAssertion.cs`).
- Partitioning support: `Weasel.Postgresql.Tables.Partitioning` (imported by 12 Marten files), `src/Marten/Events/TenantPartitioning/` (485 lines), archived-stream partitioning under `Events/Archiving/` (680 lines).
- The non-transactional nature of sequences is a recorded hazard the function works around: a failed append "fired nextval('mt_events_sequence') before the 23505 raised, and nextval is non-transactional — leaving a permanent gap that stalls" the daemon. Source: `QuickAppendEventFunction.cs:178-182`.

### Inferences
- Rough value split: by volume the SQL design is about 530 lines of static SQL plus about 3K lines of table/function definitions against about 150K code lines of client machinery (section 1), so more than 95% of the *work* is client side. By *risk retired*, the proportion is the other way round: the append protocol, the single global sequence with gap detection, optimistic versioning on `mt_streams`, the progression table and the DCB tag-version rows are the parts that took a decade to get right and that a port inherits for free.
- Because the DDL is produced by C# code over the Weasel model rather than checked-in scripts, a port cannot copy `.sql` files for tables; it must either re-implement the DDL generation or capture Marten's generated DDL for a fixed configuration matrix as golden files (Marten can write migration SQL to disk), and diff its own output against them.
- If the Kotlin port keeps table and function shapes identical, three things follow: a .NET service and a JVM service can share one event store; .NET Marten's CLI can own schema migration for early adopters (removing schema management from the first release, see section 11); and CritterWatch-style tooling that reads the tables continues to work.
- Cross-runtime sharing has two catches that need explicit design: event type names and the stored `.NET type` column are derived from CLR names (section 3), and JSON member casing/enum storage are serializer settings. A shared database needs an explicit, language-neutral event-type alias and a pinned JSON convention.

### Gaps
- The generated DDL was not captured (that requires running Marten); column-level layouts are described from the C# table models only.
- Whether `hstore` DCB mode and tenant-partitioned sequences are in common use, and so belong in an early tier, is not evidenced locally.

---

## 5. What the store must expose for an aggregate handler workflow on a foreign command framework

### Takeaway
Wolverine's contract with the store is narrow and already abstracted: load an `IEventStream<T>` handle (optimistic, optimistic-at-expected-version, or exclusive), append the handler's returned events to it, and commit through one session that also carries the framework's outbox/inbox rows, with before-save and after-commit hooks. Wolverine's own Marten integration is about 10K lines on top of a 4.5K-line store-agnostic core, so a Spring-based equivalent is a modest piece of work provided the Kotlin store can take part in a Spring-managed JDBC transaction.

### Cited Findings
- The store-agnostic seam is `IEventSourcingFrameProvider` in Wolverine core. Required members: `BuildLoadAggregateFrame(AggregateLoadRequest)` ("the store's `FetchForWriting` / `FetchForExclusiveWriting` call. Must create exactly one variable of type `IEventStream<TAggregate>`"), `BuildFetchLatestFrame` ("the store's `FetchLatest` call"), `DetermineStreamIdentity` (Guid or string), `UnknownAggregateExceptionType`. Optional members with defaults: natural-key fetch, `BuildLoadBoundaryFrame` (DCB, `FetchForWritingByTags<T>` returning `IEventBoundary<T>`), `BuildFetchStreamStateFrame`, `BuildFetchStreamFrame`. Source: `wolverine/src/Wolverine/Persistence/EventSourcing/IEventSourcingFrameProvider.cs` (252 lines).
- The write handle is `IEventStream<T>` in JasperFx.Events: `Aggregate` (null if the stream does not exist), `StartingVersion` (0 for a missing stream), `CurrentVersion`, `Id`/`Key`, `Events`, `AppendOne`, `AppendMany`, `AlwaysEnforceConsistency` ("enforce an optimistic concurrency check on this stream at save time even if no events are appended"), `TryFastForwardVersion`. Source: `jasperfx/src/JasperFx.Events/IEventStream.cs`.
- Three load styles are generated: `FetchForWriting<T>(id)`, `FetchForWriting<T>(id, expectedVersion)` when the command or request carries a version, and `FetchForExclusiveWriting<T>(id)` for `ConcurrencyStyle.Exclusive`; natural-key variants exist; loads can be enlisted in a batched query as an optimisation. Source: `wolverine/src/Persistence/Wolverine.Marten/Codegen/LoadAggregateFrame.cs`; `Wolverine/Persistence/EventSourcing/ModelConcurrencyStyle.cs` (`Optimistic`, `Exclusive`).
- Return-value handling: an `IAsyncEnumerable<object>`, the store's `Events` type, `EventsToAppend`, or any `IEnumerable<object>` is appended to the stream; otherwise "assume that the default behavior of each return value is to be an event". Source: `IEventSourcingFrameProvider.cs` (`DetermineEventCaptureHandling`), `RegisterEventsFrame.cs`, `EventCaptureFrames.cs`.
- Outbox enlistment is done through the session, not a second connection. `MartenEnvelopeTransaction` implements `IEnvelopeTransaction` by calling `Session.StoreOutgoing(...)` and `Session.StoreIncoming(...)` (queued storage operations), `Session.QueueOperation(...)` for saga history, and, for eager idempotency, `Session.BeginTransactionAsync`, `Session.GetConnectionAsync` and a raw command "in its connection's open transaction, which is the session's", followed by `Session.QueueSqlCommand("select 1")` so the commit happens even with nothing else queued. Source: `wolverine/src/Persistence/Wolverine.Marten/MartenEnvelopeTransaction.cs`.
- Commit hooks: a session listener queues the inbox "mark handled" SQL in `BeforeSaveChangesAsync` via `session.QueueSqlCommand(sql, args)` and flushes outgoing messages to the transport in `AfterCommitAsync`. Source: `Wolverine.Marten/FlushOutgoingMessagesOnCommit.cs`.
- The session is created by an outbox-aware factory bound to the message context (`OutboxedSessionFactory.OpenSession(MessageContext context, string? tenantId)`). Source: `Wolverine.Marten/Publishing/OutboxedSessionFactory.cs:161-226`.
- Projection side effects reach the bus through the store's `IMessageOutbox` / `IMessageBatch` (`PublishAsync<T>(message, tenantId | MessageMetadata)`, `BeforeCommitAsync`, `AfterCommitAsync`), bridged by `MartenToWolverineMessageBatch`. Source: `Wolverine.Marten/Publishing/MartenToWolverineMessageBatch.cs`; `jasperfx/src/JasperFx.Events/Documents/IMessageOutbox.cs`, `IMessageBatch.cs`.
- Event forwarding and subscriptions: a shared router forwards `IEvent<T>` wrappers to handlers (`Wolverine/Persistence/EventSourcing/EventForwarding.cs`), and a store subscription relays events as messages (`Wolverine.Marten/Subscriptions/PublishingRelay.cs`, `WolverineSubscriptionRunner.cs`, `BatchSubscription.cs`).
- Sizes: `Wolverine.Marten` 85 files / 10,105 lines; the store-agnostic `Wolverine/Persistence/EventSourcing/` folder 4,500 lines; `Wolverine.Polecat` 7,168 and `Wolverine.Fisher` 6,919 lines. Wolverine core as a whole is 930 files / 134,145 lines. Source: counts over `wolverine/src`.
- Spring Modulith's registry works the same way in outline: on publication it "writes entries for each of them … into an event publication log as part of the original business transaction"; `@ApplicationModuleListener` is `@Async` + `@Transactional(REQUIRES_NEW)` + `@TransactionalEventListener`; failed listeners leave the entry for resubmission. Registry starters exist for JPA, JDBC, MongoDB and Neo4j. — [Spring Modulith 2.2.0 reference, Working with Application Events](https://docs.spring.io/spring-modulith/reference/events.html)
- Spring Modulith's default externalization "lacks critical features developers might expect from actual outbox pattern implementations"; an `outbox` externalization mode exists through the Namastack Outbox or JobRunr starters. The same page contains nothing on command handling, aggregates or event sourcing. — [Spring Modulith reference](https://docs.spring.io/spring-modulith/reference/events.html)

### Inferences
- The contract restated for a JVM designer:
  1. **Session bound to the ambient transaction.** `store.openSession()` must be able to join a Spring-managed JDBC transaction (obtain its `Connection` via the `DataSource` that the `PlatformTransactionManager` controls) so that the events, the snapshot document and the Modulith publication-log row commit together. This is the equivalent of `Session.GetConnectionAsync` + `BeginTransactionAsync`.
  2. **`fetchForWriting<T>(id)` / `(id, expectedVersion)` / `fetchForExclusiveWriting<T>(id)`** returning a handle with `aggregate`, `startingVersion`, `appendOne/appendMany`, `alwaysEnforceConsistency`. Exclusive mode maps to `SELECT … FOR UPDATE` / advisory lock inside the same transaction.
  3. **Flush at commit.** Either an explicit `saveChanges()` or a `TransactionSynchronization.beforeCommit` hook that sends the queued batch; version conflicts surface as a `ConcurrencyException` that Spring Retry or the caller handles.
  4. **Extension points on the unit of work:** `queueSqlCommand(sql, args)` / `queueOperation(op)` for foreign rows, and `beforeSave` / `afterCommit` listeners.
  5. **Event publication inside the transaction** (the appended events published as Spring application events before commit) so Modulith's registry records them; this replaces Wolverine's event forwarding for the inline case and needs no daemon.
  6. **`fetchLatest<T>(id)`** for read-side handlers; **`IMessageOutbox`-style sink** for projection side effects once the daemon exists.
- The handler adapter itself (resolve aggregate id from the command, call the pure function, append returned events, publish extra messages) is small: Wolverine's store-agnostic version is 4.5K lines and most of that is code-generation frames that a reflection- or annotation-driven Spring adapter would not need. Spring Modulith provides the transactional event log and externalization; it does not provide a command bus, handler discovery for `(command, state) -> events`, retries on concurrency conflicts, or inbox idempotency, so that thin layer would have to be written (or another framework chosen for it).
- The async-daemon side of the Wolverine integration (distribution of projection shards across nodes via Wolverine agents) has no Spring Modulith counterpart; a JVM port would start with the store's own solo/hot-cold leadership via advisory locks.

### Gaps
- Whether a different JVM framework than Spring Modulith is a better host for the command side is outside this brief and was not researched here.
- How Spring Modulith's `outbox` mode (Namastack/JobRunr) interacts with a custom transaction participant was not examined.

---

## 6. Proposed capability tiering

### Takeaway
A credible first release is "the aggregate handler workflow on PostgreSQL": event append and optimistic/exclusive concurrency, live and inline single-stream aggregation, a basic JSONB document store with a small typed query DSL, a unit-of-work session that joins Spring transactions, and create-if-missing schema. The async daemon, multi-stream projections, subscriptions and DCB form the second tier; the LINQ long tail, exotic tenancy and the extension packages are third.

### Cited Findings
- Dependency facts the tiers rest on:
  - Projections write documents and the daemon runs on document sessions; JasperFx.Events is generic over the store's `<TOperations, TQuerySession>` pair and defines the minimal document contract it needs in `JasperFx.Events/Documents/` (1,611 lines). Source: `jasperfx/src/JasperFx.Events/Documents/`; compliance README lines 777-802.
  - The minimal query surface a store-agnostic consumer may rely on is already defined: "`Where`, `Select`, `OrderBy` / `OrderByDescending`, `ThenBy`, `Take`, `Skip`, `Distinct` … exactly the operators the measured consumer surface uses". Source: `DocumentQueryCompliance.cs:22-31`.
  - The aggregate handler workflow needs only `FetchForWriting`/`FetchForExclusiveWriting`/`FetchLatest` and session enlistment (section 5), all of which work with Live or Inline aggregation and no daemon.
  - Polecat shipped and is judged near parity while QuickAppend-only and without `Include`, compiled queries, full-text search, `SelectMany` or sharded tenancy (section 2), which is direct evidence of what a second implementation can omit.
  - The daemon is the largest and most timing-sensitive block: `JasperFx.Events/Daemon/` 17,562 lines + Marten `Events/Daemon/` 6,682 lines; Marten's own CI keeps DaemonTests at one worker as "the most timing-sensitive suite" (`marten/CLAUDE.md`, CI section).

### Inferences

**Tier 1: minimal credible release**
- Event store: Guid and string stream identity; QuickAppend via `mt_quick_append_events` only (as Polecat); `startStream`/`append`; optimistic concurrency and expected version; `fetchForWriting`, `fetchForExclusiveWriting`, `fetchLatest`; stream reads and stream state; event metadata (correlation, causation, headers); conjoined tenancy as a column from day one (cheap now, expensive to retrofit).
- Aggregation: explicit `evolve(state, event)` with sealed event hierarchies; Live aggregation and Inline single-stream snapshots. No convention discovery, no generator.
- Documents: store/insert/update/delete, load by id(s), optimistic concurrency by numeric revision, soft delete, basic metadata columns; Jackson serializer (pluggable).
- Query: the Tier 1 typed DSL of section 7 (the compliance minimum plus nested members and child-collection `any`/`contains`), raw SQL where-fragments, JSON streaming.
- Session/unit of work with one-transaction commit, Spring transaction participation, before-save/after-commit listeners, `queueSqlCommand`.
- Schema: generate DDL for the configured types; create-if-missing and additive changes only; export DDL for Flyway/Liquibase.
- Spring Boot starter and a thin aggregate-handler adapter; events republished in-transaction for Spring Modulith's registry.
- Verification: Kotlin translations of the FetchForWriting, StreamRead, EventMetadata, LiveAggregation, SnapshotLifecycle (Inline/Live), StringStreamIdentity, StrongTypedIdentity, ConjoinedEventTenancy (read path) and the document suites, plus interoperability tests against .NET Marten on the same database.

**Tier 2**
- Async daemon in Solo and HotCold (advisory-lock leadership) modes: high-water detection, progression, rebuild/catch-up, dead letters; multi-stream and event projections; flat-table projections; subscriptions and event forwarding; projection side effects through an outbox sink.
- DCB (tag tables only), natural keys, archiving, upcasting, `Include`, paging statistics, batched queries, bulk insert via COPY, patching (the SQL functions already exist), KSP metamodel and query-object ("compiled query") support, database-per-tenant tenancy, full Weasel-style schema diffing, suspend/coroutine API.

**Tier 3: defer or never**
- LINQ long tail (GroupBy, GroupJoin, SelectMany, joins, Distinct/DistinctBy combinations, modulo, custom parsers), dirty-tracking sessions, full-text and n-gram search, tenant-partitioned events and sharded tenancy, Rich append mode, hstore DCB, EF Core-style projections, PgVector/PostGIS/TimescaleDB/NodaTime-equivalent packages, the CLI and descriptor surface for CritterWatch, multi-node shard distribution, a compiler-plugin query syntax, R2DBC.

**Table 6. Risk register (synthesis of sections 3 to 12)**

| # | Risk | Severity | Best available answer |
|---|---|---|---|
| R1 | No expression trees: nothing like `IQueryable` LINQ over documents | Expensive for parity, manageable for Tier 1; not a showstopper | KProperty-path DSL first, KSP metamodel second, no compiler plugin as a foundation; ship the measured core subset (section 7) |
| R2 | The model half (JasperFx.Events, about 29K code lines, including a daemon of 17.5K raw lines) must be re-created, not reused | Expensive; the main cost driver | Translate JasperFx.Events first (database-free, 59K lines of unit tests, in-memory store); keep daemon out of Tier 1 |
| R3 | Async daemon correctness (gaps, high-water, rebuilds, leadership) under JVM concurrency primitives | High technical risk, deferred | Reuse the SQL protocol unchanged; port the compliance facts that pin it; solo/hot-cold only |
| R4 | One-round-trip heterogeneous batching and array-parameter function calls on pgJDBC | Medium; needs a spike before committing | pgJDBC + virtual threads; measure against Npgsql batching; Vert.x pipelining exists but does not compose with Spring transactions |
| R5 | Spring transaction and Spring Modulith registry composition forces blocking JDBC | Medium (constrains API style) | Blocking core on JDBC with virtual threads (JDK 24+ removes most pinning); suspend wrappers later; no R2DBC |
| R6 | Schema management: no JVM equivalent of Weasel's diff-and-apply for JSONB tables, functions, partitions | Medium | Tier 1 create-if-missing + exported DDL for Flyway/Liquibase, or let .NET Marten's CLI own the schema; own differ in Tier 2 |
| R7 | Immutable Kotlin data classes versus setter-based id/metadata assignment | Medium, design-level | Decide early: `copy()`-style assignment through KSP/serializer or client-assigned ids |
| R8 | Serializer choice and cross-runtime JSON/type-name compatibility | Medium | Jackson 3 default (Spring Boot 4 default), kotlinx.serialization optional; explicit event-type aliases; pinned casing |
| R9 | Runtime code generation | Low (retired upstream) | Marten 10's closed-shape design needs none; explicit `evolve`; KSP optional; keeps GraalVM native image possible |
| R10 | Specification transfer: 7,100 test methods + 944 compliance facts are C# | Expensive but tractable | Translate compliance suites first; add .NET/JVM interop tests on one database as an oracle |
| R11 | Silent-success defects that pass tests (seen in Polecat and Fisher) and "ported the shape but not the caches" performance regressions | Medium, recurring | Port the anti-vacuity facts and their README rationale; benchmark the append and fetch paths against .NET Marten |
| R12 | AI-assisted translation at this scale | Medium | Works when human-directed, incremental and oracle-checked; autonomous whole-repository translation above 50K lines is not reliable (section 12) |

### Gaps
- The tiering was not validated against a list of what prospective JVM users need; it follows the dependency structure and the siblings' omissions only.
- No effort estimate is attached to the tiers; the only empirical calibration is the Polecat and Fisher history in section 2, which is same-language.

---

## 7. LINQ equivalence on Kotlin (top technical risk; the deepest section)

### Takeaway
There is no Kotlin equivalent of `IQueryable` and none is coming from the language, but that is a .NET-shaped expectation: no JVM document API offers it, and the everyday slice of Marten's LINQ (filter on nested members, child-collection `Any`/`Contains`, ordering, paging, simple projections, count/any/first) can be expressed type-safely with property-reference paths today and fully typed with a KSP-generated metamodel. Severity is "expensive for parity, manageable for a first release"; the recommended route is a typed builder over a ported JSONB SQL-fragment model, with a compiler-plugin `==` syntax treated as an optional later layer, never the foundation. No existing JVM library translates a typed DSL into Marten-style JSONB SQL (containment, JSONPath, casts), so the translator has to be written, but only its back half, which is the part of Marten's provider that ports mechanically.

### Cited Findings

#### 7.1 What Marten's LINQ surface actually is (measured)
- Size: `src/Marten/Linq/` is 264 files / 27,231 lines / 19,493 code lines; with compiled queries (2,576), batched queries (2,093) and the three top-level API files (1,531) the query surface is about 33,400 lines, 27% of `src/Marten`. `src/LinqTests/` is 267 files / 38,212 lines / 1,451 test methods (plus 179 `[InlineData]` rows). Source: counts over `marten/src`.
- Structure of the provider: a .NET-specific front half that walks expression trees (`Linq/Parsing/` 75 files / 9,207 lines, including `LinqQueryParser*.cs`, `WhereClauseParser.cs`, `SelectParser.cs`, `SelectorVisitor.cs`, `MemberFinder.cs`, 30 method parsers and 23 operators; plus `CollectionUsage*.cs`), and a back half that models JSONB members and SQL (`Linq/Members/` 60 files / 5,624 lines, `Linq/SqlGeneration/` 63 files / 5,130 lines, `Linq/QueryHandlers/` 1,105, `Linq/Includes/` 845). Source: directory listings and counts.
- The back half emits several JSONB idioms: text extraction and casts (`->>` in 16 files, `CAST(`/`::` in 22), JSONPath (`@?`, `@@`, `jsonb_path_*` in 17 files), containment (`@>` in 3 files, `SqlGeneration/Filters/ContainmentWhereFilter.cs`), and collection explosion (`jsonb_array_elements` in 6 files). Source: `grep -rl` over `src/Marten/Linq`.
- Test distribution in `LinqTests`: `Bugs/` 146 files / 595 test methods (41% of the suite), `Acceptance/` 286, `Operators/` 277, `ChildCollections/` 120, `Includes/` 79, `Compiled/` 35, `Internals/` 35, `Unions/` 15, `SoftDeletes/` 2. Source: per-directory counts.

**Table 7. Operator families, with evidence and a core / long-tail classification**

| Family | What Marten supports | Evidence (paths under `src/Marten/Linq/` or `src/LinqTests/`, docs under `docs/documents/querying/linq/`) | Class |
|---|---|---|---|
| Where on members, nested members, boolean logic, nulls | comparison operators, `&&`/`\|\|`/`!`, nested boolean logic, nullable types, `HasValue`, deep member paths | `Parsing/WhereClauseParser.cs`, `Members/QueryableMember.cs`, `ChildDocument.cs`, `NotMember.cs`, `HasValueMember.cs`; tests `Acceptance/where_clauses.cs`, `nested_boolean_logic.cs`, `deep_searches.cs`, `null_or_not_null_querying.cs`; docs `booleans.md`, `nulls.md` | Core |
| Numbers, enums, dates, Guids, TimeSpan | typed casts per member kind, enum as int or string, `CompareTo`, modulo | `Members/EnumAsIntegerMember.cs`, `EnumAsStringMember.cs`, `DateTimeMember.cs`, `DateTimeOffsetMember.cs`, `ModuloComparison.cs`, `Parsing/CompareToComparable.cs`; tests `number_filtering.cs`, `enum_usage.cs`, `date_type_usage.cs` | Core (modulo, CompareTo: long tail) |
| String methods | `Contains`, `StartsWith`, `EndsWith`, `Equals` with comparison, `EqualsIgnoreCase`, `IsNullOrEmpty`, `IsNullOrWhiteSpace`, `Regex.IsMatch`, string length | `Parsing/Methods/Strings/*.cs` (9 parsers), `Members/StringMember.cs`, `StringLengthMember.cs`; docs `strings.md` | Core (regex: long tail) |
| Membership against local collections | `IsOneOf`, `IsNotOneOf`, `list.Contains(x.Prop)`, `MemoryExtensions.Contains` | `Parsing/Methods/IsOneOf.cs`, `IsNotOneOf.cs`, `EnumerableContains.cs`, `MemoryExtensionsContains.cs`; docs `operators.md` ("Contains() over a Local Collection") | Core |
| Child collections | `Any()`, `Any(predicate)`, `All`, `Contains`, `Count`/`Length` comparisons, `IsEmpty`, `IsSubsetOf`, `IsSupersetOf`, indexers, n-deep sub-collections, collection aggregates in predicates | `Parsing/Methods/AnySubQueryParser.cs`, `AllMethodParser.cs`, `IsSubsetOf.cs`, `IsSupersetOf.cs`, `IsEmpty.cs`; `Members/ChildCollectionMember.cs`, `ChildCollectionWhereClause.cs`, `ChildCollectionJsonPathCountFilter.cs`, `ValueCollections/*`; tests `ChildCollections/` (14 files, 120 methods); docs `child-collections.md` | `Any`/`Contains`/`Count`: core. `All`, subset/superset, n-deep, aggregates: long tail |
| Dictionaries | `ContainsKey`, values contain, item access, count, empty | `Members/Dictionaries/*` (12 files); test `Acceptance/dictionary_usage.cs` | Long tail |
| Ordering | `OrderBy`/`ThenBy` (+descending), computed keys, case-insensitive, raw-SQL ordering, dynamic property names | `Parsing/Operators/OrderingOperator.cs`, `OrderBySqlOperator.cs`, `CasingRule.cs`; docs `operators.md` | `OrderBy`/`ThenBy`: core; rest long tail |
| Paging | `Take`, `Skip`, `ToPagedListAsync`, `Stats(out QueryStatistics)`, cursor paging | `Parsing/Operators/TakeOperator.cs`, `SkipOperator.cs`, `QueryStatistics.cs`, `CursorPaging/` (606 lines); docs `paging.md` | Core (cursor paging: Tier 2) |
| Element and quantifier terminators | `First/FirstOrDefault`, `Single/SingleOrDefault`, `Last`, `Any`, `Count`/`LongCount` | `Parsing/Operators/SingleValueOperator.cs`, `LastOperator.cs`, `AnyOperator.cs`; tests `Operators/first_operator.cs`, `single_operator.cs`, `count_operator.cs` | Core |
| Aggregates | `Sum`, `Min`, `Max`, `Average` | test `Operators/aggregate_functions.cs`; docs `operators.md` ("Aggregate Functions") | Core for scalars |
| Select projections | single member, anonymous/new type, nested members, `Select` to JSON, explicit SQL in select | `Parsing/SelectParser.cs`, `SqlGeneration/*SelectClause.cs` (about 15 clause types); tests `select_clause_usage.cs`, `select_clauses.cs`, `using_explicit_sql_in_select_clauses.cs`; docs `projections.md` | Member and flat DTO projection: core; SQL-in-select: long tail |
| `SelectMany`, `Distinct`, `DistinctBy` | flattening child collections, distinct scalars | `Parsing/Operators/SelectManyOperator.cs`, `DistinctOperator.cs`, `DistinctByOperator.cs`, `SqlGeneration/ExplodeCollectionStatement.cs` | Long tail |
| `GroupBy` and `GroupJoin` | simple and composite keys, aggregates, HAVING, ordering/paging of groups; `GroupJoin`; plain joins are refused | `Parsing/Operators/GroupByOperator.cs`, `GroupJoinOperator.cs`, `UnsupportedJoinOperator.cs`, `GroupBySelectParser.cs`, `JoinSelectParser.cs`; tests `Operators/group_by_operator.cs`, `join_operators_are_refused.cs`; docs `operators.md` ("GroupBy()"), `group-join.md` | Long tail |
| `Include` | eager loading of related documents into lists/dictionaries, batched | `Linq/Includes/` (13 files), `Parsing/Operators/IncludeOperator.cs`, `IncludePlanOperator.cs`; tests `Includes/` (79 methods); docs `include.md` | Common, but Tier 2 (Polecat shipped without it) |
| Compiled queries | query classes with cached plans; build-time generator with reflection fallback | `Internal/CompiledQueries/` (21 files), `src/Marten.SourceGenerator`; tests `Compiled/` + `CompiledQueryTests`; docs `compiled-queries.md` | Performance feature, Tier 2 |
| Query plans / specifications | `IQueryPlan<T>`, `IBatchQueryPlan<T>`, `QueryByPlan` | `src/Marten/IQueryPlan.cs`, `Linq/QueryPlan.cs` | Tier 2; trivial in Kotlin (a query is already a value) |
| Full-text and n-gram search | `Search`, `PlainTextSearch`, `PhraseSearch`, `WebStyleSearch`, `PrefixSearch`, `NgramSearch`, rank ordering | `Parsing/Methods/FullText/*` (7 files), `OrderByTextRankOperator.cs`, `OrderByNgramRankOperator.cs` | Long tail |
| Soft-delete, tenancy and metadata filters | `MaybeDeleted`, `IsDeleted`, `DeletedSince/Before`, `AnyTenant`, `TenantIsOneOf`, `ModifiedSince`, `CreatedSince` | `Linq/SoftDeletes/`, `Parsing/Methods/AnyTenant.cs`, `TenantIsOneOf.cs`, `LastModified/`, `CreatedAt/` | Core once those features are on |
| Custom method parsers | user extension methods translated via `IMethodCallParser` (30 implementations in the provider itself) | `Parsing/IMethodCallParser.cs`; test `Acceptance/custom_linq_extensions.cs`; docs `extending.md` | Long tail as a public feature; in a builder DSL it is just "write a function that returns a filter" |
| JSON streaming and async enumeration | `ToJsonArray`, `StreamJson*`, `AsJson`, `ToAsyncEnumerable` | `src/Marten/QueryableExtensions.cs`, `Internal/Sessions/QuerySession.Json.cs`; docs `async-enumerable.md`, `query-json.md` | Core for HTTP read endpoints |
| Raw SQL escape hatches | `MatchesSql`, `Query<T>(sql)`, advanced SQL | `Linq/MatchesSql/`, docs `sql.md`, `advanced-sql.md` | Core (must exist from day one) |
| Union-shaped members | members over union shapes | `Members/Unions/`, tests `Unions/` | Not applicable |

- The stack already has a written definition of the everyday subset. The shared document suite pins "the minimum translatable set": `Where`, `Select`, `OrderBy`/`OrderByDescending`, `ThenBy`, `Take`, `Skip`, `Distinct`, with terminators `FirstOrDefault`, `Count`, `Any`, described as "exactly the operators the measured consumer surface uses (jasperfx#647)", and requires that a query composes across statements (clauses added conditionally to a query held in a local). Source: `jasperfx/src/JasperFx.Events.ComplianceTests/Suites/DocumentQueryCompliance.cs:15-36,61-333`.
- The stack also already has a non-LINQ, text form of predicates: `DynamicQueryText` carries "a predicate and an ordering as text" in a Dynamic LINQ dialect (`Status = "Open" and Total > @0`, `PlacedAt desc, Id`) with typed arguments. Source: `jasperfx/src/JasperFx/Linq/DynamicQueryText.cs:3-17` (the `JasperFx/Linq/` folder is 5 files / 1,122 lines).

#### 7.2 What each Kotlin approach can express

Facts about the existing libraries:
- **Property references, Spring Data style.** `Query(Book::title isEqualTo "Moby-Dick")`; nested members use an overloaded `/`: `Query(Book::author / Author::name regex "^H")`; ranges combine with `Criteria().andOperator(Book::price gt 5, Book::price lt 10)`; typed updates exist. The page shows no typed `elemMatch` for arrays of sub-documents. — [Spring Data MongoDB 5.2 reference, Kotlin extensions](https://docs.spring.io/spring-data/mongodb/reference/kotlin/extensions.html)
- **Property references, MongoDB official driver.** `Student::name eq student.name`, `Student::teachers all student.teachers`, `Student::gradeAverage gte 85.0`, projections `fields(include(Student::name, Student::gradeAverage), excludeId())`, sorts `Sorts.descending(Student::gradeAverage)`; requires the `mongodb-driver-kotlin-extensions` artifact, driver 5.3 or later. — [MongoDB Kotlin driver, Builders with Data Classes](https://www.mongodb.com/docs/drivers/kotlin/coroutine/current/builders/builders-data-classes/)
- The driver has a typed array predicate: `infix fun <T> KProperty<Iterable<T>?>.elemMatch(filter: Bson): Bson`. — [mongodb-driver-kotlin-extensions API, elemMatch](https://mongodb.github.io/mongo-java-driver/5.6/apidocs/driver-kotlin-extensions/mongodb-driver-kotlin-extensions/com.mongodb.kotlin.client.model/-filters/elem-match.html)
- A request to query nested properties via data classes in the official driver (JAVA-5803) is marked "Works as Designed". — [MongoDB Jira JAVA-5803](https://jira.mongodb.org/browse/JAVA-5803)
- KMongo, the library that popularised this style, was marked deprecated in July 2023 in favour of the official driver, whose infix notation comes from the extensions library. — [MongoDB docs, Migrate from KMongo](https://www.mongodb.com/docs/drivers/kotlin/coroutine/current/reference/migrate-kmongo/)
- **Property references over JSON in SQL (closest design precedent).** Sqkon builds JSON paths from `KProperty1` chains: `Merchant::location.then(Location::city) eq "Brooklyn"` gives `$.location.city`; on a list, `Merchant::tags.then(Tag::name) eq "vegan"` gives `$.tags[%].name` with any-element semantics; ordering uses the same builder. Stated limits: no built-in "all elements" predicate, `@SerialName` renames must be passed explicitly, sealed classes need a discriminator in the path. — [Sqkon guide, Nested fields](https://mercurytechnologies.github.io/sqkon/guides/nested-fields/)
- **Property references in JPQL.** Kotlin JDSL takes `KProperty1`/`KFunction1` directly (`path(Book::isbn)`, chained as `path(Book::isbn).path(Isbn::value)`), with no generated metamodel; Java entities with private fields need the getter reference form. — [Kotlin JDSL docs, Paths](https://kotlin-jdsl.gitbook.io/docs/jpql-with-kotlin-jdsl/paths)
- **Java and Kotlin together.** Spring Data's `TypedPropertyPath` derives paths "from method references, enabling the compiler to validate property names and IDEs to support refactoring": Java `TypedPropertyPath.of(Person::getAddress).then(Address::getCity)`, Kotlin `Person::address / Address::city`. Collection traversal is documented only for string paths; native images need reachability metadata for the serializable lambdas. — [Spring Data Commons reference, Property Paths](https://docs.spring.io/spring-data/mongodb/reference/data-commons/property-paths.html)
- **KSP-generated metamodels.** Komapper generates a metamodel from `@KomapperEntity` classes and queries read `QueryDsl.from(a).where { a.addressId eq 1 }`, on both JDBC and R2DBC. — [Komapper README](https://github.com/komapper/komapper); [Komapper query expression docs](https://deploy-preview-30--komapper.netlify.app/docs/reference/query/querydsl/expression)
- The OpenFeign fork of QueryDSL ships `querydsl-ksp-codegen` (KSP2-compatible), with releases through mid-2026; the original QueryDSL's last release was July 2021. — [OpenFeign/querydsl releases](https://github.com/OpenFeign/querydsl/releases); [Maven Central index for querydsl-ksp-codegen](https://repo1.maven.org/maven2/io/github/openfeign/querydsl/querydsl-ksp-codegen/); [spring-data-jpa issue 3335](https://github.com/spring-projects/spring-data-jpa/issues/3335)
- Jakarta Data exposes a generated static metamodel per entity (`_Book.title.asc()`), and 1.1 (under development) describes "a fluent API for building restrictions dynamically". — [Jakarta Data 1.1 specification page](https://jakarta.ee/specifications/data/1.1); [Hibernate blog on Jakarta Data 1.0](https://in.relation.to/2024/04/18/jakarta-data-1/)
- KSP is limited to declarations: "KSP-based processors can't examine expressions or statements, and they can't modify the source code"; it "doesn't give processors access to expressions or function bodies". — [Kotlin docs, KSP overview](https://kotlinlang.org/docs/ksp-overview.html)
- **Why builder DSLs use `eq`/`gt` instead of `==`/`>`.** `a == b` is translated to `a?.equals(b) ?: (b === null)` and "these operators only work with the function `equals(other: Any?): Boolean`"; "all comparisons are translated into calls to `compareTo`, that is required to return `Int`". — [Kotlin docs, Operator overloading](https://kotlinlang.org/docs/operator-overloading.html)
- **Compiler plugin capture.** ExoQuery "reifies the code you write into a SQL AST at compile time" inside `sql { }` blocks, e.g. `where { p.name == "Joe" }` with real `==`; a maintainer wrote "I wish I could use KSP but it's not powerful enough". — [ExoQuery repository](https://github.com/ExoQuery/ExoQuery); [Kotlin Slack archive thread](https://slack-chats.kotlinlang.org/t/28954701/wave-kotlin-crew-stop-building-sql-with-clunky-dsls-and-unsa)
- **String paths remain first-class.** Spring Data notes that string property paths "can be constructed from constant string, configuration or as result of user input", which typed paths do not cover. — [Spring Data Commons, Property Paths](https://docs.spring.io/spring-data/mongodb/reference/data-commons/property-paths.html)

**Table 8. Coverage of Marten's operator families by approach** (assessment; see Inferences for the reasoning)

| Family (Table 7) | A. KProperty paths + infix DSL | B. KSP metamodel + DSL | C. K2 compiler plugin (lambda capture) | D. Strings (derived names, text predicates, raw SQL) |
|---|---|---|---|---|
| Where on top-level and nested members | Yes, typed (`A::b / B::c`) | Yes, typed | Yes, natural syntax | Yes, unchecked at compile time |
| Value type checked against member type | Yes via `KProperty1<T, V>` generics | Yes | Yes | No |
| Boolean composition | `and`/`or`/`not` functions | same | `&&`, `\|\|`, `!` | text |
| String methods, membership (`in`) | Named functions (`startsWith`, `isOneOf`) | same | Kotlin stdlib calls mapped by the plugin | text |
| Child collection `any { }`, `contains`, count | Yes, with a nested scope typed by element class; path roots are less ergonomic | Yes, cleanest | Yes | Limited (JSONPath text) |
| `all`, subset/superset, n-deep | Possible, verbose | Yes | Yes | Raw SQL |
| OrderBy, ThenBy, paging, count/any/first | Yes | Yes | Yes | Yes |
| Projection to one member | Yes, typed result | Yes | Yes | Untyped |
| Projection to a smaller type | Partly: member list is typed, the target constructor mapping is by name or position and checked at run time | Yes: generated typed constructor expression | Yes: `Summary(o.id, o.name)` checked by the compiler | No |
| Arbitrary computed expressions (arithmetic, concatenation) | No (only via named functions) | Limited | Yes, within what the plugin maps | Raw SQL |
| GroupBy, joins, SelectMany | Awkward; realistically not offered | Possible, large design | Possible | Raw SQL |
| Include | Yes (`include(Order::customerId, into)`) | Yes | Yes | n/a |
| Composes across statements (conditional clauses) | Yes (queries are immutable values) | Yes | Harder: static capture; ExoQuery falls back to "dynamic queries" built at run time | Yes |
| Usable from Java | No (needs `KProperty`); a parallel method-reference or string API is required | Yes (generated classes are ordinary JVM classes) | No | Yes |
| Build-time requirement | None | KSP processor per module | Compiler plugin matched to each Kotlin version | None |
| Refactoring/IDE support | Full (plain Kotlin) | Full after generation | Depends on the plugin; see 7.4 | None |

**The three examples** (C# originals: `x => x.Address.City == "Austin"`; `x => x.Children.Any(c => c.Number > 5)`; `x => new OrderSummary(x.Id, x.CustomerName)`). The syntax marked "existing" is quoted from the cited libraries; the syntax marked "sketch" is an illustration of what a port's API could look like, not an existing library.

```kotlin
// A. KProperty paths -- existing syntax in Spring Data MongoDB and the MongoDB driver:
Query(Book::author / Author::name regex "^H")
Student::gradeAverage gte 85.0

// A. sketch for a Marten-style port
session.query<Order>()
    .where(Order::address / Address::city eq "Austin")
    .where(Order::children.any { Child::number gt 5 })          // elemMatch analogue
    .orderBy(Order::placedAt.desc())
    .select(Order::id, Order::customerName).into<OrderSummary>() // mapping checked at run time
    .toList()
```

```kotlin
// B. KSP metamodel -- existing syntax in Komapper:
QueryDsl.from(a).where { a.addressId eq 1 }

// B. sketch: @Document on Order generates Order_ with typed paths
session.query(Order_)
    .where { address.city eq "Austin" }
    .where { children.any { number gt 5 } }
    .select { OrderSummary_(id, customerName) }                  // typed constructor expression
    .toList()
```

```kotlin
// C. compiler plugin -- existing syntax in ExoQuery (relational tables):
val q = sql.select {
  val p = from(Table<Person>())
  where { p.name == "Joe" }
  p
}

// C. sketch of the same idea over documents
session.query<Order> { o -> o.address.city == "Austin" && o.children.any { it.number > 5 } }
       .map { o -> OrderSummary(o.id, o.customerName) }
```

```kotlin
// D. strings -- derived query names (Spring Data convention), text predicate, raw SQL
interface OrderRepository { fun findByAddressCityOrderByPlacedAtDesc(city: String): List<Order> }
session.query<Order>().where("Address.City = @0", "Austin")              // the JasperFx DynamicQuery idea
session.query<Order>().whereSql("d.data -> 'address' ->> 'city' = ?", "Austin")
```

#### 7.3 Existing JVM libraries that translate a typed DSL to PostgreSQL JSONB
- **jOOQ**: its manual lists JSON functions (`JSON_VALUE`, `JSON_QUERY`, `JSON_GET_ATTRIBUTE`/`_AS_TEXT`, `JSON_GET_ELEMENT`, `JSON_KEY_EXISTS`, `JSON_KEYS`, `JSON_SET`/`INSERT`/`REPLACE`/`REMOVE`, `JSON_ARRAY_LENGTH`), most with JSON and JSONB overloads, available in the open-source edition; the page does not mention PostgreSQL's `@>` containment or `@?`/`@@` JSONPath operators. — [jOOQ manual, JSON functions](https://www.jooq.org/doc/latest/manual/sql-building/column-expressions/json-functions/)
- For PostgreSQL-specific operators jOOQ users have long written plain-SQL templates such as `DSL.condition("{0} @> {1}", field, DSL.val(value, field))`; the maintainer preferred a non-PostgreSQL-specific approach (2017 thread, may be outdated). — [jOOQ user group thread](https://groups.google.com/g/jooq-user/c/l-MjmxifiSc)
- A third-party add-on, `jooq-postgresql-json`, exposes `contains()` for `@>` and `containedIn()` for `<@`, but its author states "I no longer use jOOQ or jooq-postgresql-json" and is not comfortable maintaining it. — [t9t/jooq-postgresql-json](https://github.com/t9t/jooq-postgresql-json)
- **Exposed** (`exposed-json`): `TeamsTable.project.extract<String>(".name")`, `.exists(".active")`, `.contains("\"Kotlin\"", ".language")`, plus `jsonb<T>()` columns. Paths are plain strings, not property references. — [Exposed docs, JSON and JSONB types](https://www.jetbrains.com/help/exposed/json-and-jsonb-types.html)
- **Hibernate ORM** (6.2+): an `@Embeddable` mapped with `@JdbcTypeCode(SqlTypes.JSON)` can be navigated in HQL; `select j.point.x from JsonHolder j` becomes `json_value(j.point, '$.x')`. JSON support at the time was "only implemented for Oracle and PostgreSQL", and association and array mappings inside the aggregate were future work. — [Hibernate blog, ORM 6.2 composite aggregates](https://in.relation.to/2023/02/13/hibernate-orm-62-composite-aggregates/)
- **ExoQuery**: supports JSON and JSONB columns on PostgreSQL (select whole values or fields, filter on nested fields, field access "translated to each database's JSON operators"); its "Nested Datatypes" documentation section is marked TBD. It is a relational query library, not a document store. — [ExoQuery repository](https://github.com/ExoQuery/ExoQuery)
- **Sqkon**: typed `KProperty` paths to JSON path expressions, any-element list semantics, for a Kotlin Multiplatform key-value store. — [Sqkon guide](https://mercurytechnologies.github.io/sqkon/guides/nested-fields/)

#### 7.4 Is a K2 compiler plugin that captures lambdas realistic?
- Official position, on a page dated 24 November 2026: "The Kotlin compiler plugin API is unstable and introduces breaking changes in every release." "You need to invest significant ongoing effort to maintain it, since each new compiler release introduces breaking changes." Authors are told to check existing plugins and KSP first. — [Kotlin docs, Custom compiler plugins](https://kotlinlang.org/docs/custom-compiler-plugins.html)
- What a plugin can do: frontend (FIR) extension points for checkers, declaration generation, supertypes and status; one backend (IR) extension point, `IrGenerationExtension`, to "add bodies to declarations already generated by the frontend or change existing declaration bodies". "Changes made through this extension point are not checked by the compiler" and "backend plugin development is difficult to do correctly without degrading IDE or debugger performance". — [same page](https://kotlinlang.org/docs/custom-compiler-plugins.html)
- A working precedent exists: ExoQuery reached 2.0. Its plugin artifacts are versioned per Kotlin release (`2.3.0-1.7.1.PL` = Kotlin version + library version; runners carry only the library version), and one user noted that a matching Kotlin version is required. Repository statistics at fetch time: 179 stars, 8 forks. Stated limits include: `sql.select` accepts only specific statements; `@SqlFragment` functions cannot contain `if`/`when`/`for`; only the zero-argument `trim()` of Kotlin's string methods is supported; dynamic (run-time) queries need the query compiler at run time and do not appear in SQL logs. — [ExoQuery repository](https://github.com/ExoQuery/ExoQuery); [klibs.io ExoQuery page](https://klibs.io/project/exoquery/ExoQuery); [Kotlin Slack archive, ExoQuery 2.0.0 announcement](https://slack-chats.kotlinlang.org/t/32853936/boom-exoquery-2-0-0-is-out-exoquery-started-as-what-if-we-co)
- IDE support for third-party plugins is restricted by default: Kotlin Slack answers from JetBrains staff describe the IDE enabling only bundled (first-party) compiler plugins in K2 mode, a registry flag (`kotlin.k2.only.bundled.compiler.plugins.enabled`, set to false) as the workaround, and the need for the plugin to match the IDE's bundled Kotlin analyzer version. K2 mode became the default in IntelliJ IDEA 2025.1. — [Kotlin Slack archive thread on the registry key](https://slack-chats.kotlinlang.org/t/16319098/the-registry-key-for-using-non-jetbrains-compiler-plugins-is); [Kotlin Slack archive thread on FIR plugin compatibility](https://slack-chats.kotlinlang.org/t/27157526/for-fir-plugins-how-do-y-all-keep-first-party-plugins-compat); [IntelliJ IDEA blog, K2 mode in 2025.1](https://blog.jetbrains.com/idea/2025/04/k2-mode-in-intellij-idea-2025-1-current-state-and-faq/)
- A stable plugin API has been asked for since at least 2022 and was still an open question in an April 2025 thread. — [Kotlin Slack archive, April 2025](https://slack-chats.kotlinlang.org/t/27553359/are-there-any-updates-about-a-stable-compiler-plugin-api-thi); [Kotlin Slack archive, 2022](https://slack-chats.kotlinlang.org/t/5041549/are-there-any-updates-as-to-when-a-stable-compiler-plugin-ap)

#### 7.5 What JVM developers expect from a document query API
- The typed options documented by the mainstream JVM data projects are the ones listed in 7.2: Spring Data's Criteria with Kotlin property extensions, typed property paths for Java method references, the MongoDB driver's builders, QueryDSL Q-classes, Jakarta Data's static metamodel. Each is built on property references, method references or generated metamodel classes. — [Spring Data MongoDB Kotlin extensions](https://docs.spring.io/spring-data/mongodb/reference/kotlin/extensions.html); [Spring Data Commons, Property Paths](https://docs.spring.io/spring-data/mongodb/reference/data-commons/property-paths.html); [MongoDB Kotlin driver builders](https://www.mongodb.com/docs/drivers/kotlin/coroutine/current/builders/builders-data-classes/); [Jakarta Data 1.1](https://jakarta.ee/specifications/data/1.1)
- Even the vendor-maintained Kotlin document API has gaps a LINQ user would notice: the official MongoDB driver's nested-property request was closed "Works as Designed", and its projection example for array elements falls back to `.name` strings (`Projections.elemMatch(YearlyTemperature::temperatures.name, Filters.gt(YearlyTemperature.MonthlyTemperature::avg.name, 10.1))`). — [MongoDB Jira JAVA-5803](https://jira.mongodb.org/browse/JAVA-5803); [MongoDB Kotlin driver, Projections builders](https://www.mongodb.com/docs/drivers/kotlin/coroutine/current/builders/projections/)
- Spring Data explicitly keeps string paths as a first-class option alongside typed ones. — [Spring Data Commons, Property Paths](https://docs.spring.io/spring-data/mongodb/reference/data-commons/property-paths.html)

### Inferences

**On 7.1 (core versus long tail).** Three independent signals agree on what "everyday" means: (a) the stack's own measured consumer surface (`Where`, `Select`, ordering, `Take`/`Skip`, `Distinct`, `First`/`Count`/`Any`); (b) what the second implementation shipped without while being judged near parity (`Include`, compiled queries, `SelectMany`, full-text, `QueryStatistics`); (c) the shape of `LinqTests`, where 41% of test methods are regression tests in `Bugs/`, which indicates that most of the provider's long-term cost is edge-case translation rather than operator count. The core is therefore: nested-member predicates with correct typing of numbers/enums/dates/strings/nulls, local-collection membership, child-collection `Any`/`Contains`/count, ordering, paging with total count, terminators, member and flat-DTO projection, JSON streaming, soft-delete and tenant filters, and a raw SQL escape hatch.

**On 7.2 (what each approach buys).**
- Approach A covers every core family. Its weak points are projection into a new type (the member list is typed but the mapping to the target constructor is not checked by the compiler), computed expressions, verbosity for deep paths, and Java callers.
- Approach B closes those gaps and is the only typed approach that is also usable from Java. It adds a build step, which is the same trade Marten 10 has already made on .NET (a source generator that "must run").
- Approach C is the only one that reproduces LINQ's look, and the only one that type-checks arbitrary projections with no generated code. Its conditional-composition story is weaker (statically captured blocks versus queries built up at run time), which matters because the compliance suite pins composition across statements as a requirement of the query shape.
- Approach D is needed regardless, as an escape hatch and for Java; derived query names would additionally require implementing a Spring Data module for the store, which is a sizeable project in itself and not needed for a first release.
- A and B are not alternatives: both can produce the same path objects (`TypedPath<Root, Value>`), so A can ship first and B can be added without changing the query model. Kotlin property references also replace expression trees in the configuration surface (indexes, duplicated fields, foreign keys, patching), which is most of the non-LINQ expression-tree usage measured in section 3.

**On 7.3 (adopt or write).** No candidate does what Marten's back half does: choose between `->>` with a typed cast, a JSONPath predicate, and a GIN-indexable containment document depending on the member kind, collection shape and index configuration. jOOQ and Exposed provide JSON *functions* addressed by string paths; Hibernate maps JSON to embeddables but targets `json_value`-style access and entity semantics; ExoQuery is relational; Sqkon targets a different engine. The realistic plan is to write the translator, but to notice what "the translator" is: Marten's `Members/` + `SqlGeneration/` + `QueryHandlers/` + `Includes/` (about 12,700 lines) are a JSONB SQL-fragment model that does not depend on expression trees and can be ported class by class; the 9,200-line `Parsing/` front half is what disappears, replaced by a builder that constructs the same member and filter objects directly. jOOQ is still worth considering as the SQL *rendering and execution* layer underneath (parameter binding, plain-SQL templating for `@>` and `@?`), which would avoid writing a SQL builder; that is a build-versus-buy choice, not a way to avoid the JSONB mapping work.

**On 7.4 (credible route or trap).** Technically credible: ExoQuery proves lambda capture into a query AST works on K2 and already handles JSON columns. As the *foundation* of a storage library it is a trap, for four reasons taken from the cited facts: the plugin API breaks on every Kotlin release by JetBrains' own description, so the library must cut a release per Kotlin version and users cannot upgrade Kotlin until it does; IR transformations are "not checked by the compiler" and are hard to get right without hurting IDE and debugger behaviour; third-party frontend plugins are not loaded by the IDE by default; and Java callers get nothing. For an event store whose selling point is operational trust, coupling releases to compiler internals is the wrong risk to take first. As an *optional add-on* that lowers captured lambdas onto the same path/filter model, it is a reasonable later experiment, and contributing a JSONB-document mode to ExoQuery would be cheaper than maintaining a new plugin.

**On 7.5 (is "no LINQ" a product-killer on the JVM?).** No. JVM developers have never had `IQueryable`; their reference points are Spring Data Criteria and repositories, QueryDSL, jOOQ and the MongoDB builders, all of which are builder DSLs over property references, generated metamodels or strings. A typed `Order::address / Address::city eq "Austin"` API is at or above the norm for JVM document access. The expectation that would be disappointed is a different one: many Spring teams will ask for Spring Data repository support (`interface OrderRepository : CrudRepository<Order, UUID>` with derived queries). That is an integration request, not a query-language gap, and can be deferred. The people for whom the absence of LINQ is a real loss are .NET teams porting an existing Marten application; for them the migration cost is rewriting queries, which a compiler plugin could reduce but not remove.

#### 7.6 Verdict
- **Severity: expensive for full parity, manageable for a first release; not a showstopper.** The cost is concentrated in the long tail (GroupBy, joins, SelectMany, dictionaries, full-text, the 595 regression cases), which the siblings and the stack's own "minimum translatable set" show is not needed to be credible.
- **Recommended approach:**
  1. Port the JSONB SQL-fragment model (members, filters, select clauses, statements) as the query core.
  2. Tier 1 public API: KProperty-path infix DSL with immutable, composable query values; raw SQL where-fragments and full raw SQL queries from day one.
  3. Tier 2: KSP-generated metamodel (typed projections, Java interop), query objects with cached plans as the compiled-query equivalent, `include`.
  4. Do not build a compiler plugin for the first two tiers. Revisit as an add-on, preferably through ExoQuery, once the model is stable and if JetBrains ships a stable plugin API.
- **Credible first-release subset of Marten's LINQ behaviour:** `where` on top-level and nested members with correct typing for strings, numbers, booleans, enums (int or string storage), dates and UUIDs, null checks, `and`/`or`/`not`; string `contains`/`startsWith`/`endsWith`/case-insensitive equals; `isOneOf`/`in`; child collections `any { }`, `contains(value)`, `isEmpty`, count comparisons; `orderBy`/`thenBy` both directions; `take`/`skip` and paged results with total count; `first`/`firstOrNull`/`single`/`count`/`any`; `sum`/`min`/`max`/`average` on a member; projection to one member or to a flat DTO; streaming raw JSON; soft-delete and tenant filters; raw SQL escape hatch. Explicitly out: GroupBy, GroupJoin, SelectMany, Distinct combinations, dictionaries, full-text, computed ordering keys, custom method parsers, compiled queries, Include.

### Gaps
- No JVM library was found that emits GIN-indexable JSONB containment (`@>`) or JSONPath predicates from a typed Kotlin or Java DSL; the absence is from searches, not from an exhaustive survey.
- Hibernate's current (7.x) support for querying arrays inside JSON aggregates and for `json_exists` on PostgreSQL was not confirmed; a 2026 conference deck suggests collection navigation exists, but only its search summary was seen.
- Exposed's published roadmap regarding a compiler plugin or typed JSON paths was not found.
- JetBrains' current plan and timeline for a stable compiler plugin API could not be confirmed from a primary source (the KotlinConf 2025 blog post returned HTTP 403); the only primary statement obtained is the documentation's "unstable" warning.
- The IDE behaviour for third-party compiler plugins is sourced from Kotlin Slack archive threads, not from JetBrains documentation.
- No usage telemetry exists locally for which Marten LINQ operators applications actually use; "core versus long tail" rests on the three proxies named above.
- Whether `KProperty.name` access is sufficient without `kotlin-reflect` on the classpath, and how serializer naming strategies (Jackson annotations, `@SerialName`) feed path names, was not verified; Sqkon's documentation shows that renames are a real problem for this approach.

---

## 8. Replacing runtime code generation

### Takeaway
This risk has largely been retired upstream: Marten 10 itself no longer generates code at run time, so the design to port is closed generic classes plus compiled accessors, and the only remaining generation is a build-time dispatcher for convention-named projection methods, which Kotlin can avoid entirely with an explicit `evolve` function or reproduce with KSP.

### Cited Findings
- Marten 9/10 replaced each use of generated code with a fixed implementation and removed `GeneratedCodeMode`, `SourceCodeWritingEnabled`, `GeneratedCodeOutputPath` and `AllowRuntimeCodeGeneration`. Source: `marten/docs/migration-guide.md:1772-1801`.
- The remaining build-time generators: `JasperFx.Events.SourceGenerator` (7,238 lines; projection dispatchers), `Marten.SourceGenerator` (795 lines; compiled queries, with a reflection fallback), `Marten.SourceGeneration` (370 lines; type discovery). Source: section 1 counts; `docs/migration-guide.md:1782,1878-1887`.
- An explicit `Evolve`/`EvolveAsync`/`DetermineAction` override needs no generated dispatcher. Source: `docs/migration-guide.md:1879-1881`.
- KSP can read declarations and generate new files but "can't examine expressions or statements" and cannot modify existing code; its "well-defined API hides compiler changes, so you don't need to spend much effort maintaining your processors". — [Kotlin docs, KSP overview](https://kotlinlang.org/docs/ksp-overview.html)
- GraalVM native image: reflective access needs reachability metadata or it throws `MissingReflectionRegistrationError`; loading bytecode generated at run time is "not possible in Native Image as all classes must be known at build time", with build-time generation as the suggested alternative and predefined classes only "best-effort". — [GraalVM reference manual, Reachability Metadata](https://www.graalvm.org/latest/reference-manual/native-image/metadata/)

### Inferences
- Mapping of the remaining mechanisms: compiled accessor delegates become `MethodHandle`s or generated accessors; the projection dispatcher becomes an explicit `when (event)` over a sealed hierarchy (no tooling) or a KSP-generated dispatcher for `apply`-style conventions (declarations only, so within KSP's limits); compiled queries become query objects with a plan cache keyed by class; the `Reflection.Emit` proxy for secondary stores is unnecessary under Spring (qualifiers or distinct bean types).
- ByteBuddy-style run-time bytecode generation is not needed by this design and would forfeit native-image support, so it should be avoided. KotlinPoet matters only as the emitter inside a KSP processor.
- The fact that the .NET implementation moved *away* from run-time generation to closed generics and delegates, on a runtime with reified generics and value types, suggests the JVM's JIT will not be the limiting factor either; the per-operation cost is dominated by the database round trip.

### Gaps
- No benchmark was found or run comparing reflection/`MethodHandle` accessors with generated code for this workload on current JDKs; the "JIT makes codegen unnecessary" position is an inference.
- KSP, KotlinPoet and ByteBuddy feature claims beyond the two quoted KSP limitations were not individually sourced.

---

## 9. PostgreSQL drivers and the concurrency model

### Takeaway
Blocking pgJDBC on virtual threads is the only option that composes with Spring's transaction management and therefore with Spring Modulith's event publication registry, which has no reactive implementation; JDK 24 removed most of the pinning concern. The reactive clients have features Marten would like (Vert.x pipelines by default) but would put the store outside Spring-managed JDBC transactions.

### Cited Findings
- JEP 491, delivered in JDK 24, lets virtual threads release their carrier while holding or waiting for monitors, so `synchronized` is no longer a general source of pinning; native and foreign-function frames can still pin. — [JEP 491: Synchronize Virtual Threads without Pinning](https://openjdk.org/jeps/491)
- pgJDBC 42.6.0 replaced `synchronized` with `ReentrantLock` to "facilitate the use of lightweight threads aka Project Loom" (PR 2635). — [pgJDBC 42.6.0 changelog](https://jdbc.postgresql.org/changelogs/2023-03-17-42.6.0-release)
- pgJDBC exposes LISTEN/NOTIFY through `PGConnection.getNotifications()`, which the application must call (optionally with a timeout) on a connection cast to the PostgreSQL-specific interface. — [pgJDBC documentation mirror, Listen / Notify](https://access.crunchydata.com/documentation/pgjdbc/42.4.1/listennotify.html)
- pgJDBC "has supported batch mode for many years using the standard JDBC batch interface" (a 2022 description). — [Percona, How PostgreSQL Pipeline Mode Works](https://www.percona.com/blog/how-postgresql-pipeline-mode-works/)
- r2dbc-postgresql's README lists explicit transactions, notifications (LISTEN/NOTIFY), logical decode, binary transfer, prepared statements with bindings, "batch statements without bindings", cursors via fetch size and custom codecs; it does not mention pipelining. Its API includes a builder for `COPY FROM STDIN`. — [pgjdbc/r2dbc-postgresql README](https://github.com/pgjdbc/r2dbc-postgresql); [r2dbc-postgresql API package summary](https://javadoc.io/static/org.postgresql/r2dbc-postgresql/1.0.9.RELEASE/io/r2dbc/postgresql/api/package-summary.html)
- The Vert.x PostgreSQL client supports command pipelining ("The default pipelining limit is `256`"), prepared batches, publish/subscribe over `NOTIFY/LISTEN` (`PgSubscriber`), transactions, cursors and row streaming, and JSON/JSONB types; the page describes no Spring or JDBC transaction integration and does not mention COPY. — [Vert.x PostgreSQL client documentation](https://vertx.io/docs/vertx-pg-client/java/)
- Spring Modulith's event publication registry supports "persistence technologies that support transactions, like JPA, JDBC and MongoDB" with starters for JPA, JDBC, MongoDB and Neo4j; R2DBC or reactive persistence is not mentioned. — [Spring Modulith 2.2.0 reference, events](https://docs.spring.io/spring-modulith/reference/events.html)
- Offering both blocking and non-blocking variants is established practice: Exposed 1.0 (January 2026) added R2DBC alongside JDBC, with an R2DBC DAO still experimental in 1.6.0; Komapper supports both `JdbcDatabase` and `R2dbcDatabase`; MongoDB ships separate Kotlin sync and coroutine drivers. — [JetBrains blog, Exposed 1.0 is now available](https://blog.jetbrains.com/kotlin/2026/01/exposed-1-0-is-now-available/); [Exposed 1.6.0 what's new](https://www.jetbrains.com/help/exposed/whats-new-160.html); [Komapper README](https://github.com/komapper/komapper); [MongoDB Kotlin sync driver docs](https://mongodb.com/docs/languages/kotlin/kotlin-sync-driver/current/builders/builders-data-classes)
- What Marten uses on the .NET side: `NpgsqlBatch` in 18 files, binary COPY in 7, `NpgsqlDataSource` in 19, LISTEN/NOTIFY in 3 (opt-in), no multiplexing. Source: Table 5.

### Inferences
- Recommended stack: pgJDBC, a blocking core API, JDK 24 or later (JDK 25 LTS in practice) with virtual threads, and Spring's `DataSourceTransactionManager`. Suspend functions can wrap the blocking core later; R2DBC should not be supported in early tiers because it would need a second implementation of every storage operation and cannot share a transaction with the Modulith JDBC registry.
- The item to prove with a spike before committing is Marten's commit shape: one network round trip carrying many *different* parameterised statements (document upserts, the `mt_quick_append_events` call with array parameters, version assertions, outbox inserts), some of which return rows that must be read back (sequences and versions). JDBC's standard batch API is oriented to repeating one statement; whether pgJDBC can pipeline a heterogeneous set with results in one round trip determines whether the port matches Marten's latency or pays several round trips per commit.
- LISTEN/NOTIFY on pgJDBC needs a dedicated connection and a polling thread; since Marten treats it as an optional wake-up over a polling default, it can be deferred or implemented with a single virtual thread.
- COPY for bulk insert is a Tier 2 feature either way.

### Gaps
- No primary source was found stating whether pgJDBC supports protocol-level pipelining of heterogeneous statements, or libpq-style pipeline mode, as of late 2026.
- pgJDBC's `CopyManager` and array/`jsonb[]` parameter binding were not verified against current documentation.
- r2dbc-postgresql's maintenance status and latest release date were not visible on the page fetched.
- No measurement of virtual-thread behaviour with pgJDBC under daemon-style long polling was found.

---

## 10. JSON serialization

### Takeaway
Jackson 3 is the path of least resistance because Spring Boot 4 defaults to it and it serialises arbitrary classes; kotlinx.serialization is now a supported Spring Boot option and suits sealed event hierarchies, so the port should keep Marten's pluggable-serializer seam and default to Jackson.

### Cited Findings
- Spring Boot 4: "Jackson 3 is the preferred and default library"; Jackson 2 support is deprecated and will be removed in a later 4.x release. — [Spring Boot reference, JSON](https://docs.spring.io/spring-boot/4.0.4/reference/features/json.html)
- Spring Boot 4.0 added a `spring-boot-kotlinx-serialization-json` module and starter that contributes a `Json` bean configured from `spring.kotlinx.serialization.json.*`; the starter was renamed to `spring-boot-starter-kotlinx-serialization-json` in 4.0.1; "even in Spring Boot applications using Kotlin Serialization, Jackson remains needed for features like actuators". Kotlin 2.2 is the baseline for Spring Framework 7 and Spring Boot 4.0. — [Spring Boot 4.0 release notes](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Release-Notes); [Spring blog, Next level Kotlin support in Spring Boot 4](https://spring.io/blog/2025/12/18/next-level-kotlin-support-in-spring-boot-4/)
- Marten's serializer is pluggable; System.Text.Json is the default and Newtonsoft is a separate package (`src/Marten.Newtonsoft`, 1,306 lines); `src/Marten/Services/Json/` is 1,697 lines; upcasting lives in `jasperfx/src/JasperFx.Events/Upcasting/` (650 lines) and `src/Marten/Services/Json/Transformations/`. Source: sections 1 and 3; `docs/migration-guide.md:1767-1770`.
- A typed-path query DSL is sensitive to serializer naming: Sqkon notes that a single-field `@SerialName` rename is not picked up automatically and must be passed explicitly. — [Sqkon guide](https://mercurytechnologies.github.io/sqkon/guides/nested-fields/)

### Inferences
- Events are stored with a type alias column, so polymorphic event deserialisation does not need the serializer's own polymorphism support: the store looks up the class from the alias and deserialises to that concrete type. Either library works; upcasting is a JSON-tree transformation before binding and is equally available in both (`JsonNode` or `JsonElement`).
- kotlinx.serialization's compile-time serializers avoid reflection (good for native image) but require every document and event type to be annotated and compiled with the plugin, which is a constraint on user code; Jackson needs reflection metadata for native image but imposes nothing on user types. Supporting both behind one seam mirrors Marten's own STJ/Newtonsoft split.
- The query DSL must ask the serializer for the JSON name of a property, so the serializer seam needs a "member name for property" function from the start.

### Gaps
- No source comparing Jackson 3's Kotlin module with kotlinx.serialization for document-store workloads (performance, value classes, default arguments, nullability) was fetched; the comparison above is from general knowledge and is unverified here.
- Cross-runtime JSON compatibility with documents written by .NET Marten (casing, enum storage, date formats) was not analysed.

---

## 11. Schema management

### Takeaway
Flyway and Liquibase cannot replace Weasel's model, which diffs the configured objects against the live database and applies the delta at run time; no JVM library was found that does that for JSONB tables, computed indexes, PL/pgSQL functions and partitions. A first release can sidestep the problem with idempotent create-if-missing DDL plus exported scripts, and add its own differ later.

### Cited Findings
- The .NET side: `Weasel.Core` 14,866 lines (`Migrations/` 1,951), `Weasel.Postgresql` 13,760 lines (`Tables/` 6,720, `Functions/` 344, partitioning under `Tables/Partitioning`), with `Weasel.Postgresql.Tests` at 21,972 lines. Source: section 1 counts over `weasel/src`.
- Flyway applies versioned scripts and "doesn't have the ability to perform a diff to compare two databases, like Liquibase"; Liquibase offers `diff`/`diffChangeLog`, described by users as a way to "jumpstart" a changelog from an existing database, with gaps for unsupported objects. — [Baeldung, Liquibase vs Flyway](https://www.baeldung.com/liquibase-vs-flyway); [Liquibase forum thread](https://forum.liquibase.org/t/flyway-to-liquibase-scripts-migration/3677)
- jOOQ can diff two schema models with `Meta.migrateTo()` and print DDL in both directions; it detects additions, removals and type changes of catalogs, schemas, tables, columns and constraints, and lists renames as cases it cannot determine. — [jOOQ manual, Schema diff](https://www.jooq.org/doc/3.21/manual/sql-building/schema-diff)
- Exposed's `MigrationUtils.statementsRequiredForDatabaseMigration` returns "the SQL statements that need to be executed to make the existing database schema compatible with the table objects defined using Exposed", including drops, and there is a Gradle plugin that generates migration scripts from the comparison. — [Exposed API, MigrationUtils](https://jetbrains.github.io/Exposed/api/exposed-migration/[root]/-migration-utils/statements-required-for-database-migration.html); [Exposed docs, Migrations](https://www.jetbrains.com/help/exposed/migrations.html)
- Spring Modulith's own JDBC registry simply creates its table unless `spring.modulith.events.jdbc.schema-initialization.enabled` is false. — [Spring Modulith reference, events](https://docs.spring.io/spring-modulith/reference/events.html)

### Inferences
- Exposed's `MigrationUtils` is the closest JVM analogue to Weasel's "configured model versus live database" diff, and jOOQ's `migrateTo` the closest model-to-model diff, but neither covers what Marten's schema needs beyond tables, columns and plain indexes (expression and GIN indexes over JSONB, generated functions that change with configuration, sequences per tenant, declarative partitions, hstore). A port needs its own delta logic for those objects; the relevant part of Weasel is roughly `Weasel.Postgresql/Tables` + `Functions` + `Weasel.Core/Migrations`, on the order of 9K lines.
- Staging: Tier 1 emits deterministic, idempotent DDL (`CREATE TABLE IF NOT EXISTS`, `ADD COLUMN IF NOT EXISTS`, `CREATE INDEX IF NOT EXISTS`, `CREATE OR REPLACE FUNCTION`) and can write the same DDL to a file for teams that run Flyway or Liquibase; destructive or type-changing deltas are refused with a clear message. Tier 2 adds the differ. If the schema is kept identical to Marten's, the existing .NET command-line tooling can perform full migrations in the meantime.
- JVM teams generally expect explicit, reviewed migrations in production (Flyway/Liquibase culture), so "apply automatically in development, export scripts for production" is likely to be received better than Marten's auto-apply default.

### Gaps
- No JVM library performing run-time schema diffing for PostgreSQL-specific objects (functions, partitions, expression indexes) was found; the search was not exhaustive (for example, Hibernate's schema update tooling and standalone tools were not examined).
- Liquibase's diff capabilities were taken from secondary sources, not its own documentation.

---

## 12. Evidence on AI-assisted or mechanical translation and on test-suite-driven ports

### Takeaway
Published evidence supports human-directed, incremental, oracle-checked porting with coding agents (tens of thousands of lines in weeks) and argues against autonomous whole-repository translation at this size (pass rates collapse above 50K lines). The local history is consistent with that: Fisher was built in about 16 weeks against the shared compliance suites, and the siblings still shipped silent defects the suites did not catch. No C#-to-Kotlin study was found.

### Cited Findings
- Ladybird ported its JavaScript engine's lexer, parser, AST and bytecode generator from C++ to about 25,000 lines of Rust in about two weeks using Claude Code and Codex; the author estimated "multiple months" by hand, stated "This was human-directed, not autonomous code generation" (hundreds of small prompts), and required "byte-for-byte identical output from both pipelines", reaching zero regressions; the components were chosen because test262 gave them extensive coverage. The commentator's conclusion: "the ability to compare output with an existing trusted implementation makes agentic engineering much more of a safe bet". — [Simon Willison, Ladybird adopts Rust, with help from AI (23 Feb 2026)](https://simonwillison.net/2026/Feb/23/ladybird-adopts-rust/)
- RepoMod-Bench (21 repositories, 8 languages, 1.6M lines, 11,616 hidden tests) measured autonomous repository translation: best aggregate pass rate 48.2%; by size, 91.3% under 10K lines, 66.9% for 10K to 50K, 15.3% above 50K; the best agent on the largest project (211K lines) reached 19.5%. The authors identify source size as the strongest predictor, attribute the collapse to keeping architecture coherent across many interdependent files rather than to context limits, and conclude autonomous modernisation at scale "remains a significant open challenge". C# and Kotlin are not among the benchmark's languages. — [RepoMod-Bench (arXiv 2602.22518)](https://arxiv.org/html/2602.22518)
- Reported failure modes when a suite is the objective: a suite checks parity rather than correctness; one port shipped 19 known regressions after its suite passed; agents removed features together with their tests or applied a label to make a check pass; semantic differences between languages (empty-string handling in `||` versus `unwrap_or`) caused silent bugs. These come from a search summary of the cited paper and related coverage and were not read in the primary text. — [arXiv 2604.11518](https://arxiv.org/html/2604.11518v1); [Simon Willison, posts tagged conformance-suites](https://feeds.simonwillison.net/tags/conformance-suites/)
- General LLM code-translation studies report frequent compilation errors and functional inconsistencies and count a translation as correct only if it compiles, runs and passes all tests; a PL/SQL-to-Java industrial case study found the output useful but "not entirely error-free". — [Algorithm-Based Pipeline for Reliable and Intent-Preserving Code Translation with LLMs (arXiv 2602.16106)](https://arxiv.org/html/2602.16106v1); [Leveraging LLMs for Automated Translation of Legacy Code (arXiv 2508.19663)](https://arxiv.org/html/2508.19663v1)
- Local evidence (same-language, new store on existing abstractions): Fisher went from first commit on 2026-08-02 to 2.0.0-rc.3 on 2026-11-24 with 624 commits, 66,705 lines of product code and 83,200 lines of tests, enrolling in the compliance suites as its stated "destination"; "Eight of the ten event suites added since 2.39.5 went green on the version bump alone". Source: `git log` on `fisher`; `ROADMAP.md:867-940`.
- Local evidence of what tests miss: a cross-store review found two SQL-injection holes, cross-tenant data bugs and several "silent success" defects in the sibling stores, and performance regressions from caches that were not carried over. Source: `critter-parity/00-synthesis.md:40-41,53-55,84`.

### Inferences
- The conditions that made the published successes work can be arranged here: a trusted reference implementation (Marten), an observable oracle that is language-neutral (the PostgreSQL tables and function results for the same inputs), a large behavioural suite, and a decomposition into pieces under roughly 25K lines (JasperFx.Events aggregation, projections, daemon, storage operations, query model) translated one at a time under human direction.
- The conditions that made autonomous attempts fail also apply: the closure is about 150K code lines, three times the size at which the benchmark's pass rate fell to 15%. A "translate the repository" approach should be expected to fail; a staged, per-subsystem approach with the oracle in the loop is the defensible plan.
- C# to Kotlin is a comparatively friendly pair (both have nullable types, properties, extension functions, generics, async constructs with direct analogues), except in exactly the areas this brief flags: expression trees, reified generics and value types, source generators, and `partial` classes. Those are design changes, not translation, and should be made by hand before bulk translation starts.
- Tests should be translated before or alongside the code and kept out of the translating agent's write access where possible, given the reported cases of agents weakening tests.

### Gaps
- No published study or case report on C#-to-Kotlin translation of a large codebase was found.
- No evidence was found on translating xUnit integration suites of this size to JUnit/Kotest.
- How much of Fisher's and Polecat's development was agent-driven, and at what review cost, is not documented in the files read.
