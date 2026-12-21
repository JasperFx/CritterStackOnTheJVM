# Critter Stack on the JVM

Exploratory port of the Critter Stack's storage layer (Marten, with the parts of JasperFx.Events and Weasel it needs) to Kotlin on the JVM, on PostgreSQL. The project's name is not decided. Today the code is a set of spikes; see `docs/`.

## Project direction (Jeremy, 2026-12-21)

These are the owner's initial thoughts. Treat them as the brief, and ask before working against one.

- **Name:** no strong opinion yet. Candidates considered: "Stoat" (reuses existing graphics), "JMarten" (disliked).
- **Naming, provisional:** "For right now, let's call the JVM libraries `CritterStack.*`". This is the working name; the final call stays open (the `choose-name` node in the critterstack plan `jvm-phase-1`). Since #2 the code uses it: packages are `critterstack.*`, modules `core`, `migrations`, `storage`, and the Gradle root project is `critterstack-jvm`. The Docker Compose project name still follows the checkout folder.
- **Language:** Kotlin. Concern: intended Wolverine-style capabilities could cut off usage from plain Java. Every public API needs a usable Java path. Kotlin-only mechanisms (`inline`/`reified`, `suspend`, compiler plugins, property-reference DSLs) must not be the only way in.
- **Projections:** shrink to `Evolve()` / `EvolveAsync()` signatures only. How far to go depends on what Kotlin's source generation (KSP) can actually do. No convention-discovered `Apply`/`Create`/`ShouldDelete` methods.
- **JSON serialization is not pluggable.**
- **No automatic dirty checking.**
- **Wire interoperability with CritterWatch is a big deal.** A JVM service must be monitorable and operable by CritterWatch like a .NET Critter Stack service.
- **Database naming and schema design are exactly Marten's**, for easier convergence later: same table, column, function and index names and layouts.
- **Outbox: not in the initial phase.** When it comes, design it completely on Wolverine's outbox, with a **single commit just like Wolverine**: outbox rows ride the same composite as the events and documents. *Also* support integration with namastack-outbox and Spring Modulith as options. Background: `docs/research/outbox-mechanics/`.
- **Port the tests and the implementation.** At every point, adapt Marten, Weasel, JasperFx and Wolverine tests, and whatever implementation makes sense, instead of designing from scratch. The C# tests are the specification; name ported tests so the original can be found (class and test name).
- **The shared compliance suites are the JVM's specification:** "we'll assume that everything in the jasperfx compliance tests are a candidate for the JVM work, except that we will NOT support the automatic dirty checking for documents in the JVM." That is JasperFx.Events.ComplianceTests (90 suites, 1,096 facts); the document session-tracking/dirty-tracking facts are out.

## Packages (Jeremy, 2026-12-21; "for now")

1. **Core**: abstractions, if any (the JasperFx / JasperFx.Events role).
2. **Database migrations**: based on Weasel / Weasel.Postgresql, just for the database migrations aspect.
3. **Storage**: the Marten role.
4. **TBD: minimal Wolverine**: command handlers, an outbox, local queueing.
5. **RabbitMQ**.
6. **AWS SQS**.

Modules 1–3 exist as Gradle modules (issue #2): `core`, `migrations` and `storage`, under the provisional
`CritterStack.*` names (packages `critterstack.*`). Jeremy decided on #2 that spike 1's `CommandBuilder`, composite
execution and the retry loop with its classifiers live in **storage**: they are pgJDBC-specific, and core stays free of
pgJDBC. `migrations` is a skeleton until a spike builds something for it.

## Decisions made during the spikes (2026-12-21)

- **Driver:** pgJDBC with one composite `PreparedStatement` per unit of work: one Sync, autocommit off. Page at ≤ 255 statements and < 65,535 total parameters.
- **Allocations:** no fixed budget. Minimise them, and attribute every byte above the raw-JDBC floor (`docs/spikes/01-batching-and-resiliency/FINDINGS.md`).
- **Retries:** a hand-written Kotlin `inline` loop, 0 B/op. Go beyond Marten on .NET wherever the JVM can prove an attempt left nothing behind (`WriteRetryRules.BeyondMarten`, the default), and keep the "Better than Marten on .NET" list with evidence.
- **Transactions:** the store owns its transaction by default. Joining a Spring-managed transaction is opt-in (spike 2, `docs/spikes/02-transaction-ownership/FINDINGS.md`). The outbox, when built, commits in the store's own transaction (mode A); namastack-outbox and Spring Modulith are reserved for the Spring-joined modes.
- **Concurrency model:** blocking core on JDK 25 virtual threads. No `ThreadLocal` pooling.
- **Projections (spike 3, `docs/spikes/03-conventional-projections/FINDINGS.md`):** an explicit `evolve` / `evolveAsync` is the path everyone has and the only one Java needs (plain `javac`, no KSP, no Kotlin). Kotlin may also use conventional `create` / `apply` / `shouldDelete` through the KSP processor (`core-ksp`). An explicit `evolve`'s event set is declared (a sealed event type, or `@Handles`), never scanned from its body; no compiler plugin.
- **Ambient-transaction guard:** an owned-mode command inside an active Spring transaction on the same DataSource fails fast by default; opt out with `PipelineOptions.allowAmbientTransaction` (spike 2 Q6; confirmed by Jeremy).
- **Optimistic version conflicts:** re-run inside the command pipeline by default (spike 2; confirmed by Jeremy).
- **Store-owned outbox:** a later follow-up, out of the initial phase entirely (confirmed by Jeremy). When built it copies Wolverine's design with a single commit; namastack-outbox and Spring Modulith are options.

## Working rules

- Push straight to `main`; no PRs for now. Never force-push.
- This repository is public. Never commit machine-specific paths, credentials or anything private.
- Measured vs inferred: findings mark anything not measured as *(inferred)*.
- **Nothing gets published (released) until [issue #1](https://github.com/JasperFx/CritterStackOnTheJVM/issues/1) closes:** eliminate SQL injection by construction (values only bind as parameters, identifiers go through a quote_ident-style type, stored values are untrusted, no `${…}` inside SQL strings, a build gate for both quoting styles, fuzz tests, and Marten's injection tests ported with each feature).

## Build & test

**Prerequisites:** Docker, and a JDK 25 (the Gradle wrapper's toolchain asks for 25; any JDK can launch Gradle).

```bash
docker compose up -d     # PostgreSQL latest on 15432, PostgreSQL 15 on 15433, Toxiproxy API on 18474
```

The ports deliberately avoid 5432, so the spikes never touch a local Marten database. Toxiproxy proxies 16432 →
PostgreSQL latest and 16433 → PostgreSQL 15 (`toxiproxy/config.json`). Tests connect as `postgres`/`postgres` to the
`spike` database.

| Command | What it runs |
|---|---|
| `./gradlew :storage:test` | storage: spike 1's builder, execution, classifiers, retries and spike 2 Q1 (handler pipeline) |
| `./gradlew :spikes:test` | spike-only experiments: the pgJDBC internal-API attribution, composite caching, and the error matrix |
| `./gradlew :spring:test` | the `spring/` module: spike 2 modes B and C, Modulith, cost per command, the footgun guard |
| `./gradlew :storage:test :spikes:test :spring:test -Dspike.pg=15` | the same against PostgreSQL 15 (ports 15433 / 16433) |
| `./gradlew :core-ksp:test :core-ksp-it:test :core-javac-it:test` | spike 3: the KSP processor's ported generator tests (kctfork, in-process), Gradle-built subjects, and the plain-`javac` Java path. No database |
| `./gradlew :storage:test :spikes:test -PskipDisruptive` | leaves out the `@Tag("disruptive")` tests (below) |
| `./gradlew :spikes:jmh` | spike 1's JMH benchmarks with `-prof gc`. Filter with `-Pjmh.includes=Builder`; `-Pjmh.fork`, `-Pjmh.wi`, `-Pjmh.i`, `-Pjmh.jvmArgsAppend="-XX:-DoEscapeAnalysis"`, `-Pjmh.profilers="gc\|async:libPath=…;event=alloc"`, `-Pjmh.resultsFile=…` |
| `./gradlew :core-ksp-it:jmh` | spike 3's dispatch benchmark (generated vs hand-written `when`) |
| `./gradlew :spring:test --tests '*ModulithAllocationProfile*' -Pasprof=/path/to/libasyncProfiler.dylib` | the Spring allocation profile, written to `profiles/spring-alloc.collapsed` and read with `tools/alloc_attribution_spring.py` |

- Always prefix a task with its project (`:storage:test`, `:spring:test`). A bare `test` runs in every module, and a
  `--tests` filter then fails in the modules that do not have the class.
- Measured evidence is regenerated into `build/spike-results/*.md`. The findings documents quote those files.
- **Some tests are disruptive**, and are tagged `@Tag("disruptive")`. `ErrorMatrixTests` (in `spikes`) restarts the
  PostgreSQL container, and the zombie-backend test in `RetryTests` disconnects the Toxiproxy container from its
  network to simulate a partition. Run them only while nothing else uses these containers; `-PskipDisruptive` leaves
  them out.
- Tests run one class at a time against one shared `spike` database (`maxParallelForks = 1`); `Db.resetSchema()` drops
  and recreates the Marten-shaped tables.

**Layout** (issue #2). The root project has no sources; every package is a module:

| Module | Package | Role |
|---|---|---|
| `core` | `critterstack.projections` | CritterStack.Core, the JasperFx / JasperFx.Events role. Pure Java with no dependencies: the projection API from spike 3 |
| `core-kotlin` | `critterstack.projections` | Kotlin-only additions to core (`SuspendEvolver`) |
| `core-ksp` | `critterstack.projections.ksp` | the KSP processor for conventional projections |
| `migrations` | `critterstack.migrations` | CritterStack.Migrations, the Weasel role, migrations only. A skeleton |
| `storage` | `critterstack.storage` | CritterStack.Storage, the Marten role: `CommandBuilder`, pooled arrays, operations, `UnitOfWork` / `BatchExecutor` / `BatchedQuery`, the retry loop and classifiers, the handler pipeline. Its `testFixtures` (`critterstack.storage.testing`: `Db`, `Toxi`, `WireCounter`, `Results`, `Fixtures`, `Matrix`, `Accounts`, and `spike-schema.sql`) are shared with `spring` and `spikes` |
| `spring` | `critterstack.spring` | the Spring / Spring Modulith integration (spike 2) |
| `core-ksp-it`, `core-javac-it` | `subjects`, `plainjava` | spike 3's build-shape tests: aggregates compiled by the processor in Gradle, and the javac-only Java path |
| `spikes` | `critterstack.spikes` | spike-only code: the pgJDBC internal-API experiment, composite caching, the error matrix, spike 1's benchmarks. It reaches storage's `internal` seams as a Kotlin friend module (`friendPaths` in its build file) |

`tools/` holds the allocation-attribution scripts.
