# Weasel port, issue #6: indexes and partitioning (introspection, deltas, managed partitions)

**Issue:** [#6](https://github.com/JasperFx/CritterStackOnTheJVM/issues/6). **Builds on:** #5's DDL
([port-notes-indexes.md](port-notes-indexes.md), [port-notes-partitioning.md](port-notes-partitioning.md)).
**Ledger:** [ledger/indexes-partitioning.tsv](ledger/indexes-partitioning.tsv).

Reading indexes and partitioning back from PostgreSQL, comparing them with the model, and the managed partitions'
database operations. The table delta itself (columns, keys, `TableDelta`, `Table.configureQueryCommand` /
`createDelta`) is another part of #6; this part is the seam it calls.

## The seam the table delta calls

| Member | Weasel | What it does |
| --- | --- | --- |
| `IndexDefinition.parse(definition)` | `IndexDefinition.Parse` | An index from `pg_get_indexdef`: `ON ONLY`, no `USING`, `UNIQUE`, `NULLS [NOT] DISTINCT`, `INCLUDE`, `WITH`, `TABLESPACE`, `WHERE`, collation, `jsonb_path_ops`, full-text expressions, custom methods. |
| `IndexDefinition.matches(actual, parent)` | `Matches` | Both written as DDL against `parent`, compared through `canonicizeDdl`. An invalid actual never matches. |
| `IndexDefinition.isValidInDatabase` (**new member**) | `IsValidInDatabase` (internal there) | The table delta sets it from `pg_index.indisvalid` when it reads an index (weasel#503). |
| `IndexDefinition.writeDropStatement(parent, writer)` | `WriteDropIndex` | `drop index [concurrently] if exists schema.name;` |
| `IndexDefinition.buildCreateSql(parent, concurrently)` | `ToCreateSql(Table, bool)` | Unchanged from #5. The delta passes `migratorWantsConcurrency || index.isConcurrent`. |
| `IndexDefinition.assertMatches`, `canonicizeDdl` (both forms), `canonicizeCast` | the same | `String.canonicizeSql()` (Weasel's `Canonicalization.CanonicizeSql`) is in `critterstack.weasel.tables.indexes`. |
| `PartitionIntrospection.configureQueryCommand(builder, table)` | the partition part of `Table.ConfigureQueryCommand` | Appends one statement, with schema and table as parameters. |
| `PartitionIntrospection.read(results, table)` | `readPartitionsAsync` + the strategies' `ReadPartitionsAsync` | Reads one result set. Returns the actual `ListPartitioning` / `RangePartitioning` / `HashPartitioning` (`hasExistingDefault` set), or null. A `read(ResultSet, table)` overload is added. |
| `PartitionIntrospection.compare(expected, actual)` | the partition half of `TableDelta` | Partitioned on one side only gives REBUILD. Both sides partitioned: `expected.partitioning.createDelta(expected, actualPartitioning)`. Neither: NONE. |
| `TablePartitioning.createDelta(parent, actual)` (**new interface member**, default REBUILD) | `IPartitionStrategy.CreateDelta` | Ported for hash, list and range, with Weasel's rules (`ignorePartitionsInMigration`, a managed rolling window only ever adds, hash compared by modulus and remainder). |
| `PartitionComparison` (**extended**) | `PartitionDelta` + `MissingPartitions` | New members: `missing`, `actual`, `referencingForeignKeys`, `writeUpdate(migrator, writer, table)`, and the factories `rebuild()` and `additive(missing)`. `kind` is NONE / UPDATE / REBUILD, which is Weasel's None / Additive / Rebuild. |

**What the table delta should do with a comparison.**
- UPDATE: `writeUpdate` creates the missing partitions. Weasel writes them last, after the other changes.
- REBUILD: `writeUpdate` writes the whole rebuild (Weasel's `writePartitionRebuild`), and the table delta writes
  nothing else for that table, as Weasel returns right after the rebuild.
  - Call the `migrator` overload. Its `isTransactional` decides whether the rebuild opens its own transaction.
  - Fill `referencingForeignKeys` in post-processing (Weasel's `ReferencingForeignKeys`): the rebuild's
    `drop … cascade` drops those foreign keys, and the rebuild adds them back.
- A REBUILD's difference is UPDATE, as in Weasel (`partitionDifference`).

## Managed partitions against a database

The managed partitions need a database. `PartitionedDatabase` stands for Weasel's `PostgresqlDatabase` and has two
members:
- `openConnection()`;
- `allObjects()`, which the managers search for the tables they partition.

A future `Database` type should implement it. Logging goes to `java.lang.System.Logger`, with no dependency added.

- **`ManagedListPartitions`.** Each method is ported from the Weasel method of the same name:
  - `initialize(database | conn)` (the registry is loaded once, 42P01 means it is empty) and `forceReload()`;
  - `resetValues`;
  - `addPartitionToAllTables` in three forms: the registry only (on a connection), one value, or a map of values
    returning `TablePartitionStatus`es;
  - `dropPartitionFromAllTables` and `dropPartitionFromAllTablesForValue`.

  The Weasel fixes all carry over:
  - bucketing: values that share a suffix share one partition, widened or narrowed by DETACH plus ATTACH in one
    transaction (weasel#391);
  - referencing tables come first (weasel#890);
  - a referenced table keeps its bound (weasel#891);
  - a self-referencing partition is emptied before it is detached (weasel#895);
  - a covered value goes back into its bucket, or is refused before anything is written (weasel#896);
  - the published map loses exactly the values that were deleted (weasel#892);
  - a missing parent is skipped (weasel#344);
  - the suffix is sanitized on drop (weasel#338).

  Each registry write migrates the registry table first, with `create schema if not exists` plus its
  `CREATE TABLE IF NOT EXISTS`. Weasel runs `Table.MigrateAsync` there; that needs the table delta and is not needed
  for this one table.
- **`ManagedRangePartitions`.** `apply`, `rollForward`, `dropAgedPartitions` and `resolveManagedTables`. Behaviour
  carried over:
  - "now" is read once per pass;
  - the default partition is created first;
  - an idempotent create accepts 42P07 and 23505;
  - only partitions whose suffix this policy produced are retired, with a plain DETACH (beside a DEFAULT partition,
    PostgreSQL refuses `CONCURRENTLY`), and 42P01 is tolerated.
- `referencingTablesFirst` is Weasel.Core's `ReferencingTablesFirst`: a depth-first topological sort that ignores
  self-references and breaks cycles.

## Deviations from Weasel

- **One partition statement, not two.** Weasel reads the strategy with its columns, and then the partitions, as two
  statements. Here they are one `union all`, ordered so the result is deterministic (Weasel's partition query had no
  `ORDER BY`).
- **The default range partition is recognized by its bound (`DEFAULT`).** Weasel went by the name `<table>_default`.
  Lists already worked this way.
- **Read-back values are values.** `PartitionValue.fromSqlLiteral` reads `'x'`, `'O''Brien'`, `E'…'`, integers and
  booleans into the `PartitionValue` they spell. Bounds are split on commas outside quotes, so a tenant id holding
  `,` or `)` reads back whole. Weasel split on every comma, and range bounds on the text `TO`.
  `addPartitionWithSqlLiterals` / `addRangeWithSqlLiterals` are internal, as in Weasel.
- **Index tokenizer.** A single-quoted literal or a double-quoted identifier is one token, and its parentheses do not
  count. Weasel split `"Order Date"` on the space and miscounted `(data ->> 'a)b')`.
- **Other index parsing changes:**
  - `WHERE` takes the rest of the definition, because it is the last clause `pg_get_indexdef` writes.
  - Storage parameter keys are trimmed, and values are split on the first `=` only.
  - `INCLUDE` columns and the tablespace are unquoted.
  - A quoted column is unquoted (undoubling `""`). Weasel only trimmed the quotes.
- **`canonicizeDdl` removes the schema prefix both as written and as quote_ident writes it** (`"MixedCase".`). The
  model and `pg_get_indexdef` both quote a name that needs quoting.
- **Concurrent drop.** `writeDropStatement` wraps `drop index concurrently` in the index creation markers, so the
  migrator can run it as a command of its own; Weasel wrote it bare. On a partitioned table the drop is plain,
  because PostgreSQL cannot drop a partitioned index concurrently.
- **The rebuild copies the columns the old table has.** Weasel first added the missing columns to the old table and
  altered the changed ones. Here `insert … select` lists the expected columns that also exist in the actual table,
  so nothing at all is changed on the old, still-partitioned table, and a new column takes its default. A type
  change relies on PostgreSQL's assignment cast.
- **The rebuild's own transaction.** It opens one (`begin;` / `commit;`) only under a non-transactional migrator.
  The Kotlin `Migrator.applyAll` runs a transactional migration as one JDBC transaction, so a nested `commit` would
  end it early. Weasel decides this with `RunsInOneTransaction(writer)`, which has no counterpart here yet.
- **Registry deletes by suffix.** `dropPartitionFromAllTables` matches registry rows by
  `lower(coalesce(partition_suffix, partition_value))`, the key the published map uses. Weasel compared the raw
  column, which missed rows with a null or mixed-case suffix.
- **Exceptions.** `ArgumentOutOfRangeException` is `IllegalArgumentException`; `InvalidOperationException` is
  `IllegalStateException`.

## Tests

`./gradlew :weasel:test --tests 'critterstack.weasel.tables.indexes.*' --tests 'critterstack.weasel.tables.partitioning.*'`:
354 executions, 10 of them `@Disabled`, green on PostgreSQL latest and 15. New schemas are prefixed `ip6_`.

- **Through the seam, until the table delta is merged.** Weasel's index and partition delta tests go through
  `FindDeltaAsync` / `ApplyAllAsync`. Two test helpers drive the same comparisons now:
  - `IndexSeam` (indexes): reads `pg_get_indexdef` and `indisvalid`, pairs indexes by name, compares them with
    `matches`, and applies the result as `TableDelta` writes it (drop extra and different, build missing and
    different, concurrent builds as commands of their own).
  - `PartitionTesting.compare` / `applyPartitionDelta` (partitions).

  This covers `FullTextIndexDeltasTests`, `prebuilt_tsvector_index_deltas`, `an_invalid_index_is_drift`, the
  convergence tests of `indexes_in_a_*_schema` and `mixed_case_table_with_index`, `concurrent_indexes_on_partitioned_tables`,
  `long_child_index_names_on_partitioned_tables`, `resuming_a_half_built_partitioned_index`,
  `detecting_table_deltas_with_partitions`, `rebuilding_a_table_to_change_its_partitioning`, two tests of
  `a_partitioning_rebuild_locks_the_table`, the fetch and drift tests of `list_partitions`, `hash_partitions`,
  `range_partitions`, `table_partitioning` and `integer_list_partition_round_trip`, and `managed_range_partitions`.
- **The managed-partition databases** (`ManagedListDatabase`, `ForeignKeyDatabase`, `ManagedRangeDatabase`) "apply"
  by running each table's `IF NOT EXISTS` DDL. On a table that exists, that creates exactly the partitions it
  lacks.
- **`@Disabled("needs the table delta port…")`.** These use only the generic API (`SchemaMigration.determine`,
  `Migrator.applyAll`, `findDelta`, `writeUpdate`), so they compile now and should run once `Table.createDelta`
  lands:
  - `managed_list_partitions`: `ignore_partitions_in_migration_no_destructive_rebuild_over_existing_partitions`,
    `additive_partition_provisioning_restores_ignore_partitions_flag`;
  - `indexes_in_a_mixed_case_schema`: `a_named_primary_key_constraint_converges`;
  - `indexes_in_a_reserved_word_schema`: `a_named_primary_key_constraint_converges`;
  - `detecting_table_deltas_with_partitions`: `apply_migration_to_list_partitioned_with_foreign_key_to_other_partitioned_table`;
  - `foreign_keys_to_partitioned_tables`: `cloned_foreign_key_rows_are_not_read_back_as_configuration`,
    `adding_a_partition_to_the_referenced_table_does_not_become_drift`;
  - `a_partitioning_rebuild_locks_the_table`: `the_rebuild_applies_beside_other_deltas_in_one_migration`,
    `a_failure_later_in_the_command_rolls_the_rebuild_back_too`;
  - `adding_an_index_to_an_existing_table`: `is_built_blocking_by_default`.
- **Not ported** (the ledger): Weasel's `PostgresqlMigrator` command splitting (`BuildMigrationCommands`,
  `RunsInOneTransaction`, `WriteScript`) and its `BuildIndexesConcurrentlyOnAlter` option, which belong to the
  migrator core; the two `a_named_primary_key_constraint_is_read_back` tests, since there is no fetch-a-table API;
  and a null-manager guard, which the Kotlin compiler already enforces.

## Notes for the migrator core

`Migrator.applyAll` runs each delta's SQL as one statement and does not split on `--WEASEL_INDEX_CREATION_BEGIN/END`.
A concurrent index build, or concurrent drop, fails inside its transaction until it does. Weasel's `executeDelta` /
`BuildMigrationCommands` is the model to port; `IndexDb.runScript` in the tests shows the split.
