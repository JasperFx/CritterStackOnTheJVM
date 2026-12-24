# Indexes on a document table (#42)

A document table can carry indexes over members of the stored JSON, over the whole document and over the metadata
columns. They are declared on the type's mapping or by annotations, become part of the table the store migrates,
and have Marten's names and Marten's definitions, so a .NET store and a JVM store on one schema agree on every one.

The reference is Marten 10.7.0 (`src/Marten/Schema/DocumentIndex.cs`, `ComputedIndex.cs`, `DocumentMapping.cs`,
`MartenRegistry.cs`, `StoreOptions.MemberFactory.cs`, the `Linq/Members` classes) and its tests, listed under
"Marten's tests". Issue #42 is built in four pushes; this document covers the first, indexes, and grows with the
others: duplicated fields, foreign keys and the schema side of the search indexes.

```java
StoreOptions.builder(dataSource)
    .document(Order.class, m -> m
        .index("customerId")                                             // mt_doc_order_idx_customer_id
        .index("reference", i -> i.setCasing(ComputedIndex.Casings.LOWER))
        .index(List.of("customerId", "placedOn"))                        // one index over two members
        .uniqueIndex("reference")                                        // mt_doc_order_uidx_reference
        .uniqueIndexNamed("one_open_order", TenancyScope.PER_TENANT, "customerId", "status")
        .ginIndexJsonData()                                              // the whole document
        .ginIndexJsonDataMember("lines")                                 // one member of it
        .indexLastModified())
    .build();
```

## Naming a member: the path

A member is named by a path of the names the class declares, `"address.city"`: the patching rule (#39). The path is
turned into stored names by the store's serializer, so `@JsonProperty` and the store's casing are honoured, and it is
checked against the mapped type when the store is built. A path that names no member, goes into a member that has
none, or ends at a type the table below does not list fails the store's construction with an
`InvalidDocumentException` that names the type, the path and the member. A type nobody registered is checked when
it is first used.

There is no property-reference or lambda form until the query DSL spike (#28) settles; the names here are
provisional with it.

## The declarations

On `DocumentMapping.Builder` (`StoreOptions.Builder.document(type, m -> …)`, or a policy), each returning the builder:

| JVM | Marten | The index |
|---|---|---|
| `index(path)`, `index(path, configure)` | `Index(x => x.Member, configure)` | a computed index over one member |
| `index(List<path>)`, `index(List<path>, configure)` | `Index(new[] { x => x.A, x => x.B }, configure)` | one computed index over several members, in that order |
| `uniqueIndex(paths…)` | `UniqueIndex(x => x.A, …)` | a unique computed index, `…_uidx_…` |
| `uniqueIndex(TenancyScope, paths…)` | `UniqueIndex(UniqueIndexType.Computed, null, tenancyScope, …)` | the same, within a tenant for `PER_TENANT` |
| `uniqueIndexNamed(name, paths…)`, `uniqueIndexNamed(name, TenancyScope, paths…)` | `UniqueIndex(name, …)`, `UniqueIndex(UniqueIndexType.Computed, name, tenancyScope, …)` | the same under a given name |
| `ginIndexJsonData()`, `(configure)` | `GinIndexJsonData(configure)` | `USING gin (data jsonb_path_ops)` |
| `ginIndexJsonDataMember(path)`, `(path, configure)` | `GinIndexJsonDataMember(x => x.Member, configure)` | `USING gin ((data -> 'member') jsonb_path_ops)` |
| `indexLastModified()`, `(configure)` | `IndexLastModified(configure)` | on `mt_last_modified` |
| `indexCreatedAt()`, `(configure)` | `IndexCreatedAt(configure)` | on `mt_created_at`, and turns that column on (marten#6187) |
| `indexTenantId()`, `(configure)` | `IndexTenantId(configure)` | on `tenant_id`; nothing for a type that is not multi-tenanted |
| `softDeletedWithIndex()`, `(configure)` | `SoftDeletedWithIndex(configure)` | on `mt_deleted_at` for the deleted rows (#37; the callback is new here) |
| `ignoreIndex(name)` | `IgnoreIndex(name)` | an index of that name in the database is left alone by the migration |
| `startIndexesByTenantId()` | `StartIndexesByTenantId()` | every computed index of a conjoined type leads with `tenant_id`, except a unique index that is global |

`configure` is a `java.util.function.Consumer` of the index: a `ComputedIndex` for the member indexes, a
`DocumentIndex` for the others. Both are weasel `IndexDefinition`s, so the callback sets what Marten's sets:
`method` (or `customMethod`), `sortOrder`, `nullsSortOrder`, `isUnique`, `nullsNotDistinct`, `isConcurrent`,
`includeColumns`, `mask`, `predicate`, `collation`, `tableSpace`, `fillFactor`, `toGinWithJsonbPathOps()`,
`tenancyScope`, and `named(name)`. A `ComputedIndex` also has `casing` (`DEFAULT`, `UPPER`, `LOWER`), which applies
to members declared as a `String` and to no other, as in Marten.

The annotations, on the class:

| JVM | Marten |
|---|---|
| `@GinIndexed` | `[GinIndexed]` |
| `@IndexedLastModified` | `[IndexedLastModified]` |
| `@IndexedCreatedAt` | `[IndexedCreatedAt]` |
| `@IndexedTenantId` | `[IndexedTenantId]` |

and on a member (a field, a getter or a record component):

| JVM | Marten |
|---|---|
| `@UniqueIndex(tenancyScope, indexMethod, indexName)` | `[UniqueIndex(TenancyScope, IndexMethod, IndexName)]` |

Members annotated with the same `indexName` make one index over all of them, in the order the class declares them;
a member with no `indexName` makes an index of its own. The settings of the first member of a group are the
group's. Marten's `IsConcurrent` on the attribute is never read there and is not on the annotation; `IndexType`
comes with duplicated fields.

As everywhere, a mapping's indexes come from the store's policies, then the class's annotations, then
`document(type, …)`, and each adds to what came before.

## The names

| Index | Name |
|---|---|
| Computed | `<table>_idx_<members>`; unique: `<table>_uidx_<members>` |
| GIN on the document | `<table>_idx_data` |
| GIN on a member | `<table>_idx_<stored names>_gin` |
| On a column | `<table>_idx_<column>` |

- `<members>` is each member's path in Marten's table-alias form: the declared name split at its capitals, in lower
  case, joined with `_` (`customerId` → `customer_id`, `address.city` → `address_city`). **The members of one index
  are joined with nothing between them**, as in Marten: an index over `customerId` and `active` is
  `…_idx_customer_idactive`.
- The name comes from the **declared** names and the definition from the **stored** names. A JVM member
  `customerId` gives the name Marten gives its `CustomerId`, whatever either is stored as.
- A GIN index on a member is named from the stored names in lower case, as in Marten.
- A name over 63 bytes: the column and GIN names are shortened as Marten's `PostgresqlIdentifier.Shorten` does. A
  computed index's name is **not** shortened, in Marten or here: Marten fails the migration
  (`PostgresqlIdentifierTooLongException`, its `Bug_953`), and the JVM refuses when the store is built, naming the
  index and its length.

**When an explicit name is needed** (`i.named("…")`, `uniqueIndexNamed`):

- two indexes over the same members, such as one plain and one lower-cased: the second would take the first's name,
  which is refused when the store is built, with Marten's message (marten#6019);
- a derived name over 63 bytes;
- a JVM member whose declared name does not split into the .NET member's words, when a .NET store shares the
  schema: the names would differ, and each store would drop the other's index.

An explicit name is used as given, and one with upper-case letters is quoted in the DDL, as Marten quotes it.

**The primary key** is named `pkey_<table>_<key columns>` (`pkey_mt_doc_order_id`, and
`pkey_mt_doc_order_tenant_id_id` under conjoined tenancy), and a name over 63 characters is shortened the same way,
as Marten's `DocumentTable` shortens it: PostgreSQL would clip it, and two types whose names agree for 63 characters
would then ask for one key name in one schema.

## The definitions: one for each kind of member

What a computed index is over depends on the member's type. The JVM classifies a member by the .NET twin of its
type (the table of `docs/marten/JSON.md`) and writes what Marten 10.7.0 writes for that twin. Every row was printed
by Marten 10.7.0 itself (a console that builds a mapping and prints each index's DDL), and the kinds marked
**parity** are also checked both ways against a .NET store's schema by the interop harness.

| JVM member | .NET twin | The index is over | |
|---|---|---|---|
| `String` | `string` | `(data ->> 'Name')`; with casing `upper(data ->> 'Name')`, `lower(…)` | parity |
| `char` | `char` | `(CAST(data ->> 'Letter' as text))` | |
| `boolean` | `bool` | `(CAST(data ->> 'Active' as boolean))` | parity |
| `byte`, `short` | `sbyte`, `short` | `(CAST(data ->> 'Small' as smallint))` | parity (`short`) |
| `int` | `int` | `(CAST(data ->> 'Number' as integer))` | parity |
| `long` | `long` | `(CAST(data ->> 'Big' as bigint))` | parity |
| `float` | `float` | `(CAST(data ->> 'Ratio' as real))` | parity |
| `double` | `double` | `(CAST(data ->> 'Score' as double precision))` | parity |
| `BigDecimal`, `BigInteger` | `decimal`, `BigInteger` | `(CAST(data ->> 'Amount' as decimal))` | parity (`BigDecimal`) |
| `UUID` | `Guid` | `(CAST(data ->> 'OwnerId' as uuid))` | parity |
| an enum, stored as integers | an enum | `(CAST(data ->> 'Shade' as integer))` | parity |
| an enum, stored as strings | an enum | `(data ->> 'Shade')` | parity |
| `Instant`, `LocalDateTime` | `DateTime` | `(<schema>.mt_immutable_timestamp(data ->> 'CreatedOn'))` | parity (`LocalDateTime`) |
| `OffsetDateTime`, `ZonedDateTime` | `DateTimeOffset` | `(<schema>.mt_immutable_timestamptz(data ->> 'SeenAt'))` | parity (`OffsetDateTime`) |
| `LocalDate` | `DateOnly` | `(<schema>.mt_immutable_date(data ->> 'Day'))` | parity |
| `LocalTime` | `TimeOnly` | `(<schema>.mt_immutable_time(data ->> 'OpensAt'))` | parity |
| `Duration` | `TimeSpan` | `(CAST(data ->> 'Elapsed' as interval))` | |
| a list, set or array of strings, numbers, booleans, enums, `UUID`s, dates or times; a `byte[]` | `List<T>`, `HashSet<T>`, `T[]` of the same | `(CAST(data ->> 'Tags' as jsonb))` | parity (strings, `int`s) |
| a list, set or array of anything else | the same | `(data -> 'Parts')` | parity |
| a class of the application's, `URI`, `Object` | a class, `Uri`, `object` | `(data -> 'Main')` | |
| a member of a nested class | the same | the member's own form behind `data -> 'Main' ->> …`: `(data -> 'Main' ->> 'Name')`, `(CAST(data -> 'Main' ->> 'Weight' as integer))` | parity |
| a `Map` | a `Dictionary` | `(data ->> 'Counts')` | |
| a type written as one bare value (`@JsonValue`, a Kotlin value class) | a value type registered with `RegisterValueType` | the form of the value it wraps: `(CAST(data ->> 'Seat' as integer))` | parity |
| a type written as an object around its value | a wrapper that is not registered | `(data -> 'Seat')` | |

- A member that may hold nothing (`Optional<T>`, a boxed type, a Kotlin `T?`) is indexed as its `T`, as Marten
  indexes a `Nullable<T>`.
- **Refused**, when the store is built, with the member and the type named: a type of the JDK that is not in the
  table (`Period`, `Year`, `Locale`, `java.util.Date`, …), since it has no .NET twin whose definition could be
  taken, and a `char[]`, which Jackson writes as one string and System.Text.Json as an array. .NET's unsigned
  numbers have no JVM twin.
- An index over a `byte[]` is defined as Marten defines it, and is of no use in either runtime *(inferred)*: both
  store a `byte[]` as one Base64 string, which the cast to `jsonb` refuses when a row is written.
- An enum member follows the store's enum storage, so a store that changes it has a different index definition and
  migrates the index.
- With `startIndexesByTenantId()`, or `tenancyScope = PER_TENANT`, `tenant_id` is part of the index: first when the
  type starts its indexes by tenant id and the index is not a global unique one, last otherwise. A global unique
  index never carries it.

A GIN index on a member is `USING gin ((data -> 'lines') jsonb_path_ops)` for any member, whatever its type, and the
whole-document one `USING gin (data jsonb_path_ops)`. Declaring the whole-document index twice gives one index
(marten#6017); declaring it beside member indexes keeps them all.

## SQL written in configuration

`predicate`, `mask`, `collation`, `customMethod`, `tableSpace` and the storage parameters are **SQL written by the
application in its configuration**. The store puts them into the index definition as they are, as Marten does. They
are code, in the same sense as the mapping itself: never build one from a request or from stored data.

**Write a predicate as PostgreSQL prints it.** The migration compares the declared definition with what the catalog
holds, and PostgreSQL stores a predicate in its own words: `(data ->> 'number')::int > 10` comes back as
`((data ->> 'number'::text))::integer > 10`. The comparison takes away the parentheses, the spacing and `::text`,
and nothing else, so `::int` is read as a change at every migration and the index is dropped and created again;
`::integer` is not. Marten 10.7.0 does the same: its own check reports an update for an index a .NET store
declared with `::int` (measured by the interop harness, which now declares `::integer` on both sides).

Nothing else in an index definition is the application's text, and nothing at all is a document's value. A
definition is made of the table's and the schema's names (identifiers, quoted when they need it), the column names
and operators written in this codebase, a column type from the table above, and the stored names of the members,
which come from the document class and its annotations and are written as escaped literals (#1). An index is built
when the store is, before any document exists.

## A unique index refuses a write

A write that a unique index refuses fails the save with `DocumentAlreadyExistsException`, as Marten's does
(`JasperFx.DocumentAlreadyExistsException`): PostgreSQL's 23505 on the document's table, translated in the unit of
work. The exception carries the document type, the id, and PostgreSQL's error as its cause, which names the index
(`serverErrorMessage.constraint`). Nothing of the save is committed.

When the save writes several documents of the type, PostgreSQL's error names the index and the refused key, not
the row, so the exception names the type and the index and has no id (see "Where the JVM differs").

A soft-deleted document still holds its unique values; a `PER_TENANT` index lets two tenants hold the same one.

## Migration

The indexes are part of the table, so they are created with it, added to a table that exists, changed when their
definition changes and dropped when their declaration goes, through weasel's table delta (#6):
`store.storage.applyAllConfiguredChangesToDatabase()`, AutoCreate and `assertDatabaseMatchesConfiguration()`. An
index the database holds and the mapping does not declare is dropped, unless its name is in `ignoreIndex`.
`isConcurrent` creates and drops the index `CONCURRENTLY`, outside the migration's transaction, as in Marten.

Two things about weasel's comparison, both as Weasel's code reads:

- An index read from the catalog is held in the comparison's form, the parentheses around an expression gone. Its
  DDL is for comparing, and PostgreSQL does not take it as a statement. So the rollback half of a migration that
  drops a computed index, which is written from what was read, is not runnable for that index *(inferred from the
  code, in weasel and in Weasel; not run)*.
- An index that names the default tablespace (`tableSpace = "pg_default"`) is read as changed at every migration:
  the comparison removes the clause and leaves a space behind. Marten's own test of it
  (`Bug_2983…do_not_recreate_index_if_not_changed`) has its assertion commented out. Leave the default tablespace
  unnamed. *(Measured on the JVM; inferred for .NET.)*

## With a .NET store on the same schema

The owner's requirement is the same table structure as Marten, so every index a JVM mapping declares has the name
and the definition Marten 10.7.0 gives the same declaration on the .NET twin. The interop harness checks it on two
shapes, `indexes` and `indexes-string-enums` (`interop/dotnet/MartenInterop/IndexFixtures.cs` and its twin
`IndexFixtures.kt`): 8 document types and 51 indexes, on a plain table with one index for each kind of member
marked "parity" above, two conjoined tables (one starting its indexes by tenant id), a hierarchy, two types
indexed by annotations alone, and two types with no index whose primary key names are 65 and 73 characters.

- A schema .NET Marten created matches the JVM store's objects through weasel's diff, and holds nothing the JVM
  store does not define.
- A schema the JVM store created, or applied through its own migration, passes Marten's own check: its migration
  against it is empty.
- A unique index refuses the same writes from either runtime, in a schema either created
  (`IndexInteropTests`): each raises its `DocumentAlreadyExistsException` over 23505 on the same index.

For the names to agree, the JVM member must split into the same words as the .NET member (`ownerId` and
`OwnerId`), or the index takes an explicit name on both sides. For the definitions to agree, the stored names must
(`@JsonProperty`, or a casing that gives the same names, #31) and so must the enum storage.

**`Id_Then_TenantId` is not ported** (Marten's `TenancyOrdering` of a conjoined table's primary key). A .NET store
configured with it cannot share a schema with a JVM store: each would migrate the other's primary key.

## Where the JVM differs from Marten 10.7.0

None of these changes a name, a column type or an index definition.

| | Marten 10.7.0 | The JVM |
|---|---|---|
| A member is named | by an expression | by a path of declared names, checked when the store is built (provisional until #28) |
| Two indexes of one name | `InvalidOperationException` when the second is declared | `InvalidDocumentException` when the store is built (the type's first use, for a type nobody registered), with Marten's message |
| A computed index's derived name over 63 bytes | the migration fails | refused when the store is built |
| `indexLastModified()` and the like declared twice | two entries of one name, and a migration that fails | the later declaration replaces the earlier |
| Two documents of one save set against each other by a unique index | `DocumentAlreadyExistsException` naming the id of the second document (measured) | the same exception with the type and the index, and no id: PostgreSQL names the index and the key, and pgJDBC does not say which statement of the composite failed |
| `[UniqueIndex(IsConcurrent = …)]` | accepted and never read | not on the annotation; `isConcurrent` is set in a callback |
| A member type with no twin | does not arise | refused when the store is built |
| `TenancyOrdering.Id_Then_TenantId` | an option | not ported |

## Choices for the maintainer

- **`Id_Then_TenantId` left out.** The consequence is above: no shared schema with a .NET store that sets it.
- **The declaration names** (`index`, `uniqueIndex`, `uniqueIndexNamed`, `ginIndexJsonData`,
  `ginIndexJsonDataMember`, `indexLastModified`, `indexCreatedAt`, `indexTenantId`, `ignoreIndex`,
  `startIndexesByTenantId`, and the path strings) are provisional until #28.
- **A metadata-column index declared twice** replaces, where Marten's ends in a failed migration. It could refuse
  instead.
- **An index over a `byte[]`** is accepted because Marten accepts it. It could be refused, since it cannot hold a
  row.

## Marten's tests

The index tests of Marten 10.7.0 that this push takes: 30 files, 74 tests. "Ported" tests are in
`DocumentIndexTests` (`:marten:test`) under Marten's names. "Ported, read by SQL": Marten's test reads through
LINQ, and the JVM reads the same rows with SQL, since there is no query model; the query through the index is the
query nodes'.

| Marten's test | State | Reason, and who owns it |
|---|---|---|
| **`Indexes/computed_indexes`** | | |
| `example` | not ported | a documentation sample: a LINQ query. With the query nodes (`query-where-order`) |
| `smoke_test` | ported, read by SQL | |
| `specify_a_deep_index` | ported | |
| `specify_a_different_mechanism_to_customize_the_index` | ported | |
| `create_multi_property_index` | ported | |
| `create_multi_property_index_with_complex_expression` | ported, with the test above | on the JVM both forms are one list of paths |
| `fsharp_date_related_options_indexes_are_created` | ported | over `Optional` members, the JVM's members that may hold nothing |
| `create_multi_property_string_index_with_casing` | ported | |
| `creating_index_using_date_should_work` | ported | |
| `create_index_with_custom_name` | ported | |
| `patch_if_missing` | ported | |
| `create_index_on_collection` | ported | |
| `create_multi_index_including_collection` | ported | |
| `datetimeoffset_index_ddl_uses_json_property_name` | ported | |
| `datetimeoffset_required_init_index_ddl_uses_json_property_name` | not ported | a C# `required init` member; the JVM has one way to rename a member, covered by the test above |
| **`Indexes/computed_tenancy_indexes`** | | |
| `create_index_that_includes_tenant_id` | ported | without the hash partitioning of Marten's test: partitioning is not in the plan |
| `create_multi_property_index_that_includes_tenant_id` | ported | the same |
| **`Indexes/duplicate_computed_index_names`** | | |
| `the_same_index_twice_throws` | ported | refused when the store is built |
| `a_lower_cased_index_over_an_indexed_member_throws` | ported | the same |
| `two_indexes_over_one_member_with_their_own_names_both_work` | ported | |
| **`Indexes/gin_index_on_json_data_member`** | | |
| `generates_expression_gin_index_ddl` | ported | |
| `database_round_trip_is_idempotent` | ported | |
| `containment_query_uses_the_expression_index` | ported, read by SQL | the containment Marten's LINQ writes, with `EXPLAIN`; the LINQ form is `query-where-order`'s |
| `whole_document_gin_index_after_a_member_index_keeps_both` | ported | |
| `whole_document_gin_index_before_a_member_index_keeps_both` | ported | |
| `nested_member_paths_walk_the_arrow_chain` | ported | |
| **`Indexes/unique_indexes`** | | |
| `example_using_a_single_property_computed_unique_index` | ported | |
| `example_using_a_single_property_duplicate_field_unique_index` | not yet | duplicated fields, the second push of #42 |
| `example_using_a_multiple_properties_computed_unique_index` | ported | |
| `example_using_a_multiple_properties_duplicate_field_unique_index` | not yet | duplicated fields |
| `example_using_a_per_tenant_scoped_unique_index` | ported | |
| `unique_index_without_any_property_should_not_add_unique_index` | ported | refused where the index is declared, with Marten's message |
| **`Indexes/UniqueIndexTests`** | | |
| `given_two_documents_with_the_same_value_for_unique_field_with_multiple_properties_when_created_then_throws_exception` | ported | |
| `given_two_documents_with_the_same_value_for_unique_field_with_single_property_when_created_then_throws_exception` | not yet | its index is on a duplicated field |
| `given_two_events_…_with_multiple_properties_when_inline_transformation_is_applied_then_throws_exception` | not ported | an inline projection; with the projection nodes |
| `given_two_events_…_with_single_property_when_inline_transformation_is_applied_then_throws_exception` | not ported | the same |
| **`MultiTenancy/UniqueIndexMultiTenantTests`** | | |
| `given_two_documents_for_different_tenants_succeeds_using_attribute` | ported | |
| `given_two_documents_with_the_same_value_for_unique_field_with_single_property_for_different_tenants_succeeds_using_computed_index` | ported | |
| `given_two_documents_…_for_different_tenants_succeeds_using_duplicated_field` | not yet | duplicated fields |
| **`Configuration/ignoring_indexes_on_document_table`** | | |
| `index_is_ignored_on_document_table` | ported | as `an_ignored_index_in_the_database_is_left_alone` |
| `ignore_index_through_configuration` | ported | |
| **`Metadata/Bug_6187_created_at_index_enables_the_column`** | | |
| `the_attribute_enables_the_column_it_indexes` | ported | |
| `the_fluent_index_enables_the_column_it_indexes` | ported | |
| **`CoreTests/Bugs/Indexes`** | | |
| `Bug_2917_index_on_DateOnly.do_not_rebuild_index_for_dates` | ported | |
| `Bug_2917_index_on_DateOnly.do_not_rebuild_index_for_times` | ported | |
| `Bug_3019_gist_gin_index_on_arrays.can_build_index` | ported | |
| `Bug_3266_allow_for_decimal_indexes.do_not_rebuild_index` | ported | |
| `Bug_3430_warn_when_indexes_are_too_big` (2 tests) | not yet | its index is on a duplicated field |
| `Bug_4224_unique_index_on_mixed_case_table.should_not_fail_on_second_migration_with_unique_index` | not ported | the table is a projection's; with the projection nodes |
| `Bug_2893`, `Bug_2914`, `Bug_2916` (3 tests) | not yet | full-text and ngram indexes, the fourth push of #42 |
| **`DocumentDbTests/Bugs/Indexes`** | | |
| `Bug_1822….should_be_able_to_migrate_schema_with_multiple_schema_changes` | ported | |
| `Bug_2983….do_not_recreate_index_if_not_changed` | ported | as Marten's, whose assertion is commented out: the definition is compared, not the migration (see "Migration"). `a_descending_index_is_not_recreated`, the JVM's own, asserts it without the `pg_default` tablespace |
| `Bug_3194….can_create_the_index` | ported | |
| `Bug_3378….use_same_syntax_as_query` | ported | the definition; the query half is `query-where-order`'s |
| `Bug_416….should_throw_a_defensive_check_telling_you_that_you_cannot_index_a_date_time_field` | ported | the index is created, as in Marten today |
| `Bug_953….can_ensure_storage_with_index_id_greater_than_63_bytes` | ported | the JVM refuses when the store is built |
| `Bug_960….can_work_after_adding_a_new_index_and_dropping_an_existing_one` | ported | and the indexes the table then has are asserted, which Marten's test leaves out |
| `document_table_primary_key_name_length` (4 tests) | ported | and two such types are in the interop index shapes |
| `Bug_1018…`, `Bug_1982…`, `Bug_772…` (5 tests) | not yet | their indexes are on duplicated fields |
| `Bug_237_duplicate_indexing_Tests.save` | not yet | a foreign key, the third push of #42 |
| `Bug_2914…`, `Bug_3173…`, `Bug_3708…` (4 tests) | not yet | full-text and ngram indexes |
| **Elsewhere** | | |
| `Bug_1061….string_enum_serialization_does_not_work_with_ginindexjsondata` | ported, read by SQL | the containment by SQL; the LINQ form is `query-where-order`'s |
| `Bug_1821….schema_validation_should_succeed_when_document_has_index` and its `_to_upper`, `_to_lower` | ported | |
| `Bug_1821….schema_validation_should_succeed_when_document_has_foreign_key` | not yet | foreign keys |
| `Bug_3499….index_keeps_getting_recreated` | not yet | a duplicated field |
| `Bug_PR_2277….can_upsert_deleted_record_with_unique_key` | not yet | a duplicated field |

Not in #42 at all, with their owners: the tests of a query through an index or a duplicated field and
`DocumentIndexUsageCompliance` (the query nodes), `NgramSearchTests`, `NgramRankTests` and `full_text_rank_ordering`
(the search operators), `partitioning_and_foreign_keys` and `partitioning_documents_on_duplicate_fields` (no
partitioning node), and the event store's own indexes.

## What is measured

| What | Where | Covers |
|---|---|---|
| Marten's definitions | a console on Marten 10.7.0, outside the repository | the DDL of an index on every member kind and option, under three tenancy settings and with enums as strings: the table of member kinds above |
| Marten's tests | `:marten:test`, `DocumentIndexTests`, schema `documents_indexes` | the tests ported by name (the table above) |
| The JVM's own | the same class | an explicit name over the derived one, the derived names, the annotations, declarations made twice, policies, a global unique index under `startIndexesByTenantId`, the refusals when the store is built, the unique violation with its type and id |
| The Java path | `:marten-javac-it:test`, `PlainJavaIndexTests` | javac only: every builder method and every annotation, on a bean and a record |
| Interop | `:interop:test`, `SchemaParityTests` on `indexes` and `indexes-string-enums`; `IndexInteropTests` | "With a .NET store on the same schema", above |
