# Critter Stack on the JVM

Exploratory port of the Critter Stack's storage layer (Marten, with the parts of JasperFx.Events and Weasel it needs) to Kotlin on the JVM, on PostgreSQL. The project's name is not decided. Today the code is a set of spikes; see `docs/`.

## Project direction (Jeremy, 2026-12-21)

These are the owner's initial thoughts. Treat them as the brief, and ask before working against one.

- **Name:** no strong opinion yet. Candidates considered: "Stoat" (reuses existing graphics), "JMarten" (disliked).
- **Naming, provisional:** "For right now, let's call the JVM libraries `CritterStack.*`". This is the working name; the final call stays open (the `choose-name` node in the critterstack plan `jvm-phase-1`). Since #2 the code uses it: packages are `critterstack.*`, modules `core`, `weasel`, `storage`, and the Gradle root project is `critterstack-jvm`. The Docker Compose project name still follows the checkout folder.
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
2. **The Weasel-like library**: low-level JDBC (command building, batched execution, retries) and database migrations. Jeremy on #2: "Any low level jdbc code should go in the Weasel like library".
3. **Storage**: the Marten role.
4. **TBD: minimal Wolverine**: command handlers, an outbox, local queueing.
5. **RabbitMQ**.
6. **AWS SQS**.

Modules 1–3 exist as Gradle modules (issue #2), under the provisional `CritterStack.*` names: `core`
(`critterstack.events`, `critterstack.projections`), `weasel` (`critterstack.weasel`) and `storage` (`critterstack.storage`). Package 2's module
is named `weasel`, not `migrations`, because it holds all low-level JDBC: the `CommandBuilder` and pooled binary array
parameters, batched execution with per-statement result dispatch (`UnitOfWork`, `BatchExecutor`, `BatchedQuery`),
connection and transaction phases, the SQLSTATE classifiers and the inline retry loop. Migrations will join it.
`storage` builds on it with the Marten-shaped operations and the aggregate handler pipeline.

**The `weasel` module's future** (Jeremy, 2026-12-21): "Let's plan on eliminating the `weasel` name inside of the JVM
work at some point. Maybe we pull the weasel work into the Core. We can sort that out later though. No matter what,
let's keep a separate test run for the migrations and low level database execution code".

- **Planned, not decided:** the `weasel` name goes away eventually, and its code may move into `core`. The tension:
  `core` is pure Java with no dependencies today, so Java users get it without Kotlin or a driver, while this code
  needs pgJDBC and HikariCP. Nothing is renamed or moved until that is sorted out.
- **Fixed, wherever the code ends up:** the migrations and the low-level database execution code (command building,
  batched execution, retries) keep their own separate test run: their own test task or module, and their own CI job.
  Its stable entry point is `./gradlew databaseLayerTest` (today `:weasel:test`), CI's "Database layer" job.

## Decisions made during the spikes (2026-12-21)

- **Driver:** pgJDBC with one composite `PreparedStatement` per unit of work: one Sync, autocommit off. Page at ≤ 255 statements and < 65,535 total parameters.
- **Allocations:** no fixed budget. Minimise them, and attribute every byte above the raw-JDBC floor (`docs/spikes/01-batching-and-resiliency/FINDINGS.md`).
- **Retries:** a hand-written Kotlin `inline` loop, 0 B/op. Go beyond Marten on .NET wherever the JVM can prove an attempt left nothing behind (`WriteRetryRules.BeyondMarten`, the default), and keep the "Better than Marten on .NET" list with evidence.
- **Transactions:** the store owns its transaction by default (mode A), in plain Java and under the Spring Boot starter alike. Joining a Spring-managed transaction is opt-in (spike 2, `docs/spikes/02-transaction-ownership/FINDINGS.md`; the starter's settings are under "Framework integration" below). The outbox, when built, commits in the store's own transaction; namastack-outbox and Spring Modulith work in the Spring-joined modes (B, C).
- **Concurrency model:** blocking core on JDK 25 virtual threads. No `ThreadLocal` pooling.
- **Event model (#7, `docs/core/EVENT_MODEL.md`):** `core` stays pure Java. `EventEnvelope<T>` is `IEvent<T>` (read-only) and `Event<T>` the mutable implementation with `Event.of(...)`; one type serves projections and storage. The `type` column's alias is the cross-runtime key: classic snake-cased name, decoupled with `@EventTypeName` or `EventRegistry.mapEventType`. Enums keep .NET's ordinal order (stored as integers).
- **Projections (spike 3, `docs/spikes/03-conventional-projections/FINDINGS.md`):** an explicit `evolve` / `evolveAsync` is the path everyone has and the only one Java needs (plain `javac`, no KSP, no Kotlin). Kotlin may also use conventional `create` / `apply` / `shouldDelete` through the KSP processor (`core-ksp`). An explicit `evolve`'s event set is declared (a sealed event type, or `@Handles`), never scanned from its body; no compiler plugin.
- **Ambient-transaction guard:** an owned-mode command inside an active Spring transaction on the same DataSource fails fast by default; opt out with `PipelineOptions.allowAmbientTransaction` (spike 2 Q6; confirmed by Jeremy).
- **Optimistic version conflicts:** re-run inside the command pipeline by default (spike 2; confirmed by Jeremy).
- **Store-owned outbox:** planned, but after the early waves, which focus on storage and persistence first. When built it copies Wolverine's design with a single commit; see "Framework integration" below for how outboxes join the unit of work.

## Framework integration (Jeremy, 2026-12-21)

Settled in the framework-integration conversation; "Hand these decisions on to the spike repo's CLAUDE.md file now".
Items marked *recommendation* were proposed and kept but not confirmed separately.

- **Principles.** "In all cases, we should be optimizing to minimize database round trips. That philosophy has
  served us well in the .NET Critter Stack": in every transaction mode and every integration. Best practice on
  avoiding unnecessary commits goes into AI skills for the JVM rather than runtime machinery.
- **Frameworks.** Spring Boot 4 is the only framework integration at first. A Quarkus extension is a low-priority
  item ("move on with only Spring Boot integration at first"). How it would be hosted, and a JTA guard in core,
  are deferred with it.
- **Starter transaction mode.** The default is owned (mode A), as in plain Java ("Keep A as default"). Spring-started
  (B) and joined (C) are opt-in. *Recommendation:* they are the values `spring-started` and `joined` of
  `critterstack.transactions.mode`, with no automatic `participate` mode. The starter refuses mode A with a Modulith
  event sink, because mode A writes phantom publications (spike 2 Q4). The ambient guard's message names the
  property and both opt-in values. A JPA fault matrix (spike 2's, against `JpaTransactionManager`) gates offering
  mode B to JPA apps.
- **Sessions.** `DocumentStore` and the command pipeline are singletons.
  - **Mode A:** explicit sessions; one `saveChanges()` is one composite and one round trip.
  - **Handler workflow:** the pipeline passes the session or stream to the handler as an argument, Wolverine-style.
  - **Mode C:** a transaction-bound `DocumentSession` proxy (`TransactionSynchronizationManager.bindSynchronizedResource`),
    flushed once in `beforeCommit`. A mid-transaction flush is an explicit `saveChanges()`; there is no auto-flush
    before queries. The proxy throws outside a transaction, and a failed flush fails the commit.
  - **No request-scoped session** (unlike Marten's `AddScoped`). The proxy is registered only in mode C. In mode A a
    `FailureAnalyzer` explains the alternatives.
- **Outboxes.** A Wolverine-style outbox of the store's own is planned ("That's always going to give us the most
  performance"). The early waves focus on storage and persistence first. Marten's `IStorageOperation` concept is the
  seam any outbox, the store's own or a third party's, uses to join the unit of work in the same composite. Here that
  is `StorageOperation` in `weasel/src/main/kotlin/critterstack/weasel/Operations.kt`, and the Modulith fold-in
  already uses it.
  - **Spring Modulith:** the event sink (`critterstack-spring-modulith`) ships in the first release, for modes B and
    C. Its fold-in is on by default, guarded by a startup check of Modulith's schema settings (`use-legacy-structure`,
    schema name) and a CI job per supported Modulith minor. Two upstream Modulith issues (cache the default
    `JsonMapper`; an SPI to defer publication writes into a store's batch) are agreed in principle. They are not
    drafted or filed; filing needs Jeremy's go-ahead.
  - **namastack-outbox** works unchanged in modes B and C (it joins the store's transaction). In mode A it commits
    separately; the docs and a JVM skill say so.
  - **Debezium** is parked as a longer-term issue.
  - *Recommendation:* no first-class integration with any other outbox tool.
- **CritterWatch.**
  - **Module:** a framework-neutral `critterstack-critterwatch`.
  - **Channel:** the PostgreSQL queue comes first ("PostgreSQL first"). That implies porting Wolverine's binary
    `EnvelopeSerializer`, because the queue's body column carries the binary envelope.
  - **Database:** the agent has its own DataSource for the fleet-wide queue database (`wolverine_queues` by default),
    which is often not the store's.
  - **Transport layer:** the envelope codec and the PostgreSQL queue sender and listener are built as the first
    piece of the minimal Wolverine's transport layer, not code private to the agent.
  - **Timing:** the spike runs right after the Spring Boot starter ("After the starter"). Its target is a JVM process
    in the console's service list answering one command.
  - **Messaging, if built:** CloudEvents plus Wolverine's envelope wire format.
  - *Recommendations:* RabbitMQ then SQS after PostgreSQL; CritterWatch bodies sent as `0x00` + JSON, with pure-Java
    Brotli decoding inbound; CloudEvents matching Wolverine's `CloudEventsMapper` field for field.

## Working rules

- **SQL injection by construction (#1, `docs/security/SQL_INJECTION.md`).** A runtime value reaches SQL only as a
  bound parameter (`appendParameter`, `?`), a name only through `Identifier` / `DbObjectName` (`appendIdentifier`,
  quoted like `quote_ident`), and a literal that cannot be a parameter only through `appendEscapedLiteral`.
  `append(String)` and `SqlText.append` take SQL written in code, never a value. Stored values (tenant ids, stream
  keys) are untrusted. `./gradlew sqlInjectionGate` enforces it in CI; a deliberate exception takes a trailing
  `// sql-gate: <reason>`. Port Marten's injection regression tests, with their names, as each feature lands.

- Push straight to `main`; no PRs for now. Never force-push.
- This repository is public. Never commit machine-specific paths, credentials or anything private.
- Measured vs inferred: findings mark anything not measured as *(inferred)*.
- **Nothing gets published (released) until [issue #1](https://github.com/JasperFx/CritterStackOnTheJVM/issues/1) closes:** eliminate SQL injection by construction (values only bind as parameters, identifiers go through a quote_ident-style type, stored values are untrusted, no `${…}` inside SQL strings, a build gate for both quoting styles, fuzz tests, and Marten's injection tests ported with each feature).

## Build & test

**Prerequisites:** Docker, and a JDK 25 (the Gradle wrapper's toolchain asks for 25; any JDK can launch Gradle).

```bash
docker compose up -d     # PostgreSQL latest on 15432, PostgreSQL 15 on 15433, Toxiproxy API on 18474
```

The Compose network is named `critterstack-spikes` (not derived from the checkout folder); `Db.network` reads it,
overridable with `SPIKE_DOCKER_NETWORK`. `docker compose up -d --wait` returns once both databases accept connections.

The ports deliberately avoid 5432, so the spikes never touch a local Marten database. Toxiproxy proxies 16432 →
PostgreSQL latest and 16433 → PostgreSQL 15 (`toxiproxy/config.json`). Tests connect as `postgres`/`postgres` to the
`spike` database.

| Command | What it runs |
|---|---|
| `./gradlew databaseLayerTest -PskipDisruptive` | **the database layer's own test run**, CI's first job: the low-level database code (command building, batched execution, retries, migrations). Today that is `:weasel:test`; this name stays when the code moves (the list is `databaseLayerProjects` in the root `build.gradle.kts`) |
| `./gradlew modulesTest -PskipDisruptive` | every other module's tests, KSP and javac integration modules included: CI's second job |
| `./gradlew :weasel:test` | weasel: spike 1's command builder and the retry classifiers |
| `./gradlew :storage:test` | storage: spike 1's execution and retries over Marten-shaped operations, and spike 2 Q1 (handler pipeline) |
| `./gradlew :spikes:test` | spike-only experiments: the pgJDBC internal-API attribution, composite caching, and the error matrix |
| `./gradlew :spring:test` | the `spring/` module: spike 2 modes B and C, Modulith, cost per command, the footgun guard |
| `./gradlew :weasel:test :storage:test :spikes:test :spring:test -Dspike.pg=15` | the same against PostgreSQL 15 (ports 15433 / 16433) |
| `./gradlew sqlInjectionGate` | issue #1's build gate over every module's sources (its own rules: `:sql-gate:test`) |
| `./gradlew :core:test :core-kotlin:test` | the core event model: the ported JasperFx.Events unit tests. No database |
| `./gradlew :core-ksp:test :core-ksp-it:test :core-javac-it:test` | spike 3: the KSP processor's ported generator tests (kctfork, in-process), Gradle-built subjects, and the plain-`javac` Java path. No database |
| `./gradlew :weasel:test :storage:test :spikes:test -PskipDisruptive` | leaves out the `@Tag("disruptive")` tests (below) |
| `./gradlew :spikes:jmh` | spike 1's JMH benchmarks with `-prof gc`. Filter with `-Pjmh.includes=Builder`; `-Pjmh.fork`, `-Pjmh.wi`, `-Pjmh.i`, `-Pjmh.jvmArgsAppend="-XX:-DoEscapeAnalysis"`, `-Pjmh.profilers="gc\|async:libPath=…;event=alloc"`, `-Pjmh.resultsFile=…` |
| `./gradlew :core-ksp-it:jmh` | spike 3's dispatch benchmark (generated vs hand-written `when`) |
| `./gradlew :spring:test --tests '*ModulithAllocationProfile*' -Pasprof=/path/to/libasyncProfiler.dylib` | the Spring allocation profile, written to `profiles/spring-alloc.collapsed` and read with `tools/alloc_attribution_spring.py` |

- Always prefix a task with its project (`:storage:test`, `:spring:test`). A bare `test` runs in every module, and a
  `--tests` filter then fails in the modules that do not have the class.
- Measured evidence is regenerated into `build/spike-results/*.md`. The findings documents quote those files.
- **Some tests are disruptive**, and are tagged `@Tag("disruptive")`: every test that adds a Toxiproxy toxic or disables
  the proxy (`FaultMatrixTests`, the latency and connection-cut tests in `ExecutionTests`, `RetryTests`,
  `CompositeCachingExperiment` and `CostPerCommandTests`), `ErrorMatrixTests`, which restarts the PostgreSQL
  container, and the zombie-backend test, which disconnects the Toxiproxy container. The proxy is one per machine, so
  these collide with other test JVMs and other sessions. `-PskipDisruptive` leaves them out (every module);
  `Toxi.clear()` is a no-op in a JVM that never touched the proxy, so the remaining classes are safe to run side by side.
- **Bobcat lanes.** `Db` reads the database name from `SPIKE_DATABASE` (default `spike`); Bobcat's JVM lanes
  (JasperFx/bobcat#985) hand each lane its own database there. Lane runs should exclude the `disruptive` tag.
- Tests run one class at a time against one shared `spike` database (`maxParallelForks = 1`); `Db.resetSchema()` drops
  and recreates the Marten-shaped tables.

**Layout** (issue #2). The root project has no sources; every package is a module:

| Module | Package | Role |
|---|---|---|
| `core` | `critterstack.events`, `critterstack.projections` | CritterStack.Core, the JasperFx / JasperFx.Events role. Pure Java with no dependencies: the event model (#7, `docs/core/EVENT_MODEL.md`: `Event` / `EventEnvelope`, `EventRegistry` and aliases, `StreamAction`, stream identity, tenancy, `SequentialGuid`) and the projection API from spike 3 |
| `core-kotlin` | `critterstack.events`, `critterstack.projections` | Kotlin-only additions to core (`asEvent()`, reified `eventTypeName<T>()` / `identity<ID>()` / `mapEventType<T>()`, `SuspendEvolver`) |
| `core-ksp` | `critterstack.projections.ksp` | the KSP processor for conventional projections |
| `weasel` | `critterstack.weasel`, `.tables`, `.functions`, `.schema` | CritterStack.Weasel, the Weasel-like library: low-level JDBC (`CommandBuilder`, pooled arrays, `StorageOperation`, `UnitOfWork` / `BatchExecutor` / `BatchedQuery`, transaction phases, classifiers, retry loop, exceptions), the SQL-safety types (`Identifier`, `DbObjectName`, `SqlText`, #1) and the PostgreSQL schema model with its DDL (#5, `docs/weasel/README.md`: tables, columns, keys, indexes, sequences, functions, partitioning). Introspection and migrations are #6. Its `testFixtures` (`critterstack.weasel.testing`: `Db`, `Toxi`, `WireCounter`, `Results`, `RawStatement`, `spike-schema.sql`) are the database test plumbing for every module |
| `storage` | `critterstack.storage` | CritterStack.Storage, the Marten role, on top of weasel: the Marten-shaped operations (document upsert, quick append, stream version checks), query handlers and the aggregate handler pipeline. Its `testFixtures` (`critterstack.storage.testing`: `Fixtures`, `Matrix`, `Accounts`) are shared with `spring` and `spikes` |
| `spring` | `critterstack.spring` | the Spring / Spring Modulith integration (spike 2) |
| `core-ksp-it`, `core-javac-it` | `subjects`, `plainjava` | spike 3's build-shape tests: aggregates compiled by the processor in Gradle, and the javac-only Java path |
| `spikes` | `critterstack.spikes` | spike-only code: the pgJDBC internal-API experiment, composite caching, the error matrix, spike 1's benchmarks |

`tools/` holds the allocation-attribution scripts.

## CI

GitHub Actions, `.github/workflows/ci.yml` (issue #3), on every push to `main`, every pull request and by hand. One
matrix of four jobs, each on its own runner:

| Job | Runs | PostgreSQL |
|---|---|---|
| Database layer (weasel) | `./gradlew databaseLayerTest -PskipDisruptive` | latest, and 15 (`-Dspike.pg=15`) |
| Modules | `./gradlew modulesTest -PskipDisruptive` | latest, and 15 |
| SQL injection build gate (#1, placeholder) | nothing yet: replace its step with #1's gate task when #1 lands | none |

- Each job starts the repository's `docker-compose.yml` (`docker compose up -d --wait`), not GitHub service containers:
  Compose also brings Toxiproxy with its config mounted from `toxiproxy/`, which service containers cannot do, and CI
  then runs on the same ports and containers as a developer's machine.
- JDK 25 (Temurin, `actions/setup-java`) and the Gradle wrapper through `gradle/actions/setup-gradle`, which caches
  Gradle's dependencies and wrapper (read-only on pull requests).
- **`-PskipDisruptive` always**: the disruptive tests restart containers or inject Toxiproxy faults and never run in CI.
  Run them locally. **No JMH** in CI.
- Each job writes a summary of its test counts per module and its failed tests (`.github/scripts/test_summary.py`),
  and uploads its JUnit XML, HTML reports and `build/spike-results/` as the artifact
  `test-reports-<job>-pg-<latest|15>` (kept 14 days).
- To reproduce a CI job locally: `docker compose up -d --wait`, then the job's command above (add `-Dspike.pg=15` for
  the 15 leg).
