# The projection and daemon model in `jasperfx`

Issue [#29](https://github.com/JasperFx/CritterStackOnTheJVM/issues/29). The `jasperfx` module holds the
database-free model of projections and of the asynchronous daemon: the names, settings, contracts and rules that
JasperFx.Events gives Marten on .NET. The source is JasperFx `v3.38.1`; where this page says "JasperFx" it means
that tag. Nothing here opens a connection or starts a thread. A type that owns a task, a channel or a timer on .NET
is here as its data and its contract, and the part that runs belongs to the daemon nodes.

This page maps each .NET type to its JVM type, says how the JVM form works where .NET leans on something the JVM
does not have, and says what the later nodes find ready.

## Where things are

| JasperFx.Events namespace | JVM package |
|---|---|
| `JasperFx.Events` (root) | `net.jasperfx.events` |
| `JasperFx.Events.Projections`, `.Aggregation` | `net.jasperfx.projections` |
| `JasperFx.Events.Daemon` | `net.jasperfx.events.daemon` |
| `JasperFx.Events.Daemon.HighWater` | `net.jasperfx.events.daemon.highwater` |
| `JasperFx.Events.Upcasting` | `net.jasperfx.events.upcasting` |
| `JasperFx.AgentStatus` | `net.jasperfx.AgentStatus` |

The module stays pure Java with no dependencies. `jasperfx-kotlin` adds the Kotlin forms that read a class from a
type argument (`upcast<Old, New> { … }`); each does what the Java call that names the classes does.

## The rules of the translation

- **Names.** Types and members take Java names: `ShardName.identity()`, `DaemonSettings.slowPollingTime(...)`. A
  getter is `name()` and its setter `name(value)`, which returns the object where a chain reads well. An interface
  loses its `I`.
- **Text that is stored keeps JasperFx's exact form.** A shard's identity (`Trips:All`, `Trips:V2:All`,
  `Trips:All:<tenant>`), the high-water shard's name (`HighWaterMark`), the keys of the event range marks, the
  text of an `EventStorePosition` and the advisory lock id of a shard (`ProjectionLockIds.compute`, the same
  number .NET computes, held to values computed on .NET) are the same on both runtimes, so a .NET node and a JVM
  node can share a database's progress rows and exclude each other.
- **Enums** are `UPPER_CASE`. Where .NET's name is stored or shown (`ShardAction`, `ShardMode`, `AgentStatus`),
  the constant has `dotNetName()`.
- **Blocking.** The core is blocking on virtual threads, so a .NET member that returns a `Task` is a plain call
  here, and a pair of synchronous and asynchronous members is one member. A `CancellationToken` parameter is not
  carried: a caller interrupts the thread.
- **Durations** are `java.time.Duration`, instants `java.time.Instant`.
- **No statics that hold state.** JasperFx keeps three registries in statics for the process: the classifiers of
  transient failures, the classifiers of progression conflicts, and the exception types a projection calls
  transient. A JVM process may run several stores, so each is an instance a store owns (`TransientFailures`,
  `ProgressionConflicts`, `ProjectionExceptions`), with the built-in rules as static functions
  (`isTransientByDefault`, `isProgressionConflictByDefault`).
- **.NET exceptions and their JVM twins.** An `AggregateException` is an exception with suppressed exceptions; the
  walks over a failure follow causes and suppressed exceptions to depth 32, as JasperFx's follow inner exceptions.
  `DbException.IsTransient` is `SQLTransientException` or `SQLRecoverableException`; a cancelled statement is
  SQLSTATE 57014; `ObjectDisposedException` is a `ClosedChannelException` or a `SQLException` of class 08;
  `OperationCanceledException` is `InterruptedException` or `CancellationException`.
- **Lookups.** Where JasperFx holds an `ImHashMap`, the JVM type holds a `KeyLookup` or a `ClassLookup`
  (`docs/core/INTERNAL_LOOKUPS.md`).

## The type map

### The high-water contract

| JasperFx.Events | JVM |
|---|---|
| `Daemon/HighWater/HighWaterStatistics` | `highwater.HighWaterStatistics`, `HighWaterStatus` |
| `Daemon/HighWater/HighWaterVector` | `HighWaterVector`, `TenantHighWaterReading` |
| `Daemon/HighWater/HighWaterAdvance` | `HighWaterMarkPreview`, `HighWaterMarkAdvance`, `HighWaterAdvanceOutcome` |
| `Daemon/HighWater/IHighWaterDetector` | `HighWaterDetector`, the high-water contract (blocking) |
| `Daemon/HighWater/IDaemonWakeup` | `DaemonWakeup`, the contract; the timer-backed default is the daemon's |

### The daemon's model

| JasperFx.Events | JVM |
|---|---|
| `Daemon/ShardAction` | `events.daemon.ShardAction` |
| `Daemon/ShardExecutionMode` | `ShardExecutionMode` |
| `Daemon/ActionType` | `ActionType` |
| `Daemon/DaemonMode` | `DaemonMode` |
| `Daemon/DaemonSettings` | `DaemonSettings`, `ReadOnlyDaemonSettings`, Marten's names in JVM casing and its defaults |
| `Daemon/ErrorHandlingOptions` | `ErrorHandlingOptions` |
| `Daemon/ProjectionErrorAction` | `ProjectionErrorAction` |
| `Daemon/ApplyEventException` | `ApplyEventException` |
| `Daemon/EventFailureDetails` | `EventFailureDetails` |
| `Daemon/ShardFailure` | `ShardFailure` |
| `Daemon/TransientFailures` | `TransientFailures`, an instance a store owns |
| `Daemon/ProgressionConflicts` | `ProgressionConflicts`, an instance a store owns |
| `Daemon/CancellationExceptions` | `CancellationExceptions` |
| `Daemon/ProgressionProgressOutOfOrderException` | same name |
| `Daemon/EventLoaderException` | same name |
| `Daemon/ShardStopException` | same name |
| `Daemon/DeadLetterEvent` | `DeadLetterEvent` |
| `Daemon/DeadLetterShardCount` | `DeadLetterShardCount` |
| `Daemon/EventRangeCount` | `EventRangeCount` |
| `Daemon/EventRequest` | `EventRequest`, without the running handles |
| `Daemon/IProjectionDistributor` | `ProjectionLockIds.compute` only, bit for bit (a JVM and a .NET node must take the same advisory lock); the distributor itself is `daemon-core` |

### Upcasting

| JasperFx.Events | JVM |
|---|---|
| `Upcasting/UpcastingRegistry` | `events.upcasting.UpcastingRegistry`, on `KeyLookup` |
| `Upcasting/UpcastTransformation` | `UpcastTransformation` |
| `Upcasting/EventUpcaster` | `EventUpcaster`, `TypedEventUpcaster<OLD, NEW>` |
| `Upcasting/IUpcastPayload` | `UpcastPayload` |
| `Upcasting/UpcastingException` | same name |
| `Upcasting/SystemTextJson/EventUpcaster` | `JsonEventUpcaster<NEW>`, over the JSON text |

### Projections

| JasperFx.Events | JVM |
|---|---|
| `Projections/ShardName` | `projections.ShardName` |
| `Projections/ShardState` | `projections.ShardState`, `ShardMode` |
| `Projections/EventPage` | `projections.EventPage` |
| `Projections/AsyncOptions` | `projections.AsyncOptions` with its seven starting-position rules and `Position` |
| `Projections/SliceIndex` | `SliceIndexOptions`, `SliceIndexRetention`, `SliceIndexEntry`, `SliceIndexRows`, `SliceIndexPruneRequest`, `SliceIndexMarks` |
| `Projections/TenancyBehavior` | `TenancyBehavior` |
| `Projections/EventFilterable` | `projections.EventFilterable` |
| `Projections/IEventFilterable` | folded into `EventFilterable` |
| `Projections/ProjectionBase` | `projections.ProjectionBase` (no logger: the module has no logging API) |
| `Projections/IPublishesTables` | `PublishesTables`, `PublishesTypes` |
| `Projections/ProjectionExceptions` | `ProjectionExceptions`, an instance a store owns |
| `Projections/InvalidEventToStartAggregateException` | same name |

### Root types

| JasperFx.Events | JVM |
|---|---|
| `ShardRole` | `events.ShardRole` |
| `ProjectionProgressRow` | `events.ProjectionProgressRow` |
| `EventStorePosition` | `events.EventStorePosition` |
| `EventRangeMarks` | `events.EventRangeMarks` |
| `EventRangeCursor` | `events.EventRangeCursor` |
| `Backfills` | `events.BackfillRun`, `BackfillProgress` |
| `IEventDatabase` | `events.EventDatabase`: the members the model calls (identity, progress, floors, marks); the rest joins with the daemon nodes that implement them |

## What works differently from .NET

- **`AsyncOptions`** keeps every setting and every starting-position rule (`subscribeFromPresent`,
  `subscribeFromTime`, `subscribeFromSequence`, `subscribeFromFirstRun`, `subscribeFromPriorVersionMark`,
  `subscribeAsInlineToAsync`, each optionally for one database). `determineStartingPosition` and
  `determineRebuildFloor` are public and blocking, and read the database through `EventDatabase`.
  `AsyncOptions.Position` is a record.
- **`EventDatabase`** has the members the model calls: the identifier, a shard's progress, every shard's progress,
  the sequence at a time, the highest sequence, a projection's floor and the event range marks. The floor and the
  marks have default bodies that refuse, as JasperFx's have, so a store that keeps neither still implements the
  interface. The members that run things (loading events, waiting for a shard) join with the daemon nodes.
- **`DaemonSettings`** keeps Marten's names and defaults. Its `ActivitySource` and the obsolete
  `SideEffectGateTimeout` are not carried. `wakeup` and `wakeupFactory` take the `DaemonWakeup` contract; the
  timer behind the default is the daemon's.
- **`ErrorHandlingOptions`**: a new one pauses on an apply error and on a serialization error and does not skip an
  unknown event; `forContinuousRuns()` skips all three, JasperFx's default for a continuous run. Marten 10.7.0
  sets its own on top of these when it builds its options; the `marten` node that adds the daemon's options does
  the same.
- **`ShardFailure.of`** classifies a failure with the built-in rules, or with the store's `TransientFailures` and
  `ProgressionConflicts` when they are handed in.
- **`EventRequest`** is the request as data. The running handles of JasperFx's (the agent, the metrics, the
  cancellation) join with the loader.
- **Upcasting** has one form, the blocking one. `UpcastPayload` hands a transformation the stored body as a class
  the store's serializer reads (`as(Class)`) or as its JSON text (`json()`); JasperFx's `JsonDocument` is
  System.Text.Json's, and this module has no JSON library. Where .NET reads the old and the new class from type
  arguments, the Java call names them: `upcast(OrderPlacedV1.class, OrderPlaced.class, old -> …)`,
  `upcastJson(OrderPlaced.class, json -> …)`, and the base classes `TypedEventUpcaster<OLD, NEW>` and
  `JsonEventUpcaster<NEW>` take them in their constructors. `EventRegistry.upcasters()` is the store's registry.
  JasperFx's asynchronous-only transformations have no twin.
- **`ProjectionBase`** has no logger: the module has no logging API. A projection's name defaults to its class's
  simple name and its version to 1.
- **Exceptions** carry no line that links to an error page, as the exceptions already in `jasperfx` carry none.
  `InvalidEventToStartAggregateException` names the JVM's ways to begin an aggregate (`evolve` from a null
  snapshot; a constructor or `create` for conventional methods) where JasperFx's names .NET's.

## What the later nodes find ready

- **The daemon** (`daemon-core` and the nodes after it): shard names and their parsing, `ShardState` with every
  field a monitor reads, `AsyncOptions` and the decision of where a shard starts and where a rebuild starts,
  `EventPage` and its ceiling rule, `EventRequest`, the settings, the error options, `ShardFailure` with its
  classification and its correlation to a dead letter, `DeadLetterEvent`, the event range marks, cursors and
  backfill runs, the advisory lock id, and the high-water contract (`HighWaterDetector`, `HighWaterStatistics` and
  its status rule, `HighWaterVector`, the advance records).
- **The store's event reads**: `UpcastingRegistry` on `EventRegistry.upcasters()`. A read asks
  `findTransformation(eventTypeName)` before it deserializes a row and hands the transformation an `UpcastPayload`
  over the row's body. The shared compliance facts about upcasting are ported by the node that wires this in.
- **A store's failure rules**: `TransientFailures.addClassifier` and `ProgressionConflicts.addClassifier` for the
  store's own exceptions, and `ProjectionExceptions.registerTransientExceptionType`.

## What was not translated

The plan on issue #29 lists every file of JasperFx.Events with its line count in three lists: already here,
translated in this node, and not translated with the reason (needs a database, needs threads, excluded by the
owner, or the build-plan node it belongs to). The owner's exclusions: the discovery of generated evolvers at
startup, the fetch planners, and the obsolete `UseOptimizedProjectionRebuilds`. No shard distribution across
nodes: solo and hot-cold only.
