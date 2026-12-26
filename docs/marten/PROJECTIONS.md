# Inline projections beyond a single stream (#50)

A projection registered with `ProjectionLifecycle.INLINE` runs in the `saveChanges()` that appends its events, and what
it writes commits with them or not at all. The inline snapshots of single streams are in
[`EVENTS.md`](EVENTS.md#inline-snapshots); this page is the rest: **multi-stream projections** (one document from the
events of many streams), **event projections** (whatever each event asks for) and **bare projections** (a function over
the events of a save). Flat table projections are the issue's next push.

The reference is Marten 10.7.0 with JasperFx 3.38.1 (`ProjectionOptions.cs`, `MultiStreamProjection.cs`,
`EventProjection.cs`, `ProjectionStorage.cs`, `DocumentSessionBase.SaveChanges.cs`, `EventGraph.Processing.cs`; and
JasperFx's `ProjectionGraph`, `JasperFxMultiStreamProjectionBase`, `JasperFxEventProjectionBase`). The declarations are
`jasperfx`'s model ([`PROJECTION_MODEL.md`](../jasperfx/PROJECTION_MODEL.md): the grouping rules, the fan-out, the
handlers). This page says what the store does with them.

```java
StoreOptions options = StoreOptions.builder(dataSource)
    .projections(p -> {
        p.snapshot(Trip.class, SnapshotLifecycle.INLINE);                            // one stream, one document
        p.add(new CustomerSalesProjection(), ProjectionLifecycle.INLINE);            // many streams, one document
        p.add(new ReceiptProjection(), ProjectionLifecycle.INLINE);                  // each event, whatever it asks for
        p.addProjection((operations, events) -> { … }, ProjectionLifecycle.INLINE, "Audit");
    })
    .build();
```

Every call on this page is used from plain Java, with no Kotlin and no annotation processor, in
`marten-javac-it`'s `PlainJavaInlineProjectionTests`.

## Registering

The store's projections (`StoreOptions.projections`, a `ProjectionOptions`) are JasperFx's `ProjectionGraph`, as
Marten's are: every projection is a source with a name, a version, a lifecycle and shard names, whatever its kind, and
`all()`, `tryFindProjection(name)`, `tryFindAggregate(type)` and the other reads of the graph answer for all of them.

| Marten | JVM |
|---|---|
| `Projections.Add(projection, lifecycle)` for an aggregate or an event projection | `projections.add(projection, lifecycle)`, with a callback for the options of its shards |
| `Projections.Add(IProjection, lifecycle, name)` | `projections.addProjection(projection, lifecycle[, name[, options]])` |
| `Projections.Snapshot<T>(lifecycle, configure)` | `projections.snapshot(type, lifecycle[, configure])` |
| `Projections.LiveStreamAggregation<T>()` | `projections.liveStreamAggregation(type)` |

- **Existing single-stream registrations are unchanged.** Such a projection has a source in the graph now, named after
  its aggregate type, with the version of `@ProjectionVersion` on the type. Where it is registered a callback takes the
  projection (`ProjectionBase`) to set its name, version and options, Marten's `configureProjection`.
- **Built options are fixed**, like everything else on `StoreOptions`: `add` on a built store's graph is an
  `UnsupportedOperationException` that names the builder.
- **The error options start with Marten 10's values:** an apply error and a serialization error park the identity
  (marten#6003). They matter once the daemon runs.
- **The asynchronous lifecycle is refused** (`IllegalArgumentException`) until the daemon is built.

**What is refused, and where.** Each failure is an `InvalidProjectionException` unless said, with every message:

| Refused | When |
|---|---|
| a projection with nothing to apply an event with, or two ways of doing it (an explicit method and handlers, `evolve` and `evolveAsync`) | at the registration |
| a multi-stream projection with no grouping rule | at the registration |
| a projection class handed to `snapshot(type, …)` | at the registration (`IllegalArgumentException`, Marten's message) |
| two projections of one name | when the options are built (`DuplicateSubscriptionNamesException`) |
| a multi-stream document whose id type is not the projection's | when the options are built, Marten's message |
| a multi-stream document whose tenancy is not the events', unless the projection groups across tenants | when the options are built, Marten's message |
| what a projection's own `ValidatedProjection.validateConfiguration` returns, a bare projection's too | when the options are built |

**A projected type is a document type of the store.** Every type a projection publishes is mapped when the options are
built, with the store's policies and the type's annotations, so its table is migrated with the rest of the schema. A
snapshot or a multi-stream document is stored with numeric revisions (Marten's `ProjectionDocumentPolicy`); what an
event projection stores is an ordinary document. **A document an `apply` body or a `project` handler stores is found by
nothing:** name it with `registerPublishedType(type)`, or the store makes its table at the first use only, and with
schema creation off there is none. Marten has the same rule (measured: `ApplyAllConfiguredChangesToDatabaseAsync` makes
no table for such a document, and the first save fails with 42P01).

**A version above 1 gives a projection's document a table of its own** (Marten's `ProjectionVersionAliasPolicy`):
`mt_doc_<alias>_2`, so that two versions of a service run side by side during a deployment. The suffix is added to an
alias the application chose, too.

**The events a projection names are event types of the store**, so a process that has appended none of them reads them
as their classes.

## Multi-stream projections

```java
class CustomerSalesProjection extends MultiStreamProjection<CustomerSales, String> {
    CustomerSalesProjection() {
        identity(Sold.class, Sold::customer);
        identities(Shared.class, Shared::customers);
        identity(CustomerLeft.class, CustomerLeft::customer);
        deleteEvent(CustomerLeft.class);
    }

    @Override
    public CustomerSales evolve(CustomerSales snapshot, String id, EventEnvelope<?> event) { … }
}
```

**What a save does.** The save's events are grouped into one slice per document; the stored documents of all the slices
are loaded in one round trip; each slice's events are folded onto its document; and an upsert or a delete is queued for
each. The writes are in the composite that appends the events, behind them.

- **The order of the events** in a slice is the order the save writes them: stream by stream, in the order the streams
  were first touched. Marten pins the same order for the inline and the asynchronous lifecycle
  (`inline_and_async_multi_stream_projections_fold_one_save_in_the_same_order`).
- **The document's revision is its own**, one more at each write. A version member holds 0 in the JSON, as Marten's
  does: JasperFx sets it to the sequence of the last event, which no event of the save has yet.
- **A delete event decides for its whole slice.** With events of the same document behind it in one save, the document
  goes and those events make nothing. Marten does the same for a projection with an explicit `Evolve`. With conventional
  methods Marten 10.7.0 gives another answer, a new document from the events behind the delete (measured); the JVM has
  no conventional methods on a multi-stream projection, so it has the one answer.
- **A grouping rule may query.** The `ProjectionSession` a custom grouper is handed is also the store's `QuerySession`,
  so a grouper casts it to run SQL. Such a read is a round trip of its own.
- **`enrichEvents` of a multi-stream projection does not run inline**, on Marten either (measured: 0 calls in six
  saves). It is the daemon's. An event projection's does, below.
- **Side effects** (`raiseSideEffects`) run, Marten 10's default. A message published there goes nowhere until the
  store has an outbox (Marten's `NulloMessageOutbox`), and raising an event is refused, as in Marten.
- A document whose fold ends in null is deleted, and with no stored document nothing is written.

**Fan-out keeps every child** (JasperFx/jasperfx#1521). A fanned-out child has its parent's event id, and JasperFx
3.38.1 drops an event from a slice that already holds one of the same id. After a fan-out before the grouping, or a
second fan-out, that loses children: of the children 1, 1, 2 of one event Marten stores `[1]` and the JVM `[1, 1, 2]`
(measured, `ProjectionInteropTests`; `a_fan_out_keeps_every_child_where_JasperFx_can_lose_some` pins the JVM's). The
rule is in one place, `EventSlice` in `jasperfx`. **The owner has not confirmed this difference.**

## Event projections

`net.jasperfx.marten.events.EventProjection` is handed each event with the session to write with. It is written with a
handler per event class (`project`, `projectEvent`, `create`, `createFromEvent`) or as one `apply(operations, event)`.

```java
class ReceiptProjection extends EventProjection {
    ReceiptProjection() {
        create(Sold.class, Receipt.class, e -> new Receipt(e.id(), e.customer()));
        project(SaleVoided.class, (e, operations) -> operations.delete(Receipt.class, e.id()));
    }
}
```

- **`enrichEvents(session, events)` runs once per save**, before the first event is handed over, and may read. What it
  finds goes on the events: a projection instance serves every session of the store, so a field of the projection is
  shared between threads.
- **What an enrichment changes in an event's data is stored.** The save writes its events after its inline projections
  ran, so a changed member is in `mt_events.data`. That is Marten's (measured on both append modes' statements, a start
  and an append); a member that must not be stored is one the serializer ignores.
- **A failure in a handler** fails the save with `ApplyEventException`, which names the event. Nothing is written.
- **A projection may bring its own tables.** What it adds to `schemaObjects` in its constructor is part of the event
  store's schema, behind `mt_quick_append_events` in registration order as in Marten, whatever the lifecycle: weasel
  creates and migrates it. The projection writes to it with `operations.queueSqlCommand(sql, values…)`, whose values
  are parameters.

## The session of a projection

A handler is given a `ProjectionOperations`: every read and every queued write of a `DocumentSession`, without
`saveChanges()`. Marten gives the same thing, an `IDocumentOperations`. What the two have in common is the interface
`DocumentOperations`, which `DocumentSession` extends; a helper that only queues work can take it.

- Everything queued joins the save's unit of work, one composite and one commit, in the order it was queued.
  Commands of `queueSqlCommand` are never reordered among themselves.
- A read sees what is stored, not what the save has queued, unless the session keeps an identity map.
- `forTenant(id)` writes another tenant's documents in the same unit of work.
- **Appending events is refused** (`IllegalStateException`): the save prepared its events before its projections ran.
  Marten 10.7.0 accepts the call, saves, and stores the appended event nowhere, with no error (measured).
- **A failed save takes back everything its projections queued**, by whichever call, and the next save of the session
  projects its events once more. What the application queued itself stays.

## Round trips

Marten's counts, and the JVM's, asserted on the wire by `InlineProjectionRoundTripTests` and compared with Marten's
`RequestCount` save by save in `ProjectionInteropTests`:

| A projection of the save | Round trips it adds |
|---|---|
| multi-stream, with an event of the save | 1: every document of the save at once. 0 when the session's identity map holds them all, and 0 when nothing it takes is in the save |
| multi-stream, whose grouper queries | the grouper's own reads besides |
| event projection, bare projection | 0, and one for each read its handlers or its enrichment make |
| inline snapshot | 0 for a stream that is started, 1 for the streams appended to ([`EVENTS.md`](EVENTS.md#what-a-save-does)) |

Two multi-stream projections that both take events load apart, as in Marten: the second may read what the first queued.
Snapshots registered next to one another share one read, where Marten makes one each.

## With a .NET store on the same schema

`ProjectionInteropTests`, on two parity shapes (Guid stream ids and string keys): a multi-stream projection with an
identity, identities and a delete event, two fan-outs and an event projection. The same six saves made by Marten alone,
by the JVM alone and by both in turn, each way, leave the same rows after every save: the ids, the revisions and the
JSON. So each goes on from the documents the other projected. The schema parity checks run on both shapes. The one
difference is the fan-out above. The finding is [`interop/README.md`](../../interop/README.md)'s seventeenth.

## Where the JVM differs from Marten 10.7.0

1. **Appending from an inline projection is refused**, where Marten loses the event.
2. **Fan-out keeps every child** (jasperfx#1521).
3. **No conventional methods on a multi-stream projection or an event projection:** `evolve`, `apply` or handlers.
4. **A projection is registered on the builder**, and a built store's graph is fixed.
5. **Snapshots registered next to one another share one read.**
6. **A type that is only aggregated live is not validated as a document**, where Marten checks its id: the JVM makes no
   table for it and its id is optional (#46).
7. **An `EventProjection` handles one event class once.** A second handler for a class is refused.

`fetchForWriting` of an inline multi-stream document is no difference, and worth knowing: Marten does not refuse it
(*inferred* from `FetchInlinedPlan`'s source), so the JVM does not. The stream with that id is fetched with the document of
that id, which has a meaning only where the two ids are one.

## The choices the owner can overrule

1. `DocumentOperations` is split from `DocumentSession`, and `ProjectionOperations` is the type a handler is given.
2. `add` for projections that describe themselves and `addProjection` for bare ones: one name for both is ambiguous for
   a lambda.
3. A multi-stream projection's default name is JasperFx's; a bare projection's is its class's simple name, and a lambda
   should be named.
4. Built options refuse a registration.
5. `EventProjection.schemaObjects` is a mutable list filled in the constructor, Marten's `SchemaObjects`.
6. A type an `apply` or a `project` body stores is declared with `registerPublishedType`, never guessed.
7. A message published by an inline side effect goes nowhere until an outbox exists.
8. The refusal of an append from an inline projection.
9. The fan-out.

## Marten's tests

Ported by name, in `marten/src/test/kotlin/net/jasperfx/marten/projections`: `InlineMultiStreamProjectionTests` (schema
`projections_multi_stream`), `InlineEventProjectionTests` (`projections_event`) and `ProjectionRegistrationTests` (no
database); and the shared suites `MultiStreamProjectionCompliance` (10 facts), `EventProjectionEnrichmentCompliance`
(3), `EventProjectionRegistrationCompliance` (3) and `ProjectionValidationCompliance` (2).

| Marten (`src/EventSourcingTests` unless said) | Ported | Not ported, and where it goes |
|---|---|---|
| `Projections/MultiStreamProjections/simple_multi_stream_projection.cs`, `…_wih_one_to_many.cs`, `CustomGroupers/custom_slicer.cs`, `custom_grouper_with_document_session.cs`, `custom_grouper_with_events_transformation.cs` | 1 each | - |
| `…/monthly_account_activity_projection.cs` | 2 of 2 | - |
| `…/date_only_projection_identity.cs` | 2, the Inline rows | the Async rows: `daemon-core` |
| `…/range_events_fan_out.cs` | `nights_created_earlier_in_the_same_batch_are_folded_with_the_rest`, inline | `one_booking_reaches_every_night_and_is_enriched_on_each`: `daemon-core`, since no inline pass enriches |
| `…/global_document_projection.cs`, `CustomGroupers/Bug_4261_multistream_sample_coverage.cs`, `grouping_examples_for_unknown_ids.cs` | - | `daemon-core`: every one runs the daemon |
| `…/rolling_up_by_tenant.cs`, `Projections/MultiTenants/ConjoinedTenancyProjectionsTests.cs`, `Bugs/Tenancy/Bug_3946…`, `Bug_2296…` | 2, 2, 1 and 1, inline (#49, `ConjoinedTenancyProjectionsTests`, schema `projections_tenancy`) | the rebuild: `rebuilds` |
| `Projections/custom_transformation_of_events.cs`, with `Bug_3661_await_custom_projection_slicing` | 2 of 2 | - |
| `Bugs/MultiStream/inline_and_async_multi_stream_projections_fold_one_save_in_the_same_order.cs` | the inline half, under both append modes | the Async half: `daemon-core` |
| `Bugs/MultiStream/Bug_2883_…`, `Bugs/EventTypes/codegen_issue_with_IEvent.cs` | 1 of 1, 2 of 2 | - |
| `Aggregation/explicit_code_for_aggregation_logic.cs` | `use_inline_synchronous` (`use_inline_asynchronous` is the same test here) | the rest is in [`EVENTS.md`](EVENTS.md#martens-tests) |
| `Projections/EventProjectionTests.cs` | 9 of 9 | - |
| `Projections/inline_transformation_of_events.cs` | the synchronous ones, for both tenancies of the document | the Async one: `daemon-core` |
| `Projections/EventProjections/EventProjectionOrderingTests.cs` | the inline half | the Async half: `daemon-core` |
| `Projections/include_extra_schema_objects_from_projections.cs`, `Flattened/using_event_projection_for_flat_tables.cs` | 2 of 2, and the sample run | - |
| `StressTests/Bugs/Bug_3113_do_not_reorder_sql_operations.cs` | 2 of 2 | - |
| `DaemonTests/EventProjections/EventProjection_follow_up_operations.cs`, `using_custom_projection_that_depends_on_identity_map_behavior.cs` | the inline half of the one test both are | the rebuild: `rebuilds` |
| `Projections/hand_written_projection_validation.cs`, `when_registering_a_custom_projection_type.cs` | 2 of 2, 3 of 3 (registered Inline) | - |
| `Aggregation/blue_green_deployment_of_aggregates.cs` | 3, the aliases | the Async rows: `daemon-core` |
| `Aggregation/aggregation_projection_validation_rules.cs` | the empty projection and the happy path (the id and tenancy rules are in `InlineSnapshotTests`) | the signatures of conventional methods: the KSP processor's own tests |
| `Projections/inline_aggregation_with_custom_projection_configuration.cs` | `does_call_custom_projection_configuration` | - |
| `DocumentDbTests/Configuration/DocumentMappingTests.cs` | `uses_ConfigureMarten_for_projection_view_type_registered_only_via_projection`, by an annotation | the rest is in [`DOCUMENTS.md`](DOCUMENTS.md) |
| `Bugs/Bug_5192_event_projection_with_injected_dependencies.cs` | what registering says of it | building it from a container: the Spring modules |
| `Projections/refusing_subscribe_from_prior_version_mark.cs` | the shared facts in `ProjectionValidationCompliance` | an Async option: `daemon-core` |
| `DaemonTests/Bugs/Bug_deletewhere_should_remove_inserted_item.cs` | - | `query-where-order` (`DeleteWhere`) and `rebuilds` |
| `DaemonTests/Aggregations/multi_stream_projections.cs` | - | `events_applied_in_sequence_across_streams` needs Rich append, which is out of scope; the other is the daemon's |
| `ContainerScopedProjectionTests` | - | projections resolved from a container: the Spring modules |

**The facts this push leaves.** `EventProjectionRegistrationCompliance`'s four `usage_reports_…` facts ask the store to
describe itself, which `diagnostics-explorer` builds; what they would report, each projection's published types in a
stable order, is asserted in `ProjectionRegistrationTests`. `ConjoinedEventTenancyCompliance`'s
`an_inline_multi_stream_projection_writes_each_tenants_document_into_that_tenant` came with #49
([conjoined tenancy](EVENTS.md#conjoined-tenancy)). `FlatTableProjectionCompliance` (8) is the next push.
