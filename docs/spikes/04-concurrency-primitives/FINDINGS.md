# Spike 4: what JasperFx's Blocks are on the JVM

Issue [#52](https://github.com/JasperFx/CritterStackOnTheJVM/issues/52). On .NET the asynchronous daemon, Marten and
Wolverine move their work through `JasperFx.Blocks`, which is built on `System.Threading.Channels`. This spike measures
what the JVM has in their place, before anything is built on it. What was built is described in
[`docs/jasperfx/BLOCKS.md`](../../jasperfx/BLOCKS.md).

**Date:** 2026-12-26. **Measured in a shared cloud container** with 4 cores and 15 GiB of memory, on Ubuntu 24.04: Java
25.0.5.1 (`-Xms2g -Xmx2g`), and .NET 10.0.16 with JasperFx 3.38.1, one after the other with nothing else running.
**Good for ratios, not for absolute numbers.** No database is involved.

**Legend.** Everything is **measured** unless it is marked *(inferred)*.

## Verdict

**The JDK alone.** A `Block` on virtual threads, with a ring and its bookkeeping under one `ReentrantLock` and workers
started on demand, works a page and takes items at least as fast as the released .NET block with the same bound, and
wakes from idle a few microseconds later. No library is needed. It is built in `jasperfx` as `net.jasperfx.blocks`.

- **The page of the daemon** (ten workers, 100 slices of 3 µs, built, posted and drained): **107 to 111 µs, against 320 to
  329 µs** on .NET as released, and 138 to 143 µs there when `Count` is awaited first.
- **Handing over an item costs 0.15 to 1.2 µs** with every worker busy, against 0.45 to 2.9 µs on .NET with the same
  bound of 10,000. .NET's unbounded block is faster than its bounded one, and there the two runtimes are about even with
  one worker; with ten and one publisher .NET is twice as fast.
- **Waking an idle worker takes about 20 µs, whatever the block is built on,** against 13 to 17 µs on .NET. It is the
  price of waking a thread, and no queue changes it.
- **Where it loses:** a page of slices that do nothing takes 158 to 192 µs, against 27 µs with ten standing workers and 44 µs
  on .NET. Each worker is done before the next post, so nearly every post starts a thread. At 3 µs of work a slice the
  difference is gone. A real slice folds events and serializes a document, so this is accepted.
- **JCTools is much faster** (12.5 ns and 0.36 µs an item) **and not worth a dependency:** a shard moves pages that take
  milliseconds of database time, and an idle worker still takes 20 µs to wake. Its queue is for one consumer, and its
  producers cannot wait for room without polling. The Disruptor gains less, and Reactor nothing.
- **Coroutines gain nothing here.** A `Channel` is slower in every shape, the page above all (680 µs), and cancelling a
  coroutine does not stop blocking code. No facade in `jasperfx-kotlin` either: from Kotlin a `Block` already takes a
  lambda.

**Why workers on demand and not standing ones,** which are as fast or faster with nothing to do: an idle block has no
thread, so one that nobody closed leaks nothing; one post can wake only one worker, by construction; and there is no
stop signal to deliver to threads that wait. **Why one lock and not a JDK queue:** the count, the latch, the drain and the
faulted state need a lock of their own around any queue. The bare lock was as fast as the JDK's queues within the run-to-run
error.

## What the daemon asks of a block

Read from JasperFx 3.38.1's source, not measured. Nearly every block the daemon builds has **one worker**: a shard's
command loop, its pages (as one stage or two chained ones), the state tracker, the progression writer. One has **ten**:
`AggregationRunner` builds a block for each page, posts the page's slices and waits for its completion. Dead letters go
through a `RetryBlock` drained at shutdown. A shard moves pages and not events through its blocks, so a clean stop
matters more than nanoseconds per item.

## 1. Throughput, latency and allocation

Each candidate is the least that hands items to workers: no count, no drain, no error handling. `Block` and .NET's are the
whole thing. **The ranges are the means of separate processes** (four for the rows run twice, two for the others, three on
.NET), and they are the run-to-run error: with one worker and one publisher it is up to a factor of two.

### The page: ten workers built, given 100 slices, drained

| Built on | slices that do nothing | slices of 2,000 tokens of CPU (about 3 µs) | Bytes per page |
|---|---:|---:|---:|
| **`Block`** | 157 to 194 µs | **105 to 112 µs** | 11,000 to 20,000 |
| ten standing workers, one lock | 27 to 29 µs | 101 to 104 µs | 19,000 to 21,000 |
| ten standing workers, `ArrayBlockingQueue` | 41 to 44 µs | 133 to 137 µs | 60,000 |
| workers on demand, one lock (`Block` without its bookkeeping) | 146 to 201 µs | 96 to 98 µs | 7,000 to 20,000 |
| a virtual thread per item | 107 to 108 µs | 138 to 139 µs | 40,000 |
| coroutine `Channel`, ten coroutines | 723 to 725 µs | 676 to 684 µs | 9,600 |
| **.NET `Block`, as released** | 44 to 45 µs | **320 to 329 µs** | 5,600 to 10,600 |
| .NET `Block`, `Count` awaited before the drain | 17 µs | 138 to 143 µs | 12,000 |

.NET as released drains the queue with one thread (section 3), which is why it takes about 100 times one slice.

### One ordered worker, per item

| Built on | one publisher | four publishers | Bytes per item |
|---|---:|---:|---:|
| **`Block`** | 121 to 244 ns | 926 to 1,021 ns | 7 |
| one lock, a standing worker | 86 to 194 ns | 689 to 909 ns | 3 to 6 |
| one lock, a worker on demand | 110 to 296 ns | 726 to 818 ns | 4 to 9 |
| `ArrayBlockingQueue` | 97 to 123 ns | 788 to 958 ns | 3 to 6 |
| `ArrayBlockingQueue`, a platform thread | 89 ns | 371 to 376 ns | 2 |
| `LinkedBlockingQueue` | 281 to 309 ns | 1,059 to 1,060 ns | 24 to 32 |
| `LinkedTransferQueue` (unbounded) | 189 to 193 ns | 701 to 734 ns | 32 |
| `ConcurrentLinkedQueue` and `park` (unbounded) | 103 to 104 ns | 687 to 704 ns | 24 |
| JCTools `MpscBlockingConsumerArrayQueue` | 12.5 to 12.6 ns | 353 to 363 ns | 0 |
| Disruptor | 121 to 123 ns | 539 to 564 ns | 0 |
| coroutine `Channel` | 208 to 221 ns | 1,591 to 1,592 ns | 10 to 104 |
| Reactor | 185 to 190 ns | 2,240 to 2,302 ns | 2 to 10 |
| **.NET `Block`, 10,000** | 452 to 477 ns | 1,483 to 1,694 ns | 0 to 25 |
| **.NET `Block`, unbounded** | 155 to 182 ns | 1,048 to 1,143 ns | 0 to 1 |

### Ten workers, per item

| Built on | one publisher | four publishers | Bytes per item |
|---|---:|---:|---:|
| **`Block`** | 656 to 774 ns | 1,055 to 1,197 ns | 50 to 69 |
| one lock, standing workers | 182 to 343 ns | 506 to 641 ns | 5 to 15 |
| one lock, workers on demand | 439 to 513 ns | 704 to 764 ns | 36 to 43 |
| `ArrayBlockingQueue` | 255 to 374 ns | 542 to 804 ns | 6 to 15 |
| `LinkedBlockingQueue` | 214 to 277 ns | 1,355 to 1,437 ns | 31 to 44 |
| `LinkedTransferQueue` (unbounded) | 313 to 330 ns | 1,073 to 1,145 ns | 32 to 42 |
| a virtual thread per item | 731 to 811 ns | 1,696 to 1,751 ns | 380 |
| coroutine `Channel` | 968 to 1,135 ns | 1,630 to 1,881 ns | 10 to 27 |
| **.NET `Block`, 10,000** | 800 to 877 ns | 2,441 to 2,888 ns | 16 to 86 |
| **.NET `Block`, unbounded** | 327 to 344 ns | 1,181 to 1,344 ns | 0 to 17 |

A worker started on demand and the bookkeeping cost `Block` about 0.4 µs an item here, against the standing workers of
the same lock: the items do nothing, so workers end and start again all the time. Its bytes are those threads.

### One item to an idle worker

An item every millisecond; 3,000 samples in each of two runs. *Held* is what the post costs its caller, *started* the time
until the action runs.

| Built on | held, p50 | started, p50 | started, p99 |
|---|---:|---:|---:|
| **`Block`**, one worker | 9.4 to 10.3 µs | 19.3 to 20.7 µs | 35 to 39 µs |
| **`Block`**, ten workers | 9.1 to 9.2 µs | 18.9 to 19.2 µs | 33 to 34 µs |
| every other candidate, first run | 9.1 to 10.5 µs | 18.9 to 23.0 µs | 35 to 107 µs |
| **.NET `Block`** | 0.4 to 0.8 µs | 13.0 to 16.8 µs | 38 to 44 µs |

The caller is held longer on the JVM, by whatever the block is built on: it wakes a carrier thread itself.

## 2. Batching and back pressure

| `BatchingChannel`, one publisher | JVM | .NET |
|---|---:|---:|
| batches of 100, by size, per item | 53 to 54 ns | 283 to 303 ns |
| bytes per item | 7 | 5 |
| one item and a timeout of 50 ms: the batch arrives after, p50 | 50.2 to 50.3 ms | 52.3 ms |
| the longest of 50 | 50.4 to 50.6 ms | 56.5 to 56.6 ms |


- **A full block makes a post wait.** On a virtual thread that costs no carrier. Nothing has to be built for it: the wait
  is a condition of the block's lock.
- The batch's timeout is a timed wait of the one thread that posts batches. The JDK needs no timer object for it.

## 3. Drain, shutdown and an action that throws

What .NET's blocks do, from the console's `behaviour`:

| Case | .NET, JasperFx 3.38.1 | JVM `Block` |
|---|---|---|
| ten workers, 100 items of 20 ms, posted and drained | 1,863 ms: the drain stops the workers and runs the queue by itself. 202 ms when `Count` is awaited first | all ten work (`a_drain_keeps_the_blocks_workers`) |
| `Complete()` alone, 20 items queued | one more item runs, 19 stay | all of them run (`complete_alone_works_off_what_was_posted`) |
| two callers drain a one-worker block | two items at once, out of order | in order (`two_threads_that_wait_for_completion_do_not_break_the_order`) |
| a `RetryBlock` item fails during the drain | dropped after one attempt | keeps its attempts (`an_item_that_fails_during_a_drain_keeps_its_attempts`) |
| a stop while an action runs | the action's token is never cancelled | `cancel()` interrupts its thread |

The first and the third have one cause, [jasperfx#1539](https://github.com/JasperFx/jasperfx/issues/1539); the fourth is
[jasperfx#1540](https://github.com/JasperFx/jasperfx/issues/1540). `WatchedObservable` can lose a subscription and a
`ConditionalWaiter` stays subscribed after its timeout ([jasperfx#1541](https://github.com/JasperFx/jasperfx/issues/1541)).
None is copied. An action that throws ends nothing on either runtime: the error
callback is told, and the next item runs. A callback that throws too ends the block for good on both, and posts fail
from then on.

## 4. Cancellation

**Interruption is what the JDK has, and it is not harmless to a database call:**

| Thread, reading from a socket | After `interrupt()` | The socket is closed |
|---|---|---|
| virtual | `SocketException: Closed by interrupt` | **yes** |
| platform | still reading 300 ms later | no |

A worker is a virtual thread, so interrupting one that waits for PostgreSQL loses the connection *(inferred for pgJDBC,
which reads from such a socket)*. So a block interrupts only when it is told to with `cancel()`, and `close()` leaves a
running item to finish.

**Structured concurrency does not fit a block.** `StructuredTaskScope` is still a preview API in JDK 25: a class that uses
it does not compile without `--enable-preview`, and every application on it would need the flag *(inferred)*. Its rules
are for the tasks of one call: only the thread that opened a scope may fork in it (`WrongThreadException` for another),
where a block is posted to by any thread, and one failed task cancels the others, where a block goes on.

**A cancelled coroutine does not stop blocking code.** With 1,000 ms of blocking work cancelled after 50 ms,
`cancelAndJoin` returned after 951 ms; inside `runInterruptible` after 32 ms, by interrupting the thread, with the
socket's fate above. So coroutine cancellation gives nothing over interruption to a blocking core.

## 5. What still pins a virtual thread on JDK 25

From the flight recorder's `jdk.VirtualThreadPinned`, with no threshold:

| The virtual thread blocks in | Pins its carrier | The JVM's reason |
|---|---|---|
| sleep inside `synchronized`, waiting to enter one, `Object.wait` | no | |
| a `ReentrantLock`, `BlockingQueue.poll` with a timeout, a socket read | no | |
| a method called through reflection | no | |
| a class initializer | **yes** | `VM call to …<clinit> on stack` |
| waiting for a class another thread initializes | **yes** | `Waited for initialization of … by another thread` |
| a callback from native code (the C library's `qsort`) | **yes** | `Native or VM frame on stack` |

So a driver or a library that uses `synchronized` is no longer a reason to avoid virtual threads. An action that opens a
connection from a static initializer is.

## The two lessons from .NET

- **The publisher never runs the action** (wolverine#4167): `BlockIdleWakeupTests`, `BlockWorkQueueTests`. Workers are
  threads of their own, so there is no continuation that could run on the publisher.
- **One item wakes one worker** (wolverine#6183): `one_item_posted_to_an_idle_block_starts_one_worker` counts the threads. A post starts at most one.

## Running it again

```bash
./gradlew :spikes:jmh -Pjmh.includes=BlockBenchmark -Pjmh.resultsFile=build/blocks.json   # about 15 minutes
python3 tools/block_benchmark_table.py spikes/build/blocks.json
java -Xms2g -Xmx2g -cp spikes/build/libs/spikes-jmh.jar net.jasperfx.spikes.BlockLatencyKt # after :spikes:jmhJar

cd spikes/dotnet/BlockBaseline      # throughput, latency, pages, batching or behaviour
dotnet run -c Release -- throughput
```

```bash
./gradlew :spikes:test --tests '*VirtualThreadExperiments*'                # sections 4 and 5
java --enable-preview spikes/structured-scope/StructuredScope.java         # section 4, the structured scope
```

## Not measured

- Machines with many cores. With 4, ten workers share few carriers and the contention of 32 or 64 is not here.
- A block in the daemon: there is none yet. The effect of the .NET drain on `AggregationRunner` is read from its source.
- An interrupted pgJDBC call, the kept heap of an idle block, and actions that do real I/O.
- `Flow`, which is built on the coroutine `Channel` that is measured.
