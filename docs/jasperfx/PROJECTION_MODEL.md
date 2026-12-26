# The projection and daemon model in `jasperfx`

Issue [#29](https://github.com/JasperFx/CritterStackOnTheJVM/issues/29). The `jasperfx` module holds the
database-free model of projections and of the asynchronous daemon: the names, settings, contracts and rules that
JasperFx.Events gives Marten on .NET. The source is JasperFx `v3.38.1`; where this page says "JasperFx" it means
that tag. The flat table model is Marten's, from `V10.7.0`. Nothing here opens a connection or starts a thread.
A type that owns a task, a channel or a timer on .NET is here as its data and its contract, and the part that
runs belongs to the daemon nodes.

This page maps each .NET type to its JVM type, says how the JVM form works where .NET leans on something the JVM
does not have, and says what the later nodes find ready.

## Where things are

| JasperFx.Events namespace | JVM package |
|---|---|
| `JasperFx.Events` (root) | `net.jasperfx.events` |
| `JasperFx.Events.Projections`, `.Aggregation`, and `ISubscriptionSource` and `SubscriptionType` | `net.jasperfx.projections` |
| `JasperFx.Events.Projections.Composite` | `net.jasperfx.projections.composite` |
| `Marten.Events.Projections.Flattened` (Marten `V10.7.0`) | `net.jasperfx.projections.flattened` |
| `JasperFx.Events.Grouping` | `net.jasperfx.events.grouping` |
| `JasperFx.Events.Daemon` | `net.jasperfx.events.daemon` |
| `JasperFx.Events.Daemon.HighWater` | `net.jasperfx.events.daemon.highwater` |
| `JasperFx.Events.Upcasting` | `net.jasperfx.events.upcasting` |
| `JasperFx.AgentStatus` | `net.jasperfx.AgentStatus` |

The module stays pure Java with no dependencies. `jasperfx-kotlin` adds the Kotlin forms that read a class from a
type argument (`upcast<Old, New> { … }`, `identity<OrderPlaced, CustomerId> { … }`); each does what the Java call
that names the classes does.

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
- **No session and no operations type parameters.** JasperFx's projection types are generic over a store's
  `TQuerySession` and `TOperations`. Here a projection reads through `ProjectionSession` and writes through
  `StorageOperations` (which is a `ProjectionSession`), two contracts a store implements, so a type has one form
  where JasperFx has one with a session and one without (`TenantedEventSlicer`, `EventSlicer<TDoc, TId>` and
  `EventSlicer<TDoc, TId, TQuerySession>`).
- **A class argument where .NET reads a type argument.** `identity(OrderPlaced.class, OrderPlaced::customer)`,
  `enrichWith(Customer.class)`, `References.tryFind(events, Customer.class)`. Where two .NET overloads differ only
  in whether the lambda takes the data or the event, the one over the event has its own name
  (`identityFromEvent`, `identitiesFromEvent`, `fanOutEvent`, `addEventsByEnvelope`): Java cannot tell two
  lambdas apart by their parameter type.
- **No expression trees.** A fan-out or an identity is a function. JasperFx reads the member a fan-out expression
  names only to compile it, so nothing is lost.
- **Strong-typed identifiers.** `StrongTypedIds` is the JVM twin of `ValueTypeInfo`: an identifier is a `UUID`, a
  `String`, an `int` or a `long`, or a type that wraps one (a record of one component, a Kotlin value class, or a
  class with a `value()` / `getValue()` and a constructor or a static factory), by the document id rule.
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
| `Daemon/ParkedIdentity` | `ParkedIdentity` and its key, query and request records, `ParkedIdentityText`, `ParkedLimitReachedException`; `UnreadableEvent` is with `EventPage` |
| `Daemon/IProjectionDistributor` | `ProjectionLockIds.compute` only, bit for bit (a JVM and a .NET node must take the same advisory lock); the distributor itself is `daemon-core` |
| `Daemon/ISubscriptionController` | `SubscriptionController` |
| `Daemon/ISubscriptionAgent` | `SubscriptionAgent`: the data members and the calls the model makes; start, stop, drain and replay are the daemon's |
| `Daemon/IEventLoader` | `EventLoader`, `EventFilter` is its own file |
| `Daemon/IEventFilter` | `EventFilter` |
| `Daemon/IProjectionStorage` | `ProjectionStorage<S, ID>`, with the `applyInline` rule |
| `Daemon/IAggregationProjection` | `AggregationProjection<S, ID>`, `AggregationScope` |
| `Daemon/IGroupedProjectionRunner` | `SliceBehavior`; the runner contract joins with `daemon-core` |

### Upcasting

| JasperFx.Events | JVM |
|---|---|
| `Upcasting/UpcastingRegistry` | `events.upcasting.UpcastingRegistry`, on `KeyLookup` |
| `Upcasting/UpcastTransformation` | `UpcastTransformation` |
| `Upcasting/EventUpcaster` | `EventUpcaster`, `TypedEventUpcaster<OLD, NEW>` |
| `Upcasting/IUpcastPayload` | `UpcastPayload` |
| `Upcasting/UpcastingException` | same name |
| `Upcasting/SystemTextJson/EventUpcaster` | `JsonEventUpcaster<NEW>`, over the JSON text |

### Composite projections

| JasperFx.Events | JVM |
|---|---|
| `Projections/Composite/CompositeProjection` | `composite.CompositeProjection`; the warnings about ignored member settings are returned (`ignoredSettingsWarnings()`), not logged |
| `Projections/Composite/ProjectionStage` | `composite.ProjectionStage`, with the member shard name rule |
| `Projections/Composite/CompositeProjectionSource` | `composite.CompositeProjectionSource`; `processRange` is its execution's rule |
| `Projections/Composite/ExecutionStage` | `composite.ExecutionStage`: the two rules of a stage (`memberRange`, `propagate`) as static functions; running the members in parallel is the daemon's |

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
| `Projections/ProjectionTeardownPlan` | `ProjectionTeardownPlan` (`of(source)`), `ProjectionTableResolver`, and `OwnsNaturalKey`, which stands in for the natural key definition of an aggregation until `natural-keys` |
| `Projections/EventRange` | `projections.EventRange`; `markSliceAction` names the document class |
| `Projections/IdentityAccess` | `IdentityAccess`, `IdentityAccessClass`, `IdentityEventSource`, `IdentitySourcePlan`, `HasIdentityAccess` |
| `Projections/IdentityEvents` | `IdentityEventLoadRequest`, `IdentityEventsRequest`, `IdentityEventPage`, `IdentityScanProgress` |
| `Projections/IEventEnrichment` | `EventEnrichment` |
| `Projections/ITenantedQuerySession` | `TenantedProjectionSession` |
| `Projections/IMetadataApplication` | `MetadataApplication` |
| `Projections/ITagGroupedProjection` | `TagGroupedProjection`, the contract only (the tag tables are `dcb-queries-projections`) |
| `Projections/JasperFxEventProjectionBase` | `EventProjectionBase<OPS>`: one overridden `apply(operations, event)`, or handlers registered by event class (`project`, `projectEvent`, `create`, `createFromEvent`) |
| `Projections/EventProjectionApplication` | the handler table of `EventProjectionBase`; conventional `Project` / `Create` / `Transform` methods found by reflection are not ported |
| `Projections/IProjectionBatch` | `ProjectionBatch`, what a store's batch implements |
| `Projections/IJasperFxProjection` | `JasperFxProjection`, a functional interface (blocking) |
| `Projections/IProjectionSource` | `ProjectionSource`: name, version, lifecycle, shards, the inline form, published types; `Describe`, `TryBuildReplayExecutor` and `BuildExecution` are the daemon's and the monitor's |
| `Projections/IInlineProjection` | `InlineProjection` |
| `Projections/IValidatedProjection` | `ValidatedProjection<T>`, with `optionsType()` because the type argument is erased |
| `Projections/ProjectionGraph` | `ProjectionGraph`: `addProjection` (a bare projection), `add` (a source), `registerSubscription`, names, shards, published types, validity; no service container, no live aggregators, no natural keys |
| `Projections/DuplicateSubscriptionNamesException` | `DuplicateSubscriptionNamesException` |
| `Projections/AsyncShard` | `AsyncShard`, a record that carries its `SubscriptionSource` where .NET carries the factory of a running execution |
| `Projections/ProjectionVersionAttribute` | `@ProjectionVersion` |
| `Projections/ProjectionWrapper` | `ProjectionWrapper` and `ProjectionWrapping` |
| `Subscriptions/ISubscriptionSource` | `SubscriptionSource` (in `net.jasperfx.projections`): the contract a projection source extends; the rest of `Subscriptions` is `subscriptions-side-effects` |
| `Descriptors/SubscriptionType` | `SubscriptionType` (in `net.jasperfx.projections`), with `dotNetName()`; the rest of `Descriptors` is `diagnostics-explorer` |

### Flat-table projections (Marten)

| Marten | JVM |
|---|---|
| `Flattened/FlatTableProjection` | `flattened.FlatTableProjection`: the declaration, the handler per event class, `configureForStore`, and the statements of a page of events as data; the schema objects and the parameter binding are the store's |
| `Flattened/FlatTableProjection.Validation` | `FlatTableProjection.assembleAndAssertValidity()`, Marten's two messages |
| `Flattened/StatementMap` | `flattened.StatementMap<T>`: `map`, `incrementBy`, `increment`, `decrementBy`, `decrement`, `setValue`, the function's name and its parameter values in order |
| `Flattened/MemberMap` | `ColumnMap.Member`, with the column name rule in `FlatTableNames.columnNameFor` |
| `Flattened/IncrementMap` | `ColumnMap.Increment` |
| `Flattened/DecrementMap` | `ColumnMap.Decrement` |
| `Flattened/SetValueMap` | `ColumnMap.SetString`, `ColumnMap.SetInt` |
| `Flattened/IColumnMap` | `ColumnMap`, a sealed interface of records; the SQL fragments of its members are the store's |
| `Flattened/ColumnMapType` | `ColumnMap.Kind` |
| `Flattened/EventDeleter` | `flattened.EventDeleter<T>` |
| `Flattened/IEventHandler` | `flattened.FlatTableEventHandler` |
| `Flattened/SchemaNameSource` | `flattened.SchemaNameSource` |
| `Flattened/SqlOperation` | `flattened.FlatTableStatement` (`Upsert`, `Delete`) and `FlatTableOperations`, which a store's session implements |
| `Flattened/FlatTableUpsertFunction` | only `StatementMap.isPartialMapping()`; the function's text is the store's |

### Grouping and slicing

| JasperFx.Events | JVM |
|---|---|
| `Grouping/IEventSlicer` | `grouping.EventSlicer`, `TypedEventSlicer<S, ID>`, `AggregateGrouper<ID>` (`IJasperFxAggregateGrouper`), `AcrossTenantSlicer` |
| `Grouping/EventSlicer` | `grouping.RuleBasedEventSlicer<S, ID>`, with and without a session as one class |
| `Grouping/SliceGroup` | `grouping.SliceGroup<S, ID>` with the enrichment steps (`EntityStep`, `EventsStep`, `EventStep`, `IdentityStep`) |
| `Grouping/IEventGrouping` | `grouping.EventGrouping<ID>`, `TenancyGrouping` |
| `Grouping/IdentityRules` | `grouping.IdentityRules<ID>`, `IdentityRuleLog` |
| `Grouping/IFanOutRule` | `FanOutRule`, `FanoutMode` |
| `Grouping/FanOutOperator` | `FanOutOperator`: `ofData` and `ofEvent`, functions where .NET takes expressions |
| `Grouping/ByStream` | `ByStream` |
| `Grouping/ISingleStreamSlicer` | `SingleStreamSlicer`, a marker |
| `Grouping/NulloEventSlicer` | `NulloEventSlicer` |
| `Grouping/TenantGroup` | `TenantGroup` |
| `Grouping/TenantRollupSlicer` | `TenantRollupSlicer` |
| `Grouping/TenantedEventSlicer` | `TenantedEventSlicer` |
| `Grouping/EventListExtensions` | `EventLists` |

### Aggregation

| JasperFx.Events | JVM |
|---|---|
| `Aggregation/JasperFxMultiStreamProjectionBase` | `projections.MultiStreamProjection<S, ID>`: grouping rules by event class and function, one overridden `evolve` or `determineAction`, the inline pass |
| `Aggregation/JasperFxAggregationProjectionBase` | in `MultiStreamProjection`: what a multi-stream projection needs (identity, slicing, enrichment, delete events, side effects, validity); the conventional-method plumbing is not ported |
| `Aggregation/JasperFxAggregationProjectionBase.IdentityEvents` | in `MultiStreamProjection`: `identityAccess`, `identitySources`, `sliceForIdentity`, `coerceIdentity`, `refoldIdentity`; the read loop is the store's |
| `Aggregation/IAggregateProjection` | `AggregateProjection` |
| `Aggregation/IAggregator` | `Aggregator<S, ID>`, `SnapshotAction<S>` |
| `Aggregation/IAggregatorSource` | `AggregatorSource` |
| `Aggregation/AggregationCaching` | `AggregateCaching` (the limit) with `AggregateCache`, `DictionaryAggregateCache`, `NulloAggregateCache` and `AggregateCacheSource`; the cache that evicts is the daemon's |
| `Aggregation/IIdentitySetter` | `IdentitySetter<S, ID>` |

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
| `EventSlice` | `events.EventSlice<S, ID>`, `EventSliceView` (`IEventSlice`), `AggregateEventSlice<S>` (`IEventSlice<T>`) |
| `References` | `References<T>`, found by the entity's class |
| `Updated` | `Updated<T>`, `UpdatedEntity` |
| `Deleted` | `ProjectionDeleted<S, ID>`, `ProjectionDeletion`, `DeletedIdentity` |
| `IMessageSink` | `MessageSink` |
| `MessageMetadata` | `MessageMetadata` |
| `IStorageOperations` | `StorageOperations`, the write contract a projection is handed |

## A multi-stream projection

`MultiStreamProjection<S, ID>` is JasperFx's `JasperFxMultiStreamProjectionBase` with the parts of
`JasperFxAggregationProjectionBase` it needs: one document of type `S` per identity `ID`, built from the events of
many streams. The grouping rules are declared in the constructor and the events are applied by one overridden
method. Plain Java, no annotation processor:

```java
public final class CustomerTotalsProjection extends MultiStreamProjection<CustomerTotals, CustomerId> {
    public CustomerTotalsProjection() {
        identity(OrderPlaced.class, OrderPlaced::customer);
        identity(Parcel.class, Parcel::customer);
        fanOut(Shipment.class, Shipment::parcels, FanoutMode.BEFORE_GROUPING);
        deleteEvent(CustomerClosed.class);
    }

    @Override
    public CustomerTotals evolve(CustomerTotals snapshot, CustomerId id, EventEnvelope<?> event) {
        var totals = snapshot != null ? snapshot : new CustomerTotals();
        switch (event.data()) {
            case OrderPlaced placed -> totals.total += placed.amount();
            case Parcel parcel -> totals.weight += parcel.weight();
            default -> { }
        }
        return totals;
    }
}
```

- **The types** `S` and `ID` are read from the class's declaration, or handed to the protected constructor by a
  projection that is itself generic.
- **What applies events** is exactly one of four methods, found by which one the class overrides: `evolve`,
  `evolveAsync` (a `CompletionStage`, awaited on the calling thread), `determineAction(snapshot, id, events)`, or
  the full `determineAction(session, snapshot, id, identitySetter, events)`. None, or more than one, is an
  `InvalidProjectionException` when the projection is registered (`assembleAndAssertValidity`), and so is a
  projection with no grouping rule. There are no conventional `Apply` / `Create` / `ShouldDelete` methods here:
  those are the KSP processor's, for single-stream aggregates. `SnapshotAction<S>` is the pair .NET returns as a
  tuple.
- **The grouping rules**: `identity` and `identities` (from the event's data), `identityFromEvent` and
  `identitiesFromEvent` (from the event with its metadata), `identityFromStream(eventType)` and
  `identityFromTag(tagType)` (declared, so the store can find one identity's events without the functions),
  `customGrouping(AggregateGrouper)` for a rule that reads the database, `rollUpByTenant()`, and `fanOut` /
  `fanOutEvent`, before or after grouping. A rule for an interface or a base class takes every event whose data
  is one. `IdentityRules` keeps the rules and `IdentityRuleLog` what they were, in the JVM's call names.
- **The event filter** is what the projection declares: the classes of `@Handles` on it, of its rules, of its
  fan-outs, `deleteEvent`, `transformsEvent` and `includeType`. An empty set is every event. The body of
  `evolve` is never scanned.
- **Slicing.** `buildSlicer(session)` gives the `EventSlicer` for the projection's tenancy
  (`TenancyGrouping.RESPECT_TENANT`: a `SliceGroup` per tenant; `ACROSS_TENANTS`: one group). A `SliceGroup<S, ID>`
  holds an `EventSlice<S, ID>` per identity. `EventRange.slice(slicer)` slices a page of the daemon and keeps the
  groups.
- **Enrichment.** `enrichEvents(group, session)` is where a projection reads what its slices refer to, in one
  read per entity type: `group.enrichWith(Customer.class).forEvent(CustomerNamed.class)
  .forEntityId(CustomerNamed::customerKey).addReferences()` adds a `References<Customer>` event to each slice,
  `enrich(...)` hands the slice, the event and the entity to a callback, and `enrichUsingEntityQuery` lets the
  projection read the entities itself. The entities are read through
  `StorageOperations.fetchProjectionStorage`, or from an upstream projection's cache in a composite.
- **Side effects.** `raiseSideEffects(operations, slice)` may append events (`slice.appendEvent`) and publish
  messages (`slice.publishMessage`, with or without `MessageMetadata`); a message published without metadata
  takes the correlation id, causation id and user name its slice's events agree on.
- **The inline pass.** `apply(operations, streams)` is `InlineProjection`: it slices the events of a save, loads
  the documents of the slices in one read per tenant, applies, and stores or deletes through
  `ProjectionStorage.applyInline`. The events are folded in the order they were appended in the save, whatever
  sequence the database gave them. It does not call `enrichEvents`, as JasperFx's does not, and a side effect
  that appends an event is refused.
- **One identity.** `identityAccess()` says how the events of one document can be found (`STREAM`, `TAG`,
  `SLICE_INDEX`, `SCAN_ONLY`, `NOT_SUPPORTED`) and why; `identitySources()` lists where to read them;
  `sliceForIdentity` picks the identity's events out of what was read; `refoldIdentity` builds the document
  again from nothing. These are what a parked identity's replay and a rebuild of one document call.

## An event projection

`EventProjectionBase<OPS>` is JasperFx's `JasperFxEventProjectionBase`: a projection that handles events one by
one and writes what it likes. A store ships its own base class over it, which fixes the session type and says how
a document is stored (`storeEntity`); an application extends the store's class. It is written in one of two ways,
never both:

```java
// handlers, registered by event class in the constructor
public final class OrderLines extends EventProjection {
    public OrderLines() {
        create(OrderPlaced.class, OrderLine.class, e -> new OrderLine(e.orderId(), e.amount()));
        project(OrderCancelled.class, (e, session) -> session.delete(OrderLine.class, e.orderId()));
    }
}

// or one method
public final class Audit extends EventProjection {
    @Override
    public void apply(Session session, EventEnvelope<?> event) {
        switch (event.data()) {
            case OrderPlaced placed -> session.store(new AuditLine("placed", placed.orderId()));
            default -> { }
        }
    }
}
```

- **The handlers are the JVM form of JasperFx's conventional `Project`, `Create` and `Transform` methods** and of
  its `Project<TEvent>(…)` / `ProjectAsync<TEvent>(…)` lambdas. `project` takes the event's data, `projectEvent`
  the event with its metadata; `create` and `createFromEvent` return a document that the projection stores and
  that counts as a published type. Nothing is found by a method's name. A handler for an interface or a base
  class takes every event whose data is one; a second handler for one class is refused where it is registered.
- **The event filter** is the classes of the handlers and of `@Handles` on the class, plus `includeType`. A
  projection that overrides `apply` and declares none gets every event.
- **Validity** (`assembleAndAssertValidity`, called when the projection is registered): overriding `apply` and
  registering handlers, or doing neither, is an `InvalidProjectionException`.
- **A failure in a handler** is wrapped in `ApplyEventException` with the event, unless the projection's
  `ProjectionExceptions` call its type transient; then it is thrown as it is, for the daemon to retry.
- The projection is its own `ProjectionSource` (one shard, `<name>:All`), its own `InlineProjection`
  (`buildForInline()`), and its name defaults to the class's canonical name, as JasperFx's defaults to the full
  name.

A projection that is only a function is a `JasperFxProjection` (a lambda in Java and in Kotlin), registered with
`ProjectionGraph.addProjection`, which wraps it in a `ProjectionWrapper`. `@ProjectionVersion` is read from a bare
projection's class and from the document class of an aggregation, where JasperFx reads it; an `EventProjectionBase`
sets `version(n)`.

## Composite projections

`composite.CompositeProjection` runs several projections as one shard, in stages: every member of a stage sees
what the stages before it wrote. It is its own source with one shard (`<name>:All`, version 0 unless set) and can
only run asynchronously.

- `add(source[, stage])` and `addProjection(projection[, stage])` put a member in a stage (1 by default);
  `stages()`, `allProjections()` and `allChildren()` (members of members included) read them back.
- **A member's shard** is `ProjectionStage.memberShardName(member, parent)`: the member's name and version, the
  parent's tenant, and the stage number and the parent's name as the composite coordinates of the `ShardName`.
  `constituentShardNames()` lists them, stage by stage.
- **A member's own shard settings do not apply inside a composite**: the composite's `options()` do.
  `membersWithIgnoredShardSettings()` names the members that set some and `ignoredSettingsWarnings()` gives the
  sentences JasperFx logs, in the JVM's setting names. This module has no logger; the daemon logs them once.
- **`keepUnchangedMembers`** (JasperFx's `KeepUnchangedMembers`): when the composite's version moves, a member
  whose own version did not is not rebuilt. `membersToTearDown(database)` reads each member's stored progress and
  returns the members to clear; `keepsUnchangedMembers()` is false when any member cannot be replayed alone.
- **`ExecutionStage`** holds the two rules of a stage as static functions, with no thread: `memberRange(range,
  memberShard, keptThrough)` gives a member its own range over the same events and the composite's batch (null
  when a kept member is already past the range; a range with no batch is refused, because the member's progress
  could then commit ahead of its writes), and `propagate(range, ran, memberRanges)` hands what the stage's members
  wrote to the composite's range, where the next stage's enrichment finds it as `Updated<T>` and
  `ProjectionDeleted<S, ID>` events and as caches. Running a stage's members in parallel is the daemon's.
- `CompositeProjectionSource` makes a bare projection a member; `isEligibleForReplay()` says whether every member
  can take part in a composite replay.

## The projection graph

`ProjectionGraph` is what a store's options extend to hold its projections: it is the `DaemonSettings` too, with
the error options of a continuous run (`errors()`) and of a rebuild (`rebuildErrors()`).

```java
projections.add(new CustomerTotalsProjection(), ProjectionLifecycle.ASYNC, o -> o.batchSize(500));
projections.add(new OrderLines(), ProjectionLifecycle.INLINE);
projections.addProjection((operations, events) -> { … }, ProjectionLifecycle.ASYNC, "Audit", null);
projections.assertValidity(storeOptions);
```

- **Two names for JasperFx's `Add`.** `add(source, lifecycle[, asyncConfiguration])` registers a
  `ProjectionSource`; `addProjection(projection, lifecycle[, name, asyncConfiguration])` a bare
  `JasperFxProjection`, wrapped. One name for both is ambiguous in Java for a class that is both, and a lambda
  can only be the second.
- **Reads**: `all()`, `subscriptions()`, `tryFindProjection(name)` and `tryFindSubscription(name)` (whatever the
  case, in any locale), `tryFindAggregate(documentType)` and `allAggregateProjections()` (inside composites too),
  `allPublishedTypes()`, and for the daemon `allShards()`, `tryFindAsyncShard(identity)`,
  `registeredShardNames([includeCompositeMembers])`, `asyncShardsPublishingType(documentType)` and
  `asyncShardNamesFor(projectionOrDocumentType)`.
- **The list is replaced as a whole on each registration**, so a reader going through `all()` while a projection
  is added reads the list it started with.
- **`assertValidity(options)`** refuses two projections or subscriptions of one name
  (`DuplicateSubscriptionNamesException`) and a projection that groups by a tag type nobody registered (a store
  answers `isRegisteredTagType`; until the tag registry exists every type counts as registered), asks each
  projection that is a `ValidatedProjection` of the options' class to check itself, through its wrapper if it has
  one, and builds the shards. The shard reads refuse before it has run.
- **Not here**: the live aggregators and the discovery of generated evolvers (single-stream aggregation is the
  store's own, issue #46), natural keys, the step-through of a projection, and the queue and the governor of a
  tenanted daemon.
- **A single-stream projection is not itself a `ProjectionSource`.** `SingleStreamProjection` is an `evolve` and
  nothing else, and an aggregate with conventional methods is its own projection. The store wraps either in a source
  (name, version, one shard, the inline form) when it is registered: `SingleStreamSource` in `marten` (#50).

## The teardown plan

`ProjectionTeardownPlan.of(source)` says what a rebuild clears for a projection, read from what the projection
declared and from nothing else: the document types of its `DeleteDocuments` clean-ups, the tables of its
`DeleteTableData` clean-ups, the aggregates whose natural key table it owns (`OwnsNaturalKey`), its shards, and
the names its dead letters are stored under. A composite's plan covers its members, and a projection that opted
out (`teardownDataOnRebuild(false)`) clears nothing of its own. `resolveTables(resolver)` turns the plan into
table names through the store's `ProjectionTableResolver`.

## A flat table projection

JasperFx.Events has no flat table type: the model is Marten's (`Marten.Events.Projections.Flattened`, `V10.7.0`),
built on a table, on functions and on SQL. By the lead's answer on the issue, `net.jasperfx.projections.flattened`
holds the part with no database in it, and the node that runs flat tables in the store
(`inline-projections`) builds the schema objects and the statements from it.

```java
public final class OrderTotals extends FlatTableProjection {
    public OrderTotals() {
        super("order_totals", SchemaNameSource.DOCUMENT_SCHEMA);
        table().addColumn("id", UUID.class).asPrimaryKey();

        project(OrderPlaced.class, map -> {
            map.map("customer.name");                                     // column customer_name
            map.map("amount");
            map.setValue("status", "open");
            map.setValue("lines", 0);
        });
        project(LineAdded.class, map -> {
            map.incrementBy("amount", BigDecimal.class, LineAdded::price); // a function, no reflection
            map.increment("lines");
        }, LineAdded::orderId);
        delete(OrderCancelled.class, "orderId");
    }
}
```

- **A member is named by a path of the names the event class declares**, where Marten takes a member expression:
  `map("amount")`, `map("address.city")`. The members are found when the path is declared (a record component, a
  method of that name, a getter, a field) and a path the class does not have is refused there. **The explicit
  form** names the column, the value's type and a function, and reads nothing by reflection. The row is the
  event's stream unless the declaration names a member or a function for the primary key.
- **The names are Marten's text**, because both runtimes share the table (`FlatTableNames`): a column is each
  member name of the path in System.Text.Json's lower snake case, joined with an underscore, which is the same
  text for `customerName` as for .NET's `CustomerName`; the function of an event type is
  `mt_upsert_<table>_<event>` in lower case, the event named as .NET's `NameInCode` names it (a nested class with
  the classes around it) and sanitized as JasperFx sanitizes it. A generic event class has another function name
  on each runtime, since only .NET's name carries the type arguments.
- **`incrementBy` and `decrementBy` read a value; `increment` and `decrement` count by one.** Marten has one name
  for both forms, told apart by a member expression against a column name; here both are strings.
- **A column** carries its name, the JVM type of its values, whether it is the key and whether it takes nulls
  (`FlatTable`, `FlatTableColumn`). A column map declares its column if the table has none of that name, whatever
  the case of its letters. The database type of a column is the store's decision.
- **Validity** is Marten's: exactly one primary key column, and at least one event type. An event envelope, an
  interface or an abstract class is refused as an event type where it is declared.
- **What an event does is data**: `statementFor(event)` gives a `FlatTableStatement.Upsert` (the function's
  name, then the primary key and each value a map reads, in the order declared) or a `Delete` (the key column
  and the key), and `apply` hands each to the session through `FlatTableOperations`. Every value is for a bound
  parameter; a value is as the event holds it, and the store turns an enum or a wrapped identifier into what its
  column takes. `StatementMap.isPartialMapping()` is Marten's rule for which event types only update a row.
- **`configureForStore(documentSchema, eventSchema, streamIdentity)`** is what Marten reads from the store when
  it builds the schema objects: it moves the table to the schema its `SchemaNameSource` names, fixes the primary
  key of a row that is its stream, and registers the table to be emptied by a rebuild.
- An event class is matched exactly, as in Marten, and the last declaration for a class counts.
- **Two things Marten 10.7.0 fails on, measured:** a primary key named by a nested member
  (`project(Placed.class, map -> …, "customer.id")`), which the declaration takes by following the path, and a
  `setValue` text with a quote in it, which Marten writes into the function's body unescaped (42601 at the
  migration). The declaration keeps the text as given; the store writes it as an escaped literal.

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
- **Fan-out keeps every child.** A fanned-out child is a copy of its parent with the parent's id, and an event
  equals another by its id. JasperFx 3.38.1 applies `Distinct()` to a slice's events before its fan-out rules, so
  the children of one parent that are already in the slice (after a fan-out before grouping, or on a second
  `FanOut` call) collapse into the first: measured on .NET, three movements of one journey come out as one. Here
  an event is in a slice once by being the same object, and every child stays. `FanOutTests` holds both results.
- **Fan-out before grouping is always applied to the events.** JasperFx's slicer with a session applies those
  rules to the page's events before the grouping rules see them; its slicer without a session applies them to
  the group, which is still empty (measured: no child reaches a slice). The JVM has the one slicer and the first
  behavior.
- **`References<T>`, `Updated<T>` and `ProjectionDeleted<S, ID>`** are classes found by the class of what they
  carry (`References.tryFind(events, Customer.class)`, `References.allReferenced`), where .NET matches a closed
  generic type. `EventRange.markSliceAction(documentType, tenantId, slice)` names the document class for the same
  reason.
- **An identity that is not set** is skipped by `SliceGroup.addEvent`: null, the all-zero `UUID`, and 0 for an
  `int` or a `long`. An empty string is a value, as in .NET.
- **The identity-access reason** is in the JVM's call names (`identity(OrderPlaced.class, ...)`,
  `identityFromStream(eventType)`, `useSliceIndex()`), and a sentence that begins with a call name is not
  capitalized.
- **`MultiStreamProjection`'s custom slicer.** JasperFx's `_customSlicer` field is never assigned in 3.38.1, so
  the branches that read it are not here; a custom rule is `customGrouping`.
- **`DictionaryAggregateCache.store`** does nothing, as JasperFx's: it is the cache of one batch, filled by the
  runner. `AggregateCaching` is the limit a projection sets; the cache that evicts joins with the daemon.
- **`ParkedIdentity`** is a record made with a builder, and `ParkedIdentityText` writes an identity as the parked
  row holds it (the stored type names are .NET's: `guid`, `string`, `int`, `long`).
- **`AsyncShard`** carries its `SubscriptionSource`, where JasperFx's carries the factory that builds the running
  execution; the daemon builds the execution from the source.
- **`ValidatedProjection<T>`** has `optionsType()`: the JVM erases the type argument the graph matches on.
- **`EventProjectionBase`'s transient exceptions** are a `ProjectionExceptions` of the projection (the store hands
  it its own); JasperFx reads a static registry.
- **A projection's `Describe`** and the other descriptors are the monitor's wire shape and are not here;
  `SubscriptionType.dotNetName()` is the text a descriptor will carry.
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
- **Multi-stream projections in the store** (inline since #50, [`PROJECTIONS.md`](../marten/PROJECTIONS.md);
  `daemon-core`): `MultiStreamProjection` whole, with its inline pass. A store implements `StorageOperations` (the session a projection writes with),
  `ProjectionStorage<S, ID>` (load many, store, delete, set the identity; `applyInline` is here), `MessageSink`,
  and for the daemon `ProjectionBatch`. The daemon's runner calls `buildSlicer`, `EventRange.slice`,
  `enrichEvents`, `determineAction`, `tryApplyMetadata`, `raiseSideEffects` and `EventRange.markSliceAction` in
  that order; `SliceBehavior` and `AggregationScope` are its two settings.
- **The store's projection options** (built by #50, `ProjectionOptions` in `marten`): `ProjectionGraph` to extend (it implements
  `onAddProjection`, to register a source's document types, and `isRegisteredTagType`), `EventProjectionBase` to
  ship as the store's `EventProjection` with its session type and `storeEntity`, `ProjectionWrapper`, and
  `ProjectionSource.buildForInline()` for the save. The store's single-stream registrations
  (`projections.add(projection, lifecycle)`, `projections.snapshot(...)`) are sources of the same graph.
- **Flat tables in the store** (built by #50, [`PROJECTIONS.md`](../marten/PROJECTIONS.md#flat-table-projections)):
  `FlatTableProjection` whole. The store calls
  `configureForStore`, builds the table from `table()` (the columns in order, the key, the nulls, a database
  type per value type) and one function per `StatementMap` under `functionName()` from its `columnMaps()` and
  `isPartialMapping()`, and implements `FlatTableOperations` on its session to queue an `Upsert` as a call of the
  function and a `Delete` as a delete by the key, in the unit of work's composite. A text or a number of a
  `setValue` goes into the function's body as an escaped literal. What a store adds for its own tables
  (indexes, foreign keys, a column's database type by hand) is the store's API over the same declaration, `marten`'s
  `ConfiguresFlatTable`. `FlatTableOperations.queueFlatTableStatement` names the event class beside the statement
  (#50): two event classes can have one function name, and the store finds its SQL by the class.
- **Composite projections** (`daemon-core`): `CompositeProjection` with its stages and member shard names,
  `ExecutionStage.memberRange` and `propagate`, `CompositeProjectionSource.processRange`, `membersToTearDown`,
  and under them `EventRange.upstream`, `AggregateCacheSource`, `SliceGroup.upstream`, `Updated<T>` and
  `ProjectionDeleted<S, ID>`, `EventSliceView`, and `EventRange.updates()` / `allRecordedActions()`.
- **Rebuilds** (`rebuilds`): `ProjectionTeardownPlan` and `ProjectionTableResolver`, the clean-up actions on
  `AsyncOptions`, `AsyncOptions.determineRebuildFloor`, `CompositeProjection.isEligibleForReplay()` and
  `ProjectionSource.canParticipateInCompositeReplay()`.
- **Parked identities** (`daemon-errors`): `ParkedIdentity`, its key, query, request, selection and count
  records, the replay outcome and result, `ParkedIdentityText`, `ParkedLimitReachedException`, and on the
  projection `identityAccess()`, `identitySources()`, `sliceForIdentity`, `coerceIdentity` and `refoldIdentity`.
  The reads behind them are `IdentityEventLoadRequest`, `IdentityEventsRequest`, `IdentityEventPage` and
  `IdentityScanProgress`.
- **Side effects and messages** (`subscriptions-side-effects`): `MessageSink`, `MessageMetadata`,
  `EventSlice.publishMessages(sink | batch)` and the raised events of a slice.
- **Projections by tag** (`dcb-queries-projections`): `identityFromTag`, `identityTagTypes()`,
  `TagGroupedProjection`, `IdentitySourcePlan`.
- **A store's failure rules**: `TransientFailures.addClassifier` and `ProgressionConflicts.addClassifier` for the
  store's own exceptions, and `ProjectionExceptions.registerTransientExceptionType`.

## What was not translated

The delivery comment on issue #29 lists every file of JasperFx.Events with its line count in three lists: already
here, translated in this node, and not translated with the reason (needs a database, needs threads, excluded by the
owner, or the build-plan node it belongs to). The owner's exclusions: the discovery of generated evolvers at
startup, the fetch planners, and the obsolete `UseOptimizedProjectionRebuilds`. No shard distribution across
nodes: solo and hot-cold only.

Of the files that were translated, these parts were left to the node that runs them:

| JasperFx | Left to | Why |
|---|---|---|
| `EventSlice.BuildOperations`, `FastForwardForCompacting` | `daemon-core`, `stream-lifecycle` | builds a store's operations; compacting rewrites a stream |
| `ISubscriptionAgent` start, stop, drain, replay; its metrics | `daemon-core` | threads |
| `JasperFxAggregationProjectionBase`'s read loop over an identity's events (`LoadIdentityEventsAsync`) | `daemon-errors` | reads the database page by page; the request and page records are here |
| `…UsingStore<TStore>()` enrichment forms | a later node | names a second store's type, and the JVM has no ancillary stores yet |
| natural keys on an aggregation | `natural-keys` | its own node |
| `AggregationCaching`'s evicting cache, `ISubscriptionExecution`, `IGroupedProjectionRunner` | `daemon-core` | the running execution; only the settings they read are here |
| `ProjectionErrorHandlingDescriptor`, the descriptors a projection gives a monitor | the CritterWatch agent's node | the monitor's wire shape |
| `IProjectionSource.Describe`, `TryBuildReplayExecutor`, `ISubscriptionFactory.BuildExecution` | the monitor's node, `rebuilds`, `daemon-core` | descriptors; the running execution |
| `ProjectionGraph`'s live aggregators (`AggregatorFor`, `DiscoverGeneratedEvolvers`), natural keys, `StepThrough`, `Describe`, `TenantBatchQueue` and `TenantLoadGovernor`, `Subscribe(IEventSubscription)` | #46's types, `natural-keys`, `diagnostics-explorer`, `daemon-core`, `subscriptions-side-effects` | excluded by the owner, or the node's own |
| `ProjectionGraph.Add<TProjection>()` (a projection made by its parameterless constructor) | not ported | the caller makes the projection |
| the conventional `Project` / `Create` / `Transform` methods of an event projection | not ported | handlers registered by event class are the JVM form |
| the container-scoped wrappers (`ContainerScoped/`) and the parts of the teardown plan that read through them | a framework integration | they resolve a projection from a service container |
| `CompositeExecution`, `CompositeReplayExecutor`, the once-only logging of a composite's warnings | `daemon-core`, `rebuilds` | threads, a database |
| Marten's `FlatTableUpsertFunction` text, `ParameterSetter`, `RelayParameterSetter`, `IParameterSetter`, `EventForwarder`, and the enum and value-type storage of a flat table's parameters | `inline-projections`, which built them in `marten` (#50) | SQL and parameter binding, which read the store's options |
| Marten's `KebabConverter` | not ported | nothing in Marten 10.7.0 calls it |
| `IRefersToAggregate` | not ported | a marker for attributes that JasperFx's source generator reads to find aggregates; the JVM form would be an annotation the KSP processor reads, and the owner excluded generated-evolver discovery |
| the conventional steps of an aggregation (`CreateEvent`, `ProjectEvent`, `DeleteEvent` lambdas, method discovery) | not ported | `evolve` is the JVM form; conventional methods are the KSP processor's |
