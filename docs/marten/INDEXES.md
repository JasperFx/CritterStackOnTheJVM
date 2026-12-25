# Indexes on a document table (#42)

A document table can carry indexes over members of the stored JSON, over the whole document and over the metadata
columns. They are declared on the type's mapping or by annotations, become part of the table the store migrates,
and have Marten's names and Marten's definitions, so a .NET store and a JVM store on one schema agree on every one.

The reference is Marten 10.7.0 (`src/Marten/Schema/DocumentIndex.cs`, `ComputedIndex.cs`, `DocumentMapping.cs`,
`MartenRegistry.cs`, `StoreOptions.MemberFactory.cs`, the `Linq/Members` classes) and its tests, listed under
"Marten's tests". Issue #42 was built in four pushes, and this document covers the four: indexes, duplicated
fields ("Duplicated fields" below; `src/Marten/Schema/DuplicatedField.cs`, `DuplicatedFieldColumn.cs`,
`DuplicateFieldAttribute.cs` and the binder in `src/Marten/Internal/Storage`), foreign keys ("Foreign keys"
below) and the schema side of the search indexes ("Search indexes" below).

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
group's. Marten's `IsConcurrent` on the attribute is never read there and is not on the annotation. `indexType`
(`COMPUTED`, the default, or `DUPLICATED_FIELD`) says what the index is over: see "Duplicated fields".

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

## Duplicated fields

A duplicated field is a member kept in a column of its own beside the stored document: Marten's `DuplicatedField`.
Every write of a document fills the column from the document, so SQL (and, later, a query) can read, index and
constrain the value without going into the JSON. The column has Marten's name and Marten's type, and it gets an
index.

```java
StoreOptions.builder(dataSource)
    .document(Order.class, m -> m
        .duplicate("customerId")                                    // customer_id uuid, mt_doc_order_idx_customer_id
        .duplicate("reference", f -> f.pgType("text").notNull())    // reference text NOT NULL
        .duplicate("tags", f -> f.pgType("text[]").index(i -> i.setMethod(IndexMethod.GIN)))
        .duplicate("address.city")                                  // addresscity varchar: see "The column"
        .uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "customerId", "reference"))
    .build();
```

### The declarations

| JVM | Marten | |
|---|---|---|
| `duplicate(path)` | `Duplicate(x => x.Member)` | the column, and an index on it |
| `duplicate(path, f -> …)` | `Duplicate(x => x.Member, pgType, dbType, configure, notNull, partOfPrimaryKey)` | `f.pgType(type)`, `f.notNull()` / `f.notNull(boolean)`, `f.index(i -> …)`, Marten's `configure` |
| `duplicate(subClass, path)`, `duplicate(subClass, path, f -> …)` | `Duplicate<TSub>(x => x.Member, …)` | a member of a sub-class of the hierarchy, in the hierarchy's one table |
| `uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, paths…)`, `uniqueIndex(UniqueIndexType, TenancyScope, paths…)` | `UniqueIndex(UniqueIndexType.DuplicatedField, …)` | each member becomes a duplicated field, and one unique index is over their columns |
| `uniqueIndexNamed(name, UniqueIndexType, paths…)`, `uniqueIndexNamed(name, UniqueIndexType, TenancyScope, paths…)` | `UniqueIndex(UniqueIndexType.DuplicatedField, name, tenancyScope, …)` | the same under a given name |
| `@DuplicateField(pgType, notNull, indexMethod, indexName, indexSortOrder)` on a member | `[DuplicateField(PgType, NotNull, IndexMethod, IndexName, IndexSortOrder)]` | |
| `@UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD, …)` on a member | `[UniqueIndex(IndexType = UniqueIndexType.DuplicatedField, …)]` | members with one `indexName` make one index |
| `StoreOptions.Builder.duplicatedFieldEnumStorage(EnumStorage)` | `Advanced.DuplicatedFieldEnumStorage` | how a duplicated enum is held; the serializer's storage unless set |
| `StoreOptions.Builder.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(boolean)` | `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime` | true by default |

- `dbType` (the Npgsql parameter type) and `partOfPrimaryKey` are **not ported**. The first has no meaning on the JVM:
  a value is bound as the column's type. The second belongs to partitioning, which is not in the plan.
- **`pgType` is SQL written in configuration**, like a predicate: it goes into the table's definition and into the
  cast that fills the column, as it is.
- A member declared twice is one column, as in Marten: a later `duplicate` gives it its column type when it names
  one, and its nullability whether it names it or not. A unique index over duplicated fields declared after
  `duplicate(path, f -> f.notNull())` takes `NOT NULL` off the column again, because Marten's `UniqueIndex`
  duplicates each member anew with no settings (measured against Marten 10.7.0).
- The members come from the store's policies, then the annotations, then `document(type, …)`, like the indexes.

### The column

**The name** is Marten's `DuplicatedField.ColumnName`: the names the member is **stored** under, joined with
nothing between them, then split at each capital and at the first digit of a run, in lower case, joined by `_`.

| Member | Stored as | Column |
|---|---|---|
| `userName` | `userName` | `user_name` |
| `UserName` (.NET), or `userName` with `@JsonProperty("UserName")` | `UserName` | `user_name` |
| `time2` | `time2` | `time_2` |
| `address.city`, under the JVM's default names | `address`, `city` | `addresscity` |
| `Address.City` (.NET), or the same with `@JsonProperty` | `Address`, `City` | `address_city` |
| `status.statusType` | `status`, `statusType` | `statusstatus_type` |
| a member stored as `st` (`@JsonProperty("st")`) | `st` | `st` |

So the column follows the stored names where an index's name follows the declared ones, and **a nested member's
column has an underscore between its steps only when the stored names start with a capital**. That is Marten's
rule applied to the JVM's default names, and it is what a .NET store on camel-case names gives. A JVM store
sharing a schema with a .NET store has the .NET stored names anyway (`@JsonProperty`, or a casing that gives them,
#31), and then the columns are the same. A column whose name is a reserved word (`offset`) is quoted wherever it is
written, as in Marten.

**The type** is the one Marten 10.7.0 gives the member's .NET twin, and `f.pgType(…)` replaces it:

| JVM member | .NET twin | Column type | |
|---|---|---|---|
| `String` | `string` | `varchar` | parity |
| `char` | `char` | `text` | parity |
| `boolean` | `bool` | `boolean` | parity |
| `byte`, `short` | `sbyte`, `short` | `smallint` | parity (`short`) |
| `int` | `int` | `integer` | parity |
| `long` | `long` | `bigint` | parity |
| `float` | `float` | `real` | parity |
| `double` | `double` | `double precision` | parity |
| `BigDecimal`, `BigInteger` | `decimal`, `BigInteger` | `decimal` (the catalog's `numeric`) | parity (`BigDecimal`) |
| `UUID` | `Guid` | `uuid` | parity |
| an enum | an enum | `integer`, or `varchar` when the duplicated-field enum storage is `AS_STRING` | parity, both |
| `Instant`, `LocalDateTime` | `DateTime` | `timestamp without time zone`, or `timestamp with time zone` when the setting is false | parity, both |
| `OffsetDateTime`, `ZonedDateTime` | `DateTimeOffset` | `timestamp with time zone` | parity (`OffsetDateTime`) |
| `LocalDate` | `DateOnly` | `date` | parity |
| `LocalTime` | `TimeOnly` | `time without time zone` | parity |
| `Duration` | `TimeSpan` | `interval` | parity |
| an array of the above (`String[]`, `int[]`, `UUID[]`) | `T[]` | `<element type>[]`: `varchar[]`, `integer[]`, `uuid[]` | parity (those three) |
| a `List`, `Set` or other collection of the above | `List<T>`, `HashSet<T>` | `jsonb`, holding the member's JSON; an array column when `pgType` names one (`text[]`) | parity, both |
| a member of a nested class | the same | the member's own type | parity |
| a type written as one bare value (`@JsonValue`, a Kotlin value class) | a value type registered with `RegisterValueType` | the type of the value it wraps | parity |

- A member that may hold nothing (`Optional<T>`, a boxed type, a Kotlin `T?`) has its `T`'s column, and a null
  member, or a member behind a null parent, leaves the column null.
- **Refused**, when the store is built, with the type and the member named: a class of the application's, a list of
  them, a `Map`, a `URI`, a wrapper that is not written as one bare value (Marten refuses the same members), a
  `byte[]`, and a JDK type with no .NET twin. The four shapes Marten 10.7.0 accepts and builds broken are refused
  too: "Where the JVM differs".
- The duplicated columns come after the table's metadata columns, in the order the members were first declared,
  and before `mt_doc_type`, `mt_deleted` and `mt_deleted_at`, as Marten places them.

### What a write puts into the column

`store`, `insert`, `update` and a bulk insert in each of its modes read the member from the document object, after
the document's JSON is made, and send its value: a bound parameter in a session, a field of the copy in a bulk
insert. Nothing is read back out of the JSON on a write.

| Member | The column holds |
|---|---|
| a string, a number, a boolean, a `UUID` | the value |
| a date, a date and a time, a time of day | the value as Npgsql sends it: "Dates and times, as Npgsql sends them", below |
| a `char` | the character, as text |
| an enum | its ordinal, or its name under `AS_STRING` duplicated storage, whatever the serializer writes into the document. With the serializer's own storage, the stored form itself (an `@JsonProperty` on a constant included) |
| an `Instant` in a `timestamp without time zone` column | its UTC wall clock, which is what the stored text reads as and what Marten's fill gives. Marten 10.7.0 refuses this write |
| an `OffsetDateTime` in a `timestamp with time zone` column | the instant, whatever its offset. Marten 10.7.0 refuses an offset that is not zero |
| a `LocalDateTime` in a `timestamp with time zone` column | nothing: the field is refused when the store is built. A time with no zone has no instant, so the column would hold the zone of whichever JVM wrote the document. Marten 10.7.0 builds the schema and refuses the write |
| a `Duration` | whole days and the rest in microseconds, cut toward zero: the parts Npgsql sends for a `TimeSpan` |
| an array, or a collection with an array column | a PostgreSQL array of the elements, a null element as `NULL` |
| a collection in the `jsonb` column | the member's JSON, as the document holds it |

- A session binds a scalar as the column's own type. An array, an interval, a JSON list and a column type the
  store has no writer for (one named by `pgType`, such as `citext`) travel as text behind `CAST(? as <type>)`, so
  the server converts them. A value never becomes part of the statement.
- **A bulk insert writes binary `COPY` data, which converts nothing**, so it has a writer for each column type of
  the table above and their arrays (`BinaryCopy` in `weasel`). A type with a column type the store has no writer
  for is refused by `bulkInsert` at the call with an `IllegalArgumentException` naming the member and the type;
  such documents go through a session.
- A value the column's type cannot hold (a `pgType("integer")` on a `String` member) fails the write with an
  `IllegalArgumentException` that names the member, the column type and the value's class, never the value.

#### Dates and times, as Npgsql sends them

A column both runtimes write holds one value for one document only if the JVM sends what Npgsql sends, and for two
kinds of value pgJDBC alone would send something else. Both are converted in one place, `NpgsqlMoments`
(`.storage`, internal), which `store`, `insert`, `update`, a bulk insert and the fill all go through (the lead's
calls on the node, 2026-12-24; measured against Marten 10.7.0's `Store` by the interop harness).

- **.NET's two extremes are infinity.** 0001-01-01, at 00:00:00, is `-infinity`, and 9999-12-31, at
  23:59:59.9999999, is `infinity`, in a `date`, a `timestamp` and a `timestamp with time zone` column. Npgsql sends
  `DateOnly.MinValue`, `DateTime.MinValue`, `DateTimeOffset.MinValue` and the three `MaxValue`s so, and
  `DateOnly.MinValue` is what a .NET member nobody set holds: most rows a .NET store wrote have `-infinity` in such
  a column. Exactly those two values and no others; one tick after the earliest is a time like any other.
- **A time is cut to microseconds as Npgsql cuts its ticks.** A .NET time has seven digits of a second and
  PostgreSQL keeps six. Npgsql divides the ticks since 2000-01-01, PostgreSQL's epoch, by ten: after 2000 the
  seventh digit is dropped, and a time before 2000 that has one moves up to the next microsecond. A time of day
  and a duration lose the digit, a negative duration toward zero. pgJDBC alone rounds to the nearest microsecond.
  The eighth and ninth digits of a Java time are dropped first: a .NET store reads no more than seven, so they are
  in no value it writes.
- **Java's own extremes are not .NET's and are not mapped.** `LocalDate.MIN`, `LocalDateTime.MAX`,
  `OffsetDateTime.MIN` and every other value outside what PostgreSQL holds (4713 BC to 294276 AD for a time, to
  5874897 AD for a date) fail the write with an `IllegalArgumentException` that names the member and the column
  type and never the value. pgJDBC alone sends some of them as infinity. `Instant.MIN` and `Instant.MAX` fail
  earlier: they are outside what a date and a time of the JDK hold, so the serializer cannot write the document.

**What the query nodes own.** A parameter compared with a duplicated `date`, `timestamp`,
`timestamp with time zone`, `time` or `interval` column has to go through the same functions before it is bound:
a query for 0001-01-01 bound as that date finds no row, because the rows hold `-infinity`, and a time bound with
its seventh digit rounded finds no row for about half of the times a .NET clock gives. Npgsql cuts a .NET query's
parameter the same way, so the column's value is the one an equality finds from either runtime.

### The fill: a new column, and a patch

Two things change a row without a document object in hand, and both fill the column from the stored document with
SQL, `"column" = <the member read out of data as the column's type>`: Marten's `UpdateSqlFragment`.

- **A column added to a table that has rows** is filled in the same migration (`alter table … add column …;
  update <table> set "column" = …;`), Marten's `DuplicatedFieldColumn` (its `Bug_1002`). A change of the column's
  type drops the column and adds it again, filled. A `NOT NULL` column cannot be added to a table with rows, in
  Marten or here.
- **A patch** (#39) is followed, in the same composite, by `update <table> as d set "column" = … where <the
  patch's rows>` for the duplicated fields whose stored path the patch may have changed: the member itself, a
  parent of it, or something under it (marten#5295). A patch that touches no duplicated member sends nothing more.

The expressions are Marten 10.7.0's, printed by Marten itself and compared in
`the_fill_of_each_kind_is_martens_selector`, for every kind but a date, a time and a duration. Those are read by
Marten's function too, behind what makes the result the value a write gives ("Dates and times, as Npgsql sends
them", above):

| Member | The fill |
|---|---|
| `String`, an enum held as its stored name | `data ->> 'Name'` |
| a number, a boolean, a `UUID`, a `char`, an enum held as its stored integer | `CAST(data ->> 'Number' as integer)` (the column's type) |
| `Instant`, `LocalDateTime` | `<schema>.mt_immutable_timestamp(<cut>)`, in the `CASE` below |
| `OffsetDateTime`, `ZonedDateTime` | `<schema>.mt_immutable_timestamptz(<cut>)`, in the `CASE` below |
| `LocalDate` | `CASE <schema>.mt_immutable_date(data ->> 'Day') WHEN DATE '0001-01-01' THEN DATE '-infinity' WHEN DATE '9999-12-31' THEN DATE 'infinity' ELSE … END` |
| `LocalTime` | `<schema>.mt_immutable_time(<cut>)` |
| `Duration` | `CAST(<cut> as interval)` |
| an array column | `CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'Tags' as jsonb))) as varchar[])` |
| a collection in `jsonb` | `CAST(data ->> 'Numbers' as jsonb)` |
| a nested member | the same behind `data -> 'Main' ->> 'Name'` |

`<cut>` is the stored text with the digits after the sixth of a second taken off,
`regexp_replace(data ->> 'CreatedOn', '(\.[0-9]{6})[0-9]+', '\1')`. A date and a time is read in

```sql
CASE WHEN <typed> = TIMESTAMP '0001-01-01 00:00:00' AND data ->> 'CreatedOn' !~ '\.[0-9]*[1-9]' THEN TIMESTAMP '-infinity'
     WHEN <typed> = TIMESTAMP '9999-12-31 23:59:59.999999' AND data ->> 'CreatedOn' ~ '\.9999999' THEN TIMESTAMP 'infinity'
     WHEN <typed> < TIMESTAMP '2000-01-01 00:00:00' AND data ->> 'CreatedOn' ~ '\.[0-9]{6}[1-9]' THEN <typed> + INTERVAL '1 microsecond'
     ELSE <typed> END
```

with `TIMESTAMPTZ` and `+00` on the constants for a `timestamp with time zone` column. An array of dates or times
gets the same, element by element. Every part is a constant or a locator the store wrote; no value of a document
is in the statement.

In these cases, and in three more, Marten's expression gives another value than Marten's own write of the same
document, and there the JVM's fill gives what a write gives ("Where the JVM differs", and the finding in
`interop/README.md`). One more difference between a fill and a write is Marten's and is kept: for an array column,
a document whose member is null is filled with an empty array (`{}`) where a write leaves the column null.

### The indexes on the columns

- `duplicate` adds a `DocumentIndex` on the column, `<table>_idx_<column>`, btree. `f.index(i -> …)` is Marten's
  `configure`: the method, the sort order, `isUnique`, a mask, a predicate, a name.
- A unique index over duplicated fields is the index on those columns: `<table>_idx_<columns joined by _>` (no
  `_uidx_`, as in Marten), or the name given. Under `TenancyScope.PER_TENANT` `tenant_id` is its last column.
  When an index on exactly those columns is there already (the one `duplicate` made), that index is made unique
  and takes the name, as Marten's `AddUniqueIndex` does.
- **A computed index over a duplicated member is over the column**, as in Marten: `index(List.of("name", "note"))`
  with `name` duplicated is `((name), (data ->> 'note'))`, and a casing wraps the column (`upper(name)`).
- A write a unique index refuses is the `DocumentAlreadyExistsException` of "A unique index refuses a write".

## Foreign keys

A member that holds the id of another document can be a foreign key from the document's table to the other
type's table, so PostgreSQL refuses a reference to a document that is not there. The reference is Marten 10.7.0's
`MartenRegistry.ForeignKey`, `DocumentMapping.AddForeignKey`, `DocumentForeignKey`, `ForeignKeyAttribute`,
`DocumentTable`, `StorageFeatures` and `UnitOfWork.Sort`.

```java
StoreOptions.builder(dataSource)
    .document(Issue.class, m -> m
        .foreignKey("assigneeId", User.class)                         // mt_doc_issue_assignee_id_fkey
        .foreignKey("reporterId", User.class,
            key -> key.setOnDelete(CascadeAction.CASCADE))            // the key's cascade actions and its name
        .foreignKey("projectId", Project.class,
            key -> key.named("issue_project"),
            index -> index.setMethod(IndexMethod.HASH))               // the index on the column
        .foreignKey("customerCode", "crm", "customers", "code"))      // a table the store does not own
    .build();
```

### The declarations

| Declaration | Marten |
|---|---|
| `foreignKey(path, type)`, `foreignKey(path, type, key -> …)`, `foreignKey(path, type, key -> …, index -> …)` | `ForeignKey<TReference>(x => x.Member, foreignKeyConfiguration, indexConfiguration)` |
| `foreignKey(path, schemaName, tableName, columnName)`, `foreignKey(path, schemaName, tableName, columnName, key -> …)` | `ForeignKey(x => x.Member, schemaName, tableName, columnName, foreignKeyConfiguration)` |
| `@ForeignKey(Other.class)` on the member | `[ForeignKey(typeof(Other))]` |

- **The member is duplicated**, as by `duplicate(path)` with nothing else said: a column of the member's type
  (`assignee_id uuid`), nullable, written by every write path and filled by a migration ("Duplicated fields"
  above). A member that is already a duplicated field shares its column and keeps its type; a `notNull()` it had
  is taken off, as Marten takes it off. **The id is the exception:** a key on the id member is on the `id` column,
  and nothing is duplicated (a profile keyed by the id of the user it belongs to).
- **A key to a document type also indexes the column**: `<table>_idx_<column>`, btree, the index `duplicate` would
  make, which the second callback configures. A key on the id gets `<table>_idx_id` beside the primary key, as in
  Marten. A key to another table gets no index.
- **The referenced type becomes a document type of the store** if nobody registered it, with the default mapping,
  and its table is created before the referencing one.
- **A key to another table** names the schema (null for the documents' own schema), the table and the column. The
  three are identifiers; the store neither creates nor migrates that table, and it must exist before the document
  table is created.
- The key callback gets the key itself: `onDelete` and `onUpdate` (`CascadeAction`), and `named(…)` for a name of
  the application's.
- **A key is declared once.** The same key declared again (`foreignKey` twice with the same settings, or
  `@ForeignKey` on the member and `foreignKey(…)` of it) is one key and one index. A second declaration that
  differs in anything of the definition is refused when the store is built, with both declarations in the message;
  a second key on the member takes a name of its own (`key -> key.named(…)`). A .NET store must declare it once
  too: Marten 10.7.0 creates a twice-declared key and can then neither check nor migrate the schema ("Where the
  JVM differs").

### The constraint: Marten's name and definition

| Shape | Name | Definition |
|---|---|---|
| a key to a document type | `<table>_<column>_fkey` | `FOREIGN KEY(<column>) REFERENCES <schema>.mt_doc_<other>(id)` |
| a key on the id | `<table>_id_fkey` | `FOREIGN KEY(id) REFERENCES <schema>.mt_doc_<other>(id)` |
| both types conjoined | `<table>_tenant_id_<column>_fkey` | `FOREIGN KEY(tenant_id, <column>) REFERENCES <schema>.mt_doc_<other>(tenant_id, id)` |
| one of the two conjoined | `<table>_<column>_fkey` | `FOREIGN KEY(<column>) REFERENCES <schema>.mt_doc_<other>(id)` when the referencing type is the conjoined one; see below for the other case |
| a key to the type itself | `<table>_<column>_fkey` | `… REFERENCES <schema>.<table>(id)` |
| a key to another table | `<table>_<column>_fkey` | `FOREIGN KEY(<column>) REFERENCES <schema>.<table>(<column given>)` |
| with cascade actions | | `…(id)ON DELETE CASCADE` and `ON UPDATE SET NULL`, each on its own line, as Weasel writes them |

- The column in the name is the duplicated column's name, which comes from the **stored** names (`assigneeId` is
  `assignee_id`; a nested member under the JVM's default names is `partinnersize`, and `part_inner_size` when the
  stored names are .NET's).
- A generated name over the store's `nameDataLength` (63) ends in a hash of the whole name, as Marten's does
  (marten#5672, `PostgresqlIdentifier.Shorten`). A name given with `named(…)` is kept as it is, under conjoined
  tenancy too.
- **Between two conjoined types the key includes the tenant**, `tenant_id` first, so a document can only reference
  a document of its own tenant. The index on the column stays on the column alone.
- **Marten builds the key where it is declared, with the tenancy the type has at that moment**, and the JVM does
  the same so that the name agrees in every order of the calls. Policies and annotations come before the
  registry's calls in both runtimes, so `allDocumentsAreMultiTenanted()` and `@MultiTenanted` always count; inside
  one `document(type, m -> …)`, say `multiTenanted()` before `foreignKey(…)`. A key declared before it keeps the
  name without `tenant_id`, and its columns are widened to the referenced table's whole primary key when the tables
  are put together (Weasel's `TryToCorrectForLink`): `FOREIGN KEY(<column>, tenant_id) REFERENCES …(id, tenant_id)`.
  Measured on both sides: the interop shape holds one such key, and each runtime's migration against the other's
  schema is empty.
- **A conjoined type cannot be referenced from a type that is not**: the referenced table's primary key is
  `(tenant_id, id)`, the referencing table has no `tenant_id`, and the key cannot be made
  (`InvalidForeignKeyException`, Weasel's, when the store's tables are put together). Measured on both sides:
  Marten 10.7.0 stops with `Weasel.Postgresql.Tables.InvalidForeignKeyException` when it writes its script, the
  JVM's migration with weasel's exception of the same name and the same message, and neither creates a table
  (the interop shape `foreign-key-single-to-conjoined`).
- A key to the **root of a hierarchy** is a key to the hierarchy's table, and sub-classes of the root may be
  referenced through it. A key to a **sub-class** is refused: see "Where the JVM differs".

### The order of the tables

The store creates and migrates a referenced table before the table that references it: the document types are put
in order by alias, then sorted by their keys (Marten's `TopologicalSort` over `ReferencedTypes`), whatever order
they were registered in. A type created at first use (`AutoCreate`) has its referenced types created first.

**A ring of keys is refused** when the store is built: `InvalidDocumentException`, "Cyclic dependency between
documents detected. The types are: …", Marten's message (Marten throws `InvalidOperationException`). A key from a
type to itself is not a ring.

### The order of the writes

`saveChanges()` sends its operations in the order the session was given them, unless **two or more of the document
tables it writes are joined by a key**. Then, and only then, the operations are sorted, as Marten's
`UnitOfWork.Sort` sorts them:

1. **Deletes first**, the referencing types before the types they reference.
2. **Operations that name no document type** (`queueSqlCommand`, `queueOperation`), where Marten puts its SQL
   command.
3. **Every other write** (`store`, `insert`, `update`, a patch), the referenced types before the types that
   reference them.

The sort is stable: operations of one rank keep the order the session was given them in. The types are ordered
from the ones in the unit of work, in the order they first appear, each after what it references; a type with no
key to or from the others keeps that place.

So a valid change set is never refused for the order it was handed over in: a document may be stored before the
one it references, and a referenced document may be deleted before the ones that reference it, in the same save.
What the order does not do: it does not order the documents of **one table** (a tree stored child first is
refused; store the parent first, as in Marten), and since a delete always goes before a write, deleting a document
and storing it again in one save stores it.

When nothing is sorted the cost is one read of a flag: a store with no key between its document types never looks
at the operations.

### A write the key refuses

PostgreSQL refuses the statement with SQLSTATE 23503, and the save fails with weasel's `CommandException`, the twin
of Marten's `MartenCommandException`: there is no named exception for it in either runtime. Nothing of the save is
committed. The cause chain holds PostgreSQL's error, which names the constraint.

### Migration

A key is part of the table: created with it (after the table and its indexes), added to a table that exists,
dropped and added again when its definition changes, and dropped when its declaration goes. A key the store
declares on a table whose rows break it fails the migration, as in PostgreSQL.

## Search indexes

Three kinds of index serve a text search: a full-text index over the whole document or over members, a weighted
full-text index whose members count differently in a ranking, and an ngram index for finding a text by a part of a
word. This is their schema side: the declarations, and indexes with Marten's names and definitions. **The search
operators that read them (`Search`, `PlainTextSearch`, `PhraseSearch`, `WebStyleSearch`, `PrefixSearch`,
`NgramSearch` and the rank orderings) come with the query nodes**; until then a search is SQL written by the
application over the indexed expression (`session.query(type, "where …")`, [RAW_SQL.md](RAW_SQL.md)), as the tests
here read. The reference is Marten 10.7.0's `MartenRegistry` and `DocumentMapping` (`FullTextIndex`,
`WeightedFullTextIndex`, `NgramIndex`, `AddFullTextIndexIfDoesNotExist`), `FullTextIndexDefinitionFactory`,
`FullTextIndexAttribute`, `Schema/NgramIndex.cs`, `WeightedFullTextIndexExpression`, `RegConfigValidation`, and
Weasel's `FullTextIndexDefinition`.

```java
StoreOptions.builder(dataSource)
    .useNGramSearchWithUnaccent(true)                                  // every ngram index takes the accents off
    .document(Article.class, m -> m
        .fullTextIndex()                                               // mt_doc_article_idx_fts, the whole document
        .fullTextIndex("italian", List.of("title", "body"))            // mt_doc_article_italian_idx_fts
        .fullTextIndex(List.of("summary"), i -> i.named("mt_article_summary"))
        .weightedFullTextIndex(w -> w
            .weighted("title", TextSearchWeight.A)
            .weighted("body"), "french")                               // mt_doc_article_french_idx_fts
        .ngramIndex("author.name"))                                    // mt_doc_article_idx_ngram_authorname
    .build();
```

### The declarations

| Declaration | Marten 10.7.0 | Index |
|---|---|---|
| `fullTextIndex()` | `FullTextIndex()` | the whole document, under `english` |
| `fullTextIndex(regConfig)` | `FullTextIndex(regConfig)` | the whole document under that text search configuration. **The text is the configuration, not a member**, as in Marten |
| `fullTextIndex(configure)`, `fullTextIndex(regConfig, configure)` | `FullTextIndex(index => …)`, `FullTextIndex(regConfig, index => …)` | the whole document, the index handed to the callback |
| `fullTextIndex(List.of(paths))`, `fullTextIndex(regConfig, List.of(paths))` | `FullTextIndex(x => x.Title, …)`, `FullTextIndex(regConfig, x => x.Title, …)` | the members' texts, a space between two |
| `fullTextIndex(List.of(paths), configure)` | `FullTextIndex(index => …, x => x.Title, …)` | the same, the index handed to the callback |
| `weightedFullTextIndex(w -> w.weighted(path, weight)…)`, with `regConfig`, with `regConfig` and `indexName` | `WeightedFullTextIndex(w => w.Weighted(x => x.Title, TextSearchWeight.A)…, regConfig, indexName)` | the members, each labelled with its weight (`A` highest; `weighted(path)` is `D`) |
| `ngramIndex(path)`, `ngramIndex(path, configure)` | `NgramIndex(x => x.Name)`, `NgramIndex(index => …, x => x.Name)` | the member's trigrams |
| `ngramIndex(configure)` | `NgramIndex(index => …)` | over what the callback sets as `dataConfig` |
| `@FullTextIndex`, `@FullTextIndex(regConfig = …, indexName = …)` on the class | `[FullTextIndex]` on the class | the whole document |
| the same on members | `[FullTextIndex]` on members | the annotated members of one group (below) |
| `StoreOptions.Builder.useNGramSearchWithUnaccent(true)` | `Advanced.UseNGramSearchWithUnaccent = true` | the second argument of `mt_grams_vector` in every ngram index, and the `unaccent` extension |

A callback is handed the index itself: weasel's `FullTextIndexDefinition` (`regConfig`, `documentConfig`,
`named(…)`, and what every index has) or marten's `NgramIndex` (`dataConfig`, `named(…)`). There is no annotation
for a weighted or an ngram index, as Marten has none. The names (`fullTextIndex`, `weightedFullTextIndex`,
`ngramIndex`, `TextSearchWeight`, `WeightedFullTextIndexExpression`, `NgramIndex`, `@FullTextIndex`,
`useNGramSearchWithUnaccent`) are provisional until #28, with the rest.

### The names and the definitions: Marten's

Each row is what Marten 10.7.0 printed for the declaration on the .NET twin (type `Probe`, schema `probe`, .NET's
stored names), and what the JVM writes for it; the interop shapes compare 23 search indexes in both directions,
twice.

| Declaration | Name | Definition |
|---|---|---|
| `fullTextIndex()` | `mt_doc_probe_idx_fts` | `USING gin (to_tsvector('english',data))` |
| `fullTextIndex("italian")` | `mt_doc_probe_italian_idx_fts` | `USING gin (to_tsvector('italian',data))` |
| `fullTextIndex(i -> i.named("mt_custom_italian_fts_idx"))` with `regConfig = "italian"` | `mt_custom_italian_fts_idx` | the same |
| `fullTextIndex(List.of("name"))` | `mt_doc_probe_idx_fts` | `USING gin (to_tsvector('english',((data ->> 'Name'))))` |
| `fullTextIndex(List.of("name", "title"))` | `mt_doc_probe_idx_fts` | `…('english',((data ->> 'Name') \|\| ' ' \|\| (data ->> 'Title')))` |
| a nested member, `"part.name"` | | `(data -> 'Part' ->> 'Name')` |
| a number, `"number"` | | `(data ->> 'Number')`: the raw locator, the text as stored, with no cast |
| a member duplicated **before** the index is declared | | `((name))`, the column |
| `weightedFullTextIndex(w -> w.weighted("name", A).weighted("title", B).weighted("part.name"))` | `mt_doc_probe_idx_fts` | `USING gin ((setweight(to_tsvector('english', coalesce(data ->> 'Name', '')), 'A') \|\| setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'B') \|\| setweight(to_tsvector('english', coalesce(data -> 'Part' ->> 'Name', '')), 'D')))` |
| the same with `"french"` | `mt_doc_probe_french_idx_fts` | the same under `'french'` |
| the same with `"french", "Probe_Weighted"` | `mt_probe_weighted` | the name is lower-cased and takes `mt_` in front unless it starts with it |
| `ngramIndex("name")` | `mt_doc_probe_idx_ngram_name` | `USING gin (probe.mt_grams_vector(data ->> 'Name',FALSE))` |
| `ngramIndex("part.name")` | `mt_doc_probe_idx_ngram_partname` | `…(data -> 'Part' ->> 'Name',FALSE)` |
| `ngramIndex("name", i -> i.named("my_ngram"))` | `my_ngram` | the same as the first |
| any ngram index under `useNGramSearchWithUnaccent(true)` | | `…,TRUE)` |

- **A full-text index is named after the table and the configuration, never after its members.** So a type has
  one full-text index of a configuration unless another has a name of its own. The same index declared twice is one
  index. Two of one name over different members are refused with `AmbiguousFullTextIndexException` (Marten's, and
  its message; marten#5315): give one a name, another configuration, or put the members into one index.
- **A name given in a callback or on the annotation is taken as written** (`named("…")`, Marten's `Name = …`); only
  the `indexName` of `weightedFullTextIndex` is lower-cased and prefixed. **Give an index a name** when the type has
  two full-text indexes of one configuration, or when the JVM member and the .NET member do not come to the same
  ngram name.
- **An ngram index's name** is the indexed expression in lower case with `data`, the arrows, the quotes and the
  spaces taken out, as Marten derives it, letter for letter: the stored names joined with nothing
  (`mt_doc_user_idx_ngram_addresscity`), and a member whose name holds the letters `data` loses them (`metadata`
  gives `…_ngram_meta`). It is never shortened; over 63 bytes it needs a name.
- **A search index does not start with the tenant id** on a conjoined table, whatever `startIndexesByTenantId()`
  says, as in Marten: its definition is the same on every table.
- **The declaration order decides how a duplicated member is indexed**, as in Marten, which writes a search index's
  expression where it is declared: a member duplicated before (`duplicate`, a unique index over duplicated fields,
  a foreign key) is indexed through its column, and one duplicated after through the document. Both are correct
  indexes; a .NET store and a JVM store sharing a schema declare in the same order.
- **A member that is not a text** in an ngram index is built as Marten builds it (`CAST(data ->> 'Number' as
  integer)`), and PostgreSQL refuses the index: `mt_grams_vector` takes a text.

### The annotation

`@FullTextIndex` on the class is `fullTextIndex(regConfig, i -> i.named(indexName))`. On members, the annotated
members are grouped: those of one `indexName`, or with no name those of one `regConfig`, make one index over the
group's members in their declared order. As in Marten, the annotation is read before any `@DuplicateField`, so the
index is over the document's text and not a column, and a member that carries both annotations is part of its
group's index.

### The unaccent setting

`useNGramSearchWithUnaccent(true)` is Marten's `Advanced.UseNGramSearchWithUnaccent`. It is the second argument of
`mt_grams_vector` in **every** ngram index of the store, so it is part of each definition: a .NET store sharing
the schema sets it the same way, or each migrates the other's ngram indexes. When it is on, the PostgreSQL
extension `unaccent` is one of the store's schema objects (`create extension if not exists unaccent`), as in
Marten, so the role that migrates must be allowed to create it. `mt_grams_vector`, `mt_grams_query`,
`mt_grams_array` and `mt_safe_unaccent` have been in every store's schema since #32.

### The schema of `mt_grams_vector`

An ngram index names the function under **the document's schema**, as Marten's `NgramIndex` does
(`mapping.DatabaseSchemaName`), while the store creates its functions in **the store's schema**. For a document
type moved to another schema (`@DatabaseSchemaName`, `databaseSchemaName(…)`) the index therefore names a function
that the store does not create there, and the migration fails unless the application creates one. It is built as
Marten has it, since anything else would be another definition *(measured on the JVM; inferred for .NET from
`NgramIndex.cs` and `StorageFeatures`, and not run)*.

### What is SQL here

`documentConfig` of a full-text index and `dataConfig` of an ngram index are **SQL written by the application in
configuration**, as `predicate`, `mask` and `collation` are; they are set only in a callback. `regConfig` is the
name of a text search configuration: it is written into the definition as an escaped literal (#1), and a weighted
index refuses one that is not a plain, optionally schema-qualified identifier, when it is declared (Marten's
`RegConfigValidation`, with its message). Member names are stored names as escaped literals, a weight is one of
four constants, and no document's value is part of a definition.

### Migration

A search index is created, compared and dropped with the table, as every index. PostgreSQL prints
`to_tsvector('english'::regconfig, …)` and adds its own casts and parentheses; the comparison (weasel's, #6) reads
past them, so a second migration is empty for each kind of index (the tests of Marten's `Bug_2914`, `Bug_3173`,
`wholedoc_fts_index_comparison_works` and its neighbours). A changed definition under the same name drops the
index and creates it again.

**One search index is read as changed at every migration, by both runtimes: a weighted index over a duplicated
member whose column is `varchar`.** Marten writes the member as `coalesce(<column>, '')`, and for a `varchar`
column PostgreSQL prints `(COALESCE(name, ''::character varying))::text`, which neither Weasel's comparison nor
the JVM's reads as the definition it wrote. Measured both ways (`SearchIndexInteropTests`, the interop shape
`search-weighted-on-varchar-column`): in a schema either runtime created, Marten's own check says `Update` for the
index and the JVM's says the same, so each migration drops the index and creates it again. The index works; it is
rebuilt every time. Over a `text` column (`duplicate("title", f -> f.pgType("text"))`) the definition is read
back as written, and that is how the parity shapes declare it. A plain full-text index over a duplicated `varchar`
member (`to_tsvector('english', (name))`) is not affected, nor is a weighted index over a member that is not
duplicated. The JVM builds Marten's definition, since anything else would be another one.

## SQL written in configuration

`predicate`, `mask`, `collation`, `customMethod`, `tableSpace`, the storage parameters and a duplicated field's
`pgType` are **SQL written by the application in its configuration**. The store puts them into the index definition as they are, as Marten does. They
are code, in the same sense as the mapping itself: never build one from a request or from stored data.

**Write a predicate as PostgreSQL prints it.** The migration compares the declared definition with what the catalog
holds, and PostgreSQL stores a predicate in its own words: `(data ->> 'number')::int > 10` comes back as
`((data ->> 'number'::text))::integer > 10`. The comparison takes away the parentheses, the spacing and `::text`,
and nothing else, so `::int` is read as a change at every migration and the index is dropped and created again;
`::integer` is not. Marten 10.7.0 does the same: its own check reports an update for an index a .NET store
declared with `::int` (measured by the interop harness, which now declares `::integer` on both sides; filed as
JasperFx/weasel#965).

Nothing else in an index definition is the application's text, and nothing at all is a document's value. A
definition is made of the table's and the schema's names (identifiers, quoted when they need it), the column names
and operators written in this codebase, a column type from the table above, and the stored names of the members,
which come from the document class and its annotations and are written as escaped literals (#1). An index is built
when the store is, before any document exists. The same holds for a duplicated field: its column is an identifier, its
fill is made of stored names and an enum's constants as escaped literals, and a document's value reaches the column
only as a bound parameter or as copy data.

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
  code, in weasel and in Weasel; not run; filed to check as JasperFx/weasel#967)*.
- An index that names the default tablespace (`tableSpace = "pg_default"`) is read as changed at every migration:
  the comparison removes the clause and leaves a space behind. Marten's own test of it
  (`Bug_2983…do_not_recreate_index_if_not_changed`) has its assertion commented out. Leave the default tablespace
  unnamed. *(Measured on the JVM; inferred for .NET; filed to check as JasperFx/weasel#966. Left as Weasel has it,
  the lead's call.)*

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

**Duplicated fields** are checked on four more shapes, `duplicated`, `duplicated-string-enums`,
`duplicated-other-settings` and `duplicated-integers-under-string-enums` (`DuplicatedFixtures.cs` and its twin
`DuplicatedFixtures.kt`): six document types, of which one has a duplicated field for each kind of member a column
can hold (25 columns; 24 with `DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime` off, where a time with no
zone has no column), under the serializer's two enum storages, each with the duplicated fields' enum storage the
same and the other, and once with that setting off.

- The four shapes are parity shapes: every column's name, type and nullability and every index on a column are
  compared in both directions, as the indexes above are.
- A document written by either runtime leaves the same values in its duplicated columns through `store`,
  `insert`, `update` and a bulk insert, and a patch from either runtime refreshes the same columns
  (`DuplicatedFieldInteropTests`), in a schema either created. Among the documents on every path: one at .NET's
  earliest date and time, one at the latest, and times with a seventh digit before and after 2000.
- A unique index over duplicated fields refuses the same writes from either runtime.
- The columns the JVM's migration fills in a table with rows hold what .NET Marten's `Store`, `Insert` and
  `Update` write for the same documents.

For the column names to agree the stored names must: a column is named from the stored names, so a JVM store on
its default names beside a .NET store on its default names would name every duplicated column differently
(`ownerid` beside `owner_id`), and the two would add each other's columns at every migration.

**Foreign keys** are checked on one more shape, `foreign-keys` (`ForeignKeyFixtures.cs` and its twin
`ForeignKeyFixtures.kt`): fourteen document types and fourteen keys. One table holds a plain key, a key with both
cascade actions, a name of its own and a hash index, a key to a string id, a key on a nested member and a key to a
table no store owns (in another schema); the others hold a key on the id, a key to the type itself, a key declared
by annotation, the four conjoined cases (both conjoined, a name of its own, a referenced type that is not conjoined,
a key declared before the type was made conjoined) with a generated name over 63 characters, and a hierarchy that is
referenced by its root and whose root holds a key.

- It is a parity shape: every constraint's name, columns, referenced table and columns and cascade actions, every
  column a key adds and every index on one are compared in both directions.
- A key refuses the same writes from either runtime, in a schema either created (`ForeignKeyInteropTests`): Marten
  raises `MartenCommandException` and the JVM `CommandException`, each over 23503 on the same constraint.
- A cascading delete made by either runtime removes the other's documents.
- A save handed over in an order the keys would refuse is saved by both.

For the constraint and column names to agree the stored names must, as for a duplicated field: a key's column is
the duplicated field's column, and the constraint is named after it. The referenced type's alias must be the same
on both sides, since it is the referenced table.

**Search indexes** are checked on two more shapes, `search-indexes` and `search-indexes-unaccent`
(`SearchFixtures.cs` and its twin `SearchFixtures.kt`): eight document types and 23 search indexes. Full-text
indexes over the whole document (the default, another configuration, a name and configuration set in a callback),
over members (one, two with a nested one, a number, a callback that renames), three weighted indexes (the default,
another configuration, a given name that Marten lower-cases and prefixes), ngram indexes (a member, a nested member,
a name of its own), a type whose members are duplicated before and after its search indexes are declared, a
conjoined type that starts its indexes by tenant, and the annotation on a class and on members, a duplicated member
among them. The second shape is the first under the unaccent setting.

- Both are parity shapes: every search index's name and definition are compared in both directions, as the
  indexes above are, and under the setting both stores have the `unaccent` extension. The weighted index over a
  duplicated member is over a `text` column; over a `varchar` one both runtimes read it as changed ("Search
  indexes", "Migration"), which a third shape, `search-weighted-on-varchar-column`, pins from both sides.
- Marten's own `Search`, `PlainTextSearch` and `NgramSearch` find the documents the JVM wrote and the ones .NET
  wrote, through the indexes either runtime built (`SearchIndexInteropTests`), in a schema either created: the
  whole document, a member index (a word in another member is not found), the index of another configuration, the
  weighted index with null members, the trigrams of a member, of a nested member and of a duplicated column, the
  annotation's group, one tenant's documents; and `creme` finds `Crème` only under the setting.

For the definitions to agree the stored names must, and for an ngram index the name too: it is derived from the
stored names. The two stores declare a type's duplicated fields and search indexes in the same order, and set the
unaccent setting alike.

**`Id_Then_TenantId` is not ported** (Marten's `TenancyOrdering` of a conjoined table's primary key). A .NET store
configured with it cannot share a schema with a JVM store: each would migrate the other's primary key.

## Where the JVM differs from Marten 10.7.0

None of these changes a name, a column type or an index definition of a configuration that works in Marten.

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
| `Duplicate(…, dbType, partOfPrimaryKey)`, `[DuplicateField(DbType = …)]` | options | not ported: the Npgsql parameter type has no meaning here, and `partOfPrimaryKey` belongs to partitioning |
| A bulk insert of a duplicated field whose column type the store has no writer for | Npgsql converts the value | refused at the call, naming the member and the type; a session writes it |
| A value the column's type cannot hold | the driver's error | `IllegalArgumentException` naming the member, the column type and the value's class |
| An `Instant` (a `DateTime` of Kind Utc) duplicated into `timestamp without time zone`, the default | the write fails: `InvalidUtcDateTimeUsageException`, Npgsql takes no UTC `DateTime` for the column (measured) | written as its UTC wall clock, which is what Marten's fill of the column gives |
| An `OffsetDateTime` whose offset is not zero, in `timestamp with time zone` | the write fails: `InvalidCastException`, "Cannot write DateTimeOffset with Offset=02:00:00, only offset 0 (UTC) is supported" (measured; JasperFx/marten#6446, which notes the two other date-time refusals too) | written as the instant, which is what Marten's fill gives |
| A `LocalDateTime` (a `DateTime` of Kind Unspecified) duplicated into `timestamp with time zone` | the schema is built, and the write fails: `InvalidCastException`, "Cannot write DateTime with Kind=Unspecified, only UTC is supported" (measured) | `InvalidDocumentException` when the store is built, naming the member and the two ways out: an `Instant` or `OffsetDateTime` member, or a column with no time zone |
| A bulk insert of a document with a duplicated `string[]` (a `varchar[]` column) | fails in each mode with 42804, "binary data has array element type 25 (text) instead of expected 1043 (character varying)"; `Store` writes the same document (measured; JasperFx/marten#6447) | written, with the column's element type |
| One of Java's own extremes (`LocalDate.MIN`, `LocalDateTime.MAX`) in a duplicated member | does not arise | `IllegalArgumentException` at the write; pgJDBC alone would send some as infinity |
| A ring of foreign keys between document types | `InvalidOperationException`, "Cyclic dependency between documents detected. The types are: …", at the first use of one of the types | `InvalidDocumentException` with the same message, when the store is built |
| The operations of one save, when they are sorted for their keys | ordered by document class: a root and a sub-class of it are two types with no key between them, so their operations can change places | ordered by table: the operations on one table keep the order the session was given them in, whatever classes they are. Two writes of one table are never moved against each other in Marten either when they are of one class, and a row of a hierarchy's table does not care which class wrote it |
| A weighted full-text index with no member, with one weight for every member, or under a `regConfig` that is not an identifier | `ArgumentOutOfRangeException` / `ArgumentException` when it is declared | `IllegalArgumentException` when it is declared, with Marten's message (the method names are the JVM's) |
| Two full-text indexes of one name over different members | `AmbiguousFullTextIndexException` when the second is declared | `AmbiguousFullTextIndexException`, with Marten's message, when the store is built (the type's first use, for a type nobody registered) |
| A callback that gives a search index the name of another index of the table | two indexes of one name in the script, and the migration stops with `MartenSchemaException` over 42P07 (the relation already exists); nothing is created (measured, the interop shape `search-two-indexes-of-one-name`) | `InvalidDocumentException` when the store is built |
| One member made a foreign key twice with the same settings (`foreignKey` twice, or `@ForeignKey` and `foreignKey`) | both declarations are kept. On an empty database the constraint is written twice, the second behind Weasel's `duplicate_object` guard (weasel#681), and the table ends with the one constraint, which holds. Every later look at the table throws `System.ArgumentException`, "An item with the same key has already been added. Key: `<table>_<column>_fkey`" (Weasel's comparison keys the expected constraints by name): `CreateMigrationAsync`, `AssertDatabaseMatchesConfiguration`, and `ApplyAllConfiguredChanges` over tables that exist, which then never adds the key (measured, the interop shapes `foreign-key-declared-twice`, `foreign-key-attribute-and-registry` and `foreign-key-not-yet-declared`) | one key: the constraint Marten's first creation leaves, checked and migrated like any other (the lead's call on the node, 2026-12-25). "The same" is the whole definition: the columns, the referenced table and columns, the actions and the name |
| A member that is not there, in a search index | does not compile | `IllegalArgumentException` when the store is built, naming the member |
| An operation that names no document type, in a save that is sorted | Marten's own SQL command sorts before every write and after the deletes; another `IStorageOperation` by its `DocumentType` | `queueSqlCommand` and `queueOperation` alike sort where Marten's SQL command does |

**Declarations Marten 10.7.0 builds broken, refused here when the store is built.** The table-structure rule is
about configurations that work in Marten; each of these gives a schema that cannot be applied or an object that
can never hold a value, so there is no structure to match (the lead's call on the node, 2026-12-24). What Marten
does was printed by Marten 10.7.0 itself; the finding is in `interop/README.md`, and upstream it is
JasperFx/marten#6443.

| Declaration | Marten 10.7.0 | The JVM |
|---|---|---|
| a duplicated field on the id (`Duplicate(x => x.Id)`) | a second column named `id` in the table's definition, which PostgreSQL refuses | `InvalidDocumentException`: the id has its column |
| `Index(x => x.Name)` and then `Duplicate(x => x.Name)` | two indexes named `mt_doc_x_idx_name`, one computed over the column and one on it; the migration fails. The other order throws when the index is declared | `InvalidDocumentException` in either order, saying that a duplicated member is indexed through its column |
| a duplicated field on a `byte[]` | a `smallint[]` column filled from a JSON array, though both runtimes store a `byte[]` as one Base64 string | `InvalidDocumentException` |
| `GinIndexJsonDataMember(x => x.Part.Name)` on a duplicated nested member | an index over `data -> 'Part' -> 'PartName'`, a path no stored document has, named `…_idx_part_partname_gin`: it indexes nothing | `InvalidDocumentException`, whose message says what Marten builds and why the JVM does not |
| a foreign key to a sub-class of a hierarchy (`Schema.For<Probe>().AddSubClass<SubProbe>()` and `Schema.For<Other>().ForeignKey<SubProbe>(x => x.Id)`) | `ALTER TABLE probe.mt_doc_other ADD CONSTRAINT mt_doc_other_id_fkey FOREIGN KEY(id) REFERENCES probe.mt_doc_subprobe(id)`, and a table `mt_doc_subprobe` of the sub-class's own, in which no document is ever stored: the sub-class's documents are in the root's table. Measured by interop on a second pair of types: with a dog stored (a sub-class, in the root's table), `Store` of a document that references that dog fails with `MartenCommandException` over 23503 on the key; a document with no reference is stored | `InvalidDocumentException` naming the member, the sub-class and the root to reference in its place, whichever of the two types is registered first. A key to the root is Marten's, and a sub-class's document is referenced through it |

Two more declarations of a foreign key are refused when the store is built, each measured on Marten 10.7.0 by the
interop harness (`ForeignKeyInteropTests`, `interop/README.md`, finding 9):

| Declaration | Marten 10.7.0 | The JVM |
|---|---|---|
| a key to a table no store owns, on the id member (`ForeignKey(x => x.Id, schema, table, column)`) | a second column named `id` in the table's definition (`… mt_dotnet_type varchar NULL, id uuid NULL, …`); the migration stops with `MartenSchemaException` over 42701, `column "id" specified more than once`, and no table is created | `InvalidDocumentException`: the id has its column |
| one member made a key twice with **different** settings (the second with a cascading delete, say) | both declarations are kept. On an empty database the first one's constraint is created (a delete of a referenced document is refused over 23503, so the second's cascade is not there), and every later check or migration throws `System.ArgumentException`, as for the same key twice | `InvalidDocumentException` naming the constraint and both declarations: declare the key once, or give the second a name of its own |

The same key declared twice with the **same** settings is not refused: it is one key ("Where the JVM differs",
above). A single-tenanted type with a key to a conjoined one is refused by Weasel in both runtimes ("The
constraint", above).

**Fills that give another value than a write, corrected here.** In each, Marten's expression for the column
(`UpdateSqlFragment`, used when a column is added to a table with rows and after a patch) disagrees with what
Marten's own `Store`, `Insert`, `Update` and bulk insert put into the column for the same document. The JVM's fill
gives the value its writes give, which is the value Marten's writes give (measured by the interop harness: the
JVM's migration fills a column, and the rows equal rows .NET Marten stores, inserts and updates). The first four
are JasperFx/marten#6444 upstream.

| Case | Marten 10.7.0's fill | The JVM's fill |
|---|---|---|
| an enum, the serializer writing integers and `DuplicatedFieldEnumStorage = AsString` | `CAST(data ->> 'Shade' as varchar)`: the integer's text, `'1'`, where a write stores `'Green'` | `CAST(CASE data ->> 'Shade' WHEN '0' THEN 'Red' WHEN '1' THEN 'Green' … END as varchar)` |
| an enum, the serializer writing names and `DuplicatedFieldEnumStorage = AsInteger` | `"shade" = data ->> 'Shade'`: text into an `integer` column, which PostgreSQL refuses (42804) | `CAST(CASE data ->> 'Shade' WHEN 'Red' THEN 0 WHEN 'Green' THEN 1 … END as integer)` |
| an `Instant` (.NET's UTC `DateTime`) with `DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false` | `mt_immutable_timestamp(…)` into a `timestamp with time zone` column: the offset is dropped and the result read in the session's time zone | `mt_immutable_timestamptz(…)`, which reads the stored offset |
| a `List<T>` in the `jsonb` column Marten picks | `CAST(data ->> 'Numbers' as jsonb)`, the member's JSON. Marten's `Store` fails: 42804, the binder sends an array (measured) | the member's JSON on every path |
| a date or a time at one of .NET's two extremes | Marten's function reads the stored text, `0001-01-01`, where a write stores `-infinity` (measured) | the `CASE` that gives the two infinities |
| a time with a seventh digit of a second | PostgreSQL rounds the stored text to the nearest microsecond, where a write cuts the ticks toward 2000-01-01 (measured) | Marten's function over the text cut to six digits, and a microsecond added to a time before 2000 that had a seventh |

An enum array or list held in another storage than the serializer's gets the same `CASE`, per element.

## Choices for the maintainer

- **`Id_Then_TenantId` left out.** The consequence is above: no shared schema with a .NET store that sets it.
- **The declaration names** (`index`, `uniqueIndex`, `uniqueIndexNamed`, `ginIndexJsonData`,
  `ginIndexJsonDataMember`, `indexLastModified`, `indexCreatedAt`, `indexTenantId`, `ignoreIndex`,
  `startIndexesByTenantId`, and the path strings) are provisional until #28.
- **A metadata-column index declared twice** replaces, where Marten's ends in a failed migration. It could refuse
  instead.
- **An index over a `byte[]`** is accepted because Marten accepts it. It could be refused, since it cannot hold a
  row.
- **`dbType` and `partOfPrimaryKey`** of a duplicated field are left out, as agreed on the node.
- **The four refusals and the five corrected fills** of duplicated fields, above: each could instead follow Marten
  10.7.0 to the letter. They read as Marten defects, and the finding in `interop/README.md` is written so that it
  can be filed upstream.
- **Three writes Marten 10.7.0 refuses**: a UTC time into a column with no zone and an offset time that is not at
  zero are written here, each as the value Marten's own fill gives; a time with no zone into a column with one is
  refused earlier, when the store is built (JasperFx/marten#6446). And **a bulk insert of a `string[]`**, which
  Marten's fails, is written (JasperFx/marten#6447).
- **Dates and times follow Npgsql, not pgJDBC**: 0001-01-01 and 9999-12-31 are stored as the two infinities and a
  time is cut, not rounded, to microseconds, so that a column holds what a .NET store's write leaves. A JVM store
  that never shares a schema would see the same rows with plain pgJDBC values; this is one rule for both cases.
- **A nested member's column name under the JVM's default names** (`addresscity`) is Marten's rule applied to
  stored names that start in lower case. A store that wants `address_city` stores .NET's names
  (`@JsonProperty`, or a casing). The alternative is a naming rule of the JVM's own, which would differ from what a
  .NET store on camel-case names creates.
- **The declaration names** `duplicate`, `DuplicatedFieldOptions`, `@DuplicateField`, `UniqueIndexType` and the two
  store settings are provisional with the rest.
- **A foreign key to a sub-class is refused** (the lead's call on the node, 2026-12-24), where Marten 10.7.0
  builds a key to a table that stays empty. The other reading, a key to the root's table, would be a definition a
  .NET store with the same configuration does not build.
- **The order of the writes is by table**, where Marten's is by class. A save Marten accepts is accepted here; the
  difference shows only in the order of two operations on one hierarchy's table.
- **A ring of keys is an `InvalidDocumentException`** when the store is built, with Marten's message, where
  Marten throws `InvalidOperationException` at first use.
- **A violated key has no named exception**, as in Marten: weasel's `CommandException` over 23503. A
  `ForeignKeyViolationException` would be the JVM's own.
- **The tenancy at the declaration decides the key**, as in Marten, so the order of `multiTenanted()` and
  `foreignKey(…)` inside one `document(type, …)` matters. The JVM could instead always decide from the finished
  mapping, which would differ from Marten for a key declared first.
- **The same foreign key declared twice is one key** (the lead's call on the node, 2026-12-25), where Marten
  10.7.0 creates the one constraint and then throws from every schema check and migration. It could be refused
  instead, as a second declaration that differs is; a .NET store on the same schema has to declare it once either
  way. An outside-table key on the id member and a second, different declaration stay refused, each measured on
  Marten first.
- **The declaration names** `foreignKey`, `@ForeignKey` and `DocumentForeignKey` are provisional with the rest.
- **`fullTextIndex(String)` is the text search configuration**, as Marten's `FullTextIndex(string regConfig)` is,
  and members are a list (`fullTextIndex(List.of("title"))`). The other reading, a string as a member path, is what
  `index("title")` would suggest; it could be turned round, with the configuration given another way.
- **An ngram index names `mt_grams_vector` under the document's schema**, as Marten does, so for a document type in
  another schema than the store's the migration fails unless the function is there (above). The JVM could name the
  store's schema instead, which would be another definition than a .NET store's for such a type; or refuse the
  declaration when the store is built.
- **An ngram index over a member that is not a text** is left for PostgreSQL to refuse, as in Marten. It could be
  refused when the store is built.
- **The unaccent extension** is created by the store's migration when the setting is on, as in Marten. A database
  whose migrating role may not create extensions needs it created beforehand; `create extension if not exists`
  then finds it.
- **A weighted full-text index over a duplicated `varchar` member** is rebuilt at every migration in both
  runtimes ("Search indexes", "Migration"). It is built as Marten builds it. The JVM could warn when the store is
  built, or the comparison could be taught to read PostgreSQL's cast, which belongs upstream in Weasel first so that
  both runtimes agree.
- **The search operators** are not here: they are the query nodes'. Until then a full-text or ngram search is SQL
  the application writes over the indexed expression.
- **The declaration names** `fullTextIndex`, `weightedFullTextIndex`, `ngramIndex`, `@FullTextIndex`,
  `TextSearchWeight`, `NgramIndex` and `useNGramSearchWithUnaccent` are provisional with the rest.

## Marten's tests

The index tests of Marten 10.7.0 that the first push takes: 30 files, 74 tests. "Ported" tests are in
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
| `example_using_a_single_property_duplicate_field_unique_index` | ported | in `DocumentDuplicatedFieldTests`, with the index and the column asserted |
| `example_using_a_multiple_properties_computed_unique_index` | ported | |
| `example_using_a_multiple_properties_duplicate_field_unique_index` | ported | the same |
| `example_using_a_per_tenant_scoped_unique_index` | ported | twice: the computed index of the sample in `DocumentIndexTests`, the one over duplicated fields in `DocumentDuplicatedFieldTests` |
| `unique_index_without_any_property_should_not_add_unique_index` | ported | refused where the index is declared, with Marten's message |
| **`Indexes/UniqueIndexTests`** | | |
| `given_two_documents_with_the_same_value_for_unique_field_with_multiple_properties_when_created_then_throws_exception` | ported | |
| `given_two_documents_with_the_same_value_for_unique_field_with_single_property_when_created_then_throws_exception` | ported | in `DocumentDuplicatedFieldTests`: its index is on a duplicated field |
| `given_two_events_…_with_multiple_properties_when_inline_transformation_is_applied_then_throws_exception` | not ported | an inline projection; with the projection nodes |
| `given_two_events_…_with_single_property_when_inline_transformation_is_applied_then_throws_exception` | not ported | the same |
| **`MultiTenancy/UniqueIndexMultiTenantTests`** | | |
| `given_two_documents_for_different_tenants_succeeds_using_attribute` | ported | |
| `given_two_documents_with_the_same_value_for_unique_field_with_single_property_for_different_tenants_succeeds_using_computed_index` | ported | |
| `given_two_documents_…_for_different_tenants_succeeds_using_duplicated_field` | ported | in `DocumentDuplicatedFieldTests`; the refusals Marten's test lets pass unasserted are asserted |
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
| `Bug_3430_warn_when_indexes_are_too_big` (2 tests) | ported, as one | `get_useful_warning_from_apply_all_changes`: the JVM refuses the name when the store is built, so the second test (`…_from_ensure_storage_exists`) is the same one |
| `Bug_4224_unique_index_on_mixed_case_table.should_not_fail_on_second_migration_with_unique_index` | not ported | the table is a projection's; with the projection nodes |
| `Bug_2893`, `Bug_2914`, `Bug_2916` (3 tests) | ported | in `DocumentSearchIndexTests`: "Search indexes" below |
| **`DocumentDbTests/Bugs/Indexes`** | | |
| `Bug_1822….should_be_able_to_migrate_schema_with_multiple_schema_changes` | ported | |
| `Bug_2983….do_not_recreate_index_if_not_changed` | ported | as Marten's, whose assertion is commented out: the definition is compared, not the migration (see "Migration"). `a_descending_index_is_not_recreated`, the JVM's own, asserts it without the `pg_default` tablespace |
| `Bug_3194….can_create_the_index` | ported | |
| `Bug_3378….use_same_syntax_as_query` | ported | the definition; the query half is `query-where-order`'s |
| `Bug_416….should_throw_a_defensive_check_telling_you_that_you_cannot_index_a_date_time_field` | ported | the index is created, as in Marten today |
| `Bug_953….can_ensure_storage_with_index_id_greater_than_63_bytes` | ported | the JVM refuses when the store is built |
| `Bug_960….can_work_after_adding_a_new_index_and_dropping_an_existing_one` | ported | and the indexes the table then has are asserted, which Marten's test leaves out |
| `document_table_primary_key_name_length` (4 tests) | ported | and two such types are in the interop index shapes |
| `Bug_1018…`, `Bug_1982…`, `Bug_772…` (5 tests) | ported | in `DocumentDuplicatedFieldTests` |
| `Bug_237_duplicate_indexing_Tests.save` | ported | in `DocumentDuplicatedFieldTests`: a member duplicated and made a foreign key has one column and one index |
| `Bug_2914…`, `Bug_3173…`, `Bug_3708…` (4 tests) | ported | in `DocumentSearchIndexTests`: "Search indexes" below |
| **Elsewhere** | | |
| `Bug_1061….string_enum_serialization_does_not_work_with_ginindexjsondata` | ported, read by SQL | the containment by SQL; the LINQ form is `query-where-order`'s |
| `Bug_1821….schema_validation_should_succeed_when_document_has_index` and its `_to_upper`, `_to_lower` | ported | |
| `Bug_1821….schema_validation_should_succeed_when_document_has_foreign_key` | ported | |
| `Bug_3499….index_keeps_getting_recreated` | ported | in `DocumentDuplicatedFieldTests` |
| `Bug_PR_2277….can_upsert_deleted_record_with_unique_key` | ported | in `DocumentDuplicatedFieldTests` |

### Duplicated fields

The duplicated-field tests of Marten 10.7.0 that the second push takes: 25 files, 94 tests, of which 66 are
ported (the six store and load tests of the two `duplicated_value_type_field_operations` files as three, and the
two bulk loading tests each with its asynchronous twin), in
`DocumentDuplicatedFieldTests` (`:marten:test`) under Marten's names. The thirteen tests the table above listed as
waiting for duplicated fields are ported there too.

| Marten's test | State | Reason, and who owns it |
|---|---|---|
| **`Indexes/duplicated_field`** | | |
| `can_insert_document_with_duplicated_field_with_DuplicatedFieldEnumStorage_set_to_string`, `…_with_not_null_constraint`, `…_with_null_constraint`, `can_bulk_insert_document_with_duplicated_field_with_null_constraint` | ported | |
| `use_the_default_pg_type_for_the_member_type_if_not_overridden`, `creates_btree_index_for_the_member`, `can_override_index_type_and_name_on_the_attribute`, `can_override_index_sort_order_on_the_attribute`, `can_override_field_type_selection_on_the_attribute`, `can_override_with_MartenRegistry` | ported | |
| `duplicate_and_search_off_of_deep_accessor_by_number`, `…_by_enum`, `…_by_date` | ported, read by SQL | the query through the column is `query-where-order`'s |
| `Bug_1931_duplicated_deep_enum_field_with_string_storage`, `…_with_int_storage` | ported, read by SQL | the same |
| **`CoreTests/Storage/Identification/closed_shape_duplicated_fields_tests`** | | |
| `duplicated_column_round_trips_via_query`, `duplicated_column_can_filter_via_index_friendly_predicate`, `null_member_value_writes_DBNull_to_the_column`, `duplicated_enum_member_is_written_as_string_when_AsString`, `duplicated_column_named_after_reserved_keyword_is_quoted_on_write` | ported, read by SQL | |
| `only_for_searching_columns_are_not_written_by_save` | ported | |
| **`Bugs/DuplicatedFields`** | | |
| `Bug_1155_null_duplicate_fields` (7 tests) | ported, read by SQL | the null-check through LINQ is `query-where-order`'s |
| `Bug_1841….let_it_work`, `Bug_2169….there_should_be_no_error`, `Bug_931….can_create_for_array`, `….can_create_for_list`, `Bug_957….works_just_fine_on_the_first_cut`, `Bug_986….can_insert_new_docs` | ported | |
| `Bug_PR_3702….can_create_array_duplicate_column_on_a_list_field` | ported, read by SQL | |
| `Bug_2283….cannot_query_on_duplicated_datetime_field`, `….can_query_on_duplicated_datetimeoffset_field` | with the query nodes | a LINQ comparison on the column: `query-where-order` |
| `Bug_4916….subclass_query_on_a_duplicated_field_round_trips` | ported, read by SQL | |
| `Bug_4916…` (3 more tests) | with the query nodes | which column a sub-class query uses: `query-where-order` |
| `Bug_5777….subclass_query_on_nested_duplicated_fields_round_trips` | ported, read by SQL | |
| `Bug_5777…` (5 more tests) | with the query nodes | the same |
| **Elsewhere** | | |
| `Bugs/BulkInsert/Bug_1975….can_bulk_insert` | ported | |
| `Bugs/BulkInsert/Bug_1975….can_bulk_insert_sync` | not ported | the JVM has one `bulkInsert`, with no asynchronous twin |
| `Writing/bulk_loading.load_with_small_batch_and_duplicated_data_field`, `….load_with_small_batch_and_duplicated_fields` | ported, read by SQL | deferred by #40 ([BULK_INSERT.md](BULK_INSERT.md)); the two `…_async` twins are the same tests here, the JVM has one blocking path |
| `Bugs/BulkInsert/Bug_382….load_with_batch_larger_than_batch_size_and_overwrite_existing_on_empty_database` | ported | with its duplicated field; #40 ported it without |
| `Bugs/Schema/Bug_1002….update_patch_should_not_contain_double_semicolon` | ported | the migration's SQL, and the rows it fills |
| `Bugs/Schema/Bug_127….does_not_recreate_the_table` | ported | |
| `Bugs/Schema/Bug_1011…` (2 tests) | not ported | they override `dbType`, the Npgsql parameter type, which is not ported |
| `LinqTests/Internals/DuplicatedFieldTests` (12 of 13 tests) | ported | the column, the nullability and the fill of each kind, with every row of its theories |
| `LinqTests/Internals/DuplicatedFieldTests.sql_locator_with_custom_column_name` | not ported | it sets `ColumnName` on the field object, which no declaration reaches, in Marten's registry or here |
| `PatchingTests/Patching/Bug_5295_patch_updates_duplicated_columns` (5 tests) | ported, read by SQL | the rule #39 deferred to this node |
| `ValueTypeTests/StrongTypedId/` and `VogenIds/duplicated_value_type_field_operations`: `store_a_document_smoke_test`, `load_document`, `load_many` | ported, once | a Kotlin value class and a `@JsonValue` wrapper stand for both libraries |
| the same files: `use_in_LINQ_where_clause`, `use_in_LINQ_duplicatedDoc_clause`, `use_in_LINQ_select_clause` | with the query nodes | `query-where-order`, `query-select-projections` |
| `LinqTests/Bugs/…/Bug_2198…` (2 tests), `Bug_3151…` (3 tests) | with the query nodes | LINQ on duplicated columns: `query-where-order` |
| `Marten.NodaTime.Testing/Bug_2307….reproduction` | not ported | NodaTime and Newtonsoft's `JObject` have no JVM twin |

The bulk loading tests #40 left to this node are the ones above that bulk-insert a type with duplicated fields
(`can_bulk_insert_document_with_duplicated_field_with_null_constraint`, `Bug_1975`, the two `bulk_loading` tests,
`Bug_382`) and `when_bulk_inserting_and_field_is_null_due_to_nesting`; `bulk_insert_fills_every_column_in_each_mode`,
the JVM's own, runs every column type through each of the four modes.

### Foreign keys

The foreign key tests of Marten 10.7.0 that the third push takes: 14 files and 43 tests, all ported, in
`DocumentForeignKeyTests` and `SessionOperationOrderingTests` (`:marten:test`) under Marten's names, and the shared
suite `DocumentForeignKeyCompliance` (15 facts, below).

| Marten's test | State | Reason, and who owns it |
|---|---|---|
| **`DocumentDbTests/ForeignKeys/configuring_foreign_key_fields`** (7 tests) | ported | |
| **`CoreTests/ForeignKeys/foreign_keys`**: `throws_exception_on_cyclic_dependency`, `non_standard_id_can_be_a_foreign_key` | ported | the ring is an `InvalidDocumentException`, when the store is built |
| **`DocumentDbTests/Bugs/ForeignKeys`** | | |
| `Bug_1416….use_the_correct_naming` | ported | |
| `Bug_1779….half_null_comparison`, `….fully_null_comparison` | ported, read by SQL | the null comparison through LINQ is `query-where-order`'s |
| `Bug_274….save` | ported | |
| `Bug_5672_custom_foreign_key_name_under_conjoined_tenancy` (6 tests) | ported | |
| `Bug_628….can_reference_itself_as_an_fk`, `Bug_961….can_build_the_fk_correctly` | ported | |
| **Elsewhere** | | |
| `Bugs/SelfForeignKeyBugs.unitofwork_sort_doesnt_break_self_foreign_keys` | ported | |
| `Bugs/SubClassForeignKeyBugs` (2 tests) | ported | |
| `Bugs/bug_1338_Validate_Null_ForeignKeyDefinition_ReferenceDocumenType` (2 tests) | ported | |
| `Bugs/Querying/Bug_553….should_create_an_index_for_the_fk` | ported | |
| `Bugs/Bug_1872_concurrent_creation_of_document_mappings.try_to_make_it_crash` | ported | twenty threads ask for the storage of the two types and of a third |
| `SessionMechanics/UnitOfWork_Operation_Ordering_Tests` (15 tests) | ported | in `SessionOperationOrderingTests`. `upsert_followed_by_delete_should_order_correctly` deletes by id where Marten's uses `DeleteWhere`, a delete by a where clause, which is `query-where-order`'s |
| `Marten.Testing/Examples/ForeignKeyExamples` | not ported | three documentation samples with no assertion; each declaration is in this document's sample and in `PlainJavaIndexTests` |
| `CoreTests/Bugs/Serialization/Bug_1258_cannot_derive_updates_for_objects` | not ported | dirty tracking, which the JVM does not have |
| `DocumentDbTests/BinaryDocuments/binary_documents` (the test with a key) | with binary serialization | a later phase |
| `EventSourcingTests/Bugs/Aggregation/Bug_1781_inline_projection_foreign_key_constraint_failure` (2 tests) | with the projection nodes | a key between two inline snapshots |
| `EventSourcingTests/Bugs/Bug_5044_natural_key_foreign_key_guard` | with the event store nodes | the natural key table's own key |

**The shared suite.** `DocumentForeignKeyCompliance` (JasperFx.Events.ComplianceTests, jasperfx#1488) is ported at
the JasperFx tag **v3.38.1**, the release Marten 10.7.0 pins and so the suite Marten 10.7.0 runs; it first shipped
in 3.36.0. That is ahead of the 3.35.0 the compliance ledger is pinned to, and the pin does not move for it: the
ledger lists the suite in a section of its own ("Suites ported ahead of the pin", from `ledger/ahead.tsv`), read
at that tag. It is ported whole, 15 facts under their names, in
`marten/src/test/kotlin/net/jasperfx/marten/compliance/DocumentForeignKeyCompliance.kt`, with its four
configurations as four fixtures in the schemas the C# configurations name.

### Search indexes

The search index tests of Marten 10.7.0 that the fourth push takes: 11 files and 61 tests, of which 39 are ported
in `DocumentSearchIndexTests` (`:marten:test`) under Marten's names, and 22 are the search operators' and wait for
the query nodes. "Ported, the schema half": Marten's test declares indexes and then searches; the declaration and
the index are asserted here, and the search is the query nodes'.

| Marten's test | State | Reason, and who owns it |
|---|---|---|
| **`DocumentDbTests/Indexes/full_text_index`** (35 tests) | | |
| `creating_a_full_text_index_should_create_the_index_on_the_table`, `…_with_custom_data_configuration_should_create_the_index_without_regConfig_in_indexname_custom_data_configuration`, `…_with_custom_data_configuration_and_custom_regConfig_should_create_the_index_with_custom_regConfig_in_indexname_custom_data_configuration`, `…_and_custom_regConfig_custom_indexName_should_create_the_index_with_custom_indexname_custom_data_configuration`, `…_with_single_member_should_create_the_index_without_regConfig_in_indexname_and_member_selectors`, `…_with_multiple_members_should_create_the_index_without_regConfig_in_indexname_and_members_selectors`, `…_with_multiple_members_and_custom_configuration_should_create_the_index_with_custom_configuration_and_members_selectors`, `creating_multiple_full_text_index_with_different_regConfigs_and_custom_data_config_should_create_the_indexes_with_different_recConfigs` | ported | |
| `using_a_full_text_index_through_attribute_on_class_with_default`, `using_a_single_property_full_text_index_through_attribute_with_default`, `…_with_custom_settings`, `using_multiple_properties_full_text_index_through_attribute_with_default`, `…_with_custom_settings` | ported | |
| `wholedoc_fts_index_comparison_works`, `fts_index_comparison_must_take_into_account_automatic_cast`, `multifield_fts_index_comparison_must_take_into_account_automatic_cast`, `migration_from_v3_to_v4_should_not_result_in_schema_difference` | ported | |
| `modified_fts_index_comparison_must_generate_drop` | ported | Marten reads the drop in the migration's SQL; here the migration is applied and the catalog read |
| the 17 others: the samples and tests of `Search`, `PlainTextSearch`, `PhraseSearch`, `WebStyleSearch`, `PrefixSearch` and their combinations | with the query nodes | the search operators: `query-where-order` |
| **`DocumentDbTests/Indexes/weighted_full_text_index`** (6 tests) | | |
| `the_index_is_built_over_a_pre_weighted_vector`, `the_index_is_actually_created_in_postgresql`, `a_weighted_index_round_trips_with_no_drift`, `a_uniform_weighting_is_refused`, `a_weighted_index_with_no_members_is_refused` | ported | the two refusals are `IllegalArgumentException` |
| `a_document_with_a_null_member_still_indexes_its_other_members` | ported, read by SQL | Marten searches with `PlainTextSearch`; the same row is read by SQL over the indexed vector |
| **`CoreTests/Bugs/Indexes`** | | |
| `Bug_2893_full_text_index_recreated_every_time.can_create_index_and_not_have_to_recreate_every_time` | ported | |
| `Bug_2914_NGram_index_being_changed_incorrectly.recognize_when_it_is_correct` | ported | |
| `Bug_2916_ngram_index_on_property_with_non_default_name.can_create_index` | ported, read by SQL | the trigram search by SQL |
| **`DocumentDbTests/Bugs`** | | |
| `Indexes/Bug_2914_NGram_index_getting_recreated.do_not_recreate_the_index` | ported | |
| `Indexes/Bug_3173_fulltext_index_with_explicit_property_mapping.create_full_text_index_with_property_mapping` | ported | |
| `Indexes/Bug_3708_ngram_index_with_separate_schema.default_bug_context_schema`, `….not_public_schema` | ported, read by SQL | the trigram search by SQL |
| `Bug_4367_ngram_index_alias_mutation.ngram_index_name_picks_up_alias_mutation_after_construction` | ported | adapted: Marten mutates the mapping's alias after the index is made; here the alias is declared after the index, and the name follows it |
| **`LinqTests/Bugs/FullText/Bug_5315_ambiguous_full_text_index`** (6 tests) | | |
| `a_second_index_over_different_members_is_not_silently_discarded`, `configuring_the_same_index_twice_is_still_idempotent` | ported | |
| `two_explicitly_named_indexes_sharing_a_regconfig_are_refused_at_query_time`, `distinct_reg_configs_disambiguate` | ported, the schema half | both indexes are built; which one a search picks, and the refusal at the query, are the query nodes' |
| the 2 others | with the query nodes | which index a search reads: `query-where-order` |
| **`LinqTests/Bugs/full_text_regconfig_sql_injection`** | | |
| the theories over the search operators | with the query nodes | the operators' `regConfig` argument: `query-where-order`, with #1's rule |
| the schema side | ported, as `rejects_injection_payloads_in_regConfig` and `accepts_known_safe_regConfig_values` | Marten's payloads against `weightedFullTextIndex`, which validates the configuration, and against `fullTextIndex`, which writes it as an escaped literal: the index is refused by PostgreSQL as an unknown configuration and nothing else runs |

Not in #42 at all, with their owners: the tests of a query through an index or a duplicated field and
`DocumentIndexUsageCompliance` (the query nodes), `NgramSearchTests` (8), `NgramRankTests` (2),
`full_text_rank_ordering` (5), `Bug_5425` (4) and `Bug_1245` (the search operators), `partitioning_and_foreign_keys` and `partitioning_documents_on_duplicate_fields` (no
partitioning node; `partOfPrimaryKey` goes with it), and the event store's own indexes.

## What is measured

| What | Where | Covers |
|---|---|---|
| Marten's definitions | a console on Marten 10.7.0, outside the repository | the DDL of an index on every member kind and option, under three tenancy settings and with enums as strings: the table of member kinds above |
| Marten's tests | `:marten:test`, `DocumentIndexTests`, schema `documents_indexes` | the tests ported by name (the table above) |
| The JVM's own | the same class | an explicit name over the derived one, the derived names, the annotations, declarations made twice, policies, a global unique index under `startIndexesByTenantId`, the refusals when the store is built, the unique violation with its type and id |
| The Java path | `:marten-javac-it:test`, `PlainJavaIndexTests` | javac only: every builder method and every annotation, on a bean and a record |
| Interop | `:interop:test`, `SchemaParityTests` on `indexes` and `indexes-string-enums`; `IndexInteropTests` | "With a .NET store on the same schema", above |
| Marten's duplicated fields | a second console on Marten 10.7.0, outside the repository | the column, the index and the fill expression of a duplicated field on every member kind and option, under both enum storages and both timestamp settings: the tables under "Duplicated fields" |
| Marten's duplicated-field tests | `:marten:test`, `DocumentDuplicatedFieldTests`, schema `documents_duplicated_fields` | the tests ported by name (the table above) |
| The JVM's own duplicated-field tests | the same class | every member kind through `store`, `insert`, `update`, a bulk insert in each mode and a patch; the column names under both kinds of stored names; the two settings; the fill of a new column against a write, kind by kind; the refusals when the store is built, a `LocalDateTime` in a `timestamp with time zone` column among them; a bulk insert of a column type with no writer; .NET's two extremes as infinity, a tick beside each as a time, and Java's own extremes refused, on every write path, in the fill and after a patch; the fill against the write, by SQL, over 47 fractions of a second around a microsecond and around 2000-01-01, for `timestamp`, `timestamp with time zone`, `time` and `interval`, with the write checked against Npgsql's arithmetic written out |
| The binary copy's writers | `:weasel:test`, `BinaryCopyTests` | each column type a duplicated field can have, copied and read back, nulls included; an infinite date and timestamp, alone and in an array |
| Marten's foreign keys | the first console on Marten 10.7.0 | the column, the index, the constraint and the order of the tables for a key to a document (a Guid, an `int` and a string id), with cascade actions and a name, on the id, on a nested member, to the type itself, between conjoined and single-tenanted types in each combination, to a sub-class, to another table, and by attribute: the table under "The constraint" |
| Marten's foreign key tests | `:marten:test`, `DocumentForeignKeyTests`, schema `documents_foreign_keys`; `SessionOperationOrderingTests`, schema `sessions_operation_ordering` | the tests ported by name (the table above) |
| The JVM's own foreign key tests | the same two classes | each kind of key against Marten's printed definition; the callbacks; the tenancy at the declaration; a key to another table, with and without a schema; a referenced type nobody registered; the order of the tables whatever the order of registration; a key on a duplicated member; the refused write and what it leaves; the refusals when the store is built; the same key declared twice as one key and one index, and a different second declaration refused with both in the message; a key added by a migration to a table with rows; where each kind of operation lands in a sorted save, read from the statements sent, and that nothing moves without a key |
| The shared suite | `:marten:test`, `DocumentForeignKeyCompliance`, schemas `compliance_foreign_keys*` | the 15 facts |
| Interop, duplicated fields | `:interop:test`, `SchemaParityTests` on the four `duplicated*` shapes; `DuplicatedFieldInteropTests` | "With a .NET store on the same schema", above; what Npgsql sends for .NET's extremes and for a seventh digit of a second, against the JVM's store, insert, update, bulk insert and fill; the writes Marten 10.7.0 refuses, with their errors (`interop/README.md`, finding 8) |
| Interop, foreign keys | `:interop:test`, `SchemaParityTests` on `foreign-keys`; `ForeignKeyInteropTests` | "With a .NET store on the same schema", above: the fourteen constraints both ways, the key declared before `MultiTenanted()` among them; the same writes refused over 23503 on the same constraint; a cascading delete; a save in an order the keys would refuse; and what Marten 10.7.0 builds for a key to a sub-class, with what a write then does; the same key declared twice (one constraint from either runtime, Marten's own check of it throwing, the JVM's migration adding it to tables that exist); and what Marten does with the three declarations the JVM refuses or cannot build (`interop/README.md`, finding 9) |
| The Java path, foreign keys | `:marten-javac-it:test`, `PlainJavaIndexTests` | javac only: every `foreignKey` overload and `@ForeignKey` on a record, the constraints as PostgreSQL prints them, a save ordered by the keys, a refused write, a cascade |
| Marten's search indexes | the second console on Marten 10.7.0 | the name and the definition of each kind of full-text, weighted and ngram index: the table under "Search indexes" |
| Marten's search index tests | `:marten:test`, `DocumentSearchIndexTests`, schemas `documents_search_indexes` and `documents_search_indexes_other` | the tests ported by name (the table above) |
| The JVM's own search index tests | the same class | an explicit name over the derived one; a weighted index under another configuration; nested, renamed and number members; a member duplicated before and after; the callback handed the index already there; the same ngram index twice; an ngram index over an expression; the unaccent setting and its extension; a document in another schema; the annotation's groups; two indexes of one name and a member that is not there, refused |
| Interop, search indexes | `:interop:test`, `SchemaParityTests` on `search-indexes` and `search-indexes-unaccent`; `SearchIndexInteropTests` | "With a .NET store on the same schema", above: the 23 indexes both ways under both settings; Marten's search operators over documents from both runtimes; a weighted index over a `varchar` column read as changed by both; two search indexes of one name, which Marten cannot apply (`interop/README.md`, finding 10) |
| The Java path, search indexes | `:marten-javac-it:test`, `PlainJavaIndexTests` | javac only: every `fullTextIndex`, `weightedFullTextIndex` and `ngramIndex` overload, `@FullTextIndex` on a record and its components, the store setting, the indexes as PostgreSQL prints them, a trigram search by SQL |
