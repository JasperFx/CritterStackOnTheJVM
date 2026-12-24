# Document storage: mapping, table, the session calls, id assignment and versions (#34, #36, #37)

A mapped document type has a table with Marten's names and layout. A session loads it by id, and stores, inserts,
updates and deletes it through the unit of work's one composite. This is the storage an application's own documents
and a projected snapshot both use, so the table shape fixed in #34 is the one later document work builds on.

The reference is Marten 10 (the table and the upsert as ported at 10.6.0; the insert, the update and the date id
at 10.7.0, the release the interop harness runs since #36) (`Schema/DocumentMapping.cs`, `Storage/DocumentTable.cs`,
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
| a `String` or a day (`LocalDate`), or a type wrapping one, whatever the member | `DocumentIdRequiredException`: only a `UUID` is ever generated |

- **Empty** is null, the nil `UUID` (.NET's `Guid.Empty`), an empty `String`, or the day 0001-01-01 (.NET's
  `default(DateOnly)`, which Marten refuses as an id too), bare or inside a wrapping type.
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
it (`registerDocumentType`, `document`), or the first time a session uses the type, as in Marten. Nothing is found
by scanning the classpath. `store.mappingFor(type)` returns it, and `StoreOptions.documentMappings` lists the
registered ones.

A mapping's settings come from three places (#36), each winning over the one before, which is Marten's order
(`applyPolicies`, `applyAnyMartenAttributes`, then `Schema.For<T>()`):

1. the store's **policies**, for every document type;
2. the **annotations** on the document class;
3. what the application set for the type with `document(type, m -> …)`.

The order does not depend on which was called first: a `document(…)` given before a policy still wins over it. A
type that was never registered is mapped by the first two alone, at its first use.

| Setting | Default | Marten |
|---|---|---|
| `alias(name)` | the type's simple name in lower case; a nested type's is `<outer>_<inner>` | `Alias`, `defaultDocumentAliasName` |
| `databaseSchemaName(name)` | the store's schema | `DatabaseSchemaName` |
| `identity(memberName)` | found, see below | `IdMember` |
| `useNumericRevisions(true)` | off: the Guid version | `UseNumericRevisions` |
| `useOptimisticConcurrency(true)` (#37) | off: nothing is checked | `UseOptimisticConcurrency` |
| `versionMember(memberName)` (#37) | the member annotated `@Version`, if any | `Metadata(m => m.Version.MapTo(…))`, `m.Revision.MapTo(…)` |
| `multiTenanted()` / `singleTenanted()` / `tenancyStyle(…)` | single | `MultiTenanted()`, `SingleTenanted()` |

The table is `<schema>.mt_doc_<alias>`. An alias is lower-cased, as Marten does. Two types that would share a table
are refused when the second is mapped (`InvalidDocumentException`, Marten's ambiguous aliases). A generic class has
one mapping, because its type arguments are erased on the JVM.

### Annotations (#36, #37)

For the alias, the schema, the tenancy and the version. They are Java annotations in
`net.jasperfx.marten`, kept at run time, and are read from the document class itself, never from a superclass (two
types sharing an alias would share a table).

| Annotation | Marten | Sets |
|---|---|---|
| `@DocumentAlias("orders")` | `[DocumentAlias]` | `alias` |
| `@DatabaseSchemaName("archive")` | `[DatabaseSchemaName]` | `databaseSchemaName` |
| `@MultiTenanted` | `[MultiTenanted]` | conjoined tenancy |
| `@SingleTenanted` | `[SingleTenanted]` | single tenancy, whatever a policy says |
| `@UseOptimisticConcurrency` (#37) | `[UseOptimisticConcurrency]` | optimistic concurrency on the Guid version |
| `@Version` on a member (#37) | `[Version]`, and the `IVersioned`, `IRevisioned` and `ILongVersioned` interfaces | the version member: a `UUID` is optimistic concurrency, an `int` or a `long` numeric revisions |

A class carrying both tenancy annotations is refused (`InvalidDocumentException`). The id member's annotation is
`@Identity`, below, and the version member's `@Version`, under "Versions and optimistic concurrency". The other
member-level annotations (an index, a duplicated field, a metadata member) wait for the work that builds what they
configure.

### Policies (#36)

| Call on `StoreOptions.Builder` | Marten | |
|---|---|---|
| `forAllDocuments(m -> …)` | `Policies.ForAllDocuments` | a lambda over every type's `DocumentMapping.Builder`; it reads the type from `m.getDocumentType()` |
| `documentPolicy(policy)` | `Policies.OnDocuments` | a `DocumentPolicy` object (a Java functional interface, Marten's `IDocumentPolicy`) |
| `allDocumentsAreMultiTenanted()` | `Policies.AllDocumentsAreMultiTenanted` | conjoined tenancy for every type but the ones annotated `@SingleTenanted` or mapped with `singleTenanted()` |
| `allDocumentsEnforceOptimisticConcurrency()` (#37) | `Policies.AllDocumentsEnforceOptimisticConcurrency` | optimistic concurrency for every type but the ones with numeric revisions |

- A policy sets values on a mapping's builder and keeps nothing about the types it has seen: it is applied to the
  registered types when the options are built, to an unregistered type at its first use, and again when the options
  are copied (`toBuilder()`), which keeps the policies.
- **Of two policies that set the same value, the one added first wins** (#37; #36 had it the other way round). Marten
  puts each new policy in front of the earlier ones (`_policies.Insert(0, policy)`), so the policy added last runs
  first and the one added first has the last word. A shorthand is a policy like any other and takes its place in
  that order. It only shows when two policies set the same value.
- `StoreOptions.documentPolicies` lists them.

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
| `LocalDate` | `date` | a day id (#36): Marten's `DateOnly` id (marten#6341). Never generated; 0001-01-01 counts as not set |
| a type wrapping one `UUID`, `String` or `LocalDate` | the wrapped type's | a strong-typed id: a record with one component, or a class with one instance field (Marten's `ValueTypeIdGeneration`) |
| `int`, `long` | refused | "numeric ids are not supported yet": a later document issue |

The identity map's key is the id as the document holds it, so a strong-typed id is loaded by an instance of its
type (`session.load(Order.class, new OrderId(uuid))`). The wrapping type needs `equals` and `hashCode`, which a
record and a data class have.

**An id of another type is refused** by every call that takes one (`load`, `loadMany`, `checkExists`,
`delete(type, id)`, a batched load) with `DocumentIdTypeMismatchException`, Marten's exception of that name: it
carries the document type, the id type and the type given, and is an `IllegalArgumentException`. The raw `UUID` of
a strong-typed id is such an id.

**A day id** is bound as a `date`, so the JVM's default `Locale` (a culture with another calendar included) changes
nothing; `loadMany` sends the days as ISO text in a `date[]`. Inside `data` it is the ISO day (`"2026-12-23"`),
System.Text.Json's `DateOnly` form. A day outside the years 1 to 9999, the range of .NET's `DateOnly`, is refused
(`IllegalArgumentException`), though PostgreSQL's `date` reaches further.

**A Kotlin `@JvmInline value class` as the id** (#36; `DocumentIdKindsTests`). The compiler erases it, and the store
follows the compiled class:

- **The mapping is the underlying type's.** `class Invoice(var id: InvoiceId)` has a `UUID` member: the column is
  `uuid`, the identity map's key is the `UUID`, and `data` holds the bare value under the property's own name.
  The accessors' mangled names (`getId-<hash>`, `setId-<hash>`) are read as the property `id`, so an empty id is
  assigned through the setter like any other.
- **A session takes the id either way**: as the value class (`session.load<Invoice>(invoice.id)`, which Kotlin boxes
  because the parameter is `Any`) or as what it wraps. Both are one identity-map entry.
- **Another value class around the same type is not told apart.** After erasure the mapping knows a `UUID` and
  nothing of `InvoiceId`, so an `OrderRef(uuid)` loads an invoice. A wrapping class or record is told apart; a value
  class cannot be. Use a data class or a record for an id that must not be mixed up.
- **A nullable value class member** (`var id: InvoiceId? = null`) is erased too. Kotlin boxes a nullable value
  class only when what it wraps is a primitive or is itself nullable, and an id wraps a `UUID`, text or a day. Null
  is then the member's empty value, and the store assigns the id as it does for a nullable `UUID` (measured).
- From Java a value class is its underlying type, and the document's accessors have names Java cannot call; a
  document type meant for both languages takes a record or a class as its id.

- **The id inside `data`.** It is whatever the serializer writes for the member (#31): a wrapper record is an object
  (`{"value": "…"}`) unless the type says otherwise with `@JsonValue`.

## The table

`DocumentTables.tableFor(mapping)`, Marten's `DocumentTable`, column for column and in Marten's order:

| Column | Type | When |
|---|---|---|
| `tenant_id` | `varchar`, default `'*DEFAULT*'` | conjoined tenancy; first, and first in the key |
| `id` | `uuid`, `varchar` or `date` | always; the key |
| `data` | `jsonb`, not null | always |
| `mt_last_modified` | `timestamp with time zone`, default `transaction_timestamp()` | always |
| `mt_version` | `uuid`, not null, a random default | the default: Marten's Guid version |
| `mt_dotnet_type` | `varchar` | always |
| `mt_version` | `bigint` or `integer`, not null, default 0 | numeric revisions; after `mt_dotnet_type`, where Marten puts it. `integer` when the revision is held in an `int` member (Marten's `IRevisioned`), `bigint` for a `long` member or none (#37) |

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
select d.data from <table> as d where d.id = any(?::uuid[])       -- ::varchar[] for a string id, ::date[] for a day
```

Each is one statement; a batched query puts any number of them in one composite and one round trip. A conjoined
document is read in the session's tenant only, and the default tenant is a tenant like any other.

`mt_version` is read beside the document (`select d.data, d.mt_version …`) when the type is stored with optimistic
concurrency or has a version member, and not otherwise: see "Versions and optimistic concurrency".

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

**A statement returns a row only where the store needs one.** Marten's ends in `returning id` (or
`returning mt_version`) and reads the row back; here the affected-row count says the same thing (1, or 0 when a
guard refused), so a save's composite reads no result set. The one exception (#37) is a numeric revision with a
settable version member: its statements end in `returning mt_version`, which is how the revision that was stored
reaches the document. A projected snapshot, whose revision is named by the caller, keeps the form with no row.

**Not built:** Marten's `UseVersionFromMatchingStream`, where the revision of a single-stream snapshot is read from
`mt_streams` inside the statement. It belongs to inline aggregation. The table is the same either way.

## Versions and optimistic concurrency (#37)

A document table has one `mt_version` column, and a mapping says what it is (Marten's `ConcurrencyMode`):

| Mode | Set by | `mt_version` | What a write checks |
|---|---|---|---|
| off (the default) | nothing | `uuid`, a new value at every write | nothing |
| optimistic concurrency | `useOptimisticConcurrency(true)`, `@UseOptimisticConcurrency`, a `UUID` version member, `allDocumentsEnforceOptimisticConcurrency()` | `uuid`, a new value at every write | the stored version is the one expected |
| numeric revisions | `useNumericRevisions(true)`, an `int` or `long` version member | `bigint` or `integer` | a revision other than 0 is above the stored one |

The two are never on together: turning one on turns the other off (Marten: an explicit optimistic concurrency clears
numeric revisions), and a version member of the other kind is refused when the mapping is built
(`InvalidDocumentException`).

### The version member

`@Version` on a member, or `versionMember("etag")` in the mapping, names the member that holds the version. Its type
says which kind: a `UUID` is the Guid version of optimistic concurrency, an `int` or a `long` the numeric revision;
any other type is refused. Marten's marker interfaces (`IVersioned`, `IRevisioned`, `ILongVersioned`) have no JVM
counterpart: the annotation does their work.

- **At a load** the member gets the stored `mt_version`, whatever the JSON holds. A settable member (a Kotlin `var`,
  a Java setter, a public field) is set after the document is built. A read-only member (a record component, a
  Kotlin `val`) gets it through the constructor: the value is put into the JSON under the member's name before the
  document is built. A read-only member that is not serialized cannot be given a value and is refused when the type
  is first used.
- **After a save** a settable member holds the version that was stored: the new Guid, or the revision the statement
  returned. A read-only member is left alone and the document is never copied; `session.versionFor(document)` has
  the new Guid version.
- **Only after the commit.** The member and the session's versions change once the transaction has committed, so a
  save that fails leaves the documents as they were, and so does a save whose transaction a caller rolls back
  (joined transactions). Marten sets the member when it binds the command.

### Optimistic concurrency

```sql
insert … on conflict ([tenant_id, ]id) do update set … where d.mt_version = ?       -- store
update <table> as d set … where d.id = ? [and d.tenant_id = ?] and d.mt_version = ?  -- update
```

The version a write expects is fixed when the document is handed to the session (Marten's `storeEntity`):

1. the version the document's own member holds, when it has a member and the member is not empty; else
2. the version the session knows for that id: the one it loaded, or the one its last save wrote; else
3. none, which no stored row matches.

So a document loaded in one session can be stored through another when it carries its version in a member, and
without a member only the session that loaded it can store it. A document that is not stored yet is inserted whatever
is expected. A refused write changes no row and fails the save with a `ConcurrencyException`; the unit of work rolls
back and stays pending.

- `session.versionFor(document)` is the Guid version the session knows, or null: Marten's `VersionFor`. It reads
  nothing from the database. A session for another tenant (`forTenant`) keeps its own versions, since the same id is
  another document there.
- `session.updateExpectedVersion(document, version)` stores over that version and no other: Marten's
  `UpdateExpectedVersion`.
- `update` carries the same guard, so an optimistic `update` of a document that is not stored fails with a
  `ConcurrencyException`, as in Marten: the statement cannot tell a missing row from a changed one.
- An immutable document keeps the version it was loaded with, so after a save it is stale: load it again, or copy it
  with `session.versionFor(document)` as its version.

### Numeric revisions

The statements are under "The upsert". What names the revision:

| Call | Revision |
|---|---|
| `store(document)` | the document's version member when it is not 0 (Marten: "`Store()` is `UpdateRevision(entity, Version)`"), else the next one |
| `updateRevision(document, revision)` | the one named, whatever the member holds: Marten's `UpdateRevision` |
| `tryUpdateRevision(document, revision)` | the same, and a refused write leaves the stored document alone without failing the save: Marten's `TryUpdateRevision` |
| `insert(document)` | 1 |
| `update(document)` | the next one |

A revision other than 0 is written as given, on a new document too, and only over a lower stored one. Storing a
loaded document back with the revision it was loaded at is therefore refused: name the next revision, or 0.

### A session with its checks off

`SessionOptions.concurrencyChecks(ConcurrencyChecks.DISABLED)`: `store` uses Marten's overwrite statement, the upsert
without its guard. It writes a new Guid version, or the next numeric revision whatever the document carries, and
still writes it back. `update` drops the Guid version guard. The calls that name a version or a revision keep their
check.

### What a refused write says

`ConcurrencyException` (in `weasel`, JasperFx's exception) carries `documentType` and `id`. Its message is JasperFx's
`Optimistic concurrency check failed for <type> #<id>`, followed for a numeric revision by a sentence on what a
revision means. It never holds a version, a revision or any other bound value.

### Where the JVM differs from Marten 10.7.0

| | Marten | JVM |
|---|---|---|
| When the new version reaches the document | when the command is bound, before it is sent | after the commit |
| `update` in a session with its checks off | still guarded by the Guid version, so it fails for a document the session never loaded | not guarded |
| `updateRevision` on a type without numeric revisions, `updateExpectedVersion` on a type without optimistic concurrency | the argument is ignored | refused at the call (`IllegalArgumentException`) |
| A Guid version member on a type without optimistic concurrency | possible (`Metadata.Version.MapTo`) | a `UUID` version member makes the type optimistically concurrent |
| Marker interfaces | `IVersioned`, `IRevisioned`, `ILongVersioned` | none; `@Version` |

## What is measured

| Check | Where | |
|---|---|---|
| Schema parity both ways, on seven shapes, PostgreSQL latest and 15 | `interop`, `SchemaParityTests` | every shape's .NET schema holds six document tables (default, numeric revisions, conjoined with a string id, conjoined with numeric revisions, and since #36 a strong-typed id around a Guid and a day id in a `date` column), and the JVM store maps the same six types: weasel's diff is empty in both directions, .NET created nothing the store does not define, and .NET's own migration finds nothing to change in a schema the JVM created |
| Documents both ways | `interop`, `DocumentInteropTests` | .NET Marten 10.7.0 loads what the JVM stored and the JVM loads what .NET stored, for all four shapes; each side writes over the other's numeric revision (JVM 1 and 2, .NET 3, JVM 4); a conjoined document is seen in its tenant only |
| The public calls both ways (#36) | `interop`, `DocumentCallsInteropTests` | by a strong-typed id and by a day: .NET reads what the JVM's `insert`, `update` and `delete` left and the JVM what .NET's did; an insert of a stored id and an update of a missing one are refused on both sides (.NET's `JasperFx.DocumentAlreadyExistsException` and `Marten.Exceptions.NonExistentDocumentException`); `data` is equal as jsonb text whichever side stored the row |
| The storage on a real table | `:marten:test`, `DocumentStorageTests` | AutoCreate on first use and its refusal under `NONE`, the upsert, revisions, tenancy, string and strong-typed ids, the identity map; a save of four document types and an SQL command is one composite and the COMMIT, and four loads of four tables are one round trip, counted on the wire |
| Sessions on the real storage | `:marten:test`, `net.jasperfx.marten.sessions` | #33's 49 session tests (`load`, `loadMany`, the identity map rules, the batched query, listeners, isolation) now run on mapped types; the test-only storage is deleted |
| The mapping | `:marten:test`, `DocumentMappingTests` | no database; the tests named as in Marten's `DocumentMappingTests` are ports of it |
| The Java path | `:marten-javac-it:test`, `PlainJavaDocumentTests` | javac only: a record, a bean, an annotated member and a strong-typed id, mapped through the builder and loaded by id |
| The session calls (#36) | `:marten:test`, `DocumentSessionCallsTests` | `store`, `insert`, `update` and both deletes over any mix of types; the two refusals by the affected-row count; an insert, an update and a delete of three types are one composite and the COMMIT, counted on the wire |
| Id assignment (#36) | `:marten:test`, `DocumentIdAssignmentTests` | assigned at the call and only to a settable member holding the empty value; the read-only member's refusal and its message; no copy; `update` never assigns |
| A queued operation joins the commit (#36) | `:marten:test`, `QueuedOperationTests` | the JVM's own seam: the statement rides the composite, `postprocess` may fail the save, it is sent once, a save listener may queue one |
| The id kinds (#36) | `:marten:test`, `DocumentIdKindsTests` | on real tables: a day in a `date` column through every session call, bare, wrapped and per tenant, the years 1 to 9999 and the refusal outside them; a value class id, non-null and nullable, assigned through its mangled setter and written as the bare value; an id of another type refused by every call that takes one |
| Annotations and policies (#36, #37) | `:marten:test`, `DocumentPoliciesTests` | no database; Marten's `document_policies` tests under their names and with its own policy (optimistic concurrency), the order of the three layers, of two policies that set the same value the first added winning, the annotations and the refusal of both tenancy annotations |
| Versions and optimistic concurrency (#37) | `:marten:test`, `DocumentVersioningTests` | the mapping with no database; on real tables the `integer` and `bigint` revision columns, the version read into a settable and a read-only member, written back after the commit and not after a failed save, `versionFor` with no round trip, the calls that name a version or a revision, a session with its checks off, the guard per tenant, and the refusal's message |
| The compliance suites (#37) | `:marten:test`, `net.jasperfx.marten.compliance` | `NumericRevisionCompliance` (9 facts), `GuidOptimisticConcurrencyCompliance` (10) and seven facts of `DocumentConjoinedTenancyCompliance`, each in its own schema |
| Initial data and reset (#36) | `:marten-test:test`, `ResetAllDataTests` | a fixture's initial data is stored once, `resetAllData()` empties the documents and the events and stores it again |
| The compliance suites (#36) | `:marten:test`, `net.jasperfx.marten.compliance` | eight suites of JasperFx.Events.ComplianceTests, 59 facts, each in its own schema; every other fact of those suites has a row in the ledger saying which node ports it |
| The Java path of #36 | `:marten-javac-it:test`, `PlainJavaDocumentCallsTests` | javac only: the annotations (a second schema, created by the store), a policy class and a lambda, the session calls with varargs and a collection, a `LocalDate` id, and a reset to initial data |

The .NET store in these checks is on its default casing, so the JVM twins carry `@JsonProperty` with the .NET names
(#31).

**Marten's metadata for an id two tenants hold** was wrong in Marten 10.6.0 (its `MetadataForAsync` answered with
the first tenant's row; JasperFx/marten#6417) and is fixed in 10.7.0, which the harness runs since #36:
`DocumentInteropTests` asserts each tenant's own tenant id and revision.

## Tests outside the marten module

They store through the public calls. `DocumentTesting` in marten's test fixtures, which reached the module's
internals for #34, is deleted (#36), and with it the fixtures' access to those internals. A write at a revision the
caller names has no public call yet, so marten's own tests reach the internal one and the interop harness leaves
that row out until the versioned calls exist.

## Left for the next document issues

Metadata members other than the version (last modified, tenant id, the optional columns) and their annotations;
soft delete; hierarchies (the rest of #37); indexes and duplicated fields; queries; numeric ids and their sequences;
`UseVersionFromMatchingStream`. None of them changes a column of the table above: each adds columns or statements.
