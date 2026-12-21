# Weasel port, issue #6: other schema objects, and the low-level tests

The schema objects other than tables (functions, sequences, views, triggers, user-defined types, stored procedures,
extensions), each read back from the catalog and compared on #6's contract (`SchemaObject.configureQueryCommand` /
`createDelta`, `SchemaMigration.determine`, `Migrator.applyAll`). The low-level JDBC tests and Weasel.Core's storage
runtime tests are accounted for in `docs/weasel/ledger/objects-lowlevel.tsv`.

The C# sources are Weasel.Postgresql's `Functions/Function.cs` and `FunctionDelta.cs`, `Views/View.cs` and
`MaterializedView.cs`, `Triggers/Trigger.cs`, `Types/UserDefinedType.cs`, `Procedures/StoredProcedure.cs`,
`Extension.cs`, `Canonicalization.cs`, `SchemaObjectsExtensions.cs`, and Weasel.Core's `ViewBase`, `ViewDefinition`,
`ViewSqlNormalizer`, `TriggerBase`, `StoredProcedureBase` and `FunctionBase`.

## Where things are

| Kotlin | Weasel |
| --- | --- |
| `functions/Function.kt` (introspection added), `functions/FunctionDelta.kt` | `Function` (`ConfigureQueryCommand`, `FetchExistingAsync`, `FindDeltaAsync`), `FunctionDelta`, `WriteDropFunction` / `WriteReplaceFunction` |
| `functions/Canonicalization.kt` | `Canonicalization.CanonicizeSql` / `ReplaceMultiSpace` |
| `views/View.kt` | `View`, `MaterializedView` (with `ViewBase`) |
| `views/ViewDefinition.kt`, `views/ViewSqlNormalizer.kt` | Weasel.Core's `ViewDefinition`, `ViewSqlNormalizer` |
| `triggers/Trigger.kt` | `Trigger` (with `TriggerBase`, `TriggerTiming`, `TriggerEvents`) |
| `types/UserDefinedType.kt` | `UserDefinedType` |
| `procedures/StoredProcedure.kt` | `StoredProcedure` (with `StoredProcedureBase`) |
| `Extension.kt` | `Extension` |
| `SchemaObjects.kt` (`@file:JvmName("SchemaObjects")`) | `SchemaObjectsExtensions`: `applyChanges`, `migrate`, `create`, `drop`, `ensureSchemaExists`, `createSchema`, `dropSchema`, `resetSchema`, `activeSchemaNames`, `existingTables`, `existingFunctions`, `functionExists`, `findExistingFunction`; plus `readBack` (run one object's introspection on its own). `DropAndCreateDelta` is in `schema/SchemaObjectDelta.kt` |

`Sequence.kt` needed nothing more.

## The object type matrix

`object_type_support_matrix` (Weasel.Core.Tests, PostgreSQL rows) asserts this table against the weasel module's
classes: every row is a `SchemaObject`, and every concrete public `SchemaObject` is a row or named as infrastructure.
Add a row here and in the test when you add an object type.

| Object type | Class |
| --- | --- |
| Table | `critterstack.weasel.tables.Table` |
| Sequence | `critterstack.weasel.Sequence` |
| View | `critterstack.weasel.views.View` |
| MaterializedView | `critterstack.weasel.views.MaterializedView` |
| Function | `critterstack.weasel.functions.Function` |
| Extension | `critterstack.weasel.Extension` |
| Trigger | `critterstack.weasel.triggers.Trigger` |
| StoredProcedure | `critterstack.weasel.procedures.StoredProcedure` |
| UserDefinedType | `critterstack.weasel.types.UserDefinedType` |

Infrastructure (exempt by name): `critterstack.weasel.functions.UpsertFunction`, `critterstack.weasel.schema.SchemaExistenceCheck` (the migrator's missing-schema bookkeeping, as in Weasel).

## Tests: what was ported

Ported tests keep the C# class and method names; tests not in the C# class say so in their KDoc. PostgreSQL tests
use their own `o6_`-prefixed schemas, created and dropped by the test class.

### Weasel.Postgresql.Tests

| .NET test class | Status |
| --- | --- |
| `Functions/FunctionTests` | all 17 (5 from #5, 12 here), schema `o6_functions`, plus 3 added: a composite determine reading both result sets, the update DDL, and #5's DDL tests. `FunctionExistsAsync` / `ExistingFunctionsAsync` / `FindExistingFunction` are `Connection.functionExists` / `existingFunctions` / `findExistingFunction`. `RollbackAllAsync` is `SchemaMigration.rollbackAll`. |
| `Views/ViewTests`, `Views/creating_views_in_database` | all, plus a materialized view round trip, a changed view, `CREATE_ONLY` on a missing view, delimited names |
| `Triggers/TriggerTests` | all 6, plus the full DDL and the empty-events refusal |
| `Types/UserDefinedTypeTests` | all 8, plus escaped labels and quoted field names, and the drop statements |
| `Procedures/StoredProcedureTests` | all 7, plus a removed procedure |
| `ExtensionTests` | ported with `tablefunc` instead of `pgcrypto` (an extension is database-wide and the drop cascades; nothing else here installs `tablefunc`), plus name normalisation |
| `SchemaObjectExtensionsTests` | all 4, plus a hostile schema name through every helper |
| `KeywordIdentifierTests` | the view, index and hash/list/range/default partition rows (the six #5 left), against the index and partitioning ports' code. The hash and list rows match ignoring case, since Weasel writes those statements in lower case. |
| `PostgresqlProviderTests` | `canonicizesql_supports_tabs_as_whitespace`, `replaces_multiple_spaces_with_new_string` (in `functions/CanonicalizationTests`). The rest is .NET type mapping: deferred. |
| `CommandBuilderTests` | `append_parameters_with_one_at_the_end`, `…_multiples_at_end`, `…_multiples_in_the_middle` in `WeaselCommandBuilderTests`, against spike 1's builder: the template keeps `?` and the caller binds in order, where Weasel rewrites to `:pN`. The rest: n/a (named parameters, DbParameter objects). |

### Weasel.Core.Tests

| .NET test class | Status |
| --- | --- |
| `ViewDefinitionTests` (and its nested `the_defect`, `guards`, `per_dialect_delimiters`) | all, as JUnit `@Nested` classes |
| `ViewSqlNormalizerTests` | all, theory rows as `@MethodSource` |
| `object_type_support_matrix` | the PostgreSQL rows; the other five providers have no JVM counterpart |

### Accounted for, not ported

The ledger (`objects-lowlevel.tsv`) says where each goes. In short:

- **n/a**: ADO.NET command and parameter objects (`NpgsqlCommand` extensions, named parameters, `DbParameter`
  objects, `DbDataReader` wrappers, xUnit version attributes); Weasel.Core's dialect-neutral builder layer (one
  dialect here); .NET-only concerns (trim annotations, runtime-async, closing generics over value types for AOT);
  pluggable serializers ("JSON serialization is not pluggable"); dirty tracking ("no automatic dirty checking").
- **deferred**: .NET-to-PostgreSQL parameter type mapping (`weasel CommandBuilder: parameter types`); the storage
  runtime (Weasel.Storage's batch executor, document storage, event loading and appending, flat tables, union types,
  HiLo) to the storage module; SequentialGuid to core's `SequentialGuid`; LINQ fragments to the storage module.
- **adapted**: `playing_with_npgsql_batch` (CommandBuilderTests.can_use_the_batcher), and two
  `parameter_count_reports_the_current_command` rows (CommandBuilderTests.statement_1_…).

## API decisions and deviations

- **Function introspection reads two result sets**, Weasel's: `pg_get_functiondef`, then one drop statement per
  overload, built by the server. The drop is formatted with `%I` (Weasel: `%s`), so a schema or function name that
  needs quoting comes back quoted; for ordinary names the text is identical. Both result sets are always read, so the
  function composes with other objects in one `determine` round trip.
- **`FunctionDelta` for a missing function writes the create statement.** Weasel's `WriteUpdate` calls
  `WriteReplaceFunction(Actual!, …)` and relies on the migrator to handle CREATE.
- **A view's delta compares through `ViewSqlNormalizer`** (whitespace and case outside literals ignored, trailing `;`
  dropped). Weasel's PostgreSQL view compares the raw texts case-insensitively, so any view not written in
  PostgreSQL's own line layout reported UPDATE on every check. PostgreSQL still re-renders some SQL (qualified
  columns, casts); such a view still reports UPDATE, as in Weasel.
- **A missing view is CREATE.** Weasel reports UPDATE, which `AutoCreate.CREATE_ONLY` then refuses.
- **Replace-whole objects use `DropAndCreateDelta`** (Weasel's non-generic `SchemaObjectDelta`): the update drops,
  guarded, and creates. Its rollback of a creation drops the object (Weasel writes no rollback), and its restoration
  of a previous state writes nothing (Weasel throws `NotSupportedException`). It carries an invalid reason, so a
  refused migration names why.
- **Triggers.** `TriggerEvents` (a .NET flags enum) is `Set<TriggerEvent>`, rendered in the stable order
  INSERT, UPDATE, DELETE, TRUNCATE. The trigger's name is an `Identifier`, the target a `DbObjectName`, and the
  function call and `WHEN` condition are developer SQL (`appendFragment`). Weasel compared a second form with the
  table unqualified; the target here is always qualified, as `pg_get_triggerdef` writes it.
- **User-defined types.** The factories are `enumType` (Weasel: `Enum`, a reserved word in Java), `domain` and
  `composite` (`vararg Pair<String, String>`, or a `Map` for Java). Enum labels are written with
  `appendEscapedLiteral` (`quote_literal`), field names as identifiers. A changed type is INVALID, as in Weasel; the
  delta's reason says the type cannot be changed in place. The comparison maps only the four spellings Weasel's regex
  catches (`character varying`, `timestamp with[out] time zone`, `double precision`), so `int` written by the
  developer still reads back as `integer` and reports INVALID, as in Weasel.
- **Stored procedures.** Weasel's `Canonicize` joins lines with `Environment.NewLine`; here `\n` (both sides go
  through it). A procedure marked removed is dropped by its delta.
- **Extensions** write the name as an `Identifier`, so `uuid-ossp` is `"uuid-ossp"` (Weasel wrote it bare, which
  PostgreSQL refuses).
- **`existingTables` / `existingFunctions` bind the schema list as one `text[]` parameter**, as Weasel does with
  `ANY(:schemas)`; `functionExists` compares the name with `=` (Weasel: `like`, so `_` in a name matched any
  character).
- **`createSchema` is `create schema if not exists`**, the statement Weasel's `CreateSchemaStatementFor` writes.

## Merged into the #6 core (schema/**)

- `SchemaMigration.rollbackAll(conn, migrator)` is the member the migrator area added (run through
  `Migrator.executeRollback`); the extension is gone.
- `DropAndCreateDelta` is in `schema/SchemaObjectDelta.kt`, beside `SimpleSchemaObjectDelta`.
- `Extension` is a `ProvisioningSchemaObject`: its install runs as a command of its own under the provisioning timeout.
- Still to fold: `critterstack.weasel.SchemaObjects` (`applyChanges`, `migrate`, `create`, `drop`, the catalog helpers)
  overlaps the migrator area's `critterstack.weasel.schema.SchemaObjects`; both are kept, under different packages.
