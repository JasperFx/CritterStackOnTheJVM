# Document storage: mapping, table, the session calls and id assignment (#34, #36)

A mapped document type has a table with Marten's names and layout. A session loads it by id, and stores, inserts,
updates and deletes it through the unit of work's one composite. This is the storage an application's own documents
and a projected snapshot both use, so the table shape fixed in #34 is the one later document work builds on.

The reference is Marten 10 (10.6.0 for the table and the upsert, `master` at 10.7 for the insert, the update and the
date id) (`Schema/DocumentMapping.cs`, `Storage/DocumentTable.cs`,
`Internal/ClosedShape/DocumentStorageDescriptorBuilder.cs`). API names are the JVM's own; database names are
Marten's, because a .NET store must be able to share the schema.

```java
DocumentStore store = StoreOptions.builder(dataSource)
    .registerDocumentType(Invoice.class)                                  // the default mapping
    .document(Ledger.class, m -> m.useNumericRevisions(true))             // a projected snapshot's shape
    .document(Note.class, m -> m.multiTenanted().alias("notes"))          // conjoined tenancy
    .buildStore();

try (DocumentSession session = store.lightweightSession()) {
    session.store(invoice, note);              // any mix of types
    session.delete(Invoice.class, oldId);
    session.saveChanges();                     // one composite, one round trip
}

try (QuerySession session = store.querySession()) {
    Invoice invoice = session.load(Invoice.class, id);
    boolean there = session.checkExists(Invoice.class, id);
}
```

Kotlin has the same calls (`document(Ledger::class.java) { it.useNumericRevisions(true) }`, `session.load<Invoice>(id)`,
`session.delete<Invoice>(id)`, `session.checkExists<Invoice>(id)`).

## The session calls (#36)

| Call | Marten | What `saveChanges()` sends | When the row is not as expected |
|---|---|---|---|
| `store(documents…)` / `store(collection)` | `Store`, `StoreObjects` | the upsert (below) | never fails: it inserts or replaces |
| `insert(documents…)` / `insert(collection)` | `Insert` | `insert … on conflict (<key>) do nothing` | the id is stored already: `DocumentAlreadyExistsException`, and the stored document is untouched |
| `update(documents…)` / `update(collection)` | `Update` | `update … set … where id = ?` | the id is not stored: `NonExistentDocumentException` |
| `delete(document)` | `Delete(T)` | `delete … where id = ?` | not stored: nothing happens |
| `delete(type, id)` | `Delete<T>(id)` | the same; the document is never read | not stored: nothing happens |
| `checkExists(type, id)` (any session) | `CheckExistsAsync` | `select exists(select 1 … where id = ?)`, at once | |

- **One call each, for any mix of types.** The runtime class of each document picks its mapping, so there are no
  separate untyped forms: Marten's `StoreObjects` is `store`. A collection is stored element by element; pass an array
  with the spread operator in Kotlin (`store(*widgets)`).
- **Nothing is written until `saveChanges()`**, and one save is one composite in one round trip (`SESSIONS.md`). The
  operations go in the order they were queued: storing the same id twice keeps the last write.
- **A failed save writes nothing.** The insert and the update report through the affected-row count, as the upsert
  does: no statement returns rows. Marten's own statements end in `returning`, which the JVM leaves off.
- **The statements are Marten 10's** (`DocumentStorageDescriptorBuilder.BuildInsertSql`, `BuildUpdateSql`), with the
  upsert's columns. On a type with numeric revisions an insert writes revision 1 and an update the next revision; the
  calls that name a revision are the next document issue.
- **`delete(document)` given an id** (a `UUID`, a `String`, a number) is refused with a message naming
  `delete(type, id)`: both languages would otherwise compile it.
- **The identity map.** A stored, inserted or updated document becomes its session's instance for its id; a deleted
  one leaves the map.
- **The change set.** `inserted()` holds what was inserted, `updated()` what was stored or updated, and `deleted()` a
  `DocumentDeletion` per deletion with the type and the id, never the document: a deletion by id has no document to
  report (JasperFx's `IDocumentDeletion`).
- **Listeners** (`DocumentSessionListener`): `documentAddedForStorage(id, document)` when a document is handed to
  `store`, `insert` or `update`, after its id was assigned; `documentLoaded(id, document)` when a session reads a
  document from the database (`load`, `loadMany`, a batch), not when its identity map answers. Marten's
  `DocumentAddedForStorage` and `DocumentLoaded`.

### Id assignment

The rule (the owner's, 2026-12-22): **the store assigns an id only when the member is settable and holds the empty
value. It never copies a document to give it an id.**

| The id member | Empty id at `store` or `insert` |
|---|---|
| settable: a Kotlin `var`, a Java setter (`set<Name>`, any visibility), a public field that is not final | assigned, when the id is a `UUID` or wraps one |
| read-only: a Kotlin `val`, a record component, a getter with no setter, a `var` with a private setter | `DocumentIdRequiredException`, at the call |
| a `String`, or a type wrapping one, whatever the member | `DocumentIdRequiredException`: a `String` id is never generated |

- **Empty** is null, the nil `UUID` (.NET's `Guid.Empty`) or an empty `String`, bare or inside a wrapping type.
- **When.** At the call that hands the document over, so the document has its id before `saveChanges()` and the
  identity map and the listeners see it. Marten assigns in `Store` too.
- **What.** A sequential `UUID` in PostgreSQL's order (`SequentialGuid.nextPostgresOrder()`), as Marten's default
  `SequentialGuidIdGeneration` gives. A strong-typed id is built through the wrapping type's constructor that takes
  the `UUID` alone; a type with no such constructor is refused with a message saying so.
- **The message names the ways out**: set the id before storing (`UUID.randomUUID()`, or the sequential one), or
  make the member settable.
- **`update` never assigns.** A document with an empty id is not stored, so there is nothing to update: the call
  refuses it.

## There is no upsert function

Marten 9 gave every document type an `mt_upsert_` function, and issue #34 was first written from that shape. Marten
10 has none: marten#4404 removed `mt_upsert_`, `mt_insert_`, `mt_update_` and `mt_overwrite_`
(`Schema/DocumentSchema.cs`), and Marten 10 sends an `insert … on conflict … do update` statement of its own
(`Internal/ClosedShape/DocumentStorageDescriptorBuilder.cs`). The issue was corrected to match. Measured on this machine: 56 schemas created by Marten 10.6.0 hold `mt_doc_interopuser`, and none holds
any such function. So the store creates one table per document type and no function, and the schema parity check is
on the table. A function here would be an object .NET does not create, and the parity check from .NET to the JVM
could never be empty.

The same holds for the issues that follow: `insert`, `update` and `overwrite` are statements, not functions.

## The mapping

`DocumentMapping<T>` (public, immutable; Marten's `DocumentMapping`). A type gets one when the application registers
it (`registerDocumentType`, `document`), or with every setting at its default the first time a session uses the
type, as in Marten. Nothing is found by scanning the classpath. `store.mappingFor(type)` returns it, and
`StoreOptions.documentMappings` lists the registered ones.

| Setting | Default | Marten |
|---|---|---|
| `alias(name)` | the type's simple name in lower case; a nested type's is `<outer>_<inner>` | `Alias`, `defaultDocumentAliasName` |
| `databaseSchemaName(name)` | the store's schema | `DatabaseSchemaName` |
| `identity(memberName)` | found, see below | `IdMember` |
| `useNumericRevisions(true)` | off: the Guid version | `UseNumericRevisions` |
| `multiTenanted()` / `tenancyStyle(…)` | single | `MultiTenanted()` |

The table is `<schema>.mt_doc_<alias>`. An alias is lower-cased, as Marten does. Two types that would share a table
are refused when the second is mapped (`InvalidDocumentException`, Marten's ambiguous aliases). A generic class has
one mapping, because its type arguments are erased on the JVM.

**The alias and JVM names.** The alias comes from the class name, and the rule is Marten's. A .NET type and its JVM
twin share a table when their simple names are equal, whatever their packages; a JVM type named differently takes
`alias(…)`. That is a database name following Marten's rule, not a JVM name giving way.

### The id member

The JVM form of JasperFx's `DocumentIdentity.FindIdMember`. In this order:

1. the member named in the mapping (`identity("reference")`);
2. a member annotated `@Identity` (`net.jasperfx.projections.Identity`, the one annotation for documents and
   aggregates, as `JasperFx.IdentityAttribute` is in .NET);
3. a member called `id`, whatever its case.

A member is a record component, a public getter with no parameter (`getId()` or `id()`), or a field, declared on the
type or inherited. It is read with core reflection, resolved once per mapping. A Kotlin `val id` is a field with a
getter, and a `@field:Identity` on a property is found on its field.

| Id type | Column | |
|---|---|---|
| `UUID` | `uuid` | |
| `String` | `varchar` | |
| a type wrapping one `UUID` or `String` | the wrapped type's | a strong-typed id: a record with one component, or a class with one instance field (Marten's `ValueTypeIdGeneration`) |
| `int`, `long` | refused | "numeric ids are not supported yet": a later document issue |

The identity map's key is the id as the document holds it, so a strong-typed id is loaded by an instance of its
type (`session.load(Order.class, new OrderId(uuid))`); the raw `UUID` is refused with a message naming the type. The
wrapping type needs `equals` and `hashCode`, which a record and a data class have.

Not here yet:

- **A Kotlin `@JvmInline value class` as the id.** The JVM erases it: the document's field is the underlying `UUID`
  or `String`, so the mapping is a plain one and the document is loaded by the underlying value. Whether a session
  should also take the boxed value class is left for `documents-core`.
- **The id inside `data`.** It is whatever the serializer writes for the member (#31): a wrapper record is an object
  (`{"value": "…"}`) unless the type says otherwise with `@JsonValue`.

## The table

`DocumentTables.tableFor(mapping)`, Marten's `DocumentTable`, column for column and in Marten's order:

| Column | Type | When |
|---|---|---|
| `tenant_id` | `varchar`, default `'*DEFAULT*'` | conjoined tenancy; first, and first in the key |
| `id` | `uuid` or `varchar` | always; the key |
| `data` | `jsonb`, not null | always |
| `mt_last_modified` | `timestamp with time zone`, default `transaction_timestamp()` | always |
| `mt_version` | `uuid`, not null, a random default | the default: Marten's Guid version |
| `mt_dotnet_type` | `varchar` | always |
| `mt_version` | `bigint`, not null, default 0 | numeric revisions; after `mt_dotnet_type`, where Marten puts it |

The primary key is `pkey_mt_doc_<alias>_id`, or `pkey_mt_doc_<alias>_tenant_id_id` under conjoined tenancy
(`tenant_id` leads: Marten's `TenantId_Then_Id`, which adds no index of its own).

`mt_dotnet_type` holds the JVM class name, as `mt_events.mt_dotnet_type` does for an event. Marten never reads it to
load a document.

### Created and migrated with the store

A document's table is a feature of the store's database (`DocumentFeature`, Marten's `DocumentSchema`), keyed by the
document type, and follows #32's rules like the event store's objects:

- a registered type's table is part of `applyAllConfiguredChangesToDatabase()`, `assertDatabaseMatchesConfiguration()`,
  `allObjects()` and the exported script from the start;
- any type's table is checked and, if the store may, created the first time a session uses the type
  (`ensureStorage`, under `AutoCreate`); under `AutoCreate.NONE` nothing is created and the first statement fails on
  the missing table;
- a type mapped on first use joins the store's objects from then on.

Features are ordered: system functions, the application's own objects, the documents by alias, then the event store.

## Load

`MappedDocumentStorage<T>` implements the internal `DocumentStorage<T>` seam of #33, so `load`, `loadMany`, the
identity map and the batched query run on the real table with no change to sessions.

```sql
select d.data from <table> as d where d.id = ?                    -- and d.tenant_id = ? when conjoined
select d.data from <table> as d where d.id = any(?::uuid[])       -- ::varchar[] for a string id
```

Each is one statement; a batched query puts any number of them in one composite and one round trip. A conjoined
document is read in the session's tenant only, and the default tenant is a tenant like any other.

`mt_version` is not read: nothing in a session uses it yet. Reading the revision onto a member, or keeping it for a
concurrency check, belongs to the metadata and versioning work of `documents-core`.

## The upsert

An internal `StorageOperation` (`MappedDocumentStorage.upsert`), queued by `store` and written into the same
composite as everything else in `saveChanges()`. The statement is Marten 10's (`BuildUpsertSql`), with the table aliased:

```sql
-- the Guid version: every write puts a new one, nothing is checked
insert into <table> as d ([tenant_id, ]id, data, "mt_dotnet_type", "mt_last_modified", "mt_version")
values ([?, ]?, ?::jsonb, ?, transaction_timestamp(), ?)
on conflict ([tenant_id, ]id) do update set data = excluded.data, "mt_dotnet_type" = excluded."mt_dotnet_type",
  "mt_last_modified" = excluded."mt_last_modified", "mt_version" = excluded."mt_version"

-- numeric revisions
… values (…, CASE WHEN ? = 0 THEN 1 ELSE ? END)
on conflict (…) do update set …, mt_version = CASE WHEN ? = 0 THEN d.mt_version + 1 ELSE ? END
where ? = 0 or d.mt_version < ?
```

- **Revision 0** means "the next one": 1 for a new row, the stored revision plus one otherwise.
- **A given revision** is written as it is, and only over a lower stored one. This is how a projected snapshot is
  written at its stream's version. A write the guard refuses changes no row and fails the save with a
  `ConcurrencyException`; the whole unit of work rolls back and stays pending.
- The JSON is written when the command is written, so a document changed between `storeDocument` and `saveChanges()`
  is stored as it is at the save.
- `mt_last_modified` is the server's `transaction_timestamp()`, as in Marten.

**No statement returns rows.** Marten's ends in `returning id` (or `returning mt_version`) and reads the row back;
here the affected-row count says the same thing (1, or 0 when the revision guard refused), so a save's composite
reads no result set. A later node that writes the new revision back onto the document adds `returning mt_version`;
that changes a statement, not the table.

**Not built:** Marten's `UseVersionFromMatchingStream`, where the revision of a single-stream snapshot is read from
`mt_streams` inside the statement. It belongs to inline aggregation. The table is the same either way.

## What is measured

| Check | Where | |
|---|---|---|
| Schema parity both ways, on seven shapes, PostgreSQL latest and 15 | `interop`, `SchemaParityTests` | every shape's .NET schema now holds four document tables (default, numeric revisions, conjoined with a string id, conjoined with numeric revisions), and the JVM store maps the same four types: weasel's diff is empty in both directions, .NET created nothing the store does not define, and .NET's own migration finds nothing to change in a schema the JVM created |
| Documents both ways | `interop`, `DocumentInteropTests` | .NET Marten 10.6.0 loads what the JVM stored and the JVM loads what .NET stored, for all four shapes; each side writes over the other's numeric revision (JVM 1 and 2, .NET 3, JVM 4); a conjoined document is seen in its tenant only |
| The storage on a real table | `:marten:test`, `DocumentStorageTests` | AutoCreate on first use and its refusal under `NONE`, the upsert, revisions, tenancy, string and strong-typed ids, the identity map; a save of four document types and an SQL command is one composite and the COMMIT, and four loads of four tables are one round trip, counted on the wire |
| Sessions on the real storage | `:marten:test`, `net.jasperfx.marten.sessions` | #33's 49 session tests (`load`, `loadMany`, the identity map rules, the batched query, listeners, isolation) now run on mapped types; the test-only storage is deleted |
| The mapping | `:marten:test`, `DocumentMappingTests` | no database; the tests named as in Marten's `DocumentMappingTests` are ports of it |
| The Java path | `:marten-javac-it:test`, `PlainJavaDocumentTests` | javac only: a record, a bean, an annotated member and a strong-typed id, mapped through the builder and loaded by id |

The .NET store in these checks is on its default casing, so the JVM twins carry `@JsonProperty` with the .NET names
(#31).

**Measured and not the JVM's doing:** for an id that two tenants hold, Marten 10.6.0's `MetadataForAsync` in the
second tenant's session answers with the first tenant's row (its tenant id and its revision), while `LoadAsync`
returns the right document. `DocumentInteropTests` records it and reads such rows directly.

**Not checked against .NET:** a strong-typed id (its column is the wrapped type's, the same table as a plain id) and
the JSON of a wrapper id inside `data`.

## Tests outside the marten module

They store through the public calls. `DocumentTesting` in marten's test fixtures, which reached the module's
internals for #34, is deleted (#36), and with it the fixtures' access to those internals. A write at a revision the
caller names has no public call yet, so marten's own tests reach the internal one and the interop harness leaves
that row out until the versioned calls exist.

## Left for the next document issues

The versioned operations and `session.concurrencyChecks`; metadata members (version, revision, last modified, tenant id, the optional columns);
policies; soft delete; hierarchies; indexes and duplicated fields; queries; numeric ids and their sequences;
`UseVersionFromMatchingStream`. None of them changes a column of the table above: each adds columns or statements.
