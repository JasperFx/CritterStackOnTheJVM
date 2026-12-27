# Blocks: work in the background, in order

Issue [#52](https://github.com/JasperFx/CritterStackOnTheJVM/issues/52). `net.jasperfx.blocks` in `jasperfx` is the JVM's
form of JasperFx's `src/JasperFx/Blocks` (3.38.1): what the asynchronous daemon, and later Wolverine, move their work
through. It is plain Java on the JDK's virtual threads, with no dependency. Why it is built that way, and the numbers:
[`docs/spikes/04-concurrency-primitives/FINDINGS.md`](../spikes/04-concurrency-primitives/FINDINGS.md).

Nothing in the libraries uses it yet: the daemon is a later issue.

## The types

| .NET | Here | What it is |
|---|---|---|
| `Block<T>` | `Block<T>` | an action over posted items, by one worker in strict order or by several |
| `IBlock<T>`, `BlockBase<T>` | `BlockBase<T>` | what a block, a chain and a batching channel have in common |
| `BlockSet<T>`, `PushUpstream` | `BlockSet<T>`, `pushUpstream` | a stage in front of a block, as one block |
| `BatchingChannel<T>`, `BatchUpstream` | `BatchingChannel<T>` | gathers items into batches, by size or by timeout, for the block behind it |
| `RetryBlock<T>` | `RetryBlock<T>` | runs a handler, and again after a pause when it fails |
| `WatchedObservable<T>` | `WatchedObservable<T>` | publishes states to observers |
| `ConditionalWaiter<T, S>` | `ConditionalWaiter<T, S>` | waits for a published state that matches, for no longer than a timeout |

```java
var block = new Block<EventPage>(page -> apply(page));      // one worker, room for 10,000 items
block.onError((page, failure) -> logger.log(ERROR, "A page failed", failure));

block.post(page);                                           // returns; waits only when the block is full

if (!block.waitForCompletion(Duration.ofSeconds(5))) {      // no more posts, work off what is queued
    block.cancel();                                         // still busy: drop the rest, interrupt what runs
}
```

```java
new Block<Slice>(10, slice -> apply(slice));                // ten at once, order not kept
new Block<Command>(1, Block.UNBOUNDED, command -> run(command)); // a post never waits: for an action that posts to itself

var grouped = new Block<Group>(group -> apply(group)).pushUpstream((EventPage page) -> group(page));  // two stages
var batches = new BatchingChannel<Message>(Duration.ofMillis(250), new Block<>(batch -> send(batch)), 100);
```

From Kotlin the same calls take a lambda. There is no Kotlin layer of its own: a coroutine that posts to a bounded block
wraps the call in `runInterruptible(Dispatchers.IO)`, because a full block holds the thread.

## What holds

- **The publisher never runs the action** (wolverine#4167). Only `RetryBlock.postInline` does, and says so.
- **One posted item wakes one worker** (wolverine#6183). A worker is a virtual thread that a post starts when fewer than
  `parallelCount` are running, and that ends when it finds nothing left. An idle block has no thread.
- **With one worker the items run in the order they were posted,** and each sees what the one before it wrote. They do not
  all run on the same thread, so an action keeps nothing in a thread-local.
- **A full block makes a post wait; it never drops an item.** An action must not post to its own bounded block.
- **An item that fails goes to `onError` with its exception, and the next one runs.** Unset, `onError` writes to standard
  error, with the item's type and never its value. When `onError` itself throws, the block has failed for good: nothing
  more runs, `failure()` says why, and every `post` throws `IllegalStateException`, so publishers find out.
- **`count()`** is what is posted and not finished: queued, running, and posts that wait for room. A chain counts all of
  its stages.
- **A worker carries nothing over from the thread that posted:** no inheritable thread-local, so no trace that happened to
  be current. It has the context class loader the block was built under.

## How a block ends

| Call | Queued items | Running items | Waits |
|---|---|---|---|
| `complete()` | worked off | finish | no |
| `waitForCompletion()`, `waitForCompletion(timeout)` | worked off | finish | yes; false when the time was up, and then they go on |
| `close()` | dropped | finish | no |
| `cancel()` | dropped | their threads are interrupted | no |

The first two are "take no more and finish", the last two "stop now"; the daemon needs both. A drain that must end in time
is the pair: `waitForCompletion(timeout)`, and `cancel()` when it returns false.

A post after any of them is dropped quietly, and so is one that was waiting for room.

**Why only `cancel()` interrupts.** The JDK closes the socket of a virtual thread that is interrupted while it reads from
it (measured), so an action interrupted inside a database call loses its connection. An action that wants to stop earlier
at a point of its own choosing looks at a flag of the application's.

`BatchingChannel` and chains end from the top down, each stage before the one behind it, with one timeout for all.
`RetryBlock.drain()` waits for the retries too.

## What differs from .NET

Behaviour that differs because .NET's was measured to lose work or order (the console prints each case:
`spikes/dotnet/BlockBaseline`, `behaviour`):

| .NET 3.38.1 | Here | Test |
|---|---|---|
| `WaitForCompletionAsync` stops the workers and runs what is queued by itself, one item at a time: a block of ten drains like a block of one ([jasperfx#1539](https://github.com/JasperFx/jasperfx/issues/1539)) | the block's workers drain it | `BlockWorkQueueTests`: `a_drain_keeps_the_blocks_workers` |
| two callers of it run items side by side, so a one-worker block loses its order (the same issue) | any number of threads may wait | `BlockWorkQueueTests`: `two_threads_that_wait_for_completion_do_not_break_the_order` |
| an item that fails while a `RetryBlock` drains is dropped, its remaining attempts with it ([jasperfx#1540](https://github.com/JasperFx/jasperfx/issues/1540)) | it keeps its attempts | `RetryBlockTests`: `an_item_that_fails_during_a_drain_keeps_its_attempts` |
| two `Subscribe` calls at once can lose one ([jasperfx#1541](https://github.com/JasperFx/jasperfx/issues/1541)) | none is lost | `WatchedObservableTests`: `no_subscription_is_lost_when_many_come_at_once` |
| a `ConditionalWaiter` whose time is up stays subscribed (the same issue) | it stops listening | `WatchedObservableTests`: `a_waiter_whose_time_is_up_says_so_and_stops_listening` |

## Choices the owner can overrule

1. **`complete()` works off what is queued.** On .NET the queue then stands still until somebody calls
   `WaitForCompletionAsync`. What drops the queue here is `close()`.
2. **`close()` drops what is queued,** as .NET's `DisposeAsync` does. The JDK's own `ExecutorService.close()` waits
   instead, so a Java developer could expect that of `try (var block = …)`: `waitForCompletion()` comes first where the
   work matters.
3. **`cancel()` is new.** On .NET the action is handed a token that the block never cancels. Here an action takes the item
   alone, and cancellation is the thread's interrupt.
4. **`post` is one call that may wait,** for .NET's `Post` and `PostAsync`. A thread interrupted while it waits gets an
   unchecked `CancellationException`; `waitForCompletion` throws the checked `InterruptedException`, as the JDK's waits do.
5. **`RetryBlock.PostAsync` is `postInline`,** because it runs the handler once on the caller, which `post` never does.
6. **There is no `IBlock`:** `BlockBase` is the type to take a block as. It cannot be extended outside the package.
7. **A batch is a `List<T>`,** not an array, which Java cannot make for a type parameter. There is no `BatchUpstream`
   either: it is the constructor.
8. **A `BatchingChannel` closes the block behind it too,** as it completes it. .NET disposes only the channel.
9. **Names of .NET's that are gone:** `RetryBlockSync` (a loop with `Thread.sleep`), `IItemHandler` and `IObserver`
   (`BlockAction` and `Consumer`), and `RetryBlock`'s cancellation token (`cancel()`).
10. **An item is never null** (`NullPointerException`), and a transformation that returns null drops the item, as on .NET.

## The ported tests

JasperFx's eleven classes under `CoreTests/Blocks` hold 52 facts; 50 are here under their names, in
`jasperfx/src/test/java/net/jasperfx/blocks`. `BlockPostRacingCompleteTests` has one test for .NET's pair of a
synchronous and an asynchronous post, which are one call here. `an_undisposed_activity_from_one_item_does_not_parent_the_next`
has no JVM form: items a worker runs back to back share its thread, and the JDK has no way to clear a thread's
thread-locals. The tests of the JVM's own behaviour are marked in each class.
