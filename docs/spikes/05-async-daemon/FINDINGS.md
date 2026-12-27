# Spike 5: the asynchronous daemon on virtual threads

Issue [#53](https://github.com/JasperFx/CritterStackOnTheJVM/issues/53). One asynchronous single-stream projection, from
the high-water mark to a leader that loses its lock, beside Marten 10.7.0's own daemon on the same events. The prototype
is in `spikes/src/main/kotlin/net/jasperfx/spikes/daemon`, its tests beside it, and Marten's side is
`spikes/dotnet/DaemonBaseline`. The daemon is not a feature of the store yet: `marten` still refuses the asynchronous
lifecycle.

**Date:** 2026-12-26. **Measured on a shared developer machine** with 18 cores: Java 25.0.5.1, PostgreSQL 18.7 in
Docker, and .NET 10 with Marten 10.7.0 and JasperFx 3.38.1. Other work ran on the machine, so times here are for orders
of magnitude. **Throughput is not measured yet**; it comes in a push of its own.

**Legend.** Everything is **measured** unless it is marked *(inferred)*.

## Verdict

**Build it on plain virtual threads with an owner, on Marten's own SQL, with the progression row as the one fence.**

- **No fault in the matrix lost a page or applied one twice,** a lost answer to `COMMIT` included. After each, the row
  and every document agree with the events.
- **A page costs four round trips, as on .NET.**
- **A .NET and a JVM daemon can share a database.** They compete for the same lock, take over from each other in both
  directions, and leave the same documents and the same position.
- **Marten's stuck shard after an outage (marten#6056) does not happen here**, in the scenario where 10.7.0 sometimes
  has it.
- **`marten` lacks one thing a daemon cannot do without:** a write of a document at a given revision with no guard. With
  the store's guarded upsert, documents fell behind their streams without an error.
- **CritterWatch needs more than the position.** Marten's daemon also keeps its heartbeat, status and failure in the
  row, on by default. The prototype writes none of it, and the real daemon must.

## The design to build

A shard is **one owner and one block**. The owner is a virtual thread that loads pages. The block has one worker, which
applies a page and commits it, in order. Nothing else runs.

- **What a failure can spoil belongs to a *run*.** A run reads the shard's row of `mt_event_progression`, has a block of
  its own, and ends at the first failure of any kind. The owner then starts the next run, from the row. No code asks
  whether a page was committed: the row says so.
- **A page is one transaction** through weasel's `BatchExecutor`: Marten's progression statement first, then each
  document at the version of its last event. The statement matches only a row that still stands at the page's floor, so
  the row is the fence. Of two writers of one range the second writes nothing.
- **Back pressure is a wait before the load,** by JasperFx's rule: no page is loaded while `MaximumHopperSize` sequences
  are loaded and not committed.
- **The end of a shard** is `waitForCompletion(timeout)` and then `cancel()`, as spike 4 found. A drain finishes what is
  loaded.
- **The high-water agent** is one virtual thread over Marten's own statements.
- **The coordinator** is one virtual thread that owns the agent and the shards. In hot-cold mode it holds weasel's
  `AdvisoryLock` with Marten's lock id for each shard.

### The write of a projected document is unguarded

Marten's daemon stores a document with `OverwriteProjected`: the upsert at the version of the last event applied, with
no `where`. The store's own upsert of a snapshot has a guard, and it is the wrong one here: it writes only when
`mt_streams` is not ahead of the revision, and a daemon is nearly always behind the streams. The prototype used it at
first. Every document whose stream had gone on, or ended in an event the projection does not handle, was left at its
earlier page **without an error**, because a daemon's write ignores a refusal, and the page after it folded onto the
stale document. The progression row is the guard of the whole page, and no other is needed.

`marten`'s `DocumentStorage` has the unguarded statement only at revision 0, which writes the stream's version and not
the event's. The daemon needs it at a given revision; `OverwriteProjected` in the prototype stands in for it.

Marten's statement also asks `CASE WHEN ? = 0` for the stream's version, and returns `mt_version`. For a revision that
is given, the prototype's shorter text stores the same row.

### The high-water mark

Marten's statements, unchanged. A number that is still open holds the mark, and a number that was rolled back is stepped
over after `StaleSequenceThreshold` and recorded. So a gap that a failed save leaves without a tombstone costs a daemon
that threshold once, and no event. A daemon's own advisory lock, held in an open transaction, does not hold the mark.

One difference in how they are sent: the two statements that move the mark over a gap run in an explicit transaction,
where Marten sends them as one command. Left out: the probe for events that arrive late, marks per tenant, and an
operator's advance.

### Supervision: an owner, and no structured scope

`StructuredTaskScope` is a preview API in JDK 25, and only the thread that opened a scope may fork in it. The
coordinator starts, stops and replaces shards at any time, which is not that shape. Plain ownership covers it: whoever
starts a thread interrupts it and joins it.

| What fails | What it does to the others |
|---|---|
| A poll of the high-water mark | Nothing. The mark stands still, the shard waits, and the next poll reads again |
| A poll that hangs | The coordinator interrupts and joins the thread, then starts one. .NET leaves the hung loop behind and tells the two apart by a generation number |
| A load | The run ends, its block is cancelled, and a new run starts after `AgentPauseTime` |
| Applying or committing a page | The same. Pages already loaded behind it are dropped, because their floor was never committed |
| A page whose `COMMIT` got no answer, or a row somebody else moved | The same, without the pause |
| The lock, or an attempt to get it | The coordinator stops the shard. The agent stops with the last shard |

### What the shard does not cover yet

- **An event outside a typed `evolve`'s base type** fails the store's live aggregation
  ([#55](https://github.com/JasperFx/CritterStackOnTheJVM/issues/55)). A shard with a sealed event type or `@Handles`
  never meets one, because it loads only the declared types. With an event type that is neither, it loads every event
  and fails the same way *(inferred)*. The fix proposed there covers both.
- **Skipped events** are left out of the load (`d.is_skipped = FALSE`), as Marten leaves them out by default.

### Leadership, and the time between losing a lock and knowing it

The lock is Marten's: the same id, computed from the schema and the shard name, so a .NET and a JVM node compete for it
and take over from each other in both directions.

**Nothing makes a leader know at once that its lock is gone.** What keeps it from writing then is the progression row:
a page commits only over the floor it was loaded from. The checks below only shorten the time in which it works for
nothing. The prototype looks at the lock before it loads a page and before it sends one, which costs no round trip.

From the end of the lock's backend until the leader knows, 20 each:

| | least | median | most |
|---|---:|---:|---:|
| weasel's probe (`isValid` every 500 ms) | 28 ms | 332 ms | 516 ms |
| a thread waiting in `getNotifications(1000)` | 0.1 ms | 0.1 ms | 0.6 ms |

A thread that waits on the connection hears its end at once and sends nothing. It holds the connection while it waits,
so `weasel` would have to take the thread off before it uses the connection again, to release a lock for instance.
Neither hears a connection that is silently dead *(inferred)*.

### An outage of both nodes (marten#6056)

Both nodes lose the database, the one that did not lead is back first, and events go on:

| runtime | attempts | caught up | stuck |
|---|---:|---:|---:|
| Marten 10.7.0 | 12 | 8 | **4** |
| the prototype | 12 | 12 | 0 |

It is intermittent. Stuck means no progress for 15 s after the outage. On .NET the old owner's attempt at the lock
throws, which stops nothing, so its agent moves the row under the new owner, whose agent is then `Stopped` and never
started again. The lock is still held while the shard is stuck. Two rules avoid it here: **an attempt at the lock that
throws stops the node's shard, as a refusal does, and a conflict over the row ends a run and not the shard.** The
configuration and the logs are in [a comment on
#53](https://github.com/JasperFx/CritterStackOnTheJVM/issues/53#issuecomment-8108860746).

### A stop in the middle of a backlog

4,000 streams, batch size 500, hopper 5,000, solo, stopped once the row was past 2,000, nine times each over three runs.
.NET finished none or one page and stopped in 24 to 71 ms; the prototype finished what was loaded, none to two pages, in
3 to 17 ms. The row and the documents agreed after every stop. The .NET time is the whole host's, so the times do not
compare the daemons. Finishing what is loaded saves loading it again; with a slow projection it can also take up to a
hopper of pages, which the timeout bounds.

### What each fault does

The faults are made by a proxy in the test that reads the protocol, so a cut falls on a chosen statement.

| Fault | What happens |
|---|---|
| Connection cut while a page is loaded | The run ends, and the next one starts at the row |
| Cut while a page is written | The transaction is rolled back, and the page is applied once |
| Cut before `COMMIT` arrives | The outcome is unknown. A new run reads the row, finds the page missing and applies it |
| Cut after `COMMIT`, its answer lost | The same, and the row shows the page is there. It is not applied again |
| The leader loses every connection | It stops, and the other node takes over |
| The database goes away for 0.7 s, three times | The node goes on each time |
| Every connection cut every 60 ms, 25 times | Only time is lost |
| The PostgreSQL container restarts | The node gets its lock back and goes on |
| A .NET leader is killed | The JVM node takes over |

After each, the row and every document are compared with the events by SQL.

### Round trips of a page

One proxy counted both runtimes on a page of 40 streams, batch size 1,000, the documents already stored:

| | JVM | Marten 10.7.0 |
|---|---|---|
| 1 | the events | the events |
| 2 | the stored documents | the stored documents |
| 3 | `BEGIN`, the progression row, the documents | the same |
| 4 | `COMMIT` | `COMMIT` |

The high-water agent's polls, and .NET's writes of its status, are not counted. `COMMIT` could ride with the third
message. It stays apart so that a page whose documents failed is told from one whose outcome is unknown.

### A .NET and a JVM daemon on one database

Each projected the same events from the start, some appended by .NET and some by the JVM. The documents are the same,
id, `data` and version, and so are the row's name and position. **What differs is the daemon's status in the row:**
Marten fills `heartbeat`, `agent_status` and `parked_count` (`EnableExtendedProgressionTracking`, on by default since
10.0), and the prototype leaves them null. It moves no position. It does mean that a row a JVM daemon took over still
shows the last heartbeat .NET wrote.

## The types of #29

| Type | Verdict |
|---|---|
| `ShardName`, `ProjectionLockIds` | Hold. The names and the lock id are .NET's |
| `HighWaterDetector`, `HighWaterStatistics`, `HighWaterStatus` | Hold. Marten's additional readings are a subclass in `marten` |
| `EventLoader`, `EventRequest`, `EventPage` | Hold. `EventLoader.load` needs no cancellation token: an interrupt ends a read |
| `AsyncOptions`, `DaemonSettings`, `DaemonMode` | Hold |
| `ProgressionProgressOutOfOrderException` | Holds |
| `ProgressionConflicts` | Is not needed by a shard whose failures all end the run. The one thing it decides is whether to pause |
| `SubscriptionAgent`, `SubscriptionController` | **Change.** `reportCriticalFailure` and `markSuccess` are how .NET's execution reports to its agent across a queue. Here the worker returns or throws. What is left is what a caller reads: name, status, position, failure, paused time |
| `EventRange`, `ProjectionBatch` | Not exercised: a single-stream projection writes straight to the unit of work. The runner of multi-stream projections needs both *(inferred)* |
| Wake-ups, dead letters, parked identities, per-tenant marks | Not exercised |

## What to build, in order

1. **`marten`: the unguarded write at a given revision** in `DocumentStorage`, Marten's `OverwriteProjected`. Internal.
2. **`marten`: the high-water detector and the event loader,** from the prototype, with the probe for late events. Internal.
3. **`jasperfx`: `SubscriptionAgent` cut to what a caller reads** (see the table above). It has no user yet.
4. **`marten`: the shard,** with JasperFx's error policies in place of the prototype's one pause.
5. **`marten`: the daemon's status in the progression row,** Marten's statement and cadence, for CritterWatch. A write of
   its own outside the page's transaction, as Marten's is.
6. **`marten`: the coordinator,** solo and hot-cold, and the asynchronous lifecycle accepted by `ProjectionOptions`.
7. **`weasel`, if the owner wants it: notice a lost lock at once,** by waiting on the connection.
8. Then what this spike leaves out: multi-stream and event projections, dead letters, rebuilds, subscriptions, side
   effects, tenants, and distribution over nodes.

[#55](https://github.com/JasperFx/CritterStackOnTheJVM/issues/55) should land before 4.

## Choices the owner can overrule

| Choice | The alternative |
|---|---|
| A drain finishes every page that is loaded, within its timeout | JasperFx's: only the page in flight |
| A conflict over the row ends the run, and the shard reads the row and goes on | JasperFx's: the shard is stopped, for good while its node keeps the lock |
| An attempt at the lock that throws stops the node's shard | Marten's: it is logged, and the shard goes on |
| The lock is looked at before a page is loaded and before it is sent | Not at all: the row guards the write anyway |
| `COMMIT` is a round trip of its own, as on .NET | Send it with the page: three round trips, and more outcomes that are unknown |
| A lost lock is noticed by weasel's 500 ms probe | A waiting read: under a millisecond, and a change to `weasel` |

## Running it again

```bash
docker compose up -d --wait
./gradlew :spikes:test --tests 'net.jasperfx.spikes.daemon.*' -PskipDisruptive
```

The interop tests need a .NET SDK 10 or later and are skipped without one. The restart of the container is a test of its
own, and it takes the database from everybody who uses it:

```bash
./gradlew :spikes:test --tests '*DaemonNodeTests.a_server_that_restarts'
```

What was measured is written to `build/spike-results/daemon/`. `./gradlew :spikes:daemonThroughput` is the throughput
run.

## What was not measured

- **Throughput and memory against .NET, and where the time goes.** The harness is written and has not been run.
- **Which node holds the lock while a .NET shard is stuck.** It is held, and the second node is the one with the stopped
  agent, so it is that node's *(inferred)*. Nor whether the shard stays stuck past 15 s.
- **A connection that is silently dead,** where no packet says so: neither way of noticing was tried on one.
- **More than one shard on a node,** and more than two nodes.
- **String stream keys, conjoined tenancy and the `Quick` append mode.** The prototype takes Guid streams only.
- **A stop with a slow projection on .NET.**
