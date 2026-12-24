# Bulk insert: many documents through `COPY` (#40)

A bulk insert loads documents into their tables through PostgreSQL's `COPY`, outside any session. It is the way to
load initial data, a migration's output or a test's fixtures: thousands of rows in a few round trips, where a session
sends one statement for each document.

The reference is Marten 10.7.0 (`src/Marten/Storage/BulkInsertion.cs`, `Internal/CodeGeneration/ClosedShapeBulkLoader.cs`,
`Schema/BulkLoading/`) and its tests (`DocumentDbTests/Writing/bulk_loading.cs`, the bug tests beside it, and
CoreTests' `closed_shape_bulk_loader_tests`). The statements are Marten's; the places where the JVM's rule is its
own are under "Where the JVM differs".

```java
store.bulkInsert(orders);                                               // inserts only, 1,000 documents a COPY
store.bulkInsert(orders, BulkInsertMode.IGNORE_DUPLICATES);
store.bulkInsert(orders, BulkInsertMode.OVERWRITE_EXISTING, 5_000);     // 5,000 documents a COPY
store.bulkInsert("tenant-a", orders, BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES);
store.bulkInsert(List.of(order, customer, invoice));                    // any mix of types
```

Kotlin has the same calls, with the mode and the batch size as named arguments.

## The calls

`DocumentStore.bulkInsert(documents[, mode[, batchSize]])` and `bulkInsert(tenantId, documents[, mode[, batchSize]])`.

| JVM | Marten |
|---|---|
| `bulkInsert(documents, mode, batchSize)` | `BulkInsertAsync<T>(documents, mode, batchSize)` and `BulkInsertDocumentsAsync(documents, mode, batchSize)` |
| `bulkInsert(tenantId, documents, mode, batchSize)` | `BulkInsertAsync<T>(tenantId, …)` and `BulkInsertDocumentsAsync(tenantId, …)` |
| not ported | `BulkInsertEnlistTransactionAsync` (the owner's decision: the enlist-in-a-transaction forms are not ported) |
| not here | `BulkInsertEventsAsync`, `BulkInsertEventStreamAsync` (bulk event import is its own work) |

**One name.** Marten has two: `BulkInsertAsync<T>` for a list of one type and `BulkInsertDocumentsAsync` for a list of
objects, which it groups by their class. The JVM has one, because a Java or Kotlin collection of one type is also a
collection of objects: `bulkInsert` takes any mix of types and groups the documents by the table each goes to, as
`store` picks each document's mapping from its runtime class. Marten's `BulkInsertDocumentsAsync` is this same call.

- **`documents`** is any collection. A null among them is skipped, as Marten's `BulkInsertDocumentsAsync` skips it.
  An empty collection, or one of nulls only, does nothing and opens no connection.
- **`mode`** is a `BulkInsertMode`, below. The default is `INSERTS_ONLY`.
- **`batchSize`** is how many documents one `COPY` carries: 1,000 by default
  (`DocumentStore.DEFAULT_BULK_INSERT_BATCH_SIZE`), as in Marten. Below 1 it is refused with
  `IllegalArgumentException` before anything is read. It bounds neither the transaction nor what a failure undoes.
- **`tenantId`** is stored with each row of a table with conjoined tenancy; any other table ignores it. The form
  without it writes the default tenant, and is refused like a session for the default tenant where the store has
  default-tenant usage off.

## The four modes

`BulkInsertMode`, with Marten's four, under the JVM's names for the constants:

| Mode | Marten | A document whose id is already stored |
|---|---|---|
| `INSERTS_ONLY` | `InsertsOnly` | fails the call with `DocumentAlreadyExistsException`, and nothing is written |
| `IGNORE_DUPLICATES` | `IgnoreDuplicates` | is left out; the stored document stays as it is |
| `OVERWRITE_EXISTING` | `OverwriteExisting` | replaces the stored document |
| `OVERWRITE_IF_VERSION_MATCHES` | `OverwriteIfVersionMatches` | replaces the stored document only if the stored version is the one the document carries in its version member; otherwise the stored document stays, **without an error** |

On a table with conjoined tenancy "stored" means stored for the call's tenant: the same id under another tenant is
another document, in every mode.

**Overwrite if the version matches** reads the version each document expects from its own version member (`@Version`,
`versionMember`), before anything is written: a Guid for a type with a Guid version, a number for a type with numeric
revisions.

- A document whose expected version is the stored one is written over the stored document.
- A document whose expected version is another one is skipped. There is no `ConcurrencyException` and nothing says
  which documents were skipped: this is Marten's behaviour, kept. Load the documents afterwards to learn what stands.
- A document that expects nothing (no version member, an empty Guid, a revision of 0 or less) overwrites nothing. It
  is inserted when its id is new.
- A type with no version column at all (`disableInformationalFields`) is loaded as `OVERWRITE_EXISTING`, as in Marten.

**The same id twice in one call:** inserts-only fails (`DocumentAlreadyExistsException`); ignore-duplicates keeps the
first of the two; overwrite-existing fails with PostgreSQL's 21000, "ON CONFLICT DO UPDATE command cannot affect row
a second time", as a `CommandException`. Marten behaves the same: the statements are its own.

## The row

A bulk-written row is the row `store` writes for the same document in a session with no correlation id, causation
id, user name or headers, apart from the version value and the time:

| Column | A bulk insert writes |
|---|---|
| `tenant_id` (conjoined) | the call's tenant |
| `id` | the document's id, assigned first when it had none (below) |
| `data` | the document's JSON, by the store's serializer |
| `mt_dotnet_type` | the document's class name |
| `mt_doc_type` (a hierarchy) | the alias of the document's class |
| `mt_version` | a new Guid, or **revision 1** for a type with numeric revisions |
| `mt_last_modified` | the server's `transaction_timestamp()`: one value for the whole call |
| `mt_created_at` | the same, for a new row; an overwrite leaves it |
| `correlation_id`, `causation_id`, `last_modified_by`, `headers` | null: no session takes part |
| `mt_deleted`, `mt_deleted_at` | not deleted. An overwrite brings a soft-deleted document back, as `store` does |

- **The members a session fills** (`@CorrelationIdMetadata`, `@CausationIdMetadata`, `@LastModifiedByMetadata`,
  `@HeadersMetadata`) are emptied on the document before it is serialized, as `store` empties them in a session that
  has no value, so the JSON and the columns say the same.
- **Revision 1 on every row,** an overwritten one included: Marten's bulk insert writes 1 whatever revision is
  stored (measured, below), and the JVM keeps that. A document at revision 5 that a bulk insert overwrites is at
  revision 1 afterwards. Use a session where the revision must go on counting.
- **The version member.** After the commit a settable version member holds what the call wrote: the Guid version for
  a type with optimistic concurrency, 1 for a type with numeric revisions. As in Marten the member is set on every
  document of the call, so in `IGNORE_DUPLICATES` and `OVERWRITE_IF_VERSION_MATCHES` a document that was skipped
  carries a version that is not the stored one. A call that fails leaves the member alone.

### Ids

A settable id that is not set gets one before anything is written, by the rule of `store`, **in every mode** and for
every id kind the store assigns: a `UUID`, an `int` or a `long` through HiLo, bare, wrapped or a value class. The
numbers come from the same sequences a session draws from. An immutable document with no id is refused as `store`
refuses it (`DocumentIdRequiredException`, with the same message), before a connection is taken. An id the caller
gave is kept.

The documents keep the ids they were given when the call fails, as after a `store` whose save fails.

### The table

A type the store has not seen gets its mapping and its table at the call, under the store's AutoCreate rule, before
the copy's connection is taken (Marten's `EnsureStorageExists`). Under `AutoCreate.NONE` a missing table fails the
call with the server's error. A sub-class nobody registered is refused as `store` refuses it
(`InvalidDocumentException`).

## The statements

For a type `Order` in the schema `public`, with the default metadata:

**Inserts only** copies straight into the document table, one `COPY` for each batch:

```sql
COPY public.mt_doc_order (id, data, "mt_dotnet_type", "mt_version") FROM STDIN BINARY
```

**The other three** copy into a temporary table and move the rows from it in one statement:

```sql
create temporary table mt_doc_order_temp on commit drop as select * from public.mt_doc_order limit 0;
alter table mt_doc_order_temp add column "mt_expected_version" uuid

COPY mt_doc_order_temp (id, data, "mt_dotnet_type", "mt_version", "mt_expected_version") FROM STDIN BINARY   -- each batch

-- ignore duplicates
insert into public.mt_doc_order (id, data, "mt_dotnet_type", "mt_version")
  (select id, data, "mt_dotnet_type", "mt_version" from mt_doc_order_temp) on conflict (id) do nothing;
drop table mt_doc_order_temp

-- overwrite existing
insert into public.mt_doc_order (…) (select … from mt_doc_order_temp) on conflict (id) do update
  set data = excluded.data, "mt_dotnet_type" = excluded."mt_dotnet_type", "mt_version" = excluded."mt_version",
      "mt_last_modified" = transaction_timestamp();
drop table mt_doc_order_temp

-- overwrite if the version matches
update public.mt_doc_order as target set data = source.data, "mt_dotnet_type" = source."mt_dotnet_type",
    "mt_version" = source."mt_version", "mt_last_modified" = transaction_timestamp()
  from mt_doc_order_temp as source where source.id = target.id and target.mt_version = source.mt_expected_version;
insert into public.mt_doc_order (…) (select … from mt_doc_order_temp) on conflict (id) do nothing;
drop table mt_doc_order_temp
```

A conjoined table has `tenant_id` first in the column list and in the key (`on conflict (tenant_id, id)`, and
`source.tenant_id = target.tenant_id`); a hierarchy has `mt_doc_type`; `mt_expected_version` is `bigint` for a type
with numeric revisions, and is not there for a type with no version column. An overwrite also sets the session
columns to null and the soft-delete columns to "not deleted" where the table has them.

So a call in inserts-only mode is one round trip for each batch, and a call in another mode two more for each table.

- **Names and values.** Every statement is written once for the mapping, by `SqlText`, from the mapping's table name
  and literals (#1). No value becomes SQL: the rows travel as copy data, the way a bound parameter travels.
- **The temporary table** is named `<table>_temp`, as in Marten, cut on a character boundary where the table's name
  is so long that PostgreSQL would truncate it to the table's own name.

## The transaction

Marten's rule, kept: **one connection, one transaction for the whole call**, at read committed. Every batch and, for
a mixed collection, every table is inside it. Any failure rolls all of it back, so a call that fails leaves nothing
in the database, whichever batch or table it failed in.

- **Attempted once.** A bulk insert is outside the store's retries, as in Marten. A transient failure fails the call;
  the caller may run it again, because nothing was left behind.
- **Refused inside a Spring-managed transaction** on the same data source (`AmbientTransactionException`), like a
  session's save in owned mode: the copy would commit on a second connection, independently of the caller's
  transaction.
- **No session.** No listener is called, nothing reaches an identity map or a session's version tracker, and no
  storage operation can be queued beside it. A session that loaded one of the documents earlier still holds what it
  loaded.
- **The connection** comes from the store's data source and goes back to it, committed or rolled back, with no
  temporary table left on it: the table is dropped when its rows are moved, and `on commit drop` covers the rest.
  The connection must be pgJDBC's or unwrap to it, which a pool's does.
- **Failures.** A stored id in inserts-only mode is `DocumentAlreadyExistsException`, naming the type and never the
  id (the server's message, which holds it, is the cause). Any other failure of the driver is a `CommandException`
  with the statement that was running, as from a session.

## The time limit

The store's command timeout (`StoreOptions.commandTimeout`, 5 seconds by default) is the driver's timer on a
statement. In a bulk insert it bounds **the statements around the copies**: the one that creates the temporary table
and the one that moves its rows.

- **It does not bound a `COPY`.** pgJDBC runs a copy through its `CopyManager`, which takes no query timeout, and a
  statement's timer does not cover it. A copy that waits, for a lock on the table or on a server that has stopped
  reading, waits past the command timeout. `the_command_timeout_does_not_bound_a_copy` pins this: a copy behind a
  table lock was still waiting at four times the timeout, and went through when the lock was released.
- **What does bound a copy that hangs:** the connection's socket timeout (pgJDBC's `socketTimeout`), if the
  application's data source sets one, or a server setting for the role or the database (`statement_timeout`,
  `lock_timeout`, `idle_in_transaction_session_timeout`). With none of them, nothing does.
- **The move is one statement over every row of the call** in the three modes that go through the temporary table.
  For a large call it can take longer than the default 5 seconds, and it is then cancelled and the call fails with
  nothing written. Give the store a command timeout that fits its largest bulk insert, or load in several calls.

## What the application sees

The store's observer (`StoreObserver.executing(sql)`) and the SQL logger at debug level are handed each statement
before it is sent: the `COPY` statement of each batch and, in the modes that go through the temporary table, the two
statements around them. None holds a value. No command is reported started, flushed, committed or failed, and no
`CommandKind` was added: a bulk insert is not a session's command.

*For the Micrometer node:* a metric for bulk inserts (documents and batches per call, the time of a call) would need
a callback of its own on `StoreObserver`. It was left out here on purpose and is listed below.

## The `COPY` format: binary

Binary, chosen by a measurement (`CopyFormatExperiment` in `spikes`, a timed test, not JMH; it writes
`build/spike-results/copy-format.md`). 200,000 documents of 705 bytes of JSON on average, a `COPY` for every 1,000 in
one transaction, the median of 7 measured rounds after one unmeasured, PostgreSQL 18.7 on the Compose database,
through pgJDBC's `CopyManager`:

| Format | Load, ms | Documents a second | Encoding alone, ms | Bytes sent | Bytes a document |
|---|---|---|---|---|---|
| binary | 1,563 | 127,974 | 255 | 157,245,696 | 786 |
| text | 1,655 | 120,848 | 340 | 165,443,980 | 827 |

Every round, in order: binary 1792, 1818, 1525, 1563, 1559, 1651, 1553 ms; text 1928, 1642, 1683, 1633, 1655, 1678,
1651 ms. Both formats left the same 200,000 rows (the count, and an md5 over `id`, `data`, `mt_dotnet_type` and
`mt_version`). The same documents through sessions (`store`, a `saveChanges()` for every 1,000), once: 6,899 ms,
28,990 documents a second.

- Binary is about 6% faster on the median and sends 5% fewer bytes; encoding alone is a quarter cheaper. The rounds
  overlap, so the gain is small: the server's work on `jsonb` and the table dominates in both. *(inferred)* The text
  form is larger because each `uuid` travels as 36 characters where binary sends 16 bytes, and slower to encode
  because every JSON must be scanned for the characters the text format escapes.
- Binary needs no escaping at all, so there is no escaping rule to get wrong for a value that holds a tab, a
  backslash or `\.`. That, and that Marten copies in binary too, decided it together with the figures.
- Either format is more than four times a session's rate.

`BinaryCopy` in `weasel` is the writer: the JVM's counterpart of Npgsql's `NpgsqlBinaryImporter`, over pgJDBC's
`CopyManager`. It writes each value in the binary form of its column's type (a `uuid`, an `integer`, a `bigint`, a
`boolean`, a `date`, text as UTF-8, a `jsonb` as its version byte and the JSON text), buffers the rows and sends them
in pieces of about 64 KB, so a call holds no more than that and its largest document in memory however many rows it
carries.

## With a .NET store on the same schema

`BulkInsertInteropTests` runs both ways against released Marten 10.7.0, on PostgreSQL latest and 15, in a schema
.NET created (the console's `bulk-calls` command):

- **Each mode, both ways,** on a plain table, a conjoined table with a string id, a hierarchy and a soft-deleted
  type: the JVM copies four documents and .NET four, in two `COPY`s each, and each side loads all eight. Then both
  sides copy the same stored ids again in the mode, and the outcome is the mode's on both: refused, ignored,
  overwritten, or decided by the version.
- **The row.** A row the JVM copies and one .NET copies have the same columns, apart from the id, the version, the
  two times and `mt_dotnet_type`, on six tables, and the same JSON on five (the sixth is the document that carries a
  correlation id, below).
- **Overwrite if the version matches,** on a Guid version and on a numeric revision: each side overwrites at the
  version the other wrote and skips at another, without an error.
- **Soft delete:** an overwrite by either side brings back a document the other deleted.
- **Numeric ids:** documents the JVM and .NET copy with no id draw from the one `mt_hilo` row, with no id twice.
- **The schema** is unchanged afterwards for both sides: .NET's `assert-schema` and the JVM's
  `assertDatabaseMatchesConfiguration()` find no difference, and no `_temp` table is left.

### Measured against Marten 10.7.0

Each is asserted by `BulkInsertInteropTests` and written to `build/spike-results/interop-documents.md`.

1. **An unassigned Guid id.** Marten assigns one in `InsertsOnly`. In `IgnoreDuplicates`, `OverwriteExisting` and
   `OverwriteIfVersionMatches` the document keeps the empty id and one row is stored under
   `00000000-0000-0000-0000-000000000000`; a second such document is then a duplicate of the first. (The loader
   assigns the id in the method that writes a row of the document table, and the temporary-table modes go through
   another method.) The JVM assigns in every mode.
2. **An overwrite of a higher revision.** A document at revision 3, overwritten in `OverwriteExisting`, is at
   revision 1 afterwards, written by Marten or by the JVM, and .NET then loads it with `IRevisioned.Version` 1.
3. **A mixed list with two classes of one hierarchy.** `BulkInsertDocumentsAsync` with a truck and a bus (two
   sub-classes of one mapped root) in `IgnoreDuplicates` fails with SQLSTATE 42P07 and stores neither: Marten groups
   the list by class, and the second group creates the temporary table of the same document table again. In
   `InsertsOnly`, which has no temporary table, both are stored. The JVM groups by table and copies them together in
   every mode.
4. **The members a session fills.** A document that carries a correlation id in its member: both sides leave the
   `correlation_id` column null. Marten's JSON keeps the value the document carried; the JVM's holds null, as after a
   `store` in a session with no correlation id.

## Where the JVM differs from Marten 10.7.0

| | Marten | JVM |
|---|---|---|
| The call | `BulkInsertAsync<T>` and `BulkInsertDocumentsAsync` | one `bulkInsert`, which groups any mix of types by table |
| An unassigned id | assigned in inserts-only mode only; in the other three the document goes in under the empty id (measured, above) | assigned in every mode, by the rule of `store` |
| `mt_last_modified` | the client's clock, read for each row | the server's transaction time, one value for the call, the rule of `store` |
| The members a session fills | serialized as the document carries them, so the JSON can hold a correlation id the column does not (measured, above) | emptied before the document is serialized, as `store` does |
| A mixed list with two classes of one hierarchy, in a temporary-table mode | fails with 42P07 and stores nothing (measured, above) | one table, one temporary table: copied together |
| The temporary table | left to Npgsql's reset of a pooled connection | `on commit drop`, and dropped when its rows are moved: a JDBC pool does not reset a connection |
| Overwrite existing | the upsert, then the insert of ignore-duplicates again | the upsert only: after it every row of the temporary table is stored |
| The version member | written while the row is written | written after the commit, as a session's save does; a failed call leaves it alone |
| An exact multiple of the batch size | sends one more, empty `COPY` | sends none |
| A batch size below 1 | not checked | `IllegalArgumentException` |
| A stored id in inserts-only mode | Npgsql's `PostgresException` with SQLSTATE 23505, as the driver raised it (measured) | `DocumentAlreadyExistsException`, naming the type |
| Enlisting in a transaction | `BulkInsertEnlistTransactionAsync` | not ported |
| Duplicated fields | copied, converted by Npgsql to the column's type | copied in every mode (#42, [INDEXES.md](INDEXES.md)): binary copy data converts nothing, so a column type the store has no writer for (one named by `pgType`, such as `citext`) is refused at the call, naming the member |
| Partitioned tables | the conflict key follows the partition key | the JVM has no partitioning yet |
| Row-level security | sets the tenant for the connection where the store uses it | the JVM has no row-level security yet; when it has, a bulk insert must set the tenant on its connection too |

## Choices for the maintainer

The first four differ from Marten on purpose and can be overruled; each is one small change.

1. **One name,** `bulkInsert`, for Marten's `BulkInsertAsync<T>` and `BulkInsertDocumentsAsync`. A second name would
   be an alias.
2. **Ids are assigned in every mode.** Marten's behaviour in the three temporary-table modes stores a document under
   the empty id, which reads as an oversight more than a rule.
3. **`mt_last_modified` is the server's time,** as for `store`. Marten's bulk insert writes the client's clock.
4. **The members a session fills are emptied before the document is serialized,** as `store` empties them. Marten's
   bulk insert leaves in the JSON what the document carried.
5. **The command timeout and the move statement.** The move of the temporary table's rows is one statement over all
   of them, under the store's command timeout (5 seconds by default), so a large call in a temporary-table mode needs
   a longer timeout. The alternative is to send `set local statement_timeout` for the call, which costs a round trip
   and makes the limit the server's; it was not done.
6. **Overwrite-if-the-version-matches skips silently,** as in Marten. Reporting the skipped ids would be new API.
7. **Revision 1 on an overwritten row,** as in Marten.
8. **No metric of its own** (`executing(sql)` only). A `StoreObserver` callback for a bulk insert is a small addition
   when the Micrometer node wants one.

## Marten's tests

Marten 10.7.0 has 43 tests of bulk insert. No shared compliance suite covers it, so these are the specification.
"Ported" tests are in `DocumentBulkInsertTests` (`:marten:test`) under Marten's names; where Marten counts with
`Query<T>().CountAsync()` the JVM counts the rows with SQL and loads by id, since there is no query model yet.

| Marten's test | State | Reason, and who owns it |
|---|---|---|
| `bulk_loading.load_with_ignore_duplicates` | ported | |
| `bulk_loading.load_with_multiple_batches` | ported | |
| `bulk_loading.load_with_overwrite_duplicates` | ported | |
| `bulk_loading.load_with_small_batch` | ported | |
| `bulk_loading.load_with_small_batch_and_ignore_duplicates_smoke_test` | ported | |
| `bulk_loading.load_with_small_batch_and_overwrites_smoke_test` | ported | |
| `bulk_loading.load_across_multiple_tenants_async` | ported | |
| `bulk_loading.can_bulk_insert_mixed_list_of_objects` | ported | |
| `bulk_loading.can_bulk_insert_mixed_list_of_objects_by_objects` | ported | on the JVM the same call as the one above; the documents arrive in another order |
| `bulk_loading.can_bulk_insert_soft_deletable_documents_when_using_overwrite_mode` | ported | |
| `bulk_loading.overwrite_if_version_matches_respects_expected_version` | ported | |
| `bulk_loading.overwrite_if_version_matches_respects_expected_revision` | ported | |
| `Bug_187_not_assigning_id_in_BulkInsert_Tests.does_indeed_assign_the_id_during_bulk_insert` | ported | |
| `Bug_382_bulk_insert_that_causes_multiple_batches.load_with_batch_larger_than_batch_size_and_overwrite_existing_on_empty_database` | ported | twice: here without its duplicated field, and with it in `DocumentDuplicatedFieldTests` (#42) |
| `Bug_621_bulk_insert_with_optimistic_concurrency.can_do_a_bulk_insert` | ported | |
| `Bug_980_bulk_insert_with_subclass.can_do_a_bulk_insert_against_the_parent` | ported | |
| `Bug_980_bulk_insert_with_subclass.can_do_a_bulk_insert_against_the_child_type` | ported | |
| `closed_shape_bulk_loader_tests.bulk_insert_round_trips_guid_id_docs` | ported | |
| `closed_shape_bulk_loader_tests.bulk_insert_auto_assigns_hilo_int_ids` | ported | |
| `closed_shape_bulk_loader_tests.bulk_insert_into_soft_delete_table_defaults_to_alive` | ported | |
| `closed_shape_bulk_loader_tests.bulk_insert_supports_hierarchical_root_polymorphic` | ported | |
| `bulk_loading.load_with_ignore_duplicates_async` | one test with its twin | the same body in Marten 10; the JVM has one blocking path |
| `bulk_loading.load_with_multiple_batches_async` | one test with its twin | as above |
| `bulk_loading.load_with_overwrite_duplicates_async` | one test with its twin | as above |
| `bulk_loading.load_with_small_batch_async` | one test with its twin | as above |
| `bulk_loading.load_with_small_batch_and_ignore_duplicates_smoke_test_async` | one test with its twin | as above |
| `bulk_loading.load_with_small_batch_and_overwrites_smoke_test_async` | one test with its twin | as above |
| `bulk_loading.store_multiple_types_of_documents_at_one_time` | already ported | a session's `Store`, not a bulk insert: `DocumentWriteContractCompliance.store_objects_stores_each_document_as_its_runtime_type` (#36) |
| `bulk_loading.store_multiple_types_of_documents_at_one_time_by_StoreObjects` | already ported | as above: the JVM's `store` is `StoreObjects` |
| `bulk_loading.load_enlist_transaction` | not ported | the owner's decision: the enlist-in-a-transaction forms are not ported |
| `bulk_loading.load_enlist_transaction_no_commit` | not ported | as above |
| `bulk_loading.load_enlist_transaction_async` | not ported | as above |
| `bulk_loading.load_enlist_transaction_async_no_commit` | not ported | as above |
| `bulk_loading.can_bulk_insert_mixed_list_of_objects_enlist_transaction` | not ported | as above |
| `bulk_loading.can_bulk_insert_mixed_list_of_objects_enlist_transaction_async` | not ported | as above |
| `bulk_loading.load_with_small_batch_and_duplicated_data_field` | ported with #42 | in `DocumentDuplicatedFieldTests`, read by SQL ([INDEXES.md](INDEXES.md), "Duplicated fields") |
| `bulk_loading.load_with_small_batch_and_duplicated_fields` | ported with #42 | as above |
| `bulk_loading.load_with_small_batch_and_duplicated_data_field_async` | one test with its twin | the JVM has one blocking path |
| `bulk_loading.load_with_small_batch_and_duplicated_fields_async` | one test with its twin | as above |
| `Bug_1975_bulk_insert_of_nested_guid.can_bulk_insert` | ported with #42 | in `DocumentDuplicatedFieldTests` |
| `Bug_1975_bulk_insert_of_nested_guid.can_bulk_insert_sync` | deferred | as above |
| `Bug_4219_bulk_insert_composite_pk.bulk_insert_ignore_duplicates_with_range_partitioned_table` | deferred | a partitioned document table: no plan node yet |
| `Bug_4219_bulk_insert_composite_pk.bulk_insert_overwrite_with_range_partitioned_table` | deferred | as above |

21 ported, 6 that are one test with their twin, 2 already ported as session tests, 6 not ported by decision and 8
deferred: 43.

## What is measured

All of it on PostgreSQL latest and 15.

| Check | Where | |
|---|---|---|
| Marten's tests | `:marten:test`, `DocumentBulkInsertTests`, schema `documents_bulk_insert` | the 21 ported by name (the table above) |
| The JVM's own | the same class, 53 tests in all | the row equal to the row `store` writes, column by column, for thirteen kinds of document; the server's time, one for the call; every id kind assigned in every mode, and numbers from the session's sequences; an immutable document refused with nothing written; a table created before the copy, and `AutoCreate.NONE`; each mode on a plain table, a conjoined one, a hierarchy and a soft-deleted type; the default tenant; soft-deleted documents by mode; the session columns after an overwrite; the version member after the commit and not before; revision 1 after an overwrite; the silent skip; no version column; a failure in a later batch or a later table leaving nothing; a document that cannot be serialized part of the way through a copy; one connection for the call and no temporary table left on it, a pooled one included; the statement texts of each mode, with no value in them; a long table name; no listener and no observer callback but `executing`; an empty collection and nulls; the batch size; the same id twice by mode; the command timeout not bounding a copy |
| The writer | `:weasel:test`, `BinaryCopyTests` | every value type as its column holds it, text of every plane, rows across the buffer and a row larger than it, an empty copy, a value in another type's form refused (08P01 for too few bytes, 22P03 for too many), a refused row and a cancelled copy rolled back with the connection usable, a pooled connection unwrapped, another driver's connection refused by name, a date outside PostgreSQL's range |
| The Java path | `:marten-javac-it:test`, `PlainJavaBulkInsertTests` | javac only: all six overloads, a bean, a record, a list of several types with a null in it, the four modes |
| The guard | `:critterstack-spring:test`, `FootgunAndConcurrencyTests` | a bulk insert inside a Spring transaction on the store's data source is refused before a connection is taken; one on another data source goes through |
| Interop | `:interop:test`, `BulkInsertInteropTests`, 12 tests | "With a .NET store on the same schema", above |
| The format | `:spikes:test`, `CopyFormatExperiment` | "The `COPY` format", above |
