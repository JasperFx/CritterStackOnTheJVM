# Mode B under `JpaTransactionManager` (issue #14)

Beside [`FINDINGS.md`](FINDINGS.md), which measured mode B through `JdbcTransactionManager` only. Spring Boot creates a
`JpaTransactionManager` in every JPA application, so this is what mode B would run on there.

**Date:** 2026-12-26. **Measured in a cloud container** with 4 cores and 15 GiB of memory (13 GiB visible to the JVM),
Java 25.0.5, on PostgreSQL 19.0 and 15.20, with Toxiproxy 2.13.0 built from its source. Compare the numbers here with
each other and not with spike 2's, which came from another machine: mode A is in every table from the same run.

**Stack:** Spring Framework 7.1.1 (`spring-orm`) and Hibernate 7.4.18.Final, the versions Spring Boot 4.2.1 manages, on
the test classpath only. The tests run on plain Spring Framework, configured as Boot's `JpaBaseConfiguration` and
`HibernateJpaConfiguration` do; Boot's own auto-configuration did not run.

**Legend.** Everything is **measured** unless it is marked *(inferred)*. Raw evidence is regenerated into
`build/spike-results/s2-jpa-*.md`. Every row below came out the same on both PostgreSQL versions.

```bash
./gradlew :critterstack-spring:test --tests '*Jpa*'                  # disruptive tests included
./gradlew :critterstack-spring:test --tests '*Jpa*' -Dspike.pg=15
```

## Verdict

**Mode B works under `JpaTransactionManager`. All nine faults classify like mode A, and it costs the same 3 round trips.**
The store and the `EntityManager` share one connection and one transaction, so events and entities commit together or
not at all; no fault left one without the other, and none wrote twice.

What JPA changes is which failures are re-run. Two cases lost a retry mode A has, and neither wrote anything wrong:

- **The connection dies during Hibernate's flush.** It was classified `Unknown` and not re-run, though nothing was
  committed. **Fixed by #11** (the owner's decision): mode B calls `status.flush()` before it commits, and the command is
  run again.
- **Open-in-view is on**, which is Boot's default in a web application. A connection that dies is never replaced: all 12
  attempts get the same dead one, and the caller waits about 3.6 s for the failure.

**Decided by the owner (2026-12-26): mode B is offered to JPA applications,** now that `status.flush()` is in it, and the
Spring Boot starter warns at startup when open-in-view is on. Mode C could not be offered to them as it was, and #11 fixed that: see
[Found on the way](#found-on-the-way-mode-c-loses-its-rollback-only-mark).

## The nine faults

Each fault fires on attempt 1 only. *Attempts* is how many were made.

| fault | mode A: attempt-1 failure → outcome | mode B, JPA: attempt-1 failure → outcome | both |
|---|---|---|---|
| none | – | – | committed, 1 attempt |
| domain refusal (decide throws) | InsufficientFunds → Deterministic | same | failed, 0 rows |
| pool exhaustion | SQLTransientConnectionException → **NotStarted** | CannotCreateTransactionException → JDBCConnectionException → SQLTransientConnectionException → **NotStarted** | committed on attempt 2 |
| connection cut before commit | CommandException → 08006 → EOF → **DiedUncommitted** | same | committed on attempt 2 |
| backend killed before commit | CommandException → 57P01 → **DiedUncommitted** | same | committed on attempt 2 |
| lock timeout | CommandException → 55P03 → **RolledBack** | same | committed on attempt 2 |
| version conflict at ReadCommitted | EventStreamUnexpectedMaxEventIdException → MT003 → **Conflict** | same | committed on attempt 2 |
| serialization failure at Serializable | ConcurrentUpdateException → 40001 → **Conflict** | same | committed on attempt 2 |
| commit response lost | 08006 → SocketTimeout → **Unknown** | DataAccessResourceFailureException → 08006 → SocketTimeout → **Unknown** | failed, **committed anyway** (1 row), never re-run |

The same nine faults in three more configurations of a JPA application. Only the rows named here differ from mode A:

| configuration | what differs from mode A |
|---|---|
| the handler persists an entity | Nothing since #11; the entity row is there exactly when the event is. As #14 measured it, the flush ran inside `doCommit`, after the last fault is set, so the response it lost was the flush's and not the commit's: `Unknown`, and 0 rows |
| the pool's auto-commit is off | Nothing since #11, whose check of the transaction's `DataSource` takes the connection in the Acquire phase. As #14 measured it: **pool exhaustion is `DiedUncommitted`, not `NotStarted`**, and is committed on attempt 2. Boot then sets `hibernate.connection.provider_disables_autocommit`, and Hibernate takes no connection until the first statement, in the Execute phase. It counts as a timeout there, so it is re-run once and not up to 12 times *(inferred from `maxTimeoutReplays`)* |
| open-in-view: one `EntityManager` bound around the command | **Connection cut and backend killed: 12 attempts, then failed, 0 rows.** Hibernate keeps the connection until the `EntityManager` is closed, so each re-run begins on the dead one. The caller waited about 3.6 s for its failure, nearly all of it the pipeline's own pauses between attempts (3,550 ms) |

## Failures of the flush

`JpaTransactionManager.doCommit` calls `EntityTransaction.commit()`, and Hibernate flushes inside it. By then mode B's
phase is `Commit`. Spike 2 inferred that any flush failure would therefore be `Unknown`. **That holds only when the
connection dies.** A failure the server answers with a SQLSTATE is classified by it, in any phase.

The fault fires inside the flush, on attempt 1. The last column is the same fault with `status.flush()` called right
before the commit, while the phase is still `Execute`. **Mode B does that since #11**; the middle column is what #14
measured before.

| fault in the flush | the flush inside `doCommit`, before #11 | `status.flush()` before the commit, since #11 |
|---|---|---|
| unique violation (23505) | Deterministic, failed, 0 rows | same |
| lock timeout (55P03) | RolledBack, committed on attempt 2 | same |
| serialization failure at Serializable (40001) | Conflict, committed on attempt 2 | same |
| stale `@Version` at ReadCommitted (0 rows updated) | Deterministic, failed, 0 rows | same |
| connection cut | **Unknown, failed, 0 rows** | **DiedUncommitted, committed on attempt 2** |
| backend killed (57P01) | **Unknown, failed, 0 rows** | **DiedUncommitted, committed on attempt 2** |
| flush response lost | **Unknown, failed, 0 rows** | **DiedUncommitted, committed on attempt 2** |
| commit response lost, after the flush | Unknown, failed, committed anyway (1 row) | same |

- **`TransactionStatus.flush()` is Spring's own call** and needs no JPA dependency: `JpaTransactionManager` passes it to
  the `EntityManager`, and for `JdbcTransactionManager` it does nothing *(inferred from the source)*.
- **An application could do the same itself** by calling `em.flush()` in its handler: measured, the same outcomes in every
  row.
- **Left over with either:** an entity changed later, by another `beforeCommit` callback, is still flushed inside
  `doCommit` *(inferred)*.
- **A stale `@Version` is not re-run**, while the store's own version conflict is. Hibernate reports it with no SQL
  error, and the classifier does not know Spring's `OptimisticLockingFailureException` or JPA's `OptimisticLockException`.

## Round trips and allocations per command

Spike 2 Q5's workload and counter: one deposit, state from the snapshot, `ThreadMXBean` bytes on the calling thread.
The two `status.flush()` rows are what mode B is since #11; the rows without it are as #14 measured them. Every variant is warmed up with 3,000 commands, then measured in three interleaved rounds of 1,000; the figure is the
median round. Latencies are medians too. PostgreSQL 19.0:

| variant | Syncs / command | ms / command (median) at 0 ms | at 1 ms | at 20 ms | B / command, median of 3 × 1,000 (range) | above A |
|---|---|---|---|---|---|---|
| A owned | 3 | 1.08 | 5.22 | 63.7 | 11,001 (11,000–11,002) | — |
| B, `JdbcTransactionManager` | 3 | 1.30 | 5.67 | 64.1 | 12,192 (12,192–12,192) | +1,191 |
| B, `JpaTransactionManager`, the handler never touches JPA | 3 | 1.70 | 5.56 | 64.4 | 13,752 (13,752–13,752) | +2,751 |
| the same, pool auto-commit off | 3 | 1.47 | 5.58 | 64.0 | 13,720 (13,720–13,720) | +2,720 |
| the same, `status.flush()` right before the commit | 3 | 1.50 | 5.64 | 64.0 | 13,776 (13,776–13,776) | +2,776 |
| B, `JpaTransactionManager`, the handler persists one entity | 4 | 1.76 | 7.21 | 85.3 | 17,672 (17,648–17,778) | +6,671 |
| the same, `status.flush()` right before the commit | 4 | 1.93 | 7.35 | 85.6 | 18,176 (18,176–18,253) | +7,176 |

PostgreSQL 15.20:

| variant | Syncs / command | ms / command (median) at 0 ms | at 1 ms | at 20 ms | B / command, median of 3 × 1,000 (range) | above A |
|---|---|---|---|---|---|---|
| A owned | 3 | 0.91 | 4.78 | 63.2 | 11,001 (11,001–11,002) | — |
| B, `JdbcTransactionManager` | 3 | 1.02 | 5.15 | 63.6 | 12,192 (12,192–12,192) | +1,191 |
| B, `JpaTransactionManager`, the handler never touches JPA | 3 | 1.12 | 5.34 | 63.6 | 13,752 (13,752–13,752) | +2,751 |
| the same, pool auto-commit off | 3 | 0.98 | 5.17 | 63.5 | 13,720 (13,720–13,720) | +2,720 |
| the same, `status.flush()` right before the commit | 3 | 1.00 | 5.03 | 64.0 | 13,776 (13,776–13,776) | +2,776 |
| B, `JpaTransactionManager`, the handler persists one entity | 4 | 1.18 | 6.34 | 84.7 | 17,726 (17,649–17,741) | +6,726 |
| the same, `status.flush()` right before the commit | 4 | 1.19 | 6.54 | 84.5 | 18,200 (18,176–18,267) | +7,199 |

- **No extra round trip.** An `EntityManager` is opened for every command, and that sends nothing.
- **A handler that never touches JPA pays about 2.8 KB above mode A**, of which about 1.2 KB is mode B itself
  (the `JdbcTransactionManager` row). The rest, about 1.6 KB, is what `JpaTransactionManager` and its unused
  `EntityManager` add.
- **Persisting one entity costs one round trip**, its INSERT, and about 4 KB more. Hibernate's flush is not
  part of the store's composite.
- **`status.flush()` costs no round trip**, about 24 bytes when there is nothing to flush and
  about 0.5 KB with one entity.

## Found on the way: mode C loses its rollback-only mark

**Fixed by #11.** Both rows of the JPA column now fail the commit with a `SessionFlushException`, 0 rows. The table is what
was measured before.

Not asked for by the issue, and it matters for the same applications. When its own work fails, mode C marks the
transaction rollback-only on the DataSource's connection holder, so a caller that swallows the exception cannot commit.
`JdbcTransactionManager` reads that mark. **`JpaTransactionManager` does not:** it asks the `EntityTransaction` only.

| the caller swallowed | `JdbcTransactionManager` | `JpaTransactionManager` |
|---|---|---|
| a result the store refused, with no SQL error (a test operation; an update of a missing document fails this way too *(inferred)*) | the commit fails with `UnexpectedRollbackException`, 0 rows | **the commit succeeds, and half the unit of work is committed** |
| a version conflict (MT003) | the commit fails with `UnexpectedRollbackException`, 0 rows | **the commit reports success, and everything was rolled back**, the caller's own rows included |

The fix is a synchronization registered at the failure whose `beforeCommit` throws. It must not throw a Spring
`TransactionException`: Spring takes that for a failed COMMIT, does not roll back, and the writes are committed (measured
by #11). `NESTED` scopes keep their savepoint path.

## Also true, and not particular to JPA

**Fixed by #11:** modes B and C refuse such a transaction manager. What was measured before:

**Mode B is silently not atomic when the transaction manager is on another `DataSource` object than the store.** Spring
rolled the transaction back, and the store's deposit was committed all the same, under `JpaTransactionManager` and under
`JdbcTransactionManager`. The store got a second connection, in auto-commit.

## Questions these raise

They were on issue #14 ("Question for the lead"). All three are fixed by #11: `status.flush()` in mode B, and the two
above. `JpaModeRulesTests` holds their rules.

## Not measured

All nine faults were produced on both PostgreSQL versions; none is missing. Not covered:

- Boot's own auto-configuration, a real web request (open-in-view was reproduced by binding the `EntityManager` as its
  interceptor does), and any JPA provider but Hibernate.
- Spring Modulith's JPA event registry, and modes B and C with Modulith under JPA.
- Mode C's fault matrix under JPA, beyond the two rows above.
- Contention: spike 2's Q1 workload was not repeated under JPA.
- Hibernate's JDBC batching (`hibernate.jdbc.batch_size`), which changes how many round trips several entities take.
