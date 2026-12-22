# Weasel port, issue #6: reading tables back, and the table delta

The C# sources are Weasel's `Tables/Table.FetchExisting.cs`, `Table.Deltas.cs`, `TableDelta.cs`, `ItemDelta.cs`,
`Change.cs`, the delta half of `TableColumn.cs`, `TableCheckConstraint.Canonicalize` / `Matches`, the storage
parameter delta helpers of `Table.StorageParameters.cs`, `PostgresqlProvider.ConvertSynonyms`, and Weasel.Core's
`DestructiveChange.cs`, `AddOnlyMigration.cs`, `ReferencingTablesFirst.cs`, `Migrations/SchemaObjectOrdering.cs`,
`CharacterColumnLength.cs`, `ISchemaObjectDeltaWithDeferrableForeignKeys`, `ISchemaObjectDeltaWithRebuild` and the
matching parts of `SchemaMigration.cs` and `Migrator.cs`.

Indexes (`IndexDefinition.parse` / `matches`) and partitioning (`PartitionIntrospection`) are ported separately; the
table code only calls their seam. Every test of the Weasel classes in this area is accounted for in
`docs/weasel/ledger/tables.tsv` or has a Kotlin test of the same name.

## Where things are

| Kotlin | Weasel |
| --- | --- |
| `tables/Table.kt`: `configureQueryCommand`, `createDelta`, `fetchExisting`, `findDelta`, `readExisting` | `Table.FetchExisting.cs`, `Table.Deltas.cs` |
| `tables/TableDelta.kt` | `TableDelta` |
| `tables/ItemDelta.kt` (`ItemDelta`, `Change`) | `ItemDelta<T>`, `Change<T>` |
| `tables/TableColumn.kt`: `matchesForDelta`, `hasSameDefaultAndNullability`, `hasSameComputedDefinition`, `computedDefinitionChanged`, `writeDriftCorrections`, `convertSynonyms`, `normalizeArrayType` | `TableColumn`, `PostgresqlProvider.ConvertSynonyms`, `Table.NormalizeArrayType` |
| `tables/CheckConstraint.kt`: `canonicalize`, `matches` | `TableCheckConstraint` |
| `tables/ForeignKey.kt`: `open`, structural `equals` | `ForeignKeyBase.Equals` |
| `tables/StorageParameters.kt`: `comparisonText`, `storageValuesEqual`, `parseReloptions`, `writeAlterSet`, `writeAlterReset` | `Table.StorageParameters.cs` |
| `schema/DestructiveChange.kt` (`DestructiveChange`, `SchemaObjectDeltaWithRebuild`) | `DestructiveChange`, `ISchemaObjectDeltaWithRebuild` |
| `schema/AddOnlyMigration.kt` (`AddOnlyMigration`, `SchemaObjectDeltaWithWithheldDrops`) | `AddOnlyMigration`, `ISchemaObjectDeltaWithWithheldDrops` |
| `schema/DeferrableForeignKeys.kt` | `ISchemaObjectDeltaWithDeferrableForeignKeys` |
| `schema/SchemaObjectOrdering.kt` (`SchemaObjectOrdering`, `SchemaObjectWithDependencies`, `ReferencingTablesFirst`) | `SchemaObjectOrdering`, `ISchemaObjectWithDependencies`, `ReferencingTablesFirst` |
| `schema/CharacterColumnLength.kt` | `CharacterColumnLength` |

## Reading a table back

`Table.configureQueryCommand` appends seven statements to the migration's one composite command, every value a bound
parameter: columns (`information_schema.columns`), primary key columns, indexes (`pg_index` and `pg_get_indexdef`),
check and foreign key constraints (`pg_constraint`, `conparentid = 0` so cloned partition constraints are left out),
the table's `reloptions`, each partition's `reloptions`, and one statement from `PartitionIntrospection`. A missing
table or schema reads as no rows, so a batch mixing existing and missing schemas stays aligned.

Columns keep the catalog's spelling (weasel#627); `user-defined` columns take their `udt_name`, arrays their
normalized element type, character columns their length. Generated expressions, defaults and check expressions are
kept raw and canonicalized when compared.

Deviations from Weasel:

- **A foreign key's referenced table and columns come from the catalog** (`confrelid`, `confkey`) rather than from
  parsing `pg_get_constraintdef`, which omits the schema of a table on the search path and quotes odd names. The
  parse is still used for the cascade actions.
- **`SHOW max_identifier_length` is not read.** Names are clipped as PostgreSQL clips them, through
  `Identifier.ofTruncated` (63 bytes); `Identifier` refuses anything longer anyway.
- **The index query is reduced** to name, definition, `indisprimary` and `indisvalid`. An index PostgreSQL holds as
  invalid (weasel#503) is recorded in `Table.invalidIndexNames` and never matches, so it is rebuilt. Weasel sets
  `IndexDefinition.IsValidInDatabase`; the index seam has no such property, so the table keeps it.
- **`reloptions` are read only for a table or partitioned table** (`relkind in ('r', 'p')`).
- **`fetchExisting` and `findDelta` are members of `Table`** (`findDelta` returns `TableDelta`, shadowing the generic
  `SchemaObject.findDelta`).

## The delta

`TableDelta` is Weasel's, statement for statement: columns (with add-only filtering, drift detection and generated
columns dropped and re-added, putting back the indexes and keys PostgreSQL drops with them, weasel#638), indexes
(through `IndexDefinition.matches`, dropped with `writeDropStatement`, built with `buildCreateSql`), foreign keys,
check constraints (only the ones the model declares), storage parameters (ALTER … SET, and a rollback that restores
or RESETs), the primary key (rename, drop CASCADE and re-add with the referencing keys of other tables put back,
weasel#45/#883) and partitioning.

Deviations from Weasel:

- **Names match exactly** where Weasel ignores case on a qualified name: the deferral of foreign keys to tables created
  later, `postProcess`'s search for keys referencing a table, `SchemaObjectOrdering` and `ReferencingTablesFirst`
  all use `DbObjectName` equality, because `"Foo"` and `foo` are different tables (#5's decision). Items within a
  table (columns, indexes, keys, checks) still pair case-insensitively, as PostgreSQL folds unquoted names.
- **A side holding two names that differ only in case** is refused with `IllegalArgumentException` (Weasel: the
  `ArgumentException` of its dictionary).
- **Partitioning:** expected and actual both unpartitioned is NONE, one of them partitioned is a REBUILD (as Weasel),
  both partitioned is `PartitionIntrospection.compare`. A REBUILD is written by `TableDelta` itself (copy aside, drop,
  create, copy back, put back referencing keys, weasel#871/#882) under `lock table … in access exclusive mode`. The
  delta is a `SchemaObjectDeltaNeedingTransactionBlock`, so `PostgresqlMigrator` runs every command of its migration
  in `begin;` / `commit;`; the rebuild writes its own only when the writer does not already run in one
  (`SqlText.runsInOneTransaction`, Weasel's `OneTransactionWriter` / `RunsInOneTransaction`): a delta written on its
  own opens its own, a wrapped migration command or the `DO` block of a transactional script does not.
- **`BuildIndexesConcurrentlyOnAlter`** (on `PostgresqlMigrator`) builds every missing or changed index of an existing
  table concurrently, as Weasel does; creating a table never does.
- **A primary key name longer than 63 bytes is refused** at DDL time (#5), so
  `detect_primary_key_constraint_name_change_with_key_beyond_namedatalen_limit` is adapted.
- **Messages use JVM names**: `AutoCreate.ALL`, `AutoCreate.CREATE_OR_UPDATE`, `Migrator.refuseDestructiveChanges`,
  `addOnlyMigrations`, and point at `SchemaMigration.writeAllUpdates` instead of `db-patch`; the add-only warning
  drops Weasel's EF Core `AllowDrops` hint.
- **Every name in the DDL goes through `Identifier`**: the renamed primary key, the dropped check constraint and
  the rollback's primary key drop were spliced or `QuoteName`d in Weasel.

## Migration hooks (SchemaMigration, Migrator)

Additive, for the coordinator's merge:

- `SchemaMigration`: the constructor defers foreign keys to tables created later in the same migration;
  `writeAllUpdates` ends with the new `writeDeferredForeignKeys`; `writeAllRollbacks` drops a created object, and rolls
  back a rebuildable INVALID delta with its reverse rebuild (otherwise drop and restore); `assertPatchingIsValid` lets
  a rebuildable INVALID delta through CREATE_OR_UPDATE; new `rollbackAll(conn, migrator)`; `MigrationLogger` gains
  `withheldDrop`.
- `Migrator.writeUpdate` is Weasel's switch: CREATE writes the object's creation (without deferred keys), UPDATE the
  delta's update, INVALID a rebuild in place or a drop and create, refused by `refuseDestructiveChanges`.
- `Migrator.applyAll` warns (`destructiveChange`) and reports withheld drops (`withheldDrop`) before any statement
  runs. `PostgresqlMigrator.buildMigrationCommands` writes the deferred foreign keys last, as Weasel does.
- Merged with the migrator area (#6): the apply mechanics are the migrator area's (`executeDelta`, one implicit
  transaction per command), the `writeUpdate` switch, warnings and withheld drops are this area's; the destructive
  wording is `DestructiveChange.describe` everywhere. `writeAllRollbacks` runs in `Migrator.orderRollbacks` order
  (Weasel's: the order applied, not reversed) and `assertPatchingIsValid` is Weasel's rules (NONE refuses no create
  or update; a rebuildable INVALID delta passes everything but CREATE_ONLY).
- `SchemaObjectOrdering.writeCreationScript` / `toCreationScript` write a creation script in dependency order (Weasel's
  `ToDatabaseScript` / `WriteFeatureCreation`). The migration path needs no ordering: it defers keys, as Weasel does.
- Feature schemas are ordered too (#26): `FeatureSchemaOrdering.inDependencyOrder` is Weasel's
  `SchemaObjectOrdering.InDependencyOrder(IReadOnlyList<IFeatureSchema>)`. It sits in `net.jasperfx.weasel.migrations`
  with the feature schemas, so the `schema` package keeps no reference to that one.
  - Edges: where a feature's objects point (foreign keys, `SchemaObjectWithDependencies.dependsOn`) and its declared
    `dependentTypes()`. Stable; a cycle stays in encounter order; names match exactly.
  - Used by `DatabaseBase.toDatabaseScript` and `writeScriptsByType` (one file per feature, `all.sql` in that order).
    `FeatureSchema.writeFeatureCreation` writes a feature's own objects in dependency order.
  - Applying is as in Weasel, with no sort. One migration over every feature holds back a foreign key to a table
    created later in it. `ensureStorageExists`, one migration per feature, creates the `dependentTypes()` first.

## Tests

| .NET test class | Kotlin | Notes |
| --- | --- | --- |
| `Tables/detecting_table_deltas` | `tables/detecting_table_deltas` | 19 methods disabled pending the index seam (4 of them also need concurrent builds outside the transaction). `table_with_category_c_keyword_column_should_not_quote_for_general_usage` adapted to `quote_ident`. `matching_index_ddl_concurrent` is PostgreSQL ≤ 13 only (assumption). |
| `Tables/reading_existing_table_from_database` | same name | 6 disabled pending the index seam (3 also need concurrent builds). |
| `Tables/TableDeltaTests`, `table_delta_for_a_missing_table`, `column_drift_detection`, `computed_columns`, `dropping_a_case_preserved_column`, `foreign_key_cycles`, `correcting_a_foreign_key_for_its_linked_primary_key` | same names | All ported and green. |
| `Tables/rolling_back_table_deltas` | same name | 3 index rows disabled pending the seam. |
| `Tables/add_only_migrations` | same name | 2 index rows disabled pending the seam. |
| `Tables/changing_a_generated_column_with_dependants` | same name | All 3 disabled pending the index seam. |
| `Tables/a_primary_key_change_with_a_foreign_key_change` | same name | `a_foreign_key_that_does_not_change_is_put_back` (index seam) and `a_partitioning_rebuild_that_keeps_the_primary_key_puts_back_the_keys_that_reference_it` (partition seam: the rebuild and the key put back already pass; the second check reads the table as unpartitioned) disabled. |
| `Tables/pk_migration_with_referencing_fks` | same name | `can_change_pk_columns_when_fk_references_all_pk_columns` disabled pending the index seam. |
| `Tables/generated_script_runs_in_dependency_order` | same name | All six. `a_reference_across_features_still_runs` runs over a `PostgresqlDatabase` of two features (#26), with three rows of the port's own: the per-feature script files, the apply path, and `ensureStorageExists` with dependent types. |
| `Tables/concurrent_creation_of_the_same_table` | same name | All five; the two race rows exercise `PostgresqlMigrator`'s lost-create-race retry. |
| `Tables/table_storage_parameters` | same name | The delta rows run in `t6_storage`; the two partitioned round trips are disabled pending the partition seam. |
| `Tables/TableTests` | same name | The two migration rows added. |
| `Bug550_SchemaDiffWithPrecision`, `warned_before_a_destructive_rebuild`, `delimited_schema_name_round_trip` | same names | All ported. |
| Weasel.Core `destructive_change_warnings`, `rebuildable_invalid_deltas_pass_the_gate`, `rebuildable_invalid_deltas_roll_back_in_place`, `CharacterColumnLengthTests` | `schema/` | All ported; messages adapted to JVM names. |
| Weasel.Core `schema_object_dependency_order` | `schema/` | Object rows and feature rows (#26) ported; the SQL Server case-insensitive row adapted to PostgreSQL's exact names. |
| Weasel.Core `referencing_tables_first` | `schema/` | `the_linked_table_matches_regardless_of_case` adapted (exact names); the SQL Server row n/a. |

Since the #6 merges every row above that says "disabled" runs: the index and partition seams and the migrator's
concurrent index split are in. Test schemas are `t6_`-prefixed. Every test that needs the database runs on
PostgreSQL latest and 15.

## Not ported

- `IndexDefinition.IsValidInDatabase` (kept on the table instead, see above).
