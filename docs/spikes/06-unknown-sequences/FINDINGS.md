# Spike 6: the sequence numbers of a failed save that the session never learned

Issue [#54](https://github.com/JasperFx/CritterStackOnTheJVM/issues/54). A save the server refuses behind its append has
drawn sequence numbers and rolled its events back. Marten fills those numbers with tombstones. The JVM store does not
know them, because pgJDBC drops the answers of a round trip that failed, so it leaves a gap and tells the store's
observer (`docs/marten/EVENTS.md`, "Tombstones"). This spike asks what it takes to know them. **Nothing is built:**
all code is in `spikes`.

**Date:** 2026-12-26. PostgreSQL 18.7 and 15, pgJDBC 42.7.15, HikariCP, Java 25.0.5.1, Marten 10.7.0 and JasperFx 3.38.1
(read, not run). **Legend.** Everything is **measured** unless it is marked *(inferred)* or *(read)*, from source.

**Not measured yet:** what a good save pays in time and bytes, and how long a .NET daemon stands still behind a gap.
The benchmark (`SequenceBenchmark`) and the console (`spikes/dotnet/GapCost`) are written and compile; neither has run.

## Where a gap is left today

Each row is a real save of an append of two events and what is refused, in both append modes, on PostgreSQL 18 and 15,
with the same result in all four (`UnknownSequenceTests`).

| Failed save | Today | With the answers kept |
|---|---|---|
| a later stream at another version (MT003) | gap | filled |
| a start of a stored stream behind an append | gap | filled |
| a document's unique index (23505) | gap | filled |
| queued SQL (22012) | gap | filled |
| the command timeout behind the append (57014) | gap | filled |
| the backend ended behind the append (57P01) | gap | the last attempt's numbers filled |
| 40P01 on all four attempts (raised by a function, not a real deadlock) | gap, four attempts' numbers | the last attempt's numbers filled |
| **40P01 once, then saved by the replay** | **gap, and the observer is not told** | known, but nothing writes them |
| refused by the client after every answer was read | filled | filled |

- **A replayed attempt leaves its numbers unfilled in every case.** The store queues tombstones once, when the whole save
  has failed, for the numbers the events carry then. Marten does it in the same place, behind its retry pipeline
  *(read)*, so it should leave the same gap. Filling these too would be a difference from Marten.
- **A lost DCB boundary leaves no gap today.** The check is made on the client from the affected-row counts, after every
  answer was read.

How often contended saves leave one, 12 savers and 300 saves a row (`how_often_contended_saves_leave_a_gap`; two runs, one
on each PostgreSQL version):

| Saves | Refused | Numbers left unfilled today | With the answers kept |
|---|---|---|---|
| decisions over one tag | 220 and 225 | 0 | 0 |
| one stream, fetched for writing | 234 and 230 | 0 (the function refuses before it draws) | 0 |
| two streams of six, each at the version read | 217 and 219 | 27 and 23 | 0 |

So a busy DCB application leaves gaps through its other refusals (a unique index, a timeout, a replay), not through lost
decisions.

## The ways

| Way | What it knows | What a good save pays | What it needs |
|---|---|---|---|
| **Result handler** on pgJDBC's `QueryExecutor` | every number the server answered | the same messages and round trips; time and bytes not measured yet | pgJDBC's internal classes |
| **Handler only where a statement stands behind the first append** | the same | nothing when the append is the save's last statement | the same |
| **Notice** (public JDBC: the server says the numbers) | the numbers, unless the refused statement is itself an append | one more statement and a wrapped append; no round trip | nothing internal |
| **Split** (appends in a round trip of their own) | the numbers, unless an append is refused | **one more round trip** | nothing |
| **`currval` after the rollback** | the **last** number only, always right | nothing | one round trip after a failure |
| **Counting after the rollback** | all of them, or none | nothing | one more round trip after a failure |
| **A change in pgJDBC** | every number the server answered | nothing | a release of pgJDBC |
| **Leave the gap** | nothing | nothing | nothing |

- **Notice** has a trap: its text contains the word `end`, which the store takes for SQL that may commit, so a save whose
  connection died is no longer replayed (one attempt where there were four).
- **Counting:** the numbers above one the store had already read and up to `currval` that no committed row holds. When
  there are exactly as many as the save drew, they are all its own. It never named a wrong number, and it finds little
  under load. Asked at once after the failure:

  | Savers beside each other | Numbers lost | Found on 15 | Found on 18 |
  |---|---|---|---|
  | 1 | 30 | 30 | 30 |
  | 2 | 60 | 51 | 48 |
  | 8 | 240 | 54 | 33 |
  | 24 | 720 | 15 | 9 |

- **A change in pgJDBC** is four lines in `PgStatement.executeInternal`: keep `handler.getResults()` when the execution
  throws. Compiled over the released 42.7.15 in a scratch folder and run: after a refused third statement the released
  driver gives no result, and the changed one gives the first statement's row and the second's count, with the statement
  unnamed and named. Nothing was filed.

## Is a number read before the failure the save's own?

Yes, in every run (`SequenceSafetyTests`, both PostgreSQL versions):

- 600 saves by 24 savers of two stores on one schema, some refused and some replayed: 300 attempts failed and knew 900
  numbers. None was a live event's, none was known to two attempts, and **every number drawn was a live event's or known
  to the attempt that lost it.** 720 were filled; the other 180 belonged to attempts a replay replaced.
- **An unknown commit outcome:** a commit that reached the server although the client saw it fail left its two events
  stored and no tombstone, whether the commit ended before the tombstone write or after it had begun. What protects them
  is the write's `on conflict do nothing`, today as with the handler.
- **A dying backend:** the answers were kept in 192 of 192 attempts.

## What the handler has to build again

pgJDBC keeps these in `PgStatement`, which a caller of `QueryExecutor` does not go through. The prototype is
`AnswerHandlerExecutor`, about 300 lines with comments.

| Part | Result |
|---|---|
| Query timeout | built again: a timer task, and a wait for a cancel already on its way. 320 saves ending around their limit: 20 and 28 cancelled, no later statement hit |
| Server-prepared statements | the driver's own statement cache and count; the 7th save parses nothing, as today |
| Parameters | built again for the types the store binds today; a date, a time or a decimal falls back to today's path |
| Result sets | made by the driver from the rows received, through a statement opened **before** the page is sent: opened afterwards, a dead backend's answers are lost |
| The guard against a full socket (256 statements) | inside `QueryExecutor`, so kept: 300 streams take 3 round trips on both paths |
| Warnings | dropped by the prototype; the store reads none today |

The messages sent are the same as today's, with the same parameter types, for six shapes of save. That test found a
mistake a reader would not: the driver sends a `String[]` as `varchar[]` and not `text[]`.

## The risk of the internal classes

- **One build, compiled against 42.7.15, ran unchanged on 42.2.29, 42.3.8, 42.6.2, 42.7.1, 42.7.5, 42.7.8, 42.7.12, 42.7.13
  and 42.7.15.** On 42.2.29 only the comparison of the messages ran; on the others also the refusals and the test of whose number it is.
- pgJDBC does change these classes in patch releases *(read)*: 42.7.13 removed `ResultHandlerBase.handleWarning` and made
  the class abstract. The prototype implements that method itself, so it was not hit.
- **Wrapped connections:** HikariCP and Spring's `TransactionAwareDataSourceProxy` and `LazyConnectionDataSourceProxy`
  unwrap. A proxy that does not keeps today's path, with the gap and the observer's call. HikariCP kept its connection
  after a refusal, idle, and replaced it after the backend died.

## How to repeat

```bash
docker compose up -d --wait
./gradlew :spikes:test --tests 'net.jasperfx.spikes.sequences.*' -PskipDisruptive      # add -Dspike.pg=15
./gradlew :spikes:test --tests '*UnknownSequenceTests*' -PpgjdbcAtRuntime=42.7.4       # another driver at run time
./gradlew :spikes:jmh -Pjmh.includes=SequenceBenchmark -Pjmh.fork=5                    # alone on the machine
dotnet run -c Release --project spikes/dotnet/GapCost -- 10                            # alone on the machine
```

The tables come from `build/spike-results/54-*.md`. The contention and counting numbers differ from run to run.
