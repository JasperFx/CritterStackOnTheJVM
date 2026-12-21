# namastack-outbox and the Spring Modulith event publication registry, mechanism by mechanism (state as of 2026-12-21)

Method note. Source was read through the GitHub API and raw.githubusercontent.com on 2026-12-21:

- namastack-outbox at tag **v2.1.0**, released 2026-12-17. `main` is one commit ahead, a Spring Boot 4.2.0 to 4.2.1 bump (#639).
- spring-modulith at tag **2.2.0**, released 2026-11-19. This is still the latest release; 2.2.1 and 2.3.0-M1 are milestones with fixes already merged.

Line numbers refer to those tags. Base URLs:

- namastack: `NS = https://github.com/namastack/namastack-outbox/blob/v2.1.0/`
- Modulith: `SM = https://github.com/spring-projects/spring-modulith/blob/2.2.0/`

Abbreviations: `nsj = NS + namastack-outbox-jdbc/src/main/kotlin/io/namastack/outbox/`, `nsc = NS + namastack-outbox-core/src/main/kotlin/io/namastack/outbox/`, `nsa = NS + namastack-outbox-api/src/main/kotlin/io/namastack/outbox/`.

Correction to earlier research: the latest namastack release is **v2.1.0 (2026-12-17)**, not v2.0.0. v2.0.0 (2026-11-20) remains the major version boundary.

Earlier research covers Modulith's registry: [`docs/feasibility/notes/spring_modulith_fit.md`](../../feasibility/notes/spring_modulith_fit.md), sections 1-4. This note re-checks only what changed since 2026-11-25 or what that note did not cover. Anything marked **Inference** is my reading and was not verified by running code. I built nothing and ran nothing.

---

## Part A. namastack-outbox

### Takeaway

namastack-outbox is a **poll-only, partition-owned** outbox.

- `Outbox.schedule(payload, key)` inserts one row per matching handler into `outbox_record`, in the caller's Spring transaction.
- A scheduler on each instance polls only the hash partitions it owns. There are 256 fixed partitions, assigned through `outbox_partition` and kept alive by heartbeats in `outbox_instance`.
- Records of one key are processed sequentially. With the default `stop-on-first-failure=true`, any earlier incomplete record blocks the key, and a `FAILED` record blocks it permanently.
- There is no immediate after-commit send, no `SKIP LOCKED`, no inbox (a sibling project, Namastack Once, does idempotency), no multi-DataSource support in OSS, and no coroutine API.

### 1. What is stored

**Tables.** The PostgreSQL DDL is `NS/namastack-outbox-jdbc/src/main/resources/schema/postgres/outbox-tables.sql`.

- `outbox_record` (L1-17):

  | Column | Type |
  | --- | --- |
  | `id` | `VARCHAR(255)` PK (UUIDv7 text) |
  | `status` | `VARCHAR(20)` |
  | `record_key` | `VARCHAR(255)` |
  | `record_type` | `VARCHAR(255)` (payload class name) |
  | `payload` | `TEXT` |
  | `context` | `TEXT` (string map: trace headers, tenant, and so on) |
  | `created_at` | `TIMESTAMPTZ` |
  | `completed_at` | `TIMESTAMPTZ` |
  | `failure_count` | `INT` |
  | `failure_reason` | `VARCHAR(1000)` |
  | `next_retry_at` | `TIMESTAMPTZ NOT NULL` (also the "not before" time) |
  | `partition_no` | `INTEGER` |
  | `handler_id` | `VARCHAR(1000)` |

- `outbox_instance` (L19-29): `instance_id` PK, `hostname`, `port`, `status`, `started_at`, `last_heartbeat`, `created_at`, `updated_at`.
- `outbox_partition` (L31-37): `partition_number` PK, `instance_id` (nullable), `version BIGINT` (optimistic lock), `updated_at`.

**Indexes** (L39-61):

- `(status, created_at, id) INCLUDE (partition_no, next_retry_at, record_key)`
- `(record_key, completed_at, created_at, id)`, which serves the predecessor check
- `(status, next_retry_at) INCLUDE (partition_no)`
- `(status, partition_no)`
- instance `(status, last_heartbeat)`, `(last_heartbeat)`, `(status)`
- partition `(instance_id)`

**Statuses.** `NEW`, `COMPLETED`, `FAILED` (`nsc/OutboxRecordStatus.kt` L9-24). There is no `PROCESSING` or in-flight status: claiming is by partition ownership, not by row.

**Payload.** The payload is serialized as JSON through Jackson 3 (`tools.jackson`), via `JacksonOutboxPayloadSerializer` (`NS/namastack-outbox-jackson/.../JacksonOutboxPayloadSerializer.kt` L21-35). `record_type` holds the class name used to deserialize it. `OutboxPayloadSerializer` is the extension point. Payloads are deserialized lazily, only when a worker touches the record (`JdbcOutboxRecordRepository.findIncompleteRecordPages`, `nsj/JdbcOutboxRecordRepository.kt` L182-200).

**IDs and keys.** Record IDs, and keys that are not supplied, are generated as UUIDv7 (`nsc/OutboxRecord.kt` L260-279). The partition is `MurmurHash3(key) & 0x7fffffff % 256` (`nsc/partition/PartitionHasher.kt` L19, L30-36). The code comment says the 256 "should never be changed once set in production".

**Databases.** JDBC dialect scripts and query classes exist for:

- H2, MariaDB, MySQL, Oracle, PostgreSQL, SQL Server (`NS/namastack-outbox-jdbc/src/main/resources/schema/*/outbox-tables.sql`, `nsj/query/*JdbcOutboxRecordQueries.kt`)
- MongoDB, through a separate module (`namastack-outbox-mongodb`)

The JPA module was removed in 2.0 (GH-556). JPA applications use the JDBC starter "with their existing JPA transaction manager and DataSource" (README L150-151). The PostgreSQL query class adds a `LATERAL` per-key load and `MIN()` aggregates (`nsj/query/PostgresJdbcOutboxRecordQueries.kt` L13-55).

**Schema management.**

- By default the JDBC module runs its bundled script with `DatabaseInitializationMode.ALWAYS` and `CREATE TABLE IF NOT EXISTS` (`nsj/config/JdbcOutboxSchemaAutoConfiguration.kt` L36-54). The property is `namastack.outbox.jdbc.schema-initialization.enabled`, default `true`.
- That initializer refuses to run with a custom schema name, prefix or table names (L56-72). In that case you disable it and own the DDL; the repo ships a Flyway example (`namastack-outbox-example-flyway-jdbc/.../V1__outbox_tables.sql`).
- There is no Liquibase support.
- Index changes between versions are delivered as migration guides (2.0 guide; SQL Server NVARCHAR migration in 2.1).

### 2. Same-transaction write

**API.** The `Outbox` bean (`nsa/Outbox.kt`):

- `schedule(payload)`
- `schedule(payload, key)`
- `schedule(payload, key, additionalContext)`
- `schedule(payload, key, notBefore)` (2.1)
- `schedule(payload, key, additionalContext, notBefore)` (2.1, L202-207)
- `scheduleMany(payloads)` (2.1, L484)
- `scheduleMany(payloads, keySelector)` (2.1, L517-520)

There is also an event route. Annotate an event class with `@OutboxEvent` (SpEL key and context) and publish it with `ApplicationEventPublisher.publishEvent`. `OutboxEventMulticaster` replaces Spring's multicaster, intercepts annotated events and calls `outbox.schedule(payload, key, context)`. It then optionally (`multicaster.publish-after-save`, default true) also delivers the event to ordinary in-process listeners (`nsc/multicaster/OutboxEventMulticaster.kt` L75-94, L119-125).

**Transaction requirement.** `OutboxService.requireSchedulingTransaction()` throws unless `TransactionSynchronizationManager.isActualTransactionActive()` is true (`nsc/OutboxService.kt` L564-569; added in 2.0, GH-512). The KDoc warns that "the active-transaction check does not validate resource participation" (`nsa/Outbox.kt` L13-16): the transaction must actually manage the outbox's DataSource.

**Write path.**

- `buildRecords` merges global context from every `OutboxContextProvider` bean with the caller's context. It resolves every applicable handler by walking the payload's class hierarchy and interfaces, plus generic handlers whose `supports()` returns true. It then builds **one record per handler** (`nsc/OutboxService.kt` L580-602, L700-747).
- `schedule` then calls `outboxRecordRepository.create(it)` per record (L559).
- In JDBC, `create` runs one named-parameter `INSERT` inside `transactionTemplate.execute` (`nsj/JdbcOutboxRecordRepository.kt` L49-53). The template is a plain `TransactionTemplate(transactionManager)` with default `REQUIRED` propagation on the application's `PlatformTransactionManager` (`nsj/config/JdbcOutboxAutoConfiguration.kt` L97-100), so it joins the caller's transaction.

**Statements added to the business transaction.**

- `schedule(...)`: **one `INSERT` per matching handler**, each a separate statement and so a separate round trip. A payload with one handler costs one statement.
- `scheduleMany(...)`: `NamedParameterJdbcTemplate.batchUpdate` in chunks of `scheduling.batch-size` (default 256) (`JdbcOutboxRecordRepository.createAll` L62-74).
- Nothing is read, locked or updated in the business transaction. No `TransactionSynchronization` is registered.
- **Inference:** with PgJDBC a JDBC batch is pipelined, so a `scheduleMany` chunk costs about one network round trip.

### 3. Relay

**Polling only.** There is no in-process attempt after commit. A code search for `afterCommit` in the repository returns nothing, and `TransactionSynchronization` appears only in the active-transaction check and the multicaster.

The maintainers declined both an event-driven wake-up hook and LISTEN/NOTIFY (#418, closed 2026-08-07). Their argument: "in a distributed setup a local wake-up signal is not necessarily useful. The instance writing the outbox record may not own the partition responsible for processing it."

**Scheduler.** `OutboxProcessingScheduler.process()` (`nsc/OutboxProcessingScheduler.kt` L170-188) runs at most one run at a time per instance, under `PartitionCoordinator.withStableAssignments`.

Polling defaults (`NS/namastack-outbox-core/src/main/resources/META-INF/spring-configuration-metadata.json`):

| Property | Default |
| --- | --- |
| `polling.trigger` | `fixed` (also `adaptive`) |
| `polling.fixed.interval` | 2s |
| `polling.adaptive.min-interval` / `max-interval` | 1s / 8s |
| `polling.batch-size` | 10 (record **keys** per run, not records) |
| `polling.dispatch-mode` | `batch` (also `continuous`, 2.0) |

**One batch run** (`nsc/dispatch/BatchKeyDispatcher.kt` L39-93):

1. **Key query** (`findRecordKeysInPartitions`, `nsj/JdbcOutboxRecordRepository.kt` L206-230). It selects up to `batch-size` keys in the owned partitions whose head `NEW` record is due. In strict mode it keeps a record only when `NOT EXISTS` an earlier incomplete record of the same key, in any status (`nsj/query/DefaultJdbcOutboxRecordQueries.kt` L34-47, L166-176).
2. **Bulk load.** One query loads all `NEW` records of those keys (`findIncompleteRecordPages`; the PostgreSQL version uses `unnest` + `CROSS JOIN LATERAL`).
3. **Execution.** One task per key on `outboxTaskExecutor`. Records of the key run in `(created_at, id)` order (`nsc/dispatch/OutboxRecordKeyProcessor.kt` L56-77, L98-109).
4. **Barrier.** The run waits for all keys (`CompletableFuture.allOf(...).join()`, L91).

`continuous` mode (ADR-0006, `docs/adr/0006-continuous-dispatch.md`) removes that barrier. It refills free slots, capped at `batch-size` keys in flight, after `max(1, batch-size/4)` keys complete or one polling interval passes.

**Handler call.** The handler is invoked outside any transaction: `OutboxHandlerInvoker.dispatch` calls `handler.invoke(payload, metadata)` inside instrumentation only (`nsc/handler/invoker/OutboxHandlerInvoker.kt` L73-89). Completion is then a separate write.

**Marking delivered** (`nsc/completion/OutboxRecordCompleter.kt` L36-53):

- Default: `UPDATE ... SET status, completed_at, failure_count, failure_reason, next_retry_at WHERE id = :id` (`nsj/query/DefaultJdbcOutboxRecordQueries.kt` L70-79).
- With `processing.delete-completed-records=true`: `DELETE` instead.
- Optional `completion-batching.enabled` (default false; 2.0, GH-543) groups completions from many keys into one `batchUpdate` (`nsj/JdbcOutboxCompletionBatchWriter.kt` L33-49). A key stays in flight until its completion commit is acknowledged.

**Retention** (ADR-0003). There is no archive table and no built-in cleanup job. The repository exposes `deleteCompletedRecords(completedBefore, limit)` and `deleteFailedRecords(lastRetryBefore, limit)` for the application to schedule (`nsj/JdbcOutboxRecordRepository.kt` L406-451).

### 4. Multi-instance

The scheme is **static hash partitions plus database-coordinated ownership.** It does not use row claiming.

**Instance registry** (`nsc/instance/OutboxInstanceRegistry.kt`).

- Each instance inserts an `outbox_instance` row (`ACTIVE`) and heartbeats every `instance.heartbeat-interval` (5s).
- Each heartbeat also deletes other instances whose `last_heartbeat` is older than `instance.stale-instance-timeout` (30s) (L201-211, L220-234).
- If its own heartbeat update finds no row, the instance re-registers (L240).
- On graceful stop it sets `SHUTTING_DOWN`, sleeps `graceful-shutdown-timeout` (default 0s) and deletes its row (L96-117).

**Partition coordinator** (`nsc/partition/PartitionCoordinator.kt`). It rebalances every `instance.rebalance-interval` (10s) (L133-152).

- **Bootstrap.** If no assignments exist, the instance inserts all 256 rows for itself. A unique violation means another instance won (L201-222).
- **Balance.** Otherwise it computes a target count per active instance (`DistributionCalculator`). It **claims** partitions whose owner is not an active instance, or is null, lowest numbers first, but only if enough exist to reach its target. It **releases** its own surplus, highest numbers first, by setting `instance_id` to null (`nsc/partition/PartitionContext.kt` L84-119).
- **Writes.** Ownership writes are `UPDATE outbox_partition SET instance_id, version, updated_at WHERE partition_number = ? AND version = ?` inside one transaction (`nsj/JdbcOutboxPartitionAssignmentRepository.kt` L55-57, L107-111). A version mismatch throws, so the whole claim is abandoned until the next rebalance.
- **No overlap.** Rebalance and processing runs share a fair `ReentrantLock` (`assignmentLock`), so an instance never changes its own assignment mid-run. A long continuous run ends when a rebalance is due (`isRebalanceDue`, L163-167; ADR-0006 item 8).

**No row-level claiming.** The record SQL contains no `FOR UPDATE` and no `SKIP LOCKED` (repository-wide code search returned nothing). The completion `UPDATE` is guarded by `id` only, not by status or owner. Correctness depends on only the partition owner reading a partition.

**Instance death.** The dead instance's partitions become claimable once its heartbeat is older than 30s and another instance's heartbeat cleanup deletes it. They are taken at the next 10s rebalance. Expect roughly 30-45s of stall for keys in those partitions with default settings (**inference** from the defaults). A graceful stop deletes the instance row but does not release its partitions; survivors pick them up at their next rebalance.

**Inference, not verified.** An instance that is alive but stalls for more than 30s (GC pause, network partition) loses its partitions without knowing it. When it resumes, it finishes the keys already loaded in its run and writes completions unguarded. A new owner may already have delivered the same records, which gives duplicate and possibly out-of-order delivery. At-least-once still holds; per-key ordering may not in that window. There is no fencing token on record writes.

**Single-instance cost.** All partitions stay owned and the heartbeat and rebalance tasks keep running, so there is a fixed small query load even when idle.

### 5. Ordering

**Per key** (README L58; `nsa/Outbox.kt` L72-74). All records of a key share a partition, so one instance processes them, sequentially, in `(created_at, id)` order. Before 2.0 records with equal timestamps could reorder (fixed in GH-525).

**Strict mode** (`processing.stop-on-first-failure=true`, the default):

- The key query skips a key whose head record is not yet due, whether retrying or delayed.
- The worker stops at the first record that does not complete (`OutboxRecordKeyProcessor` L98-109).
- A `FAILED` record has `completed_at IS NULL`, so it **blocks the key permanently** until someone deletes it (`DefaultJdbcOutboxRecordQueries` KDoc L12-16; ADR-0003 consequences: "Deleting a FAILED record releases its record-key barrier").

**Non-strict mode** (`stop-on-first-failure=false`). Later due records of the key are attempted past a failing or delayed one (`noEarlierDueRecord`, L53-68).

**Processing groups** (2.0, opt-in, ADR-0004). A handler-declared group is encoded into the stored key (`~ns.pg1~<group>:<key>`). Ordering and failure barriers then apply per (group, key), so one failing handler does not block another handler's records for the same business key. Groups do **not** isolate capacity (#532, closed "not planned for OSS").

**One row per handler.** Each handler gets its own record and therefore its own ordering lane per key. Ordering across handlers is not coordinated.

**Order is by `created_at`, not commit order.** The maintainer confirmed in #195 (2026-04-23) that a record from a long transaction can be processed after a later-created record from a shorter transaction that committed first. The record's `created_at` is set at scheduling time (`OutboxService.buildRecords` L587). Ordering by commit is left to the application, for example optimistic locking on the aggregate.

There is no global ordering.

### 6. Delivery semantics and failures

**At-least-once.** README L57; `nsa/Outbox.kt` L73. In #195 the maintainer rejected exactly-once relaying and recommended idempotent consumers.

**Processor chain** (`nsc/processor/`):

- `Primary`: invoke the handler. On exception, increment `failure_count` and store the reason.
- `Retry`: if retries are not exhausted and the exception is retryable, set `next_retry_at = now + delay` and persist (`RetryOutboxRecordProcessor.kt` L37-64).
- `Fallback`: if a fallback handler is registered for the handler, call it. Its disposition `COMPLETE` marks the record completed; `FAIL` keeps the failure (`FallbackOutboxRecordProcessor.kt` L46-75).
- `PermanentFailure`: set `status=FAILED` and persist (`PermanentFailureOutboxRecordProcessor.kt` L29-43).

**Retry policy defaults:**

| Property | Default |
| --- | --- |
| `retry.policy` | `exponential` (also `fixed`, `linear`) |
| `retry.max-retries` | 3 |
| `retry.exponential.initial-delay` | 2s |
| `retry.exponential.multiplier` | 2.0 |
| `retry.exponential.max-delay` | 1m |
| `retry.jitter` | 0 |
| `retry.include-exceptions` / `exclude-exceptions` | none |

Per-handler policies come from `@OutboxRetryable` or an `OutboxRetryPolicy` bean (`nsa/retry/*`, `nsc/retry/OutboxRetryPolicyRegistry`).

**Dead letters.** `FAILED` rows act as the dead-letter store, in the same table. There is no dead-letter destination.

**Manual replay.** There is no replay API. The Actuator endpoint `outbox` only deletes, by key and status or by status (`NS/namastack-outbox-actuator/.../OutboxActuatorEndpoint.kt` L18-46). To replay, an application would reset a row to `NEW` with its own SQL; ADR-0003 mentions "a FAILED record that is reset to NEW in the meantime" as a possibility, not a feature.

**Rolling-deploy safety** (ADR-0001, 1.10). If a record's payload class or handler ID is unknown on this instance, the record is left untouched, no retry is consumed, and the instance pauses polling for 30s (`OutboxRecordKeyProcessor` L38-40, L111-157). This guards against old and new versions sharing a table.

### 7. Destinations

**In-process handlers** are the primitive. Everything else is a handler.

- **Typed handlers:** `@OutboxHandler fun handle(payload: T[, metadata])`, or `OutboxTypedHandler<T>`.
- **Generic handlers:** `OutboxHandler.handle(payload: Any, metadata)`, with `supports(payload, metadata)` defaulting to `true` (`nsa/handler/OutboxHandler.kt` L68-84).
- **Fallback handlers:** `@OutboxFallbackHandler`.

Handlers are discovered by a `BeanPostProcessor` (`nsc/handler/OutboxHandlerBeanPostProcessor.kt`). The handler ID is persisted with each record, so handler identity must be stable; aliases exist for renames (#420).

**Shipped broker handlers.** Each is a generic handler plus a routing DSL (`kafkaOutboxRouting { route(...) { target; key; headers; mapping } }`).

- **Kafka** (`namastack-outbox-kafka`): `KafkaOperations.send(record).get()`, which blocks for the ack (`KafkaOutboxHandler.kt` L113-120).
- **RabbitMQ** (`namastack-outbox-rabbit`): blocks on a correlated publisher confirm with a timeout (`RabbitOutboxPublisher.kt` L45-97).
- **AWS SNS** through Spring Cloud AWS (`namastack-outbox-sns`): FIFO message group ID from the key, deduplication ID from the idempotency key (`SnsOutboxHandler.kt` L84-182).

Since 2.0 the integrations can stamp an `Idempotency-Key` header, by default the record ID, which stays stable across retries (`nsa/routing/OutboxHeaders.kt` L10-16; #521).

**Spring application events.** In-process listeners are notified at publish time by the multicaster (`publish-after-save`), not by the relay. That notification is not durable.

**Not shipped:** HTTP, SQS (as a queue), JMS, Pulsar. Write a handler for those.

### 8. Inbox / idempotency

**Absent from namastack-outbox.** #195 ended with the maintainer saying of an inbox: "exactly this! There is something coming" (2026-03-26).

That turned out to be a separate project, **Namastack Once** (github.com/namastack/namastack-once, Apache-2.0, created 2026-11-13; v0.1.0 2026-11-15, v1.0.0-RC1 2026-12-14, 15 stars):

- It is "transactional idempotency": `@Idempotent` or `IdempotencyOperations.execute(scope, key)` inserts a marker row in the same local transaction as the business writes, and duplicates are skipped.
- PostgreSQL table `once_marker(idempotency_hash CHAR(64) PK, scope, request_fingerprint, created_at, expires_at)` (`namastack-once-jdbc/src/main/resources/schema/postgres/once-tables.sql` L2-9).
- It is not a message store: it does not persist inbound messages or redeliver them.
- The README says "Once owns the transaction, so invoke it outside an existing transaction", and lists "named Once beans for separate databases" and Spring Modulith listener protection.

### 9. Scheduling / delayed delivery

**Present since 2.1, programmatic only** (ADR-0007; `nsa/Outbox.kt` L60-68, L202-207, L302-306).

- `notBefore` seeds `next_retry_at`, rounded up to a whole second because MySQL and MariaDB store seconds (`nsc/OutboxService.kt` L613-622).
- `@OutboxEvent` publishing is always immediate.
- In strict mode a delayed head record **blocks later records of the same key** until it runs. ADR-0007 says to use a separate key for independent timers.
- Precision is bounded by the polling interval.
- There is no cron or recurring scheduling.

### 10. Multi-tenancy and multiple DataSources

**One DataSource and one transaction manager per application in OSS.** The JDBC auto-configuration wires one `NamedParameterJdbcTemplate(dataSource)` and one `TransactionTemplate(transactionManager)` (`nsj/config/JdbcOutboxAutoConfiguration.kt` L87-100).

**Tenant data** travels in the `context` map through an `OutboxContextProvider`. The maintainer recommends this over a tenant column (#278, 2026-04-29).

**Multiple DataSources are not in OSS.** #278 was closed 2026-11-20 as not planned for the OSS modules. The maintainer: "An internal implementation exists as part of the unreleased Pro modules."

The code already has the hook. `namastack.outbox.mode` is `single` or `channels`, and `OutboxRuntimeMode.CHANNELS` is documented as "Multiple managed outbox runtimes supplied by an additional module" (`nsc/OutboxRuntimeMode.kt` L12-18). In #532 the maintainer names this "**Outbox Channels**, part of our **commercial Namastack Pro** offering": isolated runtimes, each with its own tables, scheduler, executor and partitions. I found no public Pro release, documentation or price on namastack.io (2026-12-21).

**Producer-only deployments** (write records without running the processor) are open as #615 (2026-12-01).

### 11. Kotlin, coroutines, reactive, virtual threads

- **Kotlin.** The library is written in Kotlin (2.5.0, JVM target 17; `gradle/libs.versions.toml` L3, root `build.gradle.kts` L30) and has a Java-friendly API, Java examples and `Function` key selectors.
- **Coroutines: none.** No `suspend` API or handler support; a code search for `suspend` hits only `detekt.yml` and one test.
- **Reactive / R2DBC: none.** JDBC and MongoDB only. Scheduling requires a thread-bound `PlatformTransactionManager` transaction.
- **Virtual threads: supported.** With `spring.threads.virtual.enabled=true`, `@ConditionalOnThreading(VIRTUAL)` switches the worker executor to `SimpleAsyncTaskExecutor` (`processing.executor-concurrency-limit`, default unlimited) and the polling and heartbeat schedulers to `SimpleAsyncTaskScheduler` (`nsc/config/OutboxCoreThreadingAutoConfiguration.kt` L33-88). Platform-thread defaults are a core pool of 4 and a maximum of 8.

### 12. Observability

**Micrometer Observations** (`NS/namastack-outbox-observability-api/.../OutboxMetricNames.kt` L13-24):

- `outbox.record.schedule`, `outbox.record.process`, `outbox.record.attempt`
- Gauges: `outbox.records` (by status), `outbox.instance.partitions.assigned`, `outbox.instance.records.pending`, `outbox.instance.records.oldest.age`, `outbox.instance.records.overdue.age`, `outbox.cluster.instances.active`, `outbox.cluster.partitions.unassigned`, `outbox.metrics.collection.last.success.timestamp`
- Low-cardinality tags include handler ID, outcome and processing group; record ID and key are high-cardinality (L38-51).
- Metrics are collected asynchronously (GH-516).

**Tracing.** `OutboxObservabilityTracingContextProvider` injects the active span through Micrometer's `Propagator` (W3C `traceparent`/`tracestate`/baggage) into the record's `context` at scheduling time, and restores it on processing (`.../tracing/OutboxObservabilityTracingContextProvider.kt` L12-43). Trace context therefore survives the poll gap.

**Admin.** The Actuator endpoint `outbox` offers only DELETE operations. There is an instrumentation SPI (ADR-0002) and the repo ships a Grafana-oriented metrics example.

### 13. Project health

- **History.** Repository created 2025-09-25. 31 releases: v0.1.0 (2025-10-21) through v1.0.0 GA (2026-02-01), v1.11.1 (2026-11-10), v2.0.0 (2026-11-20) and v2.1.0 (2026-12-17). That is one or two minor releases a month, with patch releases between.
- **Activity.** 432 stars, 45 forks, 4 open issues, 0 open PRs (2026-12-21).
- **Notable open issues:** #637 (shutdown signalling bug), #638 (graceful shutdown should finish only in-flight records), #615 (producer-only mode), #459 (testing support).
- **Bus factor: about 2.** Contributors by commit: rolandbeisel 381, Alek96 (Aleksander Zamojski) 30, 13 others at 1-2 each. Since 2026-09-21: rolandbeisel 49, Alek96 13, three others 1 each.
- **Lead maintainer:** Roland Beisel, Bad Homburg, Germany, rolandbeisel.de. He also authored the Modulith-side `NamastackOutboxEventRecorder` (`@author Roland Beisel`) and appears among Modulith's contributors.
- **Company.** GitHub org "Namastack" (namastack.io, hello@namastack.io). There is a GitHub Sponsors page; no company or legal entity is named on GitHub. A commercial "Namastack Pro" is announced but unreleased (§10).
- **Licence:** Apache-2.0.
- **Contributing.** `CONTRIBUTING.md` asks contributors to open an issue or Discussion first. I found **no CLA or DCO requirement** in `CONTRIBUTING.md`.
- **Governance.** `GOVERNANCE.md` defines contributors, maintainers and a lead maintainer, and requires a GitHub Discussion plus an accepted ADR for changes to public APIs, persisted schema, or ordering, retry and failure semantics. There are seven ADRs, 0001-0007, in `docs/adr`.
- **Compatibility.** The README says they "cannot guarantee strict Semantic Versioning for every change". 2.0 removed the JPA module and deprecated properties.
- **Baseline:** Spring Boot 4.2, Java 17.

### 14. Relationship to Spring Modulith (namastack side)

namastack itself only provides the `Outbox` bean and handler machinery. The Modulith-side bridge lives in Modulith's own repository (Part B §14).

namastack's `@OutboxEvent` multicaster would compete with Modulith's `PersistentApplicationEventMulticaster`. Modulith therefore sets `namastack.outbox.multicaster.enabled=false` whenever namastack is on the classpath (`SM/spring-modulith-events/spring-modulith-events-namastack/src/main/java/org/springframework/modulith/events/namastack/NamastackOutboxMulticasterDisabler.java` L34-49).

The repo ships `namastack-outbox-example-modulith`.

---

## Part B. Spring Modulith 2.2 event publication registry and externalization

The earlier note's sections 2-3 still hold. Re-verified and new points follow. 2.2.0 is still the newest release (2026-11-19); 2.2.1 and 2.3.0-M1 are open milestones.

### 1. What is stored

**Tables.** `event_publication`, with `event_publication_archive` for archive mode:

- Columns: `id UUID` PK, `listener_id`, `event_type`, `serialized_event TEXT`, `publication_date`, `completion_date`, `status`, `completion_attempts`, `last_resubmission_date`.
- Indexes: hash on `serialized_event`, btree on `completion_date`.
- Source: earlier note §2, from the reference appendix.

**Payload.** Serialized by `EventSerializer`, Jackson by default.

**Databases.** Registry starters exist for JDBC, JPA, MongoDB and Neo4j. JDBC dialects include PostgreSQL.

**Schema management.**

- `spring.modulith.events.jdbc.schema-initialization.enabled` creates the schema.
- Module-specific Flyway migrations exist since 2.0.
- Two open issues (#2042, 2026-11-26; #2058, 2026-12-20) report that the JDBC auto-configuration opens a connection at startup to read the database product name, so an application with the registry cannot start while its database is unreachable.

### 2. Same-transaction write

**API.** Plain `ApplicationEventPublisher.publishEvent(event)` inside a Spring transaction. There is no Modulith-specific publishing API.

**Write path.** `PersistentApplicationEventMulticaster` finds the `@TransactionalEventListener`s that would receive the event, including `@ApplicationModuleListener` and the default-mode externalizer. It calls `registry.store(event, listenerIds)` (`SM/.../events/support/PersistentApplicationEventMulticaster.java` L111, L128-134).

`JdbcEventPublicationRepositoryV2.create` runs one `INSERT` per listener through `JdbcOperations.update` (`SM/.../events/jdbc/JdbcEventPublicationRepositoryV2.java` L288-303).

**Statements added:** one `INSERT` per (event, transactional listener), each a separate statement. The whole event JSON is stored on every row. There is no batching path.

### 3. Relay

**Immediate, in-process, after commit. No poller.**

- The registered listeners run as `@TransactionalEventListener(AFTER_COMMIT)`. `@ApplicationModuleListener` adds `@Async` and a `REQUIRES_NEW` transaction.
- The publication moves to `PROCESSING` and is completed:
  - `in-listener` (the 2.2 default): in a `beforeCommit` synchronization of the listener's transaction.
  - `in-interceptor`: afterwards.
- Completion mode is `update` (default), `delete` or `archive`.
- Anything that fails or is lost (crash between commit and listener) stays incomplete. Recovery is application-driven:
  - `IncompleteEventPublications` / `FailedEventPublications.resubmit(ResubmissionOptions)`
  - or `republish-outstanding-events-on-restart`, which is off by default and discouraged on multiple instances
  - plus an optional staleness monitor
- Source: earlier note §2.

**New defects since the earlier note:**

- #2049 (2026-12-08): with `in-listener` completion, a listener transaction that fails *at commit* leaves the publication in `PROCESSING`, not `FAILED`.
- #2062 (2026-12-21): asynchronous invocations that never reach the completion interceptor are never released.
- #2054: deadlock on `EVENT_PUBLICATION_ARCHIVE` under MySQL `REPEATABLE_READ`.
- #2030/#2034-#2036, the leak of in-progress publications on rollback, was fixed for 2.0.11/2.1.4/2.2.1 but is not yet released.

### 4. Multi-instance

- There are no partitions, leases or instance registration.
- The status-guarded `UPDATE ... WHERE id = ? AND completion_date IS NULL AND status != target` makes resubmission claims best-effort exclusive (earlier note §2). There is no `FOR UPDATE` or `SKIP LOCKED`.
- The immediate after-commit delivery happens only on the publishing instance. Other instances get involved only through whatever resubmission job the application runs; coordinating that job (ShedLock and so on) is the application's problem.
- There is no rebalancing concept: a dead instance's incomplete publications wait for the next resubmission or staleness pass.

### 5. Ordering

- None guaranteed. `@Async` listeners run concurrently.
- #415 (ordering of externalized events) is still open without a maintainer answer.
- `serialize-externalization` serializes broker sends in the default externalization mode only.
- Resubmission is oldest-first, and the maintainer keeps that order so later events do not overtake earlier failed ones (#1906). That is a property of the resubmit batch, not a per-key guarantee.

### 6. Delivery semantics and failures

- At-least-once, provided the application runs resubmission.
- **Retry:** no built-in scheduler or backoff (#1439 is still open). Retries happen through `resubmit(...)` with batch size, maximum in flight, minimum age and a filter.
- **Failure states:** `FAILED`, `RESUBMITTED`, and `ABANDONED` (2.2, through `AbandonPolicy` or `resubmission.abandon-after-attempts`, default -1, meaning never).
- **Dead letters:** abandoned rows stay in the table. `AbandonedEventPublications` lists and purges them.
- **Manual replay:** the same resubmission API.
- Source: earlier note §2, §5.

### 7. Destinations

**In-process.** Any `@TransactionalEventListener` / `@ApplicationModuleListener` method.

**Externalization of `@Externalized` events** (jMolecules or Modulith annotation, or an `EventExternalizationConfiguration` bean):

| Module | Transport |
| --- | --- |
| `-kafka` | `KafkaOperations` |
| `-amqp` | Rabbit |
| `-jms` | JMS |
| `-messaging` | a Spring `MessageChannel` by bean name |

**Routing.** `@Externalized("target::#{keyExpression}")`; the target defaults to the application-local type name (events reference).

**Modes** (`spring.modulith.events.externalization.mode`):

- `module-listener` (default): the transport is wrapped in an `EventExternalizerModuleListener`, which is `@ApplicationModuleListener(propagation = SUPPORTS)` and so tracked by the registry (`SM/.../events/support/EventExternalizerModuleListener.java` L99-103).
- `outbox`: see §14.

`ExternalizationMode` has exactly these two values (`SM/spring-modulith-events/spring-modulith-events-api/.../ExternalizationMode.java`).

SNS and SQS are not Modulith modules.

### 8. Inbox

Absent (earlier note §5). The nearest thing is `in-listener` completion, which makes a local listener's work and its completion atomic.

### 9. Scheduling

- **Absent** in the registry. Moments publishes passage-of-time events only.
- In `outbox` mode with namastack, Modulith's recorder calls `outbox.schedule(payload[, key])` without `notBefore`, so delayed delivery is not reachable through Modulith (`NamastackOutboxEventRecorder.java` L101-108).
- JobRunr (as a delegate) has scheduling, but Modulith calls `scheduler.enqueue` only (`JobRunrEventExternalizer.java`).

### 10. Multi-tenancy and multiple DataSources

- Not supported, by maintainer position. Multiple DataSources are a non-goal (#683). Dedicated multi-tenancy is "not needed" (discussion #128).
- There is one publication table per application and no metadata column for tenant or correlation data.
- Source: earlier note §3, §5.

### 11. Kotlin, coroutines, reactive, virtual threads

- **Java codebase**, with zero `.kt` files.
- **No coroutine support.** A reactive registry is "no plans" (#174).
- **Virtual threads** work through Boot's `applicationTaskExecutor` for `@Async` listeners. #2062 is a user running exactly that, with a pool-pressure problem.

### 12. Observability

Per the Modulith 2.2 production-ready reference:

- **Actuator endpoint `modulith`:** module structure only.
- **`spring-modulith-observability-core`:** spans per module entry.
- **Micrometer counters:** `module.events.published` and `module.events.published.<module>.<EventType>`.

That page documents no metric or endpoint for registry state (incomplete, failed or abandoned publications). Monitoring the registry means querying `IncompleteEventPublications` and similar yourself. The event row carries no trace context. **Inference:** trace continuity across a resubmission is lost; within the immediate after-commit path, context propagation is Boot's.

### 13. Project health

- 1,224 stars, 249 forks, 172 open issues and PRs (2026-12-21).
- Cadence: two feature releases a year (2.1 2026-06, 2.2 2026-11) plus roughly monthly patches on three lines.
- In practice a single maintainer (Oliver Drotbohm, Broadcom).
- Apache-2.0, contributions under DCO (`Signed-off-by`). 2.3.0-M1 added a note "Clarify requirements on AI-supported contributions" (#2038).
- Source: earlier note §7.

### 14. Precisely how `externalization.mode=outbox` hands off to namastack-outbox

**Activation.**

- Add `spring-modulith-starter-namastack` and set `spring.modulith.events.externalization.mode=outbox` (events reference, 2.2.0). The reference notes the feature is "currently only availble [sic] for relational databases".
- `NamastackOutboxModeValidationConfiguration` fails startup if the mode is `outbox` and `io.namastack.outbox.Outbox` is not on the classpath (`SM/spring-modulith-events/spring-modulith-events-namastack/.../NamastackOutboxModeValidationConfiguration.java` L35-51).

**Write side, in the business transaction.**

- `NamastackOutboxEventRecorderAutoConfiguration` (conditional on `mode=outbox`, externalization enabled, and an `Outbox` bean) registers `NamastackOutboxEventRecorder` (`.../NamastackOutboxEventRecorderAutoConfiguration.java` L45-63).
- The recorder is a plain, synchronous `ApplicationListener<PayloadApplicationEvent<?>>`, **not** a transactional listener (`.../NamastackOutboxEventRecorder.java` L40). That makes it invisible to Modulith's registry.
- On every published payload it:
  1. checks `configuration.supports(payload)`, meaning the event is `@Externalized` or configured
  2. resolves the target with `determineTarget`
  3. evaluates the routing key through `BrokerRouting.of(target, context).getKey(payload)`
  4. calls `outbox.schedule(payload, key)`, or `outbox.schedule(payload)` when the key is null (L74-108)
- Since 2.2.0-RC1 the **original domain event** is stored, and mapping is deferred to delivery time (#1895, closed 2026-10-01). Before that the mapped payload was stored.

**What gets written per published `@Externalized` event:**

- **namastack:** one `outbox_record` `INSERT` per namastack handler whose `supports()` accepts the payload, inside the caller's transaction (Part A §2). This is the only externalization write. namastack's active-transaction check applies, so publishing an `@Externalized` event outside a transaction **throws** `IllegalStateException`. **Inference:** this differs from module-listener mode, where a transactional listener simply does not fire without a transaction.
- **Modulith registry:** in `outbox` mode the broker auto-configurations do **not** register the `EventExternalizerModuleListener` (it is `@ConditionalOnProperty(mode=module-listener, matchIfMissing=true)`, `SM/.../events/kafka/KafkaEventExternalizerConfiguration.java` L64-73). So **no `event_publication` row is written for externalization**.
- **Both tables can still be written.** Every other `@ApplicationModuleListener`/`@TransactionalEventListener` on the same event still gets its registry row. An event with N internal listeners and one externalization target costs N `event_publication` inserts plus at least one `outbox_record` insert, all in the business transaction.

**Delivery side.** Each broker module, in `mode=outbox` with namastack's `OutboxHandler` on the classpath, registers a **generic** namastack handler bean.

- For Kafka: `OutboxHandler namastackKafkaOutboxExternalizer() = (payload, metadata) -> externalizer.externalizeBlocking(payload)` (`KafkaEventExternalizerConfiguration.java` L75-98). AMQP, JMS and Spring Messaging have equivalent handlers.
- `OutboxEventExternalizer.externalizeBlocking` maps the event and sends it through the same transport as module-listener mode. It blocks on the future and, after a successful send, **publishes the send result as an application event** (`SM/.../events/support/OutboxEventExternalizer.java` L82-111).
- The namastack poller owns retries, backoff, `FAILED` state, partitioning and per-key ordering from that point on.

**Ordering keys do flow through.**

- The `@Externalized("topic::#{key}")` key becomes **both** namastack's `record_key` (so it sets the partition and the strict per-key ordering) **and** the Kafka message key or AMQP routing key on send. The transport sets `KafkaHeaders.KEY` from `routing.getKey(payload)` (`KafkaEventExternalizerConfiguration.java` L115-136).
- Events without a key expression get a UUIDv7 key, so they have no ordering.

**Open defect at 2.2.0: #2027** (filed 2026-11-19, open).

- The Modulith-registered handlers are lambdas, so they keep namastack's default `supports() = true`. namastack therefore creates a record for them for **every** payload the application schedules through `Outbox.schedule(...)`, including payloads meant only for the app's own typed handlers.
- For such payloads `OutboxEventExternalizer` ends up calling `publishEvent(null)`, which throws. The record retries and fails, and in strict mode it **blocks every later record of that key**.
- A fix (handlers support only events selected by `EventExternalizationConfiguration`) was announced with "PR follows". **Inference:** until that ships, mixing direct `Outbox.schedule` calls with Modulith outbox-mode externalization in one application is unsafe.

**JobRunr delegate, for contrast.** `JobRunrEventExternalizer` is also a plain listener. It is `@Transactional` and calls `scheduler.enqueue(transports, t -> t.externalize(payload))`, so JobRunr's job table is written in the business transaction instead (`SM/spring-modulith-events/spring-modulith-events-jobrunr/.../JobRunrEventExternalizer.java`). No ordering key is passed.

**Multicaster conflict.** Modulith disables namastack's `@OutboxEvent` multicaster by environment default (Part A §14), so in a Modulith application `@OutboxEvent` annotations stop scheduling records. **Inference** from the property's meaning; not tested.

---

## Notes for the Wolverine comparison

These points come from the source above. Wolverine-side statements are background knowledge, not re-verified here.

- **Relay trigger.** Neither JVM mechanism has Wolverine's "flush outgoing envelopes to the sender right after commit, with a durability agent as recovery".
  - namastack is poll-only: 2s fixed by default, adaptive 1-8s, plus per-key serialization. Latency after commit is about one polling interval.
  - Modulith's registry is the opposite: immediate after-commit in-process delivery, with no automatic recovery loop.
- **Ownership model.**
  - namastack's 256 hash partitions with heartbeat, rebalance and optimistic-version claiming are closer to Kafka consumer-group assignment than to Wolverine's per-envelope `owner_id`.
  - Its strength is strict per-key ordering. Its costs are a fixed partition count, a 30-45s failover gap, no fencing on record writes, and permanent key blocking on `FAILED`.
  - Modulith has no ownership model at all.
- **Write cost.**
  - namastack: one `INSERT` per (payload, handler).
  - Modulith: one `INSERT` per (event, transactional listener), with the full event JSON in every row.
  - Both are one statement per destination, unbatched on the single-event path. namastack 2.1 added a batched `scheduleMany`.
- **Gaps both leave to a Kotlin port:** inbox (namastack points to Namastack Once, which is marker-only), multi-DataSource or tenant-per-database (namastack: commercial "Pro" only, unreleased; Modulith: refused), coroutines (neither), and a replay or requeue API for dead letters (neither has more than delete or resubmit).

## Gaps (could not confirm)

- **Namastack Pro.** No public documentation, release or pricing found. Its scope (Channels, multi-DataSource) is known only from maintainer comments in #278 and #532.
- **Zombie owner.** The double-processing window after a stalled-but-alive instance loses its partitions is inferred from the code (unguarded `WHERE id = :id` completion writes, cached assignments until the next rebalance). It was not reproduced.
- **PgJDBC batch round trips** for `scheduleMany` were not measured.
- **The namastack docs site** (namastack.io/outbox/...) was only partly read: the landing pages. The Modulith-integration and reference pages were not fetched; the source was used instead.
- **#2027.** Whether the fix has been merged on Modulith `main` after 2.2.0 was not checked beyond the issue still being open.
- **Spring Modulith 2.3** plans for the registry (ordering, retry scheduler) were not researched beyond the issue list since 2026-11-20.

---

## Side by side

| | namastack-outbox 2.1.0 | Spring Modulith 2.2.0 registry (+ externalization) |
| --- | --- | --- |
| **Storage** | `outbox_record`: one row per (payload, handler), JSON payload in `TEXT` plus a string-map `context`, `NEW`/`COMPLETED`/`FAILED`. Also `outbox_instance` (heartbeats) and `outbox_partition` (256 rows, versioned). Bundled DDL for PostgreSQL, MySQL, MariaDB, Oracle, SQL Server and H2, run by default; Flyway is DIY. MongoDB module. JPA module removed in 2.0. | `event_publication` (+ `_archive`): one row per (event, transactional listener), UUID PK, full event JSON per row, hash index on the payload. Statuses `PUBLISHED`/`PROCESSING`/`COMPLETED`/`FAILED`/`RESUBMITTED`/`ABANDONED`. JDBC, JPA, MongoDB and Neo4j. |
| **Write path** | `outbox.schedule(payload, key[, ctx][, notBefore])`, `scheduleMany`, or `@OutboxEvent` + `publishEvent` (multicaster). Requires an active Spring transaction; `INSERT` through `TransactionTemplate(REQUIRED)` on the application's transaction manager. | `ApplicationEventPublisher.publishEvent` in a transaction. `PersistentApplicationEventMulticaster` inserts through `JdbcOperations`. In `outbox` mode a plain listener forwards `@Externalized` events to `outbox.schedule(payload, key)`. |
| **Round trips added** | One `INSERT` per matching handler (unbatched). `scheduleMany` uses JDBC batches of 256. No reads or locks. | One `INSERT` per transactional listener (unbatched). In `outbox` mode, add the namastack inserts for externalization; there is no registry row for externalization. |
| **Relay trigger** | Poll only: fixed 2s or adaptive 1-8s, `batch-size` 10 keys, `batch` or `continuous` dispatch. No after-commit send; LISTEN/NOTIFY wake-up declined (#418). Completed records are updated (default) or deleted; optional batched completion. | Immediate in-process `AFTER_COMMIT` listener (async with `@ApplicationModuleListener`). No poller. Recovery through application-run `resubmit()`, optional republish on restart, and a staleness monitor (off by default). Completion by update, delete or archive. |
| **Multi-node claiming** | 256 MurmurHash partitions owned per instance. Heartbeat 5s, stale after 30s, rebalance 10s; claim and release by optimistic `version` update. No row claims, no `SKIP LOCKED`, no fencing on record writes. Failover gap about 30-45s (inference). | None. Status-guarded `UPDATE` on resubmit only; no `SKIP LOCKED`, leases or instance registry. Coordinating resubmission across instances is the application's job. |
| **Ordering** | Strict per key (and per processing group) by `(created_at, id)`, within one owner. Not commit order (#195). Strict mode blocks the key behind a retrying, delayed or `FAILED` head; non-strict mode skips past it. | No guarantee (#415 open since 2023). Async listeners are concurrent. `serialize-externalization` serializes broker sends only. In `outbox` mode the `@Externalized` key becomes namastack's ordering key. |
| **Delivery semantics** | At-least-once. Optional `Idempotency-Key` header (default: the record ID) for consumers. | At-least-once only if the application resubmits; otherwise effectively at-most-once after a crash. |
| **Retries and dead letters** | Automatic: exponential, linear or fixed backoff; default 3 retries, 2s initial, x2, 1m cap, optional jitter; include/exclude exception lists; per-handler policy; fallback handler. `FAILED` rows are the dead letters, in the same table. Actuator can only delete; no replay API. | No automatic retry scheduler (#1439). `resubmit(ResubmissionOptions)` by hand. `ABANDONED` (2.2) through `AbandonPolicy`, never by default. Abandoned rows can be listed and purged. Replay = resubmit. |
| **Destinations** | Typed, generic and fallback in-process handlers (annotation or interface). Kafka (blocking `send().get()`), RabbitMQ (publisher confirms) and SNS (FIFO group and dedup ID) modules. No HTTP, SQS queue, JMS or Pulsar. | Any `@TransactionalEventListener`/`@ApplicationModuleListener`. Externalization to Kafka, AMQP, JMS or Spring Messaging, via module listener (default) or `outbox` mode delegating to namastack or JobRunr. |
| **Inbox** | Absent. Sibling project Namastack Once (v1.0.0-RC1, 2026-12-14) offers transactional idempotency markers (`once_marker`), not a message inbox. | Absent. `in-listener` completion makes a local listener's work and completion atomic. |
| **Scheduling** | `notBefore` on `schedule` (2.1), whole-second precision, polling-bounded; in strict mode it blocks later records of the key. No recurring schedules. | Absent. Moments only. `outbox` mode does not pass `notBefore`. |
| **Tenancy** | One DataSource and transaction manager in OSS. Tenant goes in the `context` map. Multi-DataSource "Channels" exists only in the unreleased commercial Namastack Pro (#278, #532). | One DataSource, one table. Multi-DataSource refused (#683); tenancy "not needed" (discussion #128). No metadata column. |
| **Coroutines / reactive** | Kotlin codebase, Java-friendly API. No `suspend`, no R2DBC; thread-bound transaction required. Virtual threads supported (`ConditionalOnThreading`). | Java codebase. No coroutines; reactive registry "no plans" (#174). Virtual threads through Boot's executor. |
| **Observability** | Micrometer observations and gauges (`outbox.record.*`, pending, oldest and overdue age, partitions, active instances). W3C trace context persisted per record and restored on processing. Actuator `outbox` (delete only). Instrumentation SPI. | Module spans and `module.events.published` counters. Actuator `modulith` shows structure only. No registry-state metrics or endpoint; no trace context stored on the publication row. |
| **Health** | Apache-2.0. Created 2025-09; 31 releases; v2.1.0 on 2026-12-17; 432 stars; 4 open issues. Lead maintainer Roland Beisel (381 commits) plus Aleksander Zamojski (30). ADR-driven governance; no CLA or DCO found. Commercial Pro announced but unreleased; no SemVer promise. | Apache-2.0, Spring/Broadcom. 2.2.0 on 2026-11-19; 1,224 stars; 172 open issues/PRs. Effectively a single maintainer (Oliver Drotbohm). DCO. Several registry correctness defects open (#2049, #2062, #2054) and #2027 in namastack outbox mode. |
