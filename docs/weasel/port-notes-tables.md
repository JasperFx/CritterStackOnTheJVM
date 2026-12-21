# Weasel port, issue #5: tables, columns, keys, storage parameters, sequences, functions, names

The C# sources are Weasel's `Tables/Table.cs`, `Table.StorageParameters.cs`, `StorageParameterNames.cs`,
`TableColumn.cs`, `ForeignKey.cs`, `Sequence.cs`, `Functions/Function.cs`, `FunctionBody.cs`, `UpsertFunction.cs`,
`PostgresqlObjectName.cs`, `PostgresqlIdentifier.cs`, `SchemaUtils.cs`, and Weasel.Core's `TableBase.cs`,
`TableCheckConstraint.cs`, `SequenceBase.cs`, `FunctionBase.cs`, `ForeignKeyBase.cs`, `DbObjectName.cs`.

Indexes and partitioning are ported separately. Introspection (FetchExisting, `ConfigureQueryCommand`, readers),
deltas, applying a migration, `ExistsInDatabaseAsync` and schema drift are issue #6. Where a test here needs the
database, it executes the object's own DDL with `Db.exec` in a `tbl_`-prefixed schema and checks the catalog
(`tables/TestSchemas.kt`).

## Where things are

| Kotlin | Weasel |
| --- | --- |
| `tables/Table.kt` | `Table` (with `TableBase`): columns, primary key and its order pin, check constraints, foreign keys, storage parameter API, DDL |
| `tables/TableColumn.kt` | `TableColumn`, `ColumnCheck`, `SerialValue`, `BigSerialValue`, `SmallSerialValue` |
| `tables/ForeignKey.kt` | `ForeignKey` (with `ForeignKeyBase`), `InvalidForeignKeyException` |
| `tables/CheckConstraint.kt` | `TableCheckConstraint`, DDL half |
| `tables/StorageParameters.kt` | `Table.StorageParameters.cs` and `StorageParameterNames` |
| `Sequence.kt` | `Sequence` (with `SequenceBase`) |
| `functions/Function.kt`, `FunctionBody.kt`, `UpsertFunction.kt` | `Function` (with `FunctionBase`), `FunctionBody`, `UpsertFunction` |
| `schema/SchemaUtils.kt` | `SchemaUtils.Unquote`, `IdentifierRules.IsDelimited` / `SplitQualifiedName`, `PostgresqlProvider.Parse`, `PostgresqlObjectName.From`, `DbObjectName.ToTempCopyTable`, `PostgresqlIdentifier` |
| `schema/SqlTemplate.kt`, `Migrator.SCHEMA` / `FUNCTION` / `SIGNATURE` | `SqlTemplate`, the `Migrator` template tokens |

## Tests: what was ported

Ported tests keep the C# class and method names. "Adapted" means the assertion was changed and the test says why in
its KDoc. Tests that are not in the C# class are marked "Not in Weasel's class" in their KDoc.

### Weasel.Postgresql.Tests

| .NET test class | Status | Not ported, and why |
| --- | --- | --- |
| `Tables/TableTests` | 21 of 25 ported, 1 adapted | `cannot_specify_column_by_enum_automatically` and `add_type_by_dotnet_type_and_name`: the port has no .NET-type-to-column-type mapping (`AddColumn<T>`); tests name the types Weasel's mapping gives (`integer`, `varchar`, `uuid`). `schema_migration_uses_create_if_not_exists_for_create_deltas` and `adding_new_schema_does_not_drop_existing_tables_in_other_schemas`: `SchemaMigration` / deltas, issue #6. `add_index_to_table_with_fluent_interface_with_customization`: adapted, the `IndexMethod` assertion is covered by the index port. |
| `Tables/TableColumnTests` | all ported | `add_column_sql_geometry` names `geometry` instead of mapping NetTopologySuite's type. |
| `Tables/ForeignKeyTests` | all ported | `write_fk_ddl_with_PostgresqlObjectName`: one name type in the port, so it uses the by-name overload. |
| `Tables/marking_primary_key_columns` | all ported | |
| `Tables/creating_tables_in_database` | 8 of 12 ported, plus 2 added | Executed as DDL, checked in the catalog. `create_tables_with_indexes_concurrently_too_in_the_database` (PG ≤ 13 only) and the three `…_with_different_methods` variants (unique, sort order, predicate, `NULLS NOT DISTINCT`, concurrent): covered by the index port. The basic indexes variant is ported without `IsConcurrent`. |
| `Tables/computed_columns` | 0 of 6 ported | Every test reads the column back with FetchExisting or diffs it: issue #6. Replaced by three DDL tests (the `GENERATED ALWAYS AS (…) STORED` text, the column created and computed, `NOT NULL` generated columns can be added). |
| `Tables/using_default_values_in_tables` | all ported | |
| `Tables/table_storage_parameters` | 6 of 16 ported | `create_and_fetch_round_trip_reads_the_parameters_back` and `fetching_a_table_without_parameters_gives_an_empty_collection` read `pg_class.reloptions` directly instead of FetchExisting. `partitioned_parent_does_not_get_the_with_clause_but_every_partition_does`, `range_and_hash_partitions_carry_the_parameters_too`, `partitioned_table_parameters_land_on_the_partitions_and_round_trip_without_delta`, `partitioned_table_change_alters_each_existing_partition`: covered by the partitioning port. `matching_parameters_yield_no_delta`, `table_without_declared_parameters_has_no_delta_even_when_the_database_has_some`, `numeric_values_compare_numerically_and_case_insensitively`, `undeclared_actual_parameters_are_ignored`, `changed_parameter_is_an_update_with_an_alter_and_a_restoring_rollback`, `declared_parameter_on_a_table_that_has_none_is_an_update`: deltas, issue #6. |
| `Tables/storage_parameter_names_and_fluent_api` | all ported | `autovacuum_logging_takes_a_timespan`: a negative `java.time.Duration` replaces `Timeout.InfiniteTimeSpan`. |
| `SequenceTester` | 5 of 8 rows ported | `determine_that_it_is_missing` and `determine_that_it_is_already_there` (two rows): deltas, issue #6. `create_and_drop` checks `information_schema.sequences` instead of the delta. |
| `Functions/FunctionTests` | 5 of 17 ported | `can_build_function_in_database` checks `pg_proc` instead of `FunctionExistsAsync`. `existing_functions_extension_method`, `can_fetch_the_existing`, `can_fetch_the_delta_when_the_existing_does_not_exist`, `for_removal_mechanics`, `rollback_existing`, `can_fetch_the_delta_when_the_existing_matches`, `can_detect_a_change_in_body`, `can_apply_the_creation_delta`, `can_apply_a_changed_delta`, `can_apply_a_changed_delta_with_different_signature`, `can_rollback_a_function_change`, `rollback_a_function_creation`: introspection, deltas and rollback, issue #6. |
| `Functions/FunctionBodyTests` | all ported | |
| `Functions/UpsertFunctionTests` | all ported | Called with `select f(?, ?, ?)`, since the port has no `CallFunction`. |
| `PostgresqlObjectNameTests` | all ported, 1 adapted | `ShouldEqualsDbObjectName_IfQualifiedNameMatches`: Weasel compares qualified names case-insensitively. The port compares exactly, because `"Foo"` and `foo` are different objects. |
| `PostgresqlIdentifierTests` | all ported | |
| `identifier_quoting` | all ported, 3 adapted | See "Quoting" below. The `IndexDefinition` half of `names_the_caller_quoted_are_normalized_on_the_way_into_the_model` is covered by the index port. |
| `KeywordIdentifierTests` | 5 of 11 ported | Function, table and sequence rows, and `partition_rebuild_temp_table_uses_correct_quoting`. `view_ddl_quotes_keyword_schema_and_name`: views are not in this port. `index_ddl_quotes_keyword_schema_and_name`: covered by the index port. `hash_/list_/range_/default_partition_ddl_quotes_keyword_table_names`: covered by the partitioning port. `between` and `authorization` expect `quote_ident`'s output; see "Quoting". |
| `delimited_schema_name_round_trip` | 1 of 3 ported | `the_schema_is_held_without_its_delimiters` is ported. One DDL test is added (the table lands in the schema the catalog reports). `a_second_check_reports_nothing_to_do` and `a_later_change_is_applied_rather_than_silently_discarded`: `SchemaMigration.DetermineAsync` / `ApplyAllAsync`, issue #6. |
| `create_and_teardown_schemas` | not ported | Not DDL-only. It uses the connection extensions `CreateSchemaAsync` / `DropSchemaAsync` / `ActiveSchemaNamesAsync`, `SchemaMigration` with schema creation, and FetchExisting: issue #6. |

### Weasel.Core.Tests (the PostgreSQL rows)

| .NET test class | Status | Not ported, and why |
| --- | --- | --- |
| `DbObjectNameTests` | all ported | `Parse(provider, …)` is `SchemaUtils.parseObjectName`. `ToTempCopyTable` is an extension in `schema/SchemaUtils.kt`, because `DbObjectName` lives in `Identifier.kt`. |
| `check_constraint_conformance` | the PostgreSQL rows | The refusal tests are for MySQL, Oracle, SQLite and Firebird, which the port does not have. |
| `column_name_conformance` | all 5, PostgreSQL row | The generated-DDL test leaves out the index text (index port). |
| `identifier_rules_conformance` | all 10, adapted | Uses `Identifier` and `SchemaUtils`. Three rows differ: already-delimited pass-through, the empty name, and `price$`. See "Quoting". |
| `object_name_normalization_conformance` | all 7, PostgreSQL row | |
| `primary_key_order_is_honoured_by_every_provider` | all, PostgreSQL row | |
| `table_identifier_coverage_conformance` | all 4, PostgreSQL row | |
| `IdentifierValidationTests` | not ported | Weasel's `IdentifierValidation.FindProblem` rejects `;`, `'`, line breaks and leading or trailing whitespace, because Weasel quoted by heuristics. The port quotes every name like `quote_ident` and refuses only an empty name, a NUL and more than 63 bytes. The fuzz round trip in `IdentifierTests` (issue #1) covers this. Whether to also refuse leading or trailing whitespace as a typo guard is open; see "Open questions". |
| `referencing_tables_first` | not ported | `ReferencingTablesFirst` orders managed tenant partitions for data removal (weasel#890): the partitioning and tenancy port. |
| `CharacterColumnLengthTests` | not ported | Column widening in deltas, issue #6. |
| `Sequences/*` (HiLo) | not in this area | HiLo id generation is the storage (Marten) layer's. |

## Quoting

The port quotes like PostgreSQL's `quote_ident` (`Identifier`). Weasel's own rules differ, and these Weasel
expectations are asserted differently:

- **Weasel has no-quote cases that `quote_ident` quotes.** Weasel leaves a column-name keyword (`between`,
  `timestamp`, `bigint`) bare outside a function name, and a type/function-name keyword (`left`, `authorization`)
  bare in a function name. It also leaves `$` and non-ASCII letters bare. `quote_ident` quotes all of these. A quoted
  lower-case name resolves to the same object, so the DDL means the same thing. Marten's ordinary names
  (`mt_doc_*`, `id`, `data`, `mt_version`, …) are written identically either way.
- **The port has no function usage.** `Function` identifiers are quoted like every other name.
- **Already-delimited names.** Weasel's `QuoteName("\"orders\"")` passes the name through. `quote_ident` quotes it
  again. The port strips the delimiters where a name enters the model, as Weasel also does
  (`PostgresqlObjectName`, `TableColumn`, `ForeignKey`, `PrimaryKeyName`): `Table(String)`, `Table(DbObjectName)`,
  `TableColumn`, `ForeignKey`, `Table.primaryKeyName`, `Sequence`, `Function`, `FunctionBody`. Each is then quoted
  once on the way out. `DbObjectName.parse` in `Identifier.kt` (not in this area) still does no unquoting, so the
  model uses `SchemaUtils.parseObjectName`.
- **The empty name.** Weasel returns `""` unchanged. `Identifier.of("")` throws.

## API decisions and deviations

- **`DbObjectName` equality is case-sensitive.** Weasel's is case-insensitive. `Table.moveToSchema` still compares
  schemas case-insensitively, as Weasel does.
- **The default primary key name is clipped** to 63 bytes, the name PostgreSQL stores. Weasel reports the unclipped
  `pkey_<table>_<cols>` and lets PostgreSQL truncate it. `Identifier.of` refuses a name longer than 63 bytes, so the
  DDL needs the clipped name anyway.
- **The primary key order pin** (`setPrimaryKeyOrder`, `hasExplicitPrimaryKeyOrder`) orders `primaryKeyColumns`, the
  `PRIMARY KEY (…)` list and the default key name, as Weasel's `ApplyPrimaryKeyOrder` does.
- **Foreign key layout is Weasel's byte for byte.** A cascade clause follows the closing parenthesis directly
  (`REFERENCES public.states(id)ON DELETE CASCADE`), each clause ends its own line, and `;` follows on the next line.
  The foundation had put a newline before the clause.
- **`Function.writeDropStatement` writes the drop statements as given**, as `FunctionBase.WriteDropStatement` does.
  The foundation appended `cascade`, but Weasel only does that in its delta's `WriteDropFunction` (issue #6).
- **A function's body** is written as given, followed by a newline (`Body()`). `forRemoval` gives a removed function
  with no drops. Drops are the given list if it is non-empty; otherwise `drop function if exists <signature>;`, with
  the signature parsed from `body()`, so `UpsertFunction`'s drop comes from its generated text, as in Weasel.
- **`SERIAL` / `BIGSERIAL` / `SMALLSERIAL` are upper case**, as Weasel writes them (`id SERIAL`). The foundation had
  lower-cased them. The obsolete spellings `serial()`, `bigSerial()` and `smallSerial()` are kept for the ported tests.
- **`defaultValue(Double)`** writes a plain decimal (`5.5`, `5`, never an exponent) and refuses NaN and infinity.
- **`defaultValueFromSequence`** writes the sequence's quoted name inside the `nextval('…')` literal (foundation
  behaviour, kept). Weasel writes the raw qualified name; for a lower-case name the two are identical, and the quoted
  one is what `regclass` needs for a mixed-case name.
- **`ColumnCheck` is an abstract class with an optional `name`**, as in Weasel, instead of the foundation's interface.
  The name is written as an `Identifier` (Weasel wrote it raw). `SerialValue`, `BigSerialValue` and
  `SmallSerialValue` are ported.
- **Function arguments** (`toArgumentName`, `p_<column>`) are quoted like `quote_ident` and clipped. Weasel wrote them
  raw, so a column named `Order Date` produced a broken function. `toFunctionArgumentDeclaration` keeps Weasel's
  quirk of mapping `nvarchar…` to `nvarchar` (the foundation had mapped it to `text`).
- **`TableColumn.hashCode`** hashes the raw type, so it agrees with `equals`. Weasel hashes the sized type. Type
  synonyms (`ConvertSynonyms`) are left to the deltas of issue #6, as are `HasSameDefaultAndNullability`,
  `MatchesForDelta`, `WriteDriftCorrections` and `TableCheckConstraint.Canonicalize` / `Matches`.
- **`Sequence` with an owner but no owner column** throws. Weasel writes a broken `OWNED BY table.;`.
- **`UpsertFunction`** names a missing column in its error. Weasel throws `NullReferenceException`.
- **Templates and ownership.** `buildTemplate` substitutes the schema and function names quoted like `quote_ident`
  (Weasel substituted them raw). `FunctionBody.toOwnershipCommand` writes the owner as an `Identifier`. Weasel spliced
  it between double quotes by hand, which is the identifier-quoting class of injection: `OWNER TO app_owner` rather
  than `OWNER TO "app_owner"`, the same role.
- **Ported pure model logic beyond the tests:** `ForeignKey.tryToCorrectForLink` with `Table.postProcess` (Marten's
  conjoined-tenancy key widening, published in one assignment as Weasel does) and `Table.readOtherTables`.
  `Table.markPrimaryKeyColumns` is `internal` and is for issue #6's introspection.

## Storage parameters (issue #1)

`StorageParameters` is an ordered map with case-sensitive keys, like Weasel's `OrderedDictionary`. Names are
lower-cased when written, so two spellings of one parameter are refused with Weasel's message ("more than once …
StorageParameterNames") rather than rendered twice. `toast.*` is refused. Errors are `IllegalStateException` (Weasel:
`InvalidOperationException`). `storageParameters[name] = null` removes the parameter.

- **Names** must match `[a-z_][a-z0-9_]*` after lower-casing, and are written as an `Identifier`.
- **Values** are rendered by type:
  - integers through `appendNumber`;
  - booleans as `True` / `False`, Weasel's `Convert.ToString` rendering (PostgreSQL folds it);
  - `Double` / `Float` / `BigDecimal` as a plain decimal (`0.05`, `70`);
  - a string that is a plain number or a plain word bare, which is Weasel's output for every realistic value;
  - anything else as an escaped literal. PostgreSQL accepts `'…'` for every reloption.

  Weasel wrote any `[A-Za-z0-9_.+-]+` bare, so a value of `1--` commented out the rest of the line. The ported
  tests assert that a hostile value either stays a literal or reaches PostgreSQL as one value (22023).
- `fillFactor`, `withStorageParameter`, `withFillFactor`, `withAutovacuum` (`@JvmOverloads`, nullable arguments),
  `withParallelWorkers` and `withAutovacuumLogging(java.time.Duration?)` are on `Table`. A negative duration means
  PostgreSQL's `-1`.
- `StorageParameters.clause()` is kept. `Table` uses `writeClause(writer, owner)`. **For the partitioning port:** a
  partition's `WITH (…)` is `parent.storageParameters.writeClause(writer, partitionName)`, or `writeList` for the
  list alone. Weasel puts the parent's parameters on every partition and none on the parent.

## Open questions

- Whether to refuse a name with leading or trailing whitespace (Weasel's typo guard, `IdentifierValidationTests`).
  `quote_ident` accepts one, and the port does too.
