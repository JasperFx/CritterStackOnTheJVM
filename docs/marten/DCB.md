# Events by their tags: dynamic consistency boundaries (#51)

An event can carry **tags**: values of types the application names, such as a student and a course. The store keeps
them in tables of their own, so events are found by what they are about, whatever stream they are in. This is
Marten's DCB (dynamic consistency boundary) support.

The reference is Marten 10.7.0 (`src/Marten/Events/Dcb`, `EventStore.Dcb.cs`, `EventGraph.cs`) with JasperFx 3.38.1
(`JasperFx.Events/Tags`). The tables, the function's parameters and the stored rows are Marten's; the names of the
API are the JVM's.

**What is built:** the tag types and their schema, the tags of an event on every way to append one, the versions a
boundary is checked by, the reads by tags, the tag filters of a query over events, `fetchForWritingByTags` with its
check in the save, and the listing of a tag's values. What waits for other nodes is [below](#what-is-not-here-and-whose-it-is).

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
try (DocumentSession session = store.lightweightSession()) {
    EventBoundary<Roster> course = session.getEvents().fetchForWritingByTags(Roster.class, EventTagQuery.forTag(math));
    if (course.aggregate().seatsLeft() > 0) course.appendOne(new StudentEnrolled(bob, math));
    session.saveChanges();                                                       // DcbConcurrencyException when somebody was faster
}
```

Kotlin has the same calls, with `registerTagType<StudentId>("student")`, `tagWith<StudentEnrolled, StudentId> { … }`,
`aggregateByTags<Roster>(query)`, `fetchForWritingByTags<Roster>(query)` and `orOf<StudentEnrolled>(ann)`. `PlainJavaTagTests` (`:marten-javac-it:test`) makes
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
| `TAG_VALUE_RECORDING_EVENT_TYPES` | also one per tag value and event type, which it does not check: the step between the two others when processes are upgraded one after another |
| `TAG_VALUE_AND_EVENT_TYPE` (the default) | the same rows, and [a boundary](#a-decision-on-the-events-of-a-tag) that names event types checks theirs alone |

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

## The values of a tag

`store.advanced.fetchTagValues(query)` lists which values of one tag type have events: Marten's
`IEventDatabase.FetchTagValuesAsync(TagValueQuery)`. It is **one round trip** on a connection of its own, as Marten's is one
command.

```java
TagValueQuery query = TagValueQuery.builder("CourseId").prefix("math-").pageSize(50).build();
TagValuePage page = store.getAdvanced().fetchTagValues(query);
for (TagValueSummary course : page.values()) report(course.value(), course.eventCount(), course.lastSequence());
if (page.nextAfter() != null) page = store.getAdvanced().fetchTagValues(query.toBuilder().after(page.nextAfter()).build());
```

- The tag type is named by its class (`CourseId`) or its suffix (`course`), in any case. A name nobody registered is
  `IllegalArgumentException`, never an empty page.
- The values come as text, in the order of the column's own type: 9 before 20, and days by date. `after` is a value of
  that type too, so one that is not is the server's error (`SQLException` over 22P02), as in Marten.
- `prefix` compares the text without regard to case.
- Archived events do not count. Skipped events do, as in Marten.
- Under conjoined tenancy `tenantId` counts one tenant's events, and without it every tenant's are counted together.
  With single tenancy it changes nothing.
- A page has `nextAfter()` only when there is a value behind it. A store whose tables do not exist answers an empty page.

## Day tags

A tag type that wraps a `LocalDate` has a `date` column. What is stored, compared and listed is the day in ISO form, whatever
the JVM's default locale and calendar and whatever the order of day and month the session of the database reads.

## A decision on the events of a tag

`session.events.fetchForWritingByTags(type, query)` is Marten's `FetchForWritingByTags<T>(query)`. It returns an
`EventBoundary<T>`: the aggregate of the events the query selects, whatever streams they are in (null when there are
none), those events, and `lastSeenSequence()`. `appendOne` and `appendMany` add what was decided. **When the session is
saved, the save fails with a `DcbConcurrencyException` if an event the query would have selected was stored since the
fetch**, by anybody, on either runtime.

| Call | Marten 10.7.0 | The JVM |
|---|---|---|
| `fetchForWritingByTags` | 1 command | 1 round trip |
| the same in `batch.events` | in the batch's one command | in the batch's one round trip |
| the save of what was decided | 1 command and the commit | 1 round trip and the commit |
| a save that lost | the same, and a read of what moved the boundary | the same: the save, the rollback, the read |

**How it is checked.** The fetch reads the version row of each condition (`mt_dcb_tag_version`; 0 where there is
none) and then the events, in one composite and in that order, so an event committed between the two is a conflict and
is never missed. The save moves the rows of its own tags and compares the ones the boundary read **in one statement
pass, at the end of the save's own composite.** There is no round trip for the check. Every save locks the rows in one
order, so:

- two decisions that cross (each reads what the other appends) end with one saved and one refused, and not with a
  deadlock;
- an append that was still in flight when the boundary was read, with sequence numbers below what the boundary saw,
  is a conflict all the same: the rows are compared, never the sequence numbers.

What follows is Marten's, and each was run on both runtimes (`TagScriptInteropTests`):

- **A save that appends nothing checks nothing,** and forgets the boundary.
- **The check is the session's, not the handle's:** any event in the save, appended through the boundary or beside
  it, has every boundary the session read checked.
- **A boundary read twice in one session is checked as it was at the first read.** After a save the handle can append
  again; nothing is checked for it until the next fetch.
- **Deleting a stream** that carried the tag is a conflict too. No event is there to be named.
- With `TAG_VALUE_AND_EVENT_TYPE` (the default), a condition that names an event type loses only to an event of that
  type. With the two other scopes it loses to any event of the tag.
- `ejectAllPendingChanges()` drops what was appended and the check of a save that was refused. A boundary that no save
  has taken up yet is still checked.

**`DcbConcurrencyException`** (`net.jasperfx.events`, a `ConcurrencyException`) says what moved: `conflictingTags`,
`conflictingSequence` and `conflictingEventType` of the first event that did, and `lastSeenSequence`. The store reads
them on a connection of its own once the save has been rolled back, and in a transaction somebody else ends in that
transaction, which the conflict has not aborted. The message names the tags' values. The command pipeline runs a
handler again that lost its decision, as it does for a stream's version.

**Where an event goes.** Its tags are its own, or, when it has none, the members of its data that are of a registered
tag type; with neither it is refused (`IllegalStateException`). Then:

1. a tag registered `asStreamIdentity()` names the stream. Two of them with different values are refused
   (`AmbiguousTagStreamException`) unless one is the primary, `asStreamIdentity(true)`;
2. else the first tag of a type registered `forAggregate(…)` whose value can be a stream id names it;
3. else the event starts a stream of its own.

The aggregate needs no id. It is folded by a registered projection, which is the way for plain Java, or by its
conventional methods; a Kotlin class with no id member carries `@Aggregate`, the counterpart of `[BoundaryAggregate]`.

**Tenants.** Under conjoined tenancy a boundary reads and checks its own tenant's events, also through
`forTenant(…)`: a version row belongs to the tenant of the stream the event was appended to, and a boundary to the tenant
of the session, or of the `forTenant` session, that fetched it.

**With single tenancy, name no tenant on a session that decides over tags.** The version rows carry the tenant the *session* names,
as in Marten, while the reads find every tenant's events. So two sessions that name different tenants of such a store both
commit over one boundary, on either runtime (measured; JasperFx/marten#6485). The stored value stays Marten's: a change on
one side alone would hide each runtime's decisions from the other.

## With a .NET store on the same schema

- **The same tag types, with the same suffixes, in the same order.** They are parameters of
  `mt_quick_append_events`, so two stores that differ replace one another's function as stores with
  [different event settings](EVENTS.md#with-a-net-store-on-the-same-schema) do. The error of a mismatch says so. The JVM's
  assert reports another order of the types, and its append names each tag parameter, so a function in another order never
  puts a tag into another type's table; a type the function does not know fails the save over 42883 (tested). Marten passes
  the arrays by position *(from its source; JasperFx/marten#6490)*.
- **Name every tag type in both stores.** Each store finds the types of its `[DcbTag]` / `@DcbTag` members and of its
  aggregates' ids in an order of its own: Marten's is neither the order of the registrations nor the alphabet
  (measured; JasperFx/marten#6490).
- **The same `DcbConflictScope`.**
- **A suffix in lower case.** Marten quotes the table's name when it creates it and not when it writes to it, so a
  suffix with an upper-case letter fails every tagged append there over 42P01 (measured; JasperFx/marten#6489). The JVM quotes both.
- The names of the event types are part of the version rows, so both stores
  [name an event alike](EVENTS.md#event-type-names).

`TagScriptInteropTests` (`:interop:test`) runs the same scripts on both runtimes over one schema in ten
configurations, and finds the same events, tags, aggregates, listed values and rows; `interop/README.md`, finding 20.

## Where the JVM differs from Marten 10.7.0

Each of the first five was measured on the released package.

- **`eventsExist` over tags of several types counts an event with any of them.** Marten's answers true only for an
  event that carries a tag of each type, where its own query finds the event (JasperFx/marten#6487).
- **A day tag of 0001-01-01 or 9999-12-31 is found.** Both runtimes store the day itself. Marten's
  reads by tags then ask for it with a parameter that Npgsql sends as `-infinity` or `infinity`, and never find it (JasperFx/marten#6488).
- **A second tag of one type on an event of `forTenant(…)` is stored.** Marten, from a session with no tenant of its
  own under conjoined tenancy, looks for the event under the outer session's tenant and writes the tag nowhere. Under its `Quick` append mode every tag
  of an event that starts a stream is lost that way (measured; JasperFx/marten#6486).
- **The version rows a save moves are those of the events' tenant,** also through `forTenant(…)`; Marten moves the
  outer session's. The table and its columns are the same. So on Marten an append through `ForTenant("red")` does not
  conflict with a boundary of `red`, and two boundaries read through `ForTenant` both commit; on the JVM the second
  one is refused (the owner's decision on #51; JasperFx/marten#6484).
- **A save that failed and is made again on the same session is the same save.** Marten sends the first attempt's
  event operations a second time: an appended event is stored twice, and a stream that was to be started collides
  with itself, which hides a lost decision behind an `ExistingStreamIdCollisionException`.
- **`DcbConcurrencyException`'s message** has no link to JasperFx's documentation at its end.
- **Refused when the store is built,** where Marten fails later or on the server *(inferred from its source)*: two tag types with one suffix, a
  suffix too long for a table's name, and a `String` stream identity tag on a store of `UUID` stream ids. A suffix
  with a colon is refused at the call: a colon parts the suffix and the event type in `mt_dcb_tag_version`.
- **Reading the tags costs no round trip of its own.**
- **Names:** `IEvent.WithTag` returns the event here too, `EventQuery` is made by a builder, and
  `NotSupportedException` is `UnsupportedOperationException`.

### Choices the owner can overrule

1. The three differences above that answer what Marten does not: `eventsExist` over several types, the two extreme
   days and the surplus tag. (The tenant of a version row is the owner's own decision.)
2. A tag type's value is one of Marten's six kinds. JasperFx's `ushort` and `uint` have no JVM twin.
3. The tag types a store finds are registered after the explicit ones, the aggregates' ids in the order of the
   projections and then the members in the order of the event types.
4. `queryByTags` and the other three are on the query session too, as in Marten, and refuse an unregistered tag type
   with `IllegalStateException`.
5. The listing is on `store.advanced`, where Marten has it on the database object of its monitoring interface, which the
   JVM has no counterpart of yet.

## Is `hstore` storage worth porting?

**Not now; keep it as the node of its own that the plan has.** Marten's second storage keeps an event's tags in one
`hstore` column of `mt_events` under one GIN index. What speaks for and against it, from Marten 10.7.0's documentation and source:

- **It buys little speed.** Marten's own numbers on a million tagged events (its `docs/events/dcb.md`, not measured
  here): 1,449 saves a second against 1,135 from one writer and 5,758 against 5,319 from sixteen; a decision on one tag
  0.80 ms against 0.89; a boundary over two tag types slower, 4.98 ms against 3.93.
- **It does less.** An event cannot carry two values of one tag type, every value is text, and a page of a tag's values
  reads every event of the type.
- **It is a matter of sharing a schema.** A .NET application that chose `hstore` cannot share its event schema with the
  JVM until this is built: that is the one reason to port it, when somebody has such a store.
- **The rest is in place:** the consistency check, the version table, the tag types, the rules and the API do not depend
  on the storage. What is missing is a column, its index and extension, one parameter of the append function and the
  second form of each read *(inferred from Marten's source)*.

## What is not here, and whose it is

- `hstore` tag storage: a decision of the plan (tag tables first).
- The has-tag operator of a query, `assignTagWhere`, and projections identified by a tag: `dcb-queries-projections`.
- What archiving, tombstoning and compacting a stream does to its tags: `stream-lifecycle`.
- The fill factor of a tag table and building its index concurrently: not in the issue.
- Tags on events of a bulk import: the bulk event import is not built.
- The registry of boundary aggregates a store describes itself with (`IDcbAggregateRegistry`): `diagnostics-explorer`.
- `IEventStore.QueryByTagsAsync` with a dictionary: the monitoring interface, `diagnostics-explorer`. The same filter
  is `EventQuery.tagValues`.

## Marten's tests

In `marten/src/test/kotlin/net/jasperfx/marten/events`: `EventTagStorageTests` (`events_tag_storage`, `…_quick`),
`EventTagSchemaTests` (`events_tag_schema`), `EventTagReadTests` (`events_tag_reads`, `…_quick`), `EventTagBoundaryTests`
(`events_tag_boundaries`, `…_quick`), `EventTagValueTests` (`events_tag_values`, `…_quick`) and `EventTagDateStyleTests`
(`events_tag_date_style`); the injection cases are in `EventInjectionRegressionTests`.

| Marten (`src/EventSourcingTests/Dcb`) | Ported | Not ported, and where it goes |
|---|---|---|
| `dcb_multiple_tags_of_one_type_tests.cs` | 2 of 2 | - |
| `Bug_5265_multiple_tags_of_one_type.cs` | 3 of 4 | `hstore` |
| `Bug_5569_quick_append_sends_stale_pooled_tag_values.cs` | 2 of 2, without the dirtied array pool | - |
| `Bug_5896_tag_writes_do_not_scan_mt_events.cs` | the two of the tag tables | `hstore` |
| `dcb_tag_members_across_storage_modes.cs` | 2 of 3 | bulk import |
| `hstore_tag_value_types_tests.cs` | every value type, on the tag tables | - |
| `Bug_6342_tag_values_do_not_change_with_the_culture.cs` | with the JVM's default locale | - |
| `Bug_6078_operations_move_dcb_tag_versions.cs`, `deleting_tagged_events.cs` | the deletions, in one tenant and in every one, the index on the sequence, and a deleted stream moving a boundary | `stream-lifecycle` |
| `auto_discover_tag_types_from_projections.cs` | 8 of 8 | - |
| `Bug_5649_tag_type_discovery_diagnostics.cs` | the silence of the discovery | the other is about .NET's ahead-of-time compiler |
| `Bug_6331_unsupported_tag_value_types_are_refused_at_registration.cs` | 9 of 9 | - |
| `explicit_tag_type_registration.cs` | here and in `EventRegistryTagTypeTests`, `TagTypeRegistrationTests` (`:jasperfx:test`) | - |
| `Bug_6035_dcb_tag_version_sequence.cs` | 7 of 7 | - |
| `conjoined_tenancy_dcb_tag_tests.cs` | 2 of 3 | archived partitions |
| `Bug_5897_tag_tables_queries_over_several_tag_types.cs` | 3 of 3, without their boundaries, which the compliance facts have | - |
| `Bug_6314_dcb_reads_leave_skipped_events_out.cs` | 5 of 5 | - |
| `event_query_tag_values_tests.cs` | 3 of 6 | the dictionary overload of the monitoring interface |
| `dcb_tag_queries_on_a_query_session.cs`, `dcb_tag_queries_in_a_batch.cs` | 5 of 5; the tenants, and the rest in `DcbTagQueryAndConsistencyCompliance` | - |
| `Bug_4591_truly_concurrent_dcb_tag_appends_both_commit.cs` | 1 of 1 | - |
| `Bug_5264_boundary_aggregate_leaves_no_document_mapping.cs` | 3 of 3 | - |
| `Bug_5887_boundary_check_does_not_bump_what_it_reads.cs` | on the tag tables | - |
| `Bug_6035_tombstone_erases_dcb_tag_values.cs` | 2, through a deletion | `stream-lifecycle` |
| `dcb_boundary_aggregate_fetch_for_writing_tests.cs`, `dcb_boundary_append_stream_routing.cs` | 2 and 2 | - |
| `dcb_conflict_scope_by_event_type.cs` | 4 of 5 | `hstore` |
| `dcb_diagnostics_across_storage_modes.cs` | 5: a conflict's details, an event's tags, the listing | - |
| `date_only_tags.cs` | 7 of 7. The date style is `ISO, DMY`: pgJDBC closes a connection with any but ISO | - |
| `stream_identity_tags.cs` | 6 of 7 | the usage descriptor: `diagnostics-explorer` |
| `dcb_inferred_boundary_aggregate_tests.cs` | - | out of scope: a JVM annotation processor sees no call sites |
| `Bug_5280_repeated_boundary_fetch_tests.cs`, `dcb_repeated_boundary_fetch_edge_cases.cs` | their facts are `DcbAppendConditionCompliance`'s | `hstore` |
| `dcb_append_condition_exploration.cs` | the default scope's facts are `DcbAppendConditionCompliance`'s; the rows of the scope `TagValue` are `TagValueScopeAppendConditionTests`, that suite again in the other scope | `hstore` |
| `Bug_6227` (one-value structs that are no strong-typed ids) | - | a projection's identity by a tag: `dcb-queries-projections` |
| `declarative_event_tag_rules.cs` | its facts are `DcbTagRuleCompliance`'s, under the same names | the bulk insert of events |
| `Bugs/Schema/Bug_4224_long_identifier_names.cs` (`src/EventSourcingTests`) | the schema | partitioning |

JasperFx's own (`src/EventTests/Tags` and the tag facts of `EventQueryTests`) are in `:jasperfx:test`: `DcbTagTests`,
`EventRegistryTagTypeTests`, `EventTagQueryTests`, `EventTagTests`, `TagTypeDiscoveryTests`, `TagTypeRegistrationTests`,
`TagValueCodecTests`, `TypedTagRuleTests`. Not ported: the facts about its source generator and ahead-of-time
compilation, `EventRecord` and `EventTagQuerySpec` (the diagnostics node's).

The compliance facts are in [the ledger](COMPLIANCE_LEDGER.md): `EventTagReadCompliance`, `DcbTagAttributeCompliance`,
`DcbTagRuleCompliance`, `EventQueryCompliance`, `DcbTagQueryAndConsistencyCompliance`, `DcbConjoinedTenancyCompliance`,
`DcbDateOnlyTagCompliance`, `DcbStreamIdentityTagCompliance`, `TagValueListingCompliance` and
`DcbAppendConditionCompliance`, which holds the races: crossed boundaries, an append in flight below what a decision
read, and many decisions at once.

