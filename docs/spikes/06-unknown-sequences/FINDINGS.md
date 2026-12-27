# Spike 6: the sequence numbers of a failed save that the session never learned

Issue [#54](https://github.com/JasperFx/CritterStackOnTheJVM/issues/54). A save the server refuses behind its append has
drawn sequence numbers and rolled its events back. Marten fills those numbers with tombstones. The JVM store does not
know them, because pgJDBC drops the answers of a round trip that failed, so it leaves a gap and tells the store's
observer. This spike asks what it takes to know them. Its code is in `spikes`, and it describes the store as it was
before the decision below was built.

**Date:** 2026-12-26 and 2026-12-27. PostgreSQL 18.7 and 15, pgJDBC 42.7.15, HikariCP, Java 25.0.5.1, Marten 10.7.0 and JasperFx 3.38.1
(read; the daemon was run). **Legend.** Everything is **measured** unless it is marked *(inferred)* or *(read)*, from source.

**The machine of the timings:** Apple M5 Max, 18 cores, on 2026-12-27, PostgreSQL in Docker on it. It was not idle (below).

**The owner's decision (2026-12-27):** build the result handler, for the saves in which a statement stands behind the first
append and for no other; keep the gap and the observer's call where a connection does not unwrap; leave the numbers of an
attempt a replay replaced unfilled, as Marten does, and tell the observer; and propose to pgJDBC that it keep the answers
itself. **Built** in `weasel` (`AnswerKeeper`) and `marten` (`SequenceAnswers`): `docs/marten/EVENTS.md`, "A refusal behind
the append", has the rule and what still leaves a gap. The store's handler was written anew; the one measured here
is the study.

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
| **Result handler** on pgJDBC's `QueryExecutor` | every number the server answered | the same messages and round trips, 72 bytes more at most, no clear difference in time | pgJDBC's internal classes |
| **Handler only where a statement stands behind the first append** | the same | nothing when the append is the save's last statement | the same |
| **Notice** (public JDBC: the server says the numbers) | the numbers, unless the refused statement is itself an append | one more statement and a wrapped append (up to 28 KB); no round trip | nothing internal |
| **Split** (appends in a round trip of their own) | the numbers, unless an append is refused | **one more round trip** (about 0.1 ms here) | nothing |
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

## What a good save pays

A whole `saveChanges()` of the store, from the open session to the rollback, so that identical saves can be repeated
(`SequenceBenchmark`). Five rounds, each a new JVM for every row, with the order of the ways turned round every other
round; three warm-up iterations of 2 s and five measured ones of 1 s.

**The times of rounds 3 to 5 were disturbed.** The machine's load average was 6 to 8 up to the start of round 3 and 39 at its end;
what ran is not known. So the first two rounds are shown by themselves, the median is over all five, and the slowest shows
the disturbance. The bytes do not depend on the load: they agree within 6 percent in all five rounds, mostly within 1.

| Save | Way | Rounds 1 and 2, µs | Median of all five, µs | Slowest, µs | Bytes | Bytes against today |
|---|---|---|---|---|---|---|
| one event | today | 267, 267 | 271 | 1,071 | 7,206 |  |
| one event | result handler | 277, 291 | 291 | 673 | 7,248 | +42 |
| one event | notice | 269, 278 | 279 | 554 | 8,990 | +1,784 |
| one event | split | 275, 287 | 279 | 1,379 | 9,223 | +2,017 |
| 100 events in one stream | today | 1,181, 1,131 | 1,181 | 3,144 | 133,588 |  |
| 100 events in one stream | result handler | 1,187, 1,192 | 1,192 | 4,016 | 133,660 | +72 |
| 100 events in one stream | notice | 1,149, 1,191 | 1,158 | 2,448 | 136,118 | +2,530 |
| 100 events in one stream | split | 1,189, 1,209 | 1,209 | 2,670 | 135,686 | +2,098 |
| 25 streams, one event each | today | 855, 879 | 879 | 2,260 | 113,744 |  |
| 25 streams, one event each | result handler | 848, 990 | 990 | 3,575 | 112,697 | -1,047 |
| 25 streams, one event each | notice | 915, 910 | 927 | 3,180 | 141,921 | +28,177 |
| 25 streams, one event each | split | 874, 858 | 882 | 3,879 | 138,128 | +24,384 |
| 3 events and 2 documents | today | 337, 313 | 332 | 1,380 | 14,320 |  |
| 3 events and 2 documents | result handler | 332, 311 | 333 | 1,928 | 14,343 | +23 |
| 3 events and 2 documents | notice | 354, 345 | 352 | 490 | 23,838 | +9,518 |
| 3 events and 2 documents | split | 435, 435 | 435 | 1,347 | 20,706 | +6,386 |
| 3 events with two tags each | today | 368, 375 | 375 | 1,046 | 16,408 |  |
| 3 events with two tags each | result handler | 372, 367 | 374 | 386 | 15,280 | -1,128 |
| 3 events with two tags each | notice | 406, 398 | 403 | 437 | 22,720 | +6,312 |
| 3 events with two tags each | split | 486, 483 | 486 | 502 | 20,571 | +4,162 |
| a `Quick` start of 10 events | today | 412, 361 | 389 | 1,830 | 37,378 |  |
| a `Quick` start of 10 events | result handler | 368, 369 | 368 | 2,028 | 37,002 | -376 |
| a `Quick` start of 10 events | notice | 363, 367 | 365 | 2,798 | 50,650 | +13,272 |
| a `Quick` start of 10 events | split | 363, 354 | 363 | 923 | 50,952 | +13,575 |

- **No clear difference in the handler's time.** In rounds 1 and 2 it was between 44 µs faster and 111 µs slower over the six
  saves, and the two rounds of one row differ by as much. **One event is the row to doubt:** the handler was slower there in
  rounds 1, 2 and 5, by 10, 24 and 12 µs of 270 (4 to 9 percent). With a commit it was faster in two of the same three rounds.
  A small cost may be real; a quiet machine would have to show it.
- **Its bytes are about today's:** 23 to 72 more for one event, 100 events and events with documents, and fewer for the other
  three.
- **Split pays for its round trip** where something follows the append: about 100 to 120 µs in rounds 1 and 2, on a database a
  loopback away. Over a network it is the network's round trip.
- Notice and split build a second unit of work in the prototype, so their bytes are an upper bound.
- Not timed: the handler used only where a statement stands behind the append. It is one of the two paths above, chosen by a
  look at the page.

The same with a commit in place of the rollback:

| Save | Way | Rounds 1 and 2, µs | Median of all five, µs | Slowest, µs | Bytes | Bytes against today |
|---|---|---|---|---|---|---|
| one event | today | 423, 352 | 423 | 1,288 | 7,185 |  |
| one event | result handler | 346, 360 | 360 | 2,516 | 7,250 | +65 |
| 3 events and 2 documents | today | 408, 717 | 420 | 2,013 | 14,327 |  |
| 3 events and 2 documents | result handler | 440, 414 | 440 | 2,544 | 14,346 | +19 |

## What a gap costs a .NET daemon

Marten 10.7.0's async daemon with its default settings, ten rounds a row (`spikes/dotnet/GapCost`): the time from the
append of an event until the daemon's high-water mark has reached it.

| Behind the event | Median | Fastest | Slowest |
|---|---|---|---|
| nothing missing | 634 ms | 83 ms | 952 ms |
| the number filled as a tombstone fills it | 659 ms | 81 ms | 939 ms |
| **a gap** | **3,645 ms** | 3,071 ms | 3,967 ms |
| a gap, with an older transaction open for 8 s | 8,122 ms | 8,032 ms | 8,301 ms |

**A gap holds every asynchronous projection of the database up for about 3 seconds,** the daemon's
`StaleSequenceThreshold`, and for as long as an older transaction that wrote is still open. A tombstone costs nothing.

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
./gradlew :spikes:jmhJar
# alone on the machine, one round; swap the ways' order every other round, and add -p commits=true for the second table
java -jar spikes/build/libs/spikes-jmh.jar SequenceBenchmark -f 1 -wi 3 -w 2s -i 5 -r 1s -prof gc -jvmArgs "-Xms2g -Xmx2g"
dotnet run -c Release --project spikes/dotnet/GapCost -- 10                            # alone on the machine
```

The tables come from `build/spike-results/54-*.md`. The contention and counting numbers differ from run to run.
