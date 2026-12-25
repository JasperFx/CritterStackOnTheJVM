# Document storage: mapping, table, the session calls, id assignment, numeric ids, versions, metadata, soft delete and hierarchies (#34, #36, #37, #38)

A mapped document type has a table with Marten's names and layout. A session loads it by id, and stores, inserts,
updates and deletes it through the unit of work's one composite. This is the storage an application's own documents
and a projected snapshot both use, so the table shape fixed in #34 is the one later document work builds on.

The reference is Marten 10 (the table and the upsert as ported at 10.6.0; the insert, the update, the date id and
all of #37 and #38 at 10.7.0, the release the interop harness runs since #36) (`Schema/DocumentMapping.cs`,
`Storage/DocumentTable.cs`, `Internal/ClosedShape/DocumentStorageDescriptorBuilder.cs`, `Schema/SubClassMapping.cs`,
and for numeric ids `Schema/Identity/Sequences/` with Weasel's `HiloSequenceBase`). API names are the JVM's own;
database names are Marten's, because a .NET store must be able to share the schema.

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

Changing a stored document in place, without loading it (`session.patch(type, id)`, #39), is in
[PATCHING.md](PATCHING.md).

## The session calls (#36)

| Call | Marten | What `saveChanges()` sends | When the row is not as expected |
|---|---|---|---|
| `store(documents…)` / `store(collection)` | `Store`, `StoreObjects` | the upsert (below) | never fails: it inserts or replaces |
| `insert(documents…)` / `insert(collection)` | `Insert` | `insert … on conflict (<key>) do nothing` | the id is stored already: `DocumentAlreadyExistsException`, and the stored document is untouched |
| `update(documents…)` / `update(collection)` | `Update` | `update … set … where id = ?` | the id is not stored: `NonExistentDocumentException` |
| `delete(document)` | `Delete(T)` | `delete … where id = ?`; on a soft-deleted type the update that marks the row (#37) | not stored: nothing happens |
| `delete(type, id)` | `Delete<T>(id)` | the same; the document is never read | not stored: nothing happens |
| `hardDelete(document)`, `hardDelete(type, id)` (#37) | `HardDelete` | `delete … where id = ?`, on a soft-deleted type too | not stored: nothing happens |
| `checkExists(type, id)` (any session) | `CheckExistsAsync` | `select exists(select 1 … where id = ?)`, at once | |
| `metadataFor(document)` (any session, #37) | `MetadataForAsync` | one `select` of the row's metadata columns, at once | not stored: `null` |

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
| settable: a Kotlin `var`, a Java setter (`set<Name>`, any visibility), a public field that is not final | assigned, when the id is a `UUID`, an `int` or a `long`, or wraps one |
| read-only: a Kotlin `val`, a record component, a getter with no setter, a `var` with a private setter | `DocumentIdRequiredException`, at the call. For an `int` or a `long` id the message names `session.nextId(Type.class)` (#38) |
| a `String` or a day (`LocalDate`), or a type wrapping one, whatever the member | `DocumentIdRequiredException`: only a `UUID` is ever generated, and only an `int` or a `long` drawn from a sequence |

- **Empty** is null, the nil `UUID` (.NET's `Guid.Empty`), an empty `String`, or the day 0001-01-01 (.NET's
  `default(DateOnly)`, which Marten refuses as an id too), bare or inside a wrapping type. A plain `int` or `long` is
  empty at zero **or below** (Marten's `HiloIntIdentification` keeps an id only when it is above zero); a wrapped one
  only when it wraps zero (Marten's `ValueTypeIdentification` compares with the default).
- **When.** At the call that hands the document over, so the document has its id before `saveChanges()` and the
  identity map and the listeners see it. Marten assigns in `Store` too.
- **What.** A sequential `UUID` in PostgreSQL's order (`SequentialGuid.nextPostgresOrder()`), as Marten's default
  `SequentialGuidIdGeneration` gives. An `int` or a `long` is the next of the type's HiLo sequence ("Numeric ids
  through HiLo", below). A strong-typed id is built through the wrapping type's constructor that takes the wrapped
  value alone; a type with no such constructor is refused with a message saying so, before anything is drawn.
- **The message names the ways out**: set the id before storing (`UUID.randomUUID()`, or the sequential one; for a
  number, `session.nextId(Type.class)` or `nextIntId`), or make the member settable.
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
| `softDeleted()` / `softDeletedWithIndex()` / `deleteStyle(…)` (#37) | `delete` removes the row | `SoftDeleted()`, `SoftDeletedWithIndex()`, `DeleteStyle` |
| `metadata(m -> …)` (#37) | Marten 10's columns, below | `Metadata(m => …)`: `m.createdAt().enabled(true)`, `m.correlationId().mapTo("trace")`, `m.disableInformationalFields()` |
| `addSubClass(type[, alias])` / `addSubClassHierarchy(types…)` / `addSubClassHierarchy()` (#37) | no sub-class: one class per table | `AddSubClass`, `AddSubClassHierarchy` |

The table is `<schema>.mt_doc_<alias>`. An alias is lower-cased, as Marten does. Two types that would share a table
are refused when the second is mapped (`InvalidDocumentException`, Marten's ambiguous aliases). A generic class has
one mapping, because its type arguments are erased on the JVM.

### Annotations (#36, #37)

For the alias, the schema, the tenancy, the version, soft delete and the metadata members. They are Java
annotations in `net.jasperfx.marten`, kept at run time. The class-level ones are read from the document class itself,
never from a superclass (two types sharing an alias would share a table); a member-level one is found on a record
component, a getter or a field, inherited ones included.

| Annotation | Marten | Sets |
|---|---|---|
| `@DocumentAlias("orders")` | `[DocumentAlias]` | `alias` |
| `@DatabaseSchemaName("archive")` | `[DatabaseSchemaName]` | `databaseSchemaName` |
| `@MultiTenanted` | `[MultiTenanted]` | conjoined tenancy |
| `@SingleTenanted` | `[SingleTenanted]` | single tenancy, whatever a policy says |
| `@HiloSequence(maxLo = 100, sequenceName = "orders")` (#38) | `[HiloSequence(MaxLo = 100, SequenceName = "orders")]` | the HiLo settings of the type's `int` or `long` id; refused on a type with another id |
| `@UseOptimisticConcurrency` (#37) | `[UseOptimisticConcurrency]` | optimistic concurrency on the Guid version |
| `@Version` on a member (#37) | `[Version]`, and the `IVersioned`, `IRevisioned` and `ILongVersioned` interfaces | the version member: a `UUID` is optimistic concurrency, an `int` or a `long` numeric revisions |
| `@SoftDeleted`, `@SoftDeleted(indexed = true)` (#37) | `[SoftDeleted]`, `[SoftDeleted(Indexed = true)]` | soft delete, and Marten's index on `mt_deleted_at` |
| `@SoftDeletedMetadata`, `@SoftDeletedAtMetadata` on a member (#37) | `[SoftDeletedMetadata]`, `[SoftDeletedAtMetadata]`, and `ISoftDeleted` | the members that hold `mt_deleted` and `mt_deleted_at` |
| `@LastModifiedMetadata`, `@CreatedAtMetadata` on a member (#37) | `[LastModifiedMetadata]`, `[CreatedAtMetadata]` | the members that hold `mt_last_modified` and `mt_created_at` |
| `@TenantIdMetadata` on a member (#37) | `[TenantIdMetadata]`, and `ITenanted` | the member that holds `tenant_id` |
| `@DocumentTypeMetadata` on a member (#37) | `[DocumentTypeMetadata]` | the member that holds `mt_doc_type` |
| `@CorrelationIdMetadata`, `@CausationIdMetadata`, `@LastModifiedByMetadata`, `@HeadersMetadata` on a member (#37) | no attribute: `ITracked`, or `Metadata(m => m.CorrelationId.MapTo(…))` | the members that hold `correlation_id`, `causation_id`, `last_modified_by` and `headers`. **The JVM's own names**, in the family of Marten's |

A class carrying both tenancy annotations is refused (`InvalidDocumentException`). The id member's annotation is
`@Identity`, below, and the version member's `@Version`, under "Versions and optimistic concurrency"; the metadata
members are under "Metadata". There are no marker interfaces (`ISoftDeleted`, `ITracked`, `ITenanted`, `IVersioned`):
an annotation on the member says what an interface says in .NET. The annotations of an index (`@GinIndexed`,
`@IndexedLastModified`, `@IndexedCreatedAt`, `@IndexedTenantId`, `@UniqueIndex`) and the mapping's index
declarations are in [INDEXES.md](INDEXES.md) (#42), with those of a duplicated field (`@DuplicateField`,
`duplicate`, a unique index over duplicated fields) and of a foreign key (`@ForeignKey`, `foreignKey`).

### Policies (#36)

| Call on `StoreOptions.Builder` | Marten | |
|---|---|---|
| `forAllDocuments(m -> …)` | `Policies.ForAllDocuments` | a lambda over every type's `DocumentMapping.Builder`; it reads the type from `m.getDocumentType()` |
| `documentPolicy(policy)` | `Policies.OnDocuments` | a `DocumentPolicy` object (a Java functional interface, Marten's `IDocumentPolicy`) |
| `allDocumentsAreMultiTenanted()` | `Policies.AllDocumentsAreMultiTenanted` | conjoined tenancy for every type but the ones annotated `@SingleTenanted` or mapped with `singleTenanted()` |
| `allDocumentsEnforceOptimisticConcurrency()` (#37) | `Policies.AllDocumentsEnforceOptimisticConcurrency` | optimistic concurrency for every type but the ones with numeric revisions |
| `allDocumentsSoftDeleted()` (#37) | `Policies.AllDocumentsSoftDeleted` | soft delete for every type |
| `disableInformationalFields()` (#37) | `Policies.DisableInformationalFields` | no `mt_last_modified`, `mt_dotnet_type` or `mt_version`; a type guarded by its version keeps `mt_version` |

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
| `int`, `Integer` | `integer` | drawn from the type's HiLo sequence (#38) |
| `long`, `Long` | `bigint` | the same |
| a type wrapping one `UUID`, `String`, `LocalDate`, `int` or `long` | the wrapped type's | a strong-typed id: a record with one component, or a class with one instance field (Marten's `ValueTypeIdGeneration`) |
| anything else (a `double`, a pair) | refused | `InvalidDocumentException` |

The identity map's key is the id as the document holds it, so a strong-typed id is loaded by an instance of its
type (`session.load(Order.class, new OrderId(uuid))`). The wrapping type needs `equals` and `hashCode`, which a
record and a data class have.

**An id of another type is refused** by every call that takes one (`load`, `loadMany`, `checkExists`,
`delete(type, id)`, a batched load) with `DocumentIdTypeMismatchException`, Marten's exception of that name: it
carries the document type, the id type and the type given, and is an `IllegalArgumentException`. The raw `UUID` of
a strong-typed id is such an id. One widening is taken, as Marten's `Load` takes it: an `Integer` given for a
plain `long` id is that `long`, and both are one identity-map entry. Nothing is narrowed (a `Long` for an `int` id is
refused), and a wrapped id is given as its own type only.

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
- **A nullable value class member** (`var id: InvoiceId? = null`) is erased too when it wraps a `UUID`, text or a
  day: null is then the member's empty value, and the store assigns the id as it does for a nullable `UUID`
  (measured). Kotlin boxes a nullable value class when what it wraps is a primitive, so over an `Int` or a `Long`
  the member is not erased: `var id: OrderNo? = null` is a member of the class `OrderNo`, which the mapping treats
  as any other wrapping type, with null as its empty value (measured, `HiloSequenceTests`). Declared non-null
  (`var id: OrderNo = OrderNo(0)`) it is erased, with zero as its empty value.
- From Java a value class is its underlying type, and the document's accessors have names Java cannot call; a
  document type meant for both languages takes a record or a class as its id.

- **The id inside `data`.** It is whatever the serializer writes for the member (#31): a wrapper record is an object
  (`{"value": "…"}`) unless the type says otherwise with `@JsonValue`.

## The table

`DocumentTables.tableFor(mapping)`, Marten's `DocumentTable`, column for column and in Marten's order:

| Column | Type | When |
|---|---|---|
| `tenant_id` | `varchar`, default `'*DEFAULT*'` | conjoined tenancy; first, and first in the key |
| `id` | `uuid`, `varchar`, `date`, `integer` or `bigint` | always; the key |
| `data` | `jsonb`, not null | always |
| `mt_last_modified` | `timestamp with time zone`, default `transaction_timestamp()` | on by default |
| `mt_version` | `uuid`, not null, a random default | on by default: Marten's Guid version |
| `mt_dotnet_type` | `varchar` | on by default |
| `mt_created_at` | `timestamp with time zone`, default `transaction_timestamp()` | opt-in (#37) |
| `correlation_id`, `causation_id`, `last_modified_by` | `varchar` | opt-in, each by itself (#37) |
| `headers` | `jsonb` | opt-in (#37) |
| `mt_version` | `bigint` or `integer`, not null, default 0 | numeric revisions; here, where Marten puts it. `integer` when the revision is held in an `int` member (Marten's `IRevisioned`), `bigint` for a `long` member or none (#37) |
| `mt_doc_type` | `varchar`, default `'BASE'` | a hierarchy (#37), with the index `mt_doc_<alias>_idx_mt_doc_type` |
| `mt_deleted` | `boolean`, default `FALSE` | soft delete (#37), with the index `mt_doc_<alias>_idx_mt_deleted` |
| `mt_deleted_at` | `timestamp with time zone` | soft delete (#37); with `softDeletedWithIndex()`, the index `mt_doc_<alias>_idx_mt_deleted_at` over the deleted rows (`where mt_deleted`) |

The primary key is `pkey_mt_doc_<alias>_id`, or `pkey_mt_doc_<alias>_tenant_id_id` under conjoined tenancy
(`tenant_id` leads: Marten's `TenantId_Then_Id`, which adds no index of its own), and a key name over 63
characters ends in a hash of the whole name, as Marten's does (#42, [INDEXES.md](INDEXES.md)). An index name is Marten's
`DocumentIndex` name, `<table>_idx_<column>`, shortened the way Marten shortens a name PostgreSQL would cut.

`mt_dotnet_type` holds the JVM class name of the document that was stored (in a hierarchy, the sub-class's), as
`mt_events.mt_dotnet_type` does for an event. Marten never reads it to load a document.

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

A load selects more than `data` only where something needs it, in Marten's order: `mt_doc_type` for a hierarchy,
`mt_version` when the type is stored with optimistic concurrency or has a version member, then each metadata column
that has a member (`tenant_id`, `mt_last_modified`, `mt_created_at`, `correlation_id`, `causation_id`,
`last_modified_by`, `mt_deleted`, `mt_deleted_at`). See "Versions and optimistic concurrency" and "Metadata".

**A load by id returns a soft-deleted document**, as in Marten: the statement has no `mt_deleted` term, and the
document's members say that it is deleted. Leaving deleted rows out is a query's, and comes with the query model.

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
- **The columns a mapping adds are written by every write** (#37), the upsert, the insert and the update alike:
  `mt_doc_type` (the alias of the document's class), `correlation_id`, `causation_id`, `last_modified_by` and
  `headers` (from the session), and `mt_deleted = false`, `mt_deleted_at = null`. `mt_created_at` is never written:
  its default fills it at the insert. A column that is switched off is left out of the statement.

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
counterpart: the annotation does their work. A type registered as an inline snapshot (#8) also takes a settable
`int` or `long` member called `version` when none is annotated, and its revision is its stream's version
([EVENTS.md](EVENTS.md), "Inline snapshots"); an ordinary document's version member is only ever the annotated or
named one.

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
still writes it back. Only `store` overwrites: `update` keeps its Guid version guard, as Marten's `Update` does
(#38; Marten reads `ConcurrencyChecks.Disabled` in `Store` alone), so an update of a document the session never loaded
and that carries no version is refused. The calls that name a version or a revision keep their check too.

### What a refused write says

`ConcurrencyException` (`net.jasperfx.ConcurrencyException`, in `jasperfx` since #8, as JasperFx has it) carries `documentType` and `id`. Its message is JasperFx's
`Optimistic concurrency check failed for <type> #<id>`, followed for a numeric revision by a sentence on what a
revision means. It never holds a version, a revision or any other bound value.

### Where the JVM differs from Marten 10.7.0

| | Marten | JVM |
|---|---|---|
| When the new version reaches the document | when the command is bound, before it is sent | after the commit |
| `updateRevision` on a type without numeric revisions, `updateExpectedVersion` on a type without optimistic concurrency | the argument is ignored | refused at the call (`IllegalArgumentException`) |
| A Guid version member on a type without optimistic concurrency | possible (`Metadata.Version.MapTo`) | a `UUID` version member makes the type optimistically concurrent |
| Marker interfaces | `IVersioned`, `IRevisioned`, `ILongVersioned` | none; `@Version` |

## Metadata (#37)

Marten 10's metadata columns, with Marten 10's defaults: `mt_version`, `mt_last_modified` and `mt_dotnet_type` are
on; `mt_created_at`, `correlation_id`, `causation_id`, `last_modified_by` and `headers` are opt-in, each by itself
(Marten 10 made the last five opt-in). `tenant_id`, `mt_doc_type` and the two soft-delete columns follow the
mapping's tenancy, hierarchy and delete style, and cannot be switched by themselves.

```java
public class Ticket {
    public UUID id;
    @CorrelationIdMetadata public String correlationId;     // the annotation also puts the column in the table
    @LastModifiedByMetadata public String lastModifiedBy;
    @LastModifiedMetadata public Instant lastModified;
}

.document(Report.class, m -> m.metadata(md -> {
    md.createdAt().enabled(true);              // the column, with no member
    md.correlationId().mapTo("trace");         // a member named here: no annotation on the class
}))
```

- **A member turns its column on** (an annotation, or `mapTo`), as in Marten, where setting `Member` sets
  `Enabled`.
- **Member types.** A timestamp member is an `Instant` or an `OffsetDateTime`; `correlation_id`, `causation_id`,
  `last_modified_by`, `tenant_id` and `mt_doc_type` take a `String`; `mt_deleted` a `boolean`; `headers` a `Map`.
  Another type is refused when the mapping is built, and so is a tenant-id member on a type that is not
  multi-tenanted, a document-type member outside a hierarchy and a soft-delete member on a type that is not
  soft-deleted (`InvalidDocumentException`, Marten's checks).
- **A write** puts the session's `correlationId`, `causationId`, `lastModifiedBy` and headers into the columns the
  table has, and onto the settable members mapped to them, **before the document is serialized** (Marten's
  `ApplyToDocument`): the JSON and the columns say the same, and the session wins over what the document carried.
  A session with no value writes null and clears the member, so a document never keeps the value of an earlier
  write. A member that cannot hold null (a Kotlin `String`) fails that save with a message saying so: declare it
  `String?`.
- **A load** gives each member its column's value: a settable member is set, a read-only one (a record component, a
  Kotlin `val`) gets it through the constructor, as the version does. A null column leaves the member as the JSON
  had it, except `mt_deleted_at`, whose null is set. The `headers` member has what the JSON holds: the column is not
  selected, as in Marten.
- **`session.metadataFor(document)`** (Marten's `MetadataForAsync`) reads the row in one round trip, whatever the
  session has loaded, and returns a `DocumentMetadata`: `id`, `currentVersion` or `currentRevision`, `lastModified`,
  `createdAt`, `dotNetType`, `documentType`, `deleted`, `deletedAt`, `tenantId`, `correlationId`, `causationId`,
  `lastModifiedBy` and `headers`. A value whose column the table does not have is null (the headers: empty). The
  statement names the session's tenant on a conjoined table. `null` when the document is not stored. It differs from
  `versionFor`, which answers from what the session knows and reads nothing.
- **`disableInformationalFields()`** on a mapping's metadata, or as a policy, drops `mt_last_modified`,
  `mt_dotnet_type` and `mt_version`. A type guarded by its version (optimistic concurrency or numeric revisions)
  keeps `mt_version`; Marten's per-document form drops the revision too, which would leave its guard with no column.

## Soft delete (#37)

```java
.document(Folder.class, m -> m.softDeleted())          // or @SoftDeleted on the class, or allDocumentsSoftDeleted()

session.delete(folder);                // the row stays: mt_deleted = true, mt_deleted_at = now()
session.hardDelete(folder);            // the row goes
session.hardDelete(Folder.class, id);
```

```sql
update <table> as d set mt_deleted = True, mt_deleted_at = now() where d.id = ? [and d.tenant_id = ?] and d.mt_deleted = False
```

- **Deleting twice keeps the first time**: the statement leaves a row that is already deleted alone.
- **`delete(document)` marks the instance at the call**, when it has settable members for the two columns and does
  not say it is deleted already (Marten sets `ISoftDeleted.Deleted` and `DeletedAt` when the delete is queued). The
  time on the instance is the JVM's clock; the row's is the server's.
- **Storing, inserting or updating a soft-deleted document brings it back**: every write puts `mt_deleted = false`
  and `mt_deleted_at = null`, as Marten's does.
- **A load by id and `checkExists` see a soft-deleted row**, as in Marten. A document a session soft-deleted leaves
  its identity map, so a later load reads the row again.
- **`hardDelete`** on a type that is not soft-deleted is `delete`.
- Reading only the live rows or only the deleted ones, deleting by a predicate and undoing a delete are a query's:
  they come with the query model. Partitioning a table by `mt_deleted` (`[SoftDeleted(UsePartitioning = true)]`)
  comes with partitioning.

## Hierarchies (#37)

A type and its sub-classes in one table, Marten's document hierarchy. The table has `mt_doc_type`, which holds the
alias of the class each row was stored as, and `BASE` for the hierarchy's own type. The JSON holds no discriminator.

```java
.document(Vehicle.class, m -> m.addSubClass(Truck.class).addSubClass(Bus.class, "coach"))
.document(Payment.class, DocumentMapping.Builder::addSubClassHierarchy)   // a sealed type: everything it permits
```

- **One mapping, the root's.** A sub-class has no mapping and no table of its own: `store.mappingFor(Truck.class)` is
  refused with a message naming the root. A class registered both as a document and as a sub-class, or as a sub-class
  of two hierarchies, is refused when the options are built.
- **The alias** of a sub-class is Marten's (`GetTypeMartenAlias`): the simple name with its camel case split by
  underscores, in lower case (`BigDog` is `big_dog`), or the one given to `addSubClass`. A nested class's is built
  from both names and has three underscores between them (`Depot.Trailer` is `depot___trailer`), which is what
  Marten's rule gives (measured against .NET Marten 10.7.0 by the interop harness: `interop_depot___trailer`). It is
  what a .NET store sharing the table must call the same class. Two sub-classes with one alias, and the alias `BASE`, are refused.
- **Nothing is scanned.** `addSubClassHierarchy()` takes what a sealed type permits (`permittedSubclasses`, and what
  those permit); Marten's finds the sub-classes in the type's assembly. A type that is not sealed names its
  sub-classes. An abstract class or an interface is a hierarchy before any sub-class is named, as in Marten.
- **Writing.** The runtime class of the document picks the storage, as everywhere; a sub-class's storage is the
  root's (`SubClassDocumentStorage`, Marten's). `mt_doc_type` is written by every write, so storing an id again as
  another class changes the row's class. **A sub-class nobody registered is refused** ("Unknown subclass type", as
  Marten says when it is stored through the hierarchy); it is not given a table of its own.
- **Reading.** `load(Vehicle.class, id)` returns the document as the class its row names. `load(Truck.class, id)`
  returns it only when the row is a truck: the id of a bus gives null, and `loadMany` through a sub-class leaves the
  other classes out. The statement is the root's; the class is checked on the document, as Marten does it.
- **One identity map and one version per id.** An id names one row whatever its class, so an identity session keeps
  one document per id for the whole hierarchy, and the Guid version a session knows is kept under the root type.
- **Deleting** by id through any class of the hierarchy removes the row, whatever class it is (Marten's sub-class
  storage deletes through the root's). `store.advanced.clean.deleteDocumentsByType(Truck.class)` deletes the trucks
  only.
- A `@DocumentTypeMetadata` member is given the row's alias at a load.

### Where the JVM differs from Marten 10.7.0 (metadata, soft delete, hierarchies)

| | Marten | JVM |
|---|---|---|
| Marker interfaces | `ITracked`, `ISoftDeleted`, `ITenanted` and their policies | none; a member annotation, which also turns the column on |
| Annotations for the correlation id, the causation id, the user name and the headers | none (`ITracked`, or the fluent mapping) | `@CorrelationIdMetadata`, `@CausationIdMetadata`, `@LastModifiedByMetadata`, `@HeadersMetadata` |
| A tracking member that cannot hold null, written by a session with no value | set to null | that save fails with a message naming the member |
| `disableInformationalFields` on a type guarded by its version | the per-document form drops the revision column too | `mt_version` stays |
| A sub-class nobody registered | stored through the root: refused; stored as itself: a table of its own | refused either way |
| `AddSubClassHierarchy()` | scans the type's assembly | a sealed type's permitted classes; no scanning |
| Timestamps | `DateTimeOffset` | `Instant` or `OffsetDateTime` members; `DocumentMetadata` has `Instant` |

## Numeric ids through HiLo (#38)

An `int` or a `long` id (bare, wrapped, or a Kotlin value class) is drawn from a HiLo sequence: Marten's
`HiloIdGeneration` over `SequenceFactory` and Weasel's `HiloSequenceBase`. The table, the function, the row a
sequence is stored under and the arithmetic are Marten 10.7.0's, so a .NET store and a JVM store over one schema
draw blocks from the same rows.

```java
DocumentStore store = StoreOptions.builder(dataSource)
    .hiloSequenceDefaults(hilo -> hilo.maxLo(100))                                    // every sequence of the store
    .document(Order.class, m -> m.hiloSettings(hilo -> hilo.sequenceName("orders")))  // this type's own settings
    .buildStore();

try (DocumentSession session = store.lightweightSession()) {
    Order order = new Order();                  // a bean with an int or a long id, left at 0
    session.store(order);                       // order.getId() is set here, before saveChanges()

    long id = session.nextId(Invoice.class);    // a record: draw the id, then construct it
    session.store(new Invoice(id, "Acme"));
    session.saveChanges();
}

store.getAdvanced().resetHiloSequenceFloor(Order.class, 50_000);
```

Kotlin has `session.nextId<Invoice>()` and `session.nextIntId<Label>()`.

### The database objects

| Object | Marten 10.7.0 | |
|---|---|---|
| `mt_hilo` | `entity_name varchar` (the primary key), `hi_value bigint default 0` | one row per sequence: its name and the last `hi` handed out |
| `mt_get_next_hi(entity varchar) returns bigint` | Marten's source, byte for byte (`schema/sql/mt_get_next_hi.sql`) | one atomic increment of the row, which it inserts at `hi` 0 the first time (marten#5938) |

- **In the store's schema** (`databaseSchemaName`), whatever schema a document type's own table is in.
- **Only while a mapped type has a numeric id**, bare, wrapped or read-only. A store with no `int` or `long` id has
  neither object, in its schema and in its creation script, like a .NET store without one. Marten's rule is
  narrower (`StorageFeatures.SequenceIsRequired`): its schema has them only for a plain `int` or `long` id it can
  write, and not for a store whose only numeric ids are strong-typed or read-only; see the differences below.
- **Created like any other object of the store**: by `applyAllConfiguredChangesToDatabase()`, or at the first
  reservation where `AutoCreate` allows it; `assertDatabaseMatchesConfiguration()` covers both. A type nobody
  registered brings them at its first use.
- Marten's file starts with a byte order mark, which .NET drops when it reads the resource. The copy keeps the file
  as it is and the store drops the mark when it reads it.

### The name a sequence is stored under

`entity_name` is `sequenceName` when the type's settings name one, and otherwise **the document class's simple name**
(`Class.getSimpleName()`), which is what .NET's `Type.Name` is for the type of the same name. This is Marten's
`SequenceFactory.GetSequenceName`, and it is not the table's alias and not the full class name.

- **A JVM class named differently from its .NET twin sets `sequenceName`** to the .NET type's name (or both sides set
  the same one). Otherwise the two runtimes draw from two rows and issue the same ids.
- **Two document types with one simple name share a sequence**, as in Marten (`sales.Order` and `returns.Order`, or
  two nested classes called `Line`). Their ids never collide with each other, which is harmless; give one of them a
  `sequenceName` for sequences of their own. The settings of the type mapped first are the shared sequence's.
- **A strong-typed id's sequence is the document's**, not the id type's: `Sack` with a `SackNo` id draws from `Sack`.
- **One sequence per type, not per tenant.** Under conjoined tenancy two tenants draw from the same row, so an id the
  store assigned is unique across tenants. An id the application sets may still be stored once per tenant.
- **A hierarchy has one sequence**, the root's.

### The arithmetic

An id is `hi * maxLo + lo`, with `lo` running from 1 to `maxLo`. The first block of a new sequence is `hi` 0, so its
ids are 1 to `maxLo`; a store never issues 0. With the default `maxLo` of 1000 the second block is 1001 to 2000.

### The settings

`HiloSettings`, Marten's class of that name, with Marten's defaults:

| Setting | Default | |
|---|---|---|
| `maxLo` | 1000 | the ids in one block |
| `sequenceName` | none | the row's name, in place of the class's simple name |
| `maxAdvanceToNextHiAttempts` | 30 | how often the function is asked again when it answers no `hi` |

| Where | Marten | |
|---|---|---|
| `StoreOptions.Builder.hiloSequenceDefaults(h -> …)` | `Advanced.HiloSequenceDefaults` | for every sequence of the store; a second call goes on from the first |
| `@HiloSequence(maxLo = …, sequenceName = …)` on the class | `[HiloSequence]` | this type's |
| `document(type, m -> m.hiloSettings(h -> …))`, or `m.hiloSettings(settings)` | `MartenRegistry.HiloSettings(settings)` | this type's, in place of the annotation's as a whole; a second call on the same mapping goes on from the first |
| a policy (`forAllDocuments`, `documentPolicy`) | a policy setting `mapping.HiloSettings` | under the annotation and the mapping, and ignored for a type with no numeric id |

- **A type's own settings replace the store's as a whole**, as in Marten (`mapping.HiloSettings ??
  Advanced.HiloSequenceDefaults`): a type that sets only `sequenceName` has Marten's `maxLo` of 1000, not the
  store's.
- **Settings on a type whose id is not an `int` or a `long` are refused** (`InvalidDocumentException`) when the type
  itself carries them, as Marten refuses them.
- **Every store drawing from one sequence must use the same `maxLo`.** The row holds a `hi` and nothing else, so a
  store with `maxLo` 100 and one with 1000 read the same `hi` as two overlapping ranges. Nothing checks this, in
  Marten or here; the interop harness runs both sides on the same value.

### When a block is reserved

- **The first block of a sequence, by the calling thread**, at the `store`, `insert` or `nextId` call that needs the
  first id, never at `saveChanges()`. It is one round trip (counted on the wire):
  `select <schema>.mt_get_next_hi(?)` on a connection of its own from the store's data source, with autocommit on
  whatever the pool hands out. The other ids of the block cost nothing.
- **Every later block, ahead of time** (Marten's prefetch, marten#5862; the owner's decision, 2026-12-24). Each time
  a block is installed the store reserves the next one in the background, on a virtual thread named
  `marten-hilo-prefetch-<sequence>`, with the same statement on a connection of its own. When the block held is used
  up the prefetched one is swapped in with no round trip. At most one prefetch is in flight per sequence. This is
  the store's only background work, and it is on by default, as in Marten; there is no switch for it.
- **A caller never waits for the prefetch** (marten#5969). When a block is needed and the prefetched one has not
  arrived, failed or was never started, the calling thread reserves a block itself, at once, as for the first block.
- **A failed prefetch fails nothing.** It is counted, kept as the sequence's last prefetch failure, and told to the
  store's observer (`StoreObserver.sequencePrefetchFailed(sequenceName, failure)`, on the prefetch's thread); the
  next block is then reserved by the thread that needs it, and that reservation starts the next prefetch.
- **Outside the unit of work.** No reservation is part of the session's composite, of its transaction, or of a
  Spring transaction the session joined: it commits by itself, and another connection sees the row at once.
- **So a failed save does not give its ids back.** An id drawn for a document whose save failed, or whose session
  was closed without saving, is a gap in the sequence, as in Marten. Ids are unique and only rise within a store;
  they are not gapless, and two stores interleave whole blocks.
- **A store holds up to one block more than it is issuing from**, as a Marten store does. That block is a gap when
  the process ends, and when the calling thread's own reservation overtakes a prefetch still in flight: the
  prefetched block is then the lower one and is dropped, never issued behind a higher id.
- **A session that holds a transaction** (repeatable read or serializable, from its first read) reserves on a second
  connection for that one round trip. A pool of one connection cannot serve such a session and a reservation at
  once, and a store with a numeric id cannot run on one connection at all while its prefetch is in flight.
- **The data source must hand out connections of its own.** A transaction-aware proxy would run the reservation
  inside the caller's transaction and turning autocommit on would commit it; the store takes a plain `DataSource`,
  as every Spring mode here gives it. The prefetch runs on its own thread, so it is never bound to the caller's
  transaction.
- **Retries.** Marten's loop: the function is asked up to `maxAdvanceToNextHiAttempts` times while it answers a
  negative number, then `HiloSequenceAdvanceToNextHiAttemptsExceededException` with Marten's message. Marten 10.7's
  function never answers one; an older Marten's did when two callers overlapped. A failed connection is not retried,
  in Marten or here: the call that needed the id fails and has drawn nothing.
- **Thread-safe.** One thread installs a block at a time per sequence; the others wait for it.

### Closing the store

`DocumentStore.close()` ends the background work. The rule, which the store's other background work follows too
(the writes of a failed save's tombstones, #43, [events](EVENTS.md#tombstones): one list of the store's threads and
one deadline for all of them):

1. **No prefetch starts after it.** A prefetch's thread is started under the same lock `close()` takes, so none
   starts behind its back.
2. **The prefetches in flight are waited for**, all together for at most the store's command timeout. That is also
   the query timeout of a reservation, so a reservation whose query is stuck (behind a row lock, say) has been
   cancelled on the server by then.
3. **One still running after that is interrupted** and waited for as long again. The interrupt ends a wait for a
   pool's connection and closes the socket of a thread blocked on the network; the prefetch then fails like any
   other, and the observer is told.

So `close()` returns within twice the command timeout (ten seconds on the default), with no thread of the store's
running and no connection of the data source's in its hands; a block a prefetch reserved in the meantime is a gap.
It releases nothing else (the data source is the application's) and is safe to call twice. A closed store's
sessions go on working: a sequence then reserves each block on the calling thread. An application that never closes
its store loses nothing but the prefetched blocks; the threads are virtual and do not keep the JVM alive.

**The pool.** A prefetch takes one connection for one round trip and gives it back, and there is at most one per
sequence, so a store asks its pool for at most one connection more per numeric sequence than its callers do. A
caller holds no connection while it draws an id at read committed. Measured on a HikariCP pool of two connections:
twelve callers storing four documents at a time at blocks of three, 480 documents, with no caller timing out and
every connection back in the pool (`HiloPrefetchTests`).

**What the prefetch is worth depends on the block size.** In that run a block of three was used up before the
prefetch behind it landed, every time: 160 blocks were reserved by a caller, none came from a prefetch, and 65
prefetched blocks of the 66 started were overtaken and dropped, so 29% of the blocks reserved were gaps. That is
Marten's rule at work (a caller never waits for a prefetch in flight, marten#5969) on a block far smaller than the
default. With one caller every block after the first came from the prefetch (measured at blocks of three and
five). A sequence that sees bursts wants a `maxLo` larger than a burst; at the default of 1000 the prefetch has a
thousand ids' time to land *(inferred)*.

### `nextId`, for a document the store cannot write to

The store never copies a document to give it an id (the owner's rule, 2026-12-22), so a record, a Kotlin class with a
`val id`, or any type whose id member is read-only gets its number first:

| Call | |
|---|---|
| `session.nextId(Invoice.class)`, `session.nextId<Invoice>()` | the next id of the type's sequence as a `long`, for an `int` id too |
| `session.nextIntId(Label.class)`, `session.nextIntId<Label>()` | the same as an `int`; refused for a `long` id |

It draws from the same sequence as `store` does for a settable member, on any `DocumentSession`. A type whose id is
not a number is refused (`IllegalArgumentException`). Storing such a document with its id not set fails at the call
with `DocumentIdRequiredException`, whose message names the call to make.

### Resetting the floor

`store.advanced.resetHiloSequenceFloor(type, floor)`, Marten's `Advanced.ResetHiloSequenceFloor<T>(floor)`: for
after documents were loaded with ids of their own, so that the sequence starts above them.

- It reserves once (which makes the row), sets `hi_value` to `ceil(floor / maxLo)`, and reserves again: the store
  then holds the block after that page. With `maxLo` 1000 and a floor of 2500 the row reads 4 and the next id is
  4001; ids up to the end of the floor's own page are skipped.
- **A block this store had prefetched below the floor is dropped**, and the block after the new floor's page is
  prefetched in its place, as in Marten.
- **Another store sees it at its next reservation.** A store, on this JVM or in a .NET process, goes on with the
  block it holds, then with the block it had already prefetched, and draws above the floor after that.
- **A floor below what the sequence reached moves it back**, as in Marten: the row is set, whatever it held.

### Emptying the store

- `deleteAllDocuments()` truncates `mt_hilo` with the document tables, as Marten's does, so every sequence starts
  again at 1. This store forgets the block it holds and the one it prefetched at once, and waits for a prefetch in
  flight before it empties the table, so that none puts a row back behind the truncate. Marten goes on with the
  blocks it holds and starts again at its next reservation, which can hand an id of those blocks out a second time;
  another store over the same schema, .NET or JVM, is in that position here too.
- `completelyRemoveAll()` drops the table and the function with everything else, and `resetSchemaExistenceChecks`
  forgets the blocks, held and prefetched, as Marten's `ResetSchemaExistenceChecks` resets its sequences.
- `deleteDocumentsByType` and `completelyRemove(type)` leave `mt_hilo` alone, as in Marten: the type's ids go on.
  After `completelyRemove(type)` they go on from a new block, because that cleaner resets the store's schema
  checks so that the table is created again, and the block held and the one prefetched go with them: a gap, never
  a repeat (measured: 1 before, 2001 after, at blocks of 1000).

### With a .NET store on the same schema

Measured by `NumericIdInteropTests` against Marten 10.7.0, on PostgreSQL latest and 15:

- **No id twice.** A JVM store and two .NET stores stored new documents with unassigned ids in turn: `int` ids,
  `long` ids in blocks of five under a sequence name, and strong-typed `int` ids. Every block was drawn by one store
  only, and each side loaded the other's documents by id.
- **The same rows.** `mt_hilo.entity_name` holds the same names in a schema only .NET wrote to and in one only the
  JVM store wrote to, and a .NET store with `AutoCreate.None` draws from the rows the JVM store made, in a schema
  the JVM store created.
- **A floor reset is seen at the next reservation.** After .NET's `ResetHiloSequenceFloor` the JVM store used up
  the block it held and the one it had prefetched before the reset, and then issued ids above the floor; after the
  JVM store's, a .NET store started afterwards issued ids above it.
- **Both sides ran on the same `maxLo`**, which nothing checks.
- **Each store holds a block more than it uses.** Both runtimes prefetch, so a store that draws one id has reserved
  two blocks, and a short-lived process leaves its second one unused. In the measured run the `int` sequence's row
  ended at `hi_value` 5, six blocks for ten documents: the JVM store issued 1 to 5 from block 0 and held block 1,
  and each of the two .NET processes issued from one block (2001 to 2004, then 4001) and had reserved the next.

### Where the JVM differs from Marten 10.7.0 (numeric ids)

| | Marten | JVM |
|---|---|---|
| Prefetch | reserves the next block in the background each time one is installed (marten#5862), on the thread pool; its synchronous path uses that block only if it has already arrived (marten#5969), and its asynchronous path waits for one in flight | the same, on a virtual thread per prefetch. There is one path, the blocking one, which never waits for a prefetch; Marten's rules for a synchronous and an asynchronous advance that overlap have nothing to apply to, because one lock orders every advance |
| A failed prefetch | counted and logged (`ILogger`), kept as `LastPrefetchFailure` | counted, kept, and told to `StoreObserver.sequencePrefetchFailed` |
| Closing the store with a prefetch in flight | nothing waits for it; `WaitForPrefetchAsync` is there "for tests and orderly shutdown" | `close()` stops new prefetches, waits for the ones in flight for at most the command timeout, then interrupts what is left: see "Closing the store" |
| A switch to turn the prefetch off | none | none |
| `deleteAllDocuments()` with a prefetch in flight | not waited for: its row can come back behind the truncate | waited for first |
| A read-only id member left at zero | no id strategy: the document is stored with id 0 | `DocumentIdRequiredException` at the call, naming `nextId` |
| `mt_hilo` for a type whose numeric id is read-only | not in the schema (`NoOpIdGeneration` is not numeric) | defined, because `nextId` draws from it |
| `mt_hilo` for a strong-typed numeric id | not in the schema either (`ValueTypeIdGeneration` is not numeric), although the id is assigned from a sequence: Marten creates the objects at the first id where `AutoCreate` allows it. Measured: a .NET store with `AutoCreate.None`, in a schema it created for a strong-typed `long` id and no plain numeric id, fails its first `Store` with `42883: function mt_get_next_hi(text) does not exist` | defined for every numeric id. So a JVM store whose only numeric ids are strong-typed or read-only has two objects a .NET store with the same types has not, and Marten's migration against the JVM store's schema is still empty (`NumericIdInteropTests`) |
| `nextId` on the session | none; the sequences are on the database (`IMartenDatabase.Sequences`) | `nextId`, `nextIntId` |
| An `int` id whose sequence has passed 2,147,483,647 | `(int)` wraps round | `IllegalStateException`: the member must become a `long` |
| The store's own blocks after `deleteAllDocuments()` | kept until used up, the prefetched one too | forgotten at once |
| An `int` for a `long` id | widened by `Load`, `LoadMany` and `CheckExists` | widened by every call that takes an id |

## What is measured

| Check | Where | |
|---|---|---|
| Schema parity both ways, on ten shapes (since #42 the two index shapes, with eight more document tables and their 51 indexes), PostgreSQL latest and 15 | `interop`, `SchemaParityTests` | every shape's .NET schema holds fifteen document tables (default, numeric revisions, conjoined with a string id, conjoined with numeric revisions, since #36 a strong-typed id around a Guid and a day id in a `date` column, and since #37 a Guid version in a member, an `integer` revision in a member, soft delete with the index on `mt_deleted_at`, the tracking metadata with headers and `mt_created_at`, a hierarchy with a nested sub-class, soft delete under conjoined tenancy, a table with no informational column, one table with every feature that adds a column, and since #39 the document the patch operations run on), and the JVM store maps the same fifteen types; the eighth shape, `numeric-ids` (#38), adds three with numeric ids and with them `mt_hilo` and `mt_get_next_hi`: weasel's diff is empty in both directions, .NET created nothing the store does not define, and .NET's own migration finds nothing to change in a schema the JVM created |
| Documents both ways | `interop`, `DocumentInteropTests` | .NET Marten 10.7.0 loads what the JVM stored and the JVM loads what .NET stored, for all four shapes; each side writes over the other's numeric revision (JVM 1 and 2, .NET 3, JVM 4); a conjoined document is seen in its tenant only |
| The features of #37 both ways | `interop`, `DocumentFeaturesInteropTests` | against .NET Marten 10.7.0, on PostgreSQL latest and 15, in one schema .NET created: a Guid version (each side reads the other's into its member and updates at it; a stale one is `ConcurrencyException` on both); numeric revisions in an `int` member and with none (`updateRevision` / `UpdateRevision` by one side is the revision the other reads, one that is not higher is refused on both, the `try` form changes nothing); soft delete (each side loads the row the other marked, a store by either brings it back, a hard delete removes it); the metadata columns (the session's correlation id, causation id, user name and headers, and both timestamps, read by the other side into members and `metadataFor` / `MetadataForAsync`; the four tracking columns equal as text whichever side wrote); a hierarchy (a truck, a bus, a nested trailer and the root stored by one side are loaded as their own class by the other, with the same `mt_doc_type`); the same id under two tenants, deleted one tenant at a time |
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
| The compliance suites (#37) | `:marten:test`, `net.jasperfx.marten.compliance` | `NumericRevisionCompliance` (9 facts), `GuidOptimisticConcurrencyCompliance` (10), seven facts of `DocumentConjoinedTenancyCompliance`, one of `SoftDeleteCompliance`, three of `DocumentMetadataCompliance` and seven of `DocumentHierarchyCompliance`, each in its own schema; the rest of those suites read through a query or the store diagnostics, and the ledger names the node for each |
| Metadata (#37) | `:marten:test`, `DocumentMetadataTests` | the mapping with no database (Marten 10's defaults, a member turning its column on, the refusals); on real tables the column types and defaults, the session's values in the columns, on the members and in the JSON, a load into settable and read-only members, a session with no value, `metadataFor` in one round trip counted on the wire, per tenant, with the numeric revision, and created-at standing still while last-modified moves |
| Soft delete (#37) | `:marten:test`, `DocumentSoftDeleteTests` | the columns and Marten's index names, the partial index as PostgreSQL reports it; delete by id and by document, the instance marked at the call, a second delete keeping the first time, a store and an update bringing the row back, `checkExists`, an immutable type, per tenant, the identity map, `hardDelete` both ways, and a soft delete and a store in one composite |
| Hierarchies (#37) | `:marten:test`, `DocumentHierarchyTests` | the mapping with no database (aliases, a sealed type, an abstract type, the refusals); on a real table `mt_doc_type` and `mt_dotnet_type` per class, the class read back, a sibling's id giving null through `load`, `loadMany` and a batch, one identity map answering for the whole hierarchy with no round trip, one Guid version per id under conjoined tenancy, an unregistered sub-class refused, and the cleaner deleting one class |
| The Java path of #37 | `:marten-javac-it:test`, `PlainJavaVersioningTests`, `PlainJavaMetadataTests` | javac only: `@Version` on a record component, a bean's field and by name, the versioned calls, a session with its checks off; metadata annotations on a bean's fields and on record components, `@SoftDeleted` and `softDeleted()`, `hardDelete`, `metadataFor`, a sealed interface and its records in one table, and the two policies |
| Numeric ids with .NET on one schema (#38) | `interop`, `NumericIdInteropTests` | against .NET Marten 10.7.0, on PostgreSQL latest and 15, see "With a .NET store on the same schema" above: interleaved new documents with no id twice and no block shared; the same `entity_name` rows whichever runtime made them; a floor reset each way; and, on a shape of its own, the two objects the JVM store defines for a strong-typed or read-only numeric id where Marten's schema has none. The eighth parity shape, `numeric-ids`, holds an `int` id, a `long` id with `[HiloSequence]` and a strong-typed `int` id: 57 objects, `mt_hilo` and `mt_get_next_hi` among them, with no difference either way |
| Numeric ids (#38) | `:marten:test`, `DocumentNumericIdTests` | the mapping and the settings with no database (the `integer` and `bigint` columns, the defaults, a type's settings replacing the store's whole, the mapping over the annotation over a policy, the refusals, `mt_hilo` and `mt_get_next_hi` only with a numeric id, the function's source as Marten 10.7.0 ships it); on real tables an id assigned at the call from 1, a set id kept, a negative plain id replaced, a wrapped id assigned only at zero or null, value-class ids, the read-only member's refusal and its message, `nextId` and `nextIntId`; every session call by an int and a long id, an `Integer` taken for a `long` id and the refusal of the reverse; a version and a revision beside a numeric id; one sequence for two tenants and for a hierarchy; a used-up block replaced by the prefetched one with no round trip by the caller (counted on the wire for its thread) and no id skipped; a floor reset (floor 2500 at blocks of 1000 gives 4001; floor 6 at blocks of 3 gives 10); two stores on one schema issuing 1 to 3 and 4 from the first store's two blocks and 7 to 9 from the second's; 320 distinct ids from two stores on virtual threads; `deleteAllDocuments()` starting again at 1; an int id past its range refused |
| The sequences against the schema (#38) | `:marten:test`, `HiloSequenceTests` | a schema of its own per test: no `mt_hilo` without a numeric id; the table and the function created with the schema, and at first use of a type nobody registered; the cleaners; a reservation committed on a pool that hands out connections with autocommit off; a serializable session reserving on another connection, and closing it keeping the gap; the attempts running out against a function that answers -1, for the prefetch (which fails nothing) and then for the caller; and on a closed store over ONE connection a reservation in one round trip and none for the rest of the block, counted on the wire |
| The prefetch (#38) | `:marten:test`, `HiloPrefetchTests` | Marten's `hilo_prefetch_tests` under their names, on sequences of their own with the prefetch's connection held back or failed by the test's data source: the prefetched block replacing a used-up one with no synchronous fetch; the fallback when it has not landed, with one prefetch in flight however many fallbacks ran; an overtaken prefetch dropped, never issued out of order; the calling thread never waiting (under a second with the prefetch held); the caller's reservation and a prefetch both waiting for a row another transaction holds, at one attempt each, and neither failing; a failing prefetch falling back five times in ten ids, told to the observer each time, and taking over again when the database is back; a floor reset dropping the block prefetched below it; 2,000 distinct ids from eight callers; 200 documents from eight sessions. The JVM's own: the thread is virtual and named for the sequence; no id at or below a floor once `setFloor` has returned, under four callers; `close()` waiting for a prefetch in flight and starting no other; `close()` interrupting a prefetch that waits for a connection past the command timeout, with no thread left and the closed store still issuing ids; `close()` returning while a reservation is stuck behind a row lock, with no statement left on the server; and a pool of two connections under twelve callers crossing block boundaries. Not ported: `the_async_path_waits_for_the_prefetch_instead_of_fetching_again` (there is no asynchronous path) |
| The compliance facts of #38 | `:marten:test`, `net.jasperfx.marten.compliance` | the seven facts #36 deferred: three of `DocumentIdentityAssignmentCompliance` (an int and a long id at zero assigned, sequential ids) and four of `StrongTypedDocumentIdCompliance` (an int-backed and a long-backed id at default assigned, an assigned one kept, the wrong id type refused), and that suite's other seven facts now run over int and long ids too, so it has no partial marker left |
| The Java path of #38 | `:marten-javac-it:test`, `PlainJavaNumericIdTests` | javac only: `@HiloSequence` and the mapping's settings, a bean's and a wrapped id assigned, `nextId` and `nextIntId` for records, an `Integer` for a `long` id, and a floor reset through `getAdvanced()` |
| Patching (#39) | `:marten:test`, `interop`, `:marten-javac-it:test` | see [PATCHING.md](PATCHING.md): 51 facts of `PatchingCompliance`, `DocumentPatchingTests`, `PlainJavaPatchingTests`, and 44 patches both ways against .NET Marten 10.7.0 in `PatchingInteropTests` |
| Raw SQL that reads (#41) | `:marten:test`, `:weasel:test`, `interop`, `:marten-javac-it:test` | see [RAW_SQL.md](RAW_SQL.md): `DocumentRawSqlTests` (38 of Marten's 42 tests by name, on lightweight and identity-map sessions, and the JVM's own), `CallerSqlTests` (the placeholder scanner and the readers of a `row(…)` value), `PlainJavaRawSqlTests`, and the same queries both ways against .NET Marten 10.7.0 in `RawSqlInteropTests` |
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
caller names is `updateRevision` (#37), and the interop harness runs that row both ways
(`DocumentFeaturesInteropTests`).

## Bulk insert (#40)

`store.bulkInsert(documents[, mode[, batchSize]])` loads many documents through `COPY`, outside any session, with
the rows `store` writes: [BULK_INSERT.md](BULK_INSERT.md).

## Raw SQL that reads (#41)

`session.query(type, sql, values…)` reads documents picked by a `where` the application wrote, or the rows of a whole
select; `session.advancedSql` reads scalars, documents and rows of up to three values, also one row at a time; and
`nextSequenceValue` draws from a sequence. Every value is bound. The store adds no tenant, soft-delete or class
filter to such a query: [RAW_SQL.md](RAW_SQL.md).

## Left for the next document issues

Queries, and with them the soft-delete filters, delete and undo-delete by a predicate, a query narrowed to a
sub-class, a patch by a where clause and a patched list element named by a predicate ([PATCHING.md](PATCHING.md));
the search indexes (#42's last push; indexes, duplicated fields and foreign keys are in
[INDEXES.md](INDEXES.md)); partitioning (by `mt_deleted`,
by tenant);
SQL fragments inside a typed query; `UseVersionFromMatchingStream`. None of them changes a column of the table above: each adds columns
or statements.
