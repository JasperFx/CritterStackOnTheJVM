# Weasel port, issue #5: indexes

> **Issue #6 update:** parsing, matching, deltas, partition introspection and the managed partitions' database
> operations are ported: see [port-notes-6-indexes-partitioning.md](port-notes-6-indexes-partitioning.md). The
> "not ported (#6)" entries below are superseded by it and by [ledger/indexes-partitioning.tsv](ledger/indexes-partitioning.tsv).

Ported from `Weasel.Postgresql/Tables/IndexDefinition.cs`, `IndexMethod.cs`, `SortOrder.cs`, `NullsSortOrder.cs`
and `Tables/Indexes/FullTextIndexDefinition.cs` to `net.jasperfx.weasel.tables` and `net.jasperfx.weasel.tables.indexes`.
DDL generation only: parsing an index read back from `pg_indexes`, canonicalising and matching are introspection and
deltas, issue #6.

Tests: `weasel/src/test/kotlin/net/jasperfx/weasel/tables/indexes/`, run with
`./gradlew :weasel:test --tests 'net.jasperfx.weasel.tables.indexes.*'` (69 test executions, all green;
`sqlInjectionGate` reports no findings). Database tests use schemas prefixed `idx_`, dropped afterwards, or a
transaction that is always rolled back.

## Test classes

| .NET test class | Ported | Partially ported | Not ported | Why not |
| --- | --- | --- | --- | --- |
| `Tables/IndexDefinitionTests` (50 methods) | 20 | 7 | 23 | See below |
| `Tables/Indexes/FullTextIndexDefinitionTests` (class `FullTextIndexTests`, 9) | 9 (+1 added) | 0 | 0 | |
| `Tables/Indexes/full_text_index_over_a_prebuilt_tsvector` (8, one a 4-row theory) | 8 | 0 | 0 | |
| `Tables/mixed_case_table_with_index` (2) | 0 | 1 | 1 | Both tests are about the second migration run (delta, apply twice): #6. `should_detect_no_delta_after_creating_table_with_unique_index` keeps its creation half: DDL text, run, the unique index found in the catalog. `should_apply_migration_twice_without_error` needs the migrator. |
| `Tables/indexes_in_a_mixed_case_schema` (5) | 0 | 1 | 4 | `the_index_is_read_back_from_the_database` keeps its creation half (DDL text, run, found in `pg_indexes` rather than through `FetchExistingAsync`). Convergence, apply-twice and the two primary-key read-backs are introspection/deltas: #6. |
| `Tables/indexes_in_a_reserved_word_schema` (5) | 0 | 1 | 4 | As above. |
| `Tables/indexes_in_a_pg_prefixed_schema` (3) | 0 | 1 | 2 | As above. |
| `Tables/Indexes/adding_an_index_to_an_existing_table` (3) | 1 | 0 | 2 | `is_built_concurrently_when_the_migrator_asks_for_it` and `is_built_blocking_by_default` write a `TableDelta` update: #6. The ported one uses the default migrator (no `BuildIndexesConcurrentlyOnAlter` here yet). |
| `Tables/partitioning/long_child_index_names_on_partitioned_tables` (4) | 2 | 0 | 2 | The two DDL tests of `childIndexName`, with a stub partitioning (the partitioning port is separate). The two database tests apply through the migrator over a failed run's leftovers: #6. |
| `Tables/partitioning/concurrent_indexes_on_partitioned_tables` (5) | 0 | 1 | 4 | `an_unpartitioned_table_still_gets_a_plain_concurrent_index` keeps its DDL and creation half; the convergence check is #6. The four partitioned tests build through `SchemaMigration`/the migrator and real list partitioning: #6 and the partitioning port. The three-step build itself is run by `IndexDdlExecutionTests.a_concurrent_index_on_a_partitioned_table_is_built_in_three_steps`. |
| `Tables/Indexes/FullTextIndexDefinitionDeltasTests`, `prebuilt_tsvector_index_deltas`, `IndexDeltasDetectionContext`, `Tables/an_invalid_index_is_drift`, `Tables/index_scenarios` | 0 | 0 | all | Deltas, drift and the shared migration scenario matrix: #6. |
| (new) `IndexDdlExecutionTests` (9) | | | | Not a Weasel class: runs every DDL shape against PostgreSQL (unique, nulls not distinct, sort/nulls orders, collation, include + storage parameters + tablespace + predicate, gin `jsonb_path_ops`, expressions, keyword and mixed-case columns, full-text, a hostile regconfig, the partitioned three-step concurrent build) and proves Weasel's clause order is a syntax error. |

### `IndexDefinitionTests` in detail

- **Ported (20):** `sort_order_only_applied_for_btree_index` (theory, 5 rows), `default_sort_order_is_asc`,
  `default_method_is_btree`, `is_not_unique_by_default`, `is_not_concurrent_by_default`, `write_basic_index`,
  `write_unique_index`, `write_concurrent_index`, `write_concurrent_index_when_the_caller_asks_for_it`,
  `the_caller_can_also_ask_for_a_blocking_build_of_a_concurrent_index`, `write_unique_and_concurrent_index`,
  `write_unique_and_concurrent_index_with_distinct_nulls`, `write_desc`, `write_gin`, `write_with_namespace`,
  `with_a_predicate`, `with_a_non_default_fill_factor`, `generate_ddl_for_descending_sort_order`,
  `nulls_not_distinct_should_generate_correct_index`, `Bug191_write_index_with_prediction_and_include_columns_is_ordered_properly`.
- **Partially ported (7):** `ensure_asc_sort_order_nulls_default_is_handled_properly`,
  `ensure_desc_sort_order_nulls_default_is_handled_properly`, `ensure_asc_sort_order_nulls_is_handled_properly`,
  `ensure_sort_order_nulls_first_without_asc_is_handled_properly`, `ensure_sort_order_nulls_last_without_asc_is_handled_properly`,
  `ensure_desc_sort_order_nulls_is_handled_properly`, `ensure_collation_is_handled_properly`. Each compared a parsed
  index with a constructed one; the constructed index's DDL assertions are kept, the `Parse` half and the
  `CanonicizeDdl` comparison are #6.
- **Not ported (23), all `Parse` / `CanonicizeDdl` / `CanonicizeCast` / `CanonicizeSql` / `AssertMatches`, i.e.
  introspection and deltas (#6):** `IndexParsing`, `Can_roundtrip_from_instance_to_ddl_and_back`,
  `canonicalize_not_equals`, `canonicize_cast`, `Bug30`, `test_multicolumn_index_with_fulltextsearch_vs_raw_sql`,
  `test_multicolumn_index_with_fulltextsearch_vs_parsed_sql`,
  `ensure_proper_delta_check_for_full_text_index_definition_between_db_and_instance`,
  `ensure_proper_delta_check_for_full_text_index_definition_with_multiple_columns_between_db_and_instance`,
  `Bug36_custom_storage_parameters_and_custom_method`, `ensure_include_columns_are_handled_properly`,
  `ensure_tablespace_is_handled_properly`, `gin_index_with_fastupdate_on` (its DDL half is covered by
  `IndexDdlExecutionTests.gin_with_jsonb_path_ops_and_an_upper_case_storage_parameter_run`),
  `ensure_handling_of_index_def_without_using_clause`, `ensure_handling_of_index_def_with_column_name_using_pg_keyword`,
  `ensure_proper_delta_check_for_parentheses_with_spaces`, `should_be_able_to_parse_index_with_nulls_not_distinct`,
  `Marten_bug_3068`, `parse_index_with_column_type_character_varying_and_canonicize_as_varchar`,
  `Bug191_should_be_able_to_parse_index_with_prediction_and_include_columns`,
  `parse_an_index_on_only_a_partitioned_table_whose_name_contains_using`, `parse_an_index_on_only_a_partitioned_table`,
  `parse_an_index_with_no_using_clause_on_a_table_whose_name_contains_using`.

## Not ported from the source

- `IndexDefinition.Parse` and its helpers (`getStorageParameters`, `getIncludeColumns`, `canonicizeColumn`,
  `removeSortOrderFromExpression`), `CanonicizeCast`, `CanonicizeDdl`, `Matches`, `AssertMatches`,
  `IsValidInDatabase`: introspection and deltas, #6.
- The neutral `ITableIndex` members (`ITableIndex.Method` as a string, `HasProviderSpecificOptions`,
  `ITableIndex.ToDDL(ITable)`): the Kotlin `TableIndex` has only `name` and `toCreateSql`.
- `FullTextIndexDefinition.DataConfig` (obsolete in Weasel).

## API decisions and deviations

- **Names.** `IndexMethod.BTREE`… (`.sql` is the `USING` text), `SortOrder.ASC/DESC`, `NullsSortOrder.NONE/FIRST/LAST`,
  following the repo's upper-case enums. Methods are `toDDL`, `toCreateSql`, `againstColumns`, `toGinWithJsonbPathOps`,
  `childIndexName` (internal, as Weasel's). Collections are Kotlin lists: `columns`, `includeColumns`;
  `storageParameters` is a `LinkedHashMap` (Weasel's `OrderedDictionary`); `fillFactor` reads and writes its
  `fillfactor` entry (null removes it).
- **Concurrency, the one real API decision.** Weasel has `ToCreateSql(Table)` (uses `IsConcurrent`) and
  `ToCreateSql(Table, bool concurrently)` (the caller decides, whatever `IsConcurrent` says), and its `Table` calls
  `allowConcurrentIndexes ? index.ToCreateSql(this) : index.ToCreateSql(this, false)`. The Kotlin `TableIndex` contract
  is `toCreateSql(parent, concurrently = true)` and `Table.kt` calls `index.toCreateSql(this, allowConcurrentIndexes)`.
  Giving that method Weasel's "caller decides" meaning would make every index in every CREATE TABLE script concurrent,
  so:
  - `toCreateSql(parent, concurrently)` (the `TableIndex` override) means *allowed*: concurrent only when
    `concurrently && isConcurrent`. That is exactly what Weasel's `Table` does, and `Table.kt` needs no change.
  - `toCreateSql(parent)` is Weasel's one-argument form (uses `isConcurrent`).
  - `buildCreateSql(parent, concurrently)` is Weasel's two-argument form, the caller deciding. The delta port (#6)
    should call it where Weasel's `TableDelta` calls `ToCreateSql(Expected, concurrently || index.IsConcurrent)`.
    `write_concurrent_index_when_the_caller_asks_for_it` uses it.
- **Clause order fixed.** Weasel writes `… TABLESPACE … WHERE (…) WITH (…)`; PostgreSQL's grammar is
  `INCLUDE, NULLS NOT DISTINCT, WITH, TABLESPACE, WHERE`, and Weasel's order is a syntax error (42601) whenever `WITH`
  meets `TABLESPACE` or `WHERE` (proven in `IndexDdlExecutionTests`). This port writes PostgreSQL's order;
  `with_a_non_default_fill_factor`'s expectation changed accordingly.
- **`NULLS NOT DISTINCT` without Weasel's trailing space** (`… NULLS NOT DISTINCT;`, not `… NULLS NOT DISTINCT ;`);
  two expectations adjusted.
- **What is a name and what is SQL (issue #1).** Index, table, schema, `INCLUDE` columns, collation, tablespace,
  custom access method and storage parameter names go through `Identifier` (quote_ident). An entry of `columns` is:
  the declared column's identifier when the parent declares it (case-insensitive match, so `Body` on a case-folding
  table writes `body`; Weasel quoted the given spelling, `"Body"`); else, if it is a plain name
  (`[A-Za-z_][A-Za-z0-9_]*`), an identifier, lower-cased on a table that does not preserve case (what PostgreSQL does
  to the bare name Weasel writes) and kept on one that does; else an expression, written with `appendFragment`. `mask`
  and `predicate` are fragments; the mask's `?` is replaced by splitting, not string replacement.
- **Quoting differences from Weasel** (quote_ident rather than Weasel's keyword lists): a column-name keyword used as a
  column is quoted (`"time"`; Weasel left non-reserved keywords bare); a collation is quoted only when quote_ident
  would (`"de_DE"`, `"C"` as before; a lower-case one such as `und` bare); a tablespace is quoted when needed
  (Weasel wrote it raw). No ported expectation changed for these.
- **Storage parameters.** The name is lower-cased and written as an identifier (`FASTUPDATE` → `fastupdate`, as
  PostgreSQL folds the bare name Weasel wrote; quoting the original case would name a parameter that does not exist).
  The value is an escaped literal (`appendEscapedLiteral`): Weasel spliced it between quotes unescaped.
- **Full-text regconfig is an escaped literal.** Weasel's `to_tsvector('{regConfig}', …)` spliced it between quotes,
  the quoted-literal injection class. `indexedTsVector` is built with `SqlText` and `appendEscapedLiteral`; an ordinary
  config produces the same bytes. Added test `FullTextIndexTests.a_reg_config_is_escaped_as_a_literal`, and
  `IndexDdlExecutionTests.a_hostile_reg_config_stays_a_literal` runs one (PostgreSQL rejects it as one bad name,
  42602, and nothing else runs).
- **Index names.** A name given to the constructor is validated with `Identifier.of` (refused if over 63 bytes rather
  than silently clipped; surrounding double quotes are removed as Weasel's `Unquote` does). A derived name (the
  full-text `<table>_idx_fts`) goes through `Identifier.ofTruncated`. `name` is a `var Identifier` (Weasel's settable
  `Name`). A child index name on a partition goes through `ofTruncated` after Weasel's character-count `Shorten`
  (ported as `IndexDefinition.shorten`, the same FNV-1a hash).
- **`FullTextIndexDefinition`** derives its name each time it is read (as Weasel's `deriveIndexName`), so setting
  `regConfig` after construction changes the derived name, as in Weasel. `regConfig` is a non-null `String` (Weasel's
  setter mapped null to `english`; the constructor still does). `forTsVector` throws `IllegalArgumentException` where
  Weasel throws `ArgumentOutOfRangeException`.
- **Unique index on a partitioned table** appends the missing partition columns as identifiers (Weasel: raw).
- **Concurrent markers** use `\n` (Weasel: `Environment.NewLine`).

## Needs in Table.kt

Nothing is required: the `toCreateSql(parent, concurrently)` reading above matches how `Table.kt` already calls it.
Suggestions only:

- Document on `TableIndex.toCreateSql` that `concurrently` *allows* a concurrent build (the index must also ask for
  one), so the delta port (#6) reaches for `IndexDefinition.buildCreateSql` when the migrator forces concurrency.
- `Table.writeCreateStatement` writes each index's DDL with `appendFragment(index.toCreateSql(...))`; that is right
  (the index's DDL is already built through `Identifier`), nothing to change.
