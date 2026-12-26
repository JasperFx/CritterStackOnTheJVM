# Events by their tags: dynamic consistency boundaries (#51)

An event can carry **tags**: values of types the application names, such as a student and a course. The store keeps
them in tables of their own, so events are found by what they are about, whatever stream they are in. This is
Marten's DCB (dynamic consistency boundary) support.

The reference is Marten 10.7.0 (`src/Marten/Events/Dcb`, `EventStore.Dcb.cs`, `EventGraph.cs`) with JasperFx 3.38.1
(`JasperFx.Events/Tags`). The tables, the function's parameters and the stored rows are Marten's; the names of the
API are the JVM's.

**What is built so far:** the tag types and their schema, the tags of an event on every way to append one, the
versions a boundary is checked by, the reads by tags, and the tag filters of a query over events. **Next, in the same
issue:** `fetchForWritingByTags` with its check in the save, then the listing of a tag's values and appends routed by
a stream identity tag.

```java
record StudentId(UUID value) {}
record CourseId(String value) {}
record StudentEnrolled(@DcbTag StudentId student, @DcbTag CourseId course) {}

StoreOptions options = StoreOptions.builder(dataSource)
    .events(events -> events
        .registerTagType(StudentId.class, "student")
        .registerTagType(CourseId.class, "course")
        .addEventType(StudentEnrolled.class))
    .build();

try (DocumentSession session = store.lightweightSession()) {
    session.getEvents().append(streamId, new StudentEnrolled(ann, math));        // tagged by its members
    session.saveChanges();
}
try (QuerySession session = store.querySession()) {
    List<EventEnvelope<?>> events = session.getEvents().queryByTags(EventTagQuery.forTag(math).or(ann));
}
```

Kotlin has the same calls, with `registerTagType<StudentId>("student")`, `tagWith<StudentEnrolled, StudentId> { … }`,
`aggregateByTags<Roster>(query)` and `orOf<StudentEnrolled>(ann)`. `PlainJavaTagTests` (`:marten-javac-it:test`) makes
every call from Java with no annotation processor.

## Tag types

A tag type is a class that wraps **one** value: a `UUID`, a `String`, an `int`, a `long`, a `short` or a `LocalDate`.
It is a record, a Kotlin data class, or any class with one such member and a way to make it from the value.

| Call | Marten |
|---|---|
| `registerTagType(StudentId.class)`: the table is named for the class, `mt_event_tag_student_id` | `RegisterTagType<StudentId>()` |
| `registerTagType(StudentId.class, "student")`: `mt_event_tag_student` | `RegisterTagType<StudentId>("student")` |
| `registerTagType(tagType, valueType, unwrapper[, suffix])`, for a type that is not a plain wrapper | `RegisterTagType<TTag, TInner>(unwrapper)` |
| the same with a callback: `tag -> tag.forAggregate(Course.class)`, `tag.asStreamIdentity()` | `.ForAggregate<Course>()`, `.AsStreamIdentity()` |

**A type wrapping anything else is refused at the call,** before anything is registered, as in Marten.

**The store finds tag types by itself** (`autoDiscoverTagTypes`, on by default as in Marten 10):

- the strong-typed id of every registered aggregate projection, for its aggregate. An aggregate with a `UUID` or a
  `String` id adds nothing;
- the type of every `@DcbTag` member of the event types known when the store is built.

An explicit registration wins over a found one. A type the store finds that cannot be a tag is passed over without a
word. `store.options.events.tagTypes` are the ones registered; `autoDiscoverTagTypes(false)` turns the search off.

**Registering a tag type changes the schema**, and so does registering an aggregate with a strong-typed id: see
[the schema](#the-schema).

## Tags on an event

An event gets its tags in three ways, in Marten's order:

1. **by hand:** `session.events.buildEvent(data).withTag(ann)` or `.withTags(List.of(ann, bob))`, appended in place of
   the data. An event may carry several tags of one type;
2. **from its members:** `@DcbTag` on a record component, a field or a getter, a base type's included. A null member
   adds nothing;
3. **from a rule** of the store: `tagWith(StudentEnrolled.class, StudentId.class, e -> e.student())`,
   `tagWith(StudentEnrolled.class, e -> …)`, and `tagEventsBy(event -> …)` for every event. A rule for a base class
   or an interface tags what derives from it. A null answer adds nothing.

The members and the rules add a tag of a type **only when the event has none of that type yet**, so a tag set by hand
wins. They run when the event is appended.

**A tag of a type the store has not registered is refused** (`IllegalStateException`, naming the type and the call
that registers it), never dropped.

`@DcbTag` in Kotlin: a value class is erased in the class file, so a member of one names its tag type,
`@DcbTag(StudentId::class)`. An aggregate whose id is a Kotlin value class is not found as a tag type for the same
reason; register it.

## The save

The tags travel with the events, in the one composite of the save: **a tagged save is one round trip and its commit,**
as an untagged one is. Marten sends one command and the commit too.

- The first tag of each type goes into `mt_quick_append_events`, whose parameter for a tag type is
  `tag_<suffix>_values`. The JVM names the tag parameters in the call.
- A second tag of one type, and under the `Quick` append mode every tag of an event that starts a stream, is inserted
  after the events, found by the event's id.
- Last come the **versions**: one upsert that gives a new number from `mt_dcb_tag_version_sequence` to the row of each
  distinct tag value of the save, and to the row of each tag value with each event type it was on. The rows are
  written in one order, so two saves that share tags wait for one another and do not deadlock.
- A failed save leaves none of it.

**What a later append conflicts with** is `events.dcbConflictScope`, Marten's `DcbConflictScope`, and it decides which
version rows a save writes:

| Value | Rows a save moves |
|---|---|
| `TAG_VALUE` | one per tag value |
| `TAG_VALUE_RECORDING_EVENT_TYPES` | also one per tag value and event type, which nothing checks yet: the step between the two others when processes are upgraded one after another |
| `TAG_VALUE_AND_EVENT_TYPE` (the default) | the same rows |

**Deleting a stream** (`store.advanced.clean.deleteSingleEventStream`) deletes its events' tag rows, and moves the
version of each tag it carried.

## The schema

Marten has two storages for tags, tag tables and `hstore`. **The tag tables are its default** (confirmed on the
released package: a store that names no storage has them) and the one storage here. A store with a tag type has, at the
end of its event schema:

| Object | Definition |
|---|---|
| `mt_event_tag_<suffix>`, one per tag type in the order they were registered | `value` (`uuid`, `text`, `integer`, `bigint`, `smallint` or `date`), `tenant_id` under conjoined tenancy, `seq_id` with a foreign key to `mt_events`; the key is all of them, the index `idx_mt_event_tag_<suffix>_seq_id` is on `seq_id` |
| `mt_dcb_tag_version` | `tag_table`, `tag_value`, `tenant_id` (the key), `version` |
| `mt_dcb_tag_version_sequence` | starts at 1,000,000,000,000,000 |
| `mt_quick_append_events` | a parameter for each tag type, in the same order |

A store with no tag type has none of it. **A store made before is migrated** by an apply, or at the first use of the
event storage under the store's `autoCreate`: the tables are added, the function is replaced, and no row changes.
A tag type added later does not tag the events that are already there.

## Reads

Every read leaves out archived events and events marked as skipped, and reads the session's tenant's events only when
the events are conjoined by tenant. Each is **one round trip**.

| Call | Marten 10.7.0 | Marten's commands |
|---|---|---|
| `queryByTags(query)`: the events, by sequence, each once | `QueryByTagsAsync(query)` | 1 |
| `queryByTags(query, true)`: each with **all** of its tags | `QueryByTagsAsync(query, includeTags: true)` | 2 |
| `aggregateByTags(type, query)`: the aggregate they fold to, or null | `AggregateByTagsAsync<T>(query)` | 1 |
| `eventsExist(query)` | `EventsExistAsync(query)` | 1 |
| `queryEvents(EventQuery)` with `tagConditions`, `tagValue(s)` or `includeTags` | `QueryEventsAsync` | 2, and 3 with the tags |

The first four are in `batch.events` too, with the batch's one round trip.

`EventTagQuery.forTag(math)` is one condition; `.or(ann)` adds another; `.or(StudentEnrolled.class, ann)` one that an
event meets only when it is of that type; `.andEventsOfType(A.class, B.class)` narrows the condition before it. An
event is found when it meets **any** condition. A query with no condition is refused (`IllegalArgumentException`), and
so is a tag of an unregistered type (`IllegalStateException`), before anything is sent.

`aggregateByTags` folds with the projection registered for the type, or with its conventional methods, as
[live aggregation](EVENTS.md#live-aggregation) does. The events can be of several streams, so the aggregate's id
member is left alone.

**The tags of an event** are `event.tags()`: null when they were not read, an empty list when they were and there are
none. Only `queryByTags(query, true)` and `includeTags(true)` read them.

**The tag filters of an `EventQuery`** are JasperFx's two, of which a query has one: `tagConditions(EventTagQuery)`
with values (any of them), and `tagValue("student", "…")` with a name and a text (all of them), for a caller that has
no tag types. The name is the class's or the table's suffix, in any case; the text is compared with the value's text
without regard to case. A name the store does not know is `IllegalArgumentException` listing the ones it does.

## With a .NET store on the same schema

- **The same tag types, with the same suffixes, in the same order.** They are parameters of
  `mt_quick_append_events`, so two stores that differ replace one another's function as stores with
  [different event settings](EVENTS.md#with-a-net-store-on-the-same-schema) do. The error of a mismatch says so.
- **Name every tag type in both stores.** Each store finds the types of its `[DcbTag]` / `@DcbTag` members and of its
  aggregates' ids in an order of its own: Marten's is neither the order of the registrations nor the alphabet
  (measured).
- **The same `DcbConflictScope`.**
- **A suffix in lower case.** Marten quotes the table's name when it creates it and not when it writes to it, so a
  suffix with an upper-case letter fails every tagged append there over 42P01 (measured). The JVM quotes both.
- The names of the event types are part of the version rows, so both stores
  [name an event alike](EVENTS.md#event-type-names).

`TagScriptInteropTests` (`:interop:test`) runs the same scripts on both runtimes over one schema in eight
configurations, and finds the same events, tags, aggregates and rows; `interop/README.md`, finding 20.

## Where the JVM differs from Marten 10.7.0

Each of the first four was measured on the released package.

- **`eventsExist` over tags of several types counts an event with any of them.** Marten's answers true only for an
  event that carries a tag of each type, where its own query finds the event.
- **A day tag of 0001-01-01 or 9999-12-31 is found.** Marten stores them as `-infinity` and `infinity` and then
  compares with the day, so its reads by tags never find them. The stored values are the same.
- **A second tag of one type on an event of `forTenant(…)` is stored.** Marten, from a session with no tenant of its
  own under conjoined tenancy, looks for the event under the outer session's tenant and writes the tag nowhere.
- **The version rows a save moves are those of the events' tenant,** also through `forTenant(…)`; Marten moves the
  outer session's. The table and its columns are the same.
- **Refused when the store is built,** where Marten fails later or on the server *(inferred from its source)*: two tag types with one suffix, a
  suffix too long for a table's name, and a `String` stream identity tag on a store of `UUID` stream ids. A suffix
  with a colon is refused at the call: a colon parts the suffix and the event type in `mt_dcb_tag_version`.
- **Reading the tags costs no round trip of its own.**
- **Names:** `IEvent.WithTag` returns the event here too, `EventQuery` is made by a builder, and
  `NotSupportedException` is `UnsupportedOperationException`.

### Choices the owner can overrule

1. The four differences above that answer what Marten does not: `eventsExist` over several types, the two extreme
   days, the surplus tag and the version rows through `forTenant`.
2. A tag type's value is one of Marten's six kinds. JasperFx's `ushort` and `uint` have no JVM twin.
3. The tag types a store finds are registered after the explicit ones, the aggregates' ids in the order of the
   projections and then the members in the order of the event types.
4. `queryByTags` and the other three are on the query session too, as in Marten, and refuse an unregistered tag type
   with `IllegalStateException`.

## What is not here, and whose it is

- `hstore` tag storage: a decision of the plan (tag tables first).
- The has-tag operator of a query, `assignTagWhere`, and projections identified by a tag: `dcb-queries-projections`.
- What archiving, tombstoning and compacting a stream does to its tags: `stream-lifecycle`.
- The fill factor of a tag table and building its index concurrently: not in the issue.
- Tags on events of a bulk import: the bulk event import is not built.
- `IEventStore.QueryByTagsAsync` with a dictionary: the monitoring interface, `diagnostics-explorer`. The same filter
  is `EventQuery.tagValues`.

## Marten's tests

In `marten/src/test/kotlin/net/jasperfx/marten/events`: `EventTagStorageTests` (`events_tag_storage`, `…_quick`),
`EventTagSchemaTests` (`events_tag_schema`), `EventTagReadTests` (`events_tag_reads`, `…_quick`); the injection cases
are in `EventInjectionRegressionTests`.

| Marten (`src/EventSourcingTests/Dcb`) | Ported | Not ported, and where it goes |
|---|---|---|
| `dcb_multiple_tags_of_one_type_tests.cs` | 2 of 2 | - |
| `Bug_5265_multiple_tags_of_one_type.cs` | 3 of 4 | `hstore` |
| `Bug_5569_quick_append_sends_stale_pooled_tag_values.cs` | 2 of 2, without the dirtied array pool | - |
| `Bug_5896_tag_writes_do_not_scan_mt_events.cs` | the two of the tag tables | `hstore` |
| `dcb_tag_members_across_storage_modes.cs` | 2 of 3 | bulk import |
| `hstore_tag_value_types_tests.cs` | every value type, on the tag tables | - |
| `Bug_6342_tag_values_do_not_change_with_the_culture.cs` | with the JVM's default locale | - |
| `Bug_6078_operations_move_dcb_tag_versions.cs`, `deleting_tagged_events.cs` | the deletions that need no boundary, and the index on the sequence | the rest: the boundary's push, `stream-lifecycle` |
| `auto_discover_tag_types_from_projections.cs` | 7 of 8 | the boundary's push |
| `Bug_5649_tag_type_discovery_diagnostics.cs` | the silence of the discovery | the other is about .NET's ahead-of-time compiler |
| `Bug_6331_unsupported_tag_value_types_are_refused_at_registration.cs` | 9 of 9 | - |
| `explicit_tag_type_registration.cs` | here and in `EventRegistryTagTypeTests`, `TagTypeRegistrationTests` (`:jasperfx:test`) | - |
| `Bug_6035_dcb_tag_version_sequence.cs` | 6 of 7 | the boundary's push |
| `conjoined_tenancy_dcb_tag_tests.cs` | 2 of 3 | archived partitions |
| `Bug_5897_tag_tables_queries_over_several_tag_types.cs` | 3 of 3, without their boundaries | the boundary's push |
| `Bug_6314_dcb_reads_leave_skipped_events_out.cs` | 4 of 5 | the boundary's push |
| `event_query_tag_values_tests.cs` | 3 of 6 | the dictionary overload of the monitoring interface |
| `dcb_tag_queries_on_a_query_session.cs`, `dcb_tag_queries_in_a_batch.cs` | 5 of 5; the tenants, and the rest in `DcbTagQueryAndConsistencyCompliance` | - |
| `declarative_event_tag_rules.cs` | its facts are `DcbTagRuleCompliance`'s, under the same names | the bulk insert of events |
| `Bugs/Schema/Bug_4224_long_identifier_names.cs` (`src/EventSourcingTests`) | the schema | partitioning |

JasperFx's own (`src/EventTests/Tags` and the tag facts of `EventQueryTests`) are in `:jasperfx:test`: `DcbTagTests`,
`EventRegistryTagTypeTests`, `EventTagQueryTests`, `EventTagTests`, `TagTypeDiscoveryTests`, `TagTypeRegistrationTests`,
`TagValueCodecTests`, `TypedTagRuleTests`. Not ported: the facts about its source generator and ahead-of-time
compilation, `EventRecord` and `EventTagQuerySpec` (the diagnostics node's).

The compliance facts are in [the ledger](COMPLIANCE_LEDGER.md): `EventTagReadCompliance`, `DcbTagAttributeCompliance`,
`DcbTagRuleCompliance`, `EventQueryCompliance` and `DcbTagQueryAndConsistencyCompliance`, but for the facts that fetch
a boundary.
