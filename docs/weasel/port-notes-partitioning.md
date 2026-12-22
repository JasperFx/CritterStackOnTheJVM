# Weasel port notes: table partitioning (issue #5)

> **Issue #6 update:** parsing, matching, deltas, partition introspection and the managed partitions' database
> operations are ported: see [port-notes-6-indexes-partitioning.md](port-notes-6-indexes-partitioning.md). The
> "not ported (#6)" entries below are superseded by it and by [ledger/indexes-partitioning.tsv](ledger/indexes-partitioning.tsv).

Source: `Weasel.Postgresql/Tables/Partitioning/*.cs`, `Tables/Table.Partitioning.cs` and, because
`ManagedRangePartitions` needs it, `Weasel.Core/Partitioning/RollingWindowPolicy.cs` + `PartitionPeriod.cs`.
Port: `weasel/src/main/kotlin/net/jasperfx/weasel/tables/partitioning/`. Tests:
`weasel/src/test/kotlin/net/jasperfx/weasel/tables/partitioning/` (103 tests, run with
`./gradlew :weasel:test --tests 'net.jasperfx.weasel.tables.partitioning.*'`).

## Files

| Kotlin | Weasel |
| --- | --- |
| `TablePartitioning.kt` | `IPartitionStrategy` (DDL half), `IPartition` (`Partition`), `PartitionExtensions.WriteDefaultPartition`, partition naming |
| `PartitionValue.kt` | `PartitionExtensions.FormatSqlValue` / `NormalizePartitionValue` / `EscapeLiteral`, as a typed value |
| `HashPartitioning.kt` | `HashPartition`, `HashPartitioning` |
| `ListPartitioning.kt` | `ListPartition`, `ListPartitioning`, `IListPartitionManager` (`ListPartitionManager`) |
| `RangePartitioning.kt` | `RangePartition`, `RangePartitioning`, `IRangePartitionManager` (`RangePartitionManager`) |
| `ManagedListPartitions.kt` | `ManagedListPartitions`, its self-contained half |
| `ManagedRangePartitions.kt` | `ManagedRangePartitions`, its self-contained half |
| `RollingWindowPolicy.kt` | Weasel.Core's `RollingWindowPolicy`, `TimeWindowPartition`, `PartitionPeriod` |

## Tests: .NET class to Kotlin

| .NET test class | Status | Why / what |
| --- | --- | --- |
| `table_partitioning` | Ported 4 of 6 | Creates run against PostgreSQL. Not ported: `detect_happy_path_difference_with_partitions`, `fetch_existing_table_with_range_partition` (deltas, introspection: #6). |
| `hash_partitions` | Ported 2 of 5 | `write_sql_for_partition_by_hash` also checks the catalog's bounds. Not ported: `reattaching_a_partition_is_not_drift`, `fetch_the_existing_tables`, `parse_expression` (#6). |
| `hash_partition_ordering` | Not ported | `CreateDelta` over a read-back partitioning (#6). |
| `list_partitions` | Ported 4 of 8, +1 | Creates check the catalog. Not ported: both `parse_*` and both `fetch_*` (#6). Added `a_long_partition_name_is_clipped_as_postgresql_clips_it`. |
| `range_partitions` | Ported 3 of 5 | Not ported: `fetch_existing_table`, `parse_expression` (#6). |
| `list_partition_equality` | Ported 6 of 6 | Values are typed; the "read-back" side is the unquoted text PostgreSQL echoes (`ListPartition("twenties", 20) == ListPartition("twenties", "20")`). |
| `list_partition_suffix_sanitization` | Ported 3 of 3 (7 cases) | |
| `partition_value_literal_escaping` | Ported 4 of 4 | Through `PartitionValue.of(x).toSql()`. |
| `partition_values_with_quotes_round_trip` | Ported 1 of 2, +2 | `quoted_value_provisions_and_does_not_execute_injected_sql` goes through the manager's DDL (Weasel's `AddPartitionToAllTables` is #6) and also checks a row with the raw value routes to the partition. Not ported: `quoted_value_can_be_dropped` (runtime drop/rebind, #6). Added the issue #1 hostile tests: `hostile_list_value_and_suffix_create_exactly_one_partition` (5 payloads with `'`, `"`, `;`, `--`, `\`) and `hostile_hash_suffix_and_range_bounds_stay_names_and_values`. |
| `range_partition_value_formatting` | Ported 10 of 10 (13 cases) | Culture tests switch the JVM default `Locale`. Decimal bounds are quoted, see deviations. |
| `integer_list_partition_round_trip` | Not ported | Both tests are delta / fetch (#6). Integer values written as numbers are covered by `range_partition_value_formatting` and `range_partitions.create_table`. |
| `partition_creation_is_idempotent` | Ported 4 of 4 | Against PostgreSQL. |
| `partition_manager_guards` | Ported 7 of 9 | Not ported: `the_internal_literal_overload_is_not_guarded` (`AddPartitionWithSqlLiterals` is the introspection read path, #6; there is no SQL-literal overload), `a_null_manager_is_still_an_argument_null_exception` (non-null Kotlin parameter: the compiler refuses null). |
| `managed_list_partition_table_names` | Ported 3 of 7 | Not ported: the two concurrent-index tests (migration apply, #6) and the two `ReadOtherTables` foreign-key-stripping tests (#6). |
| `managed_list_partitions_are_snapshots` | Ported 1 of 1 | The writer is `publishValues` (the in-memory end of `InitializeAsync`); the database reload is #6. |
| `managed_list_partitions` | Ported 3 of 23 (adapted), +2 | `migrate_tables_smoke_test`, `managed_partition_with_default_suffix_is_idempotent`, `bucketed_values_registered_together_share_one_partition`: registry published in memory, tables created from their DDL, partitions read from `pg_inherits`. Added `suffixes_that_sanitize_alike_share_one_partition` (deviation below) and `a_null_suffix_means_the_value_lower_cased`. The other 20 drive the registry, add/widen/drop partitions at runtime, or diff (#6). |
| `managed_list_partitions_with_foreign_keys` | Not ported | Runtime partition drop/rebind against referenced tables (#6). |
| `managed_range_partitions` | Ported 3 of 14 | `the_window_is_a_pure_function_of_policy_and_clock`, `declaring_static_ranges_alongside_a_manager_is_rejected`, and `the_whole_window_is_provisioned_when_the_table_is_created` (through DDL). The other 11 are migration deltas or `ApplyAsync`/`RollForwardAsync`/`DropAgedPartitionsAsync` (#6). |
| `RollingWindowPolicyTests` (Weasel.Core.Tests) | Ported 17 of 17 (29 cases) | |
| `partitioning_deltas` | Not ported | `CreateDelta` (#6). |
| `detecting_table_deltas_with_partitions` | Not ported | Deltas and migration (#6). |
| `a_partitioning_rebuild_locks_the_table` | Not ported | Migration apply of a partitioning rebuild (#6). |
| `rebuilding_a_table_to_change_its_partitioning` | Not ported | Migration rebuild (#6). |
| `concurrent_indexes_on_partitioned_tables` | Not ported | Concurrent index migration on partitions (#6, and indexes). |
| `resuming_a_half_built_partitioned_index` | Not ported | Index migration resume (#6). |
| `long_child_index_names_on_partitioned_tables` | Not ported | Child index naming in the concurrent-index migration (#6, indexes). |
| `foreign_keys_to_partitioned_tables` | Not ported | Introspection of cloned foreign keys (#6). |

## Not ported (issue #6)

- `IPartitionStrategy.CreateDelta`, `PartitionDelta`, `Table.IgnorePartitionsInMigration` (used only by deltas).
- `ReadPartitionsAsync`, `HasExistingDefault`, `HashPartition.Parse`, `ListPartition.Parse`, `RangePartition.Parse`,
  `GetSuffixName`, `GetStringWithinParantheses`, `AddPartitionWithSqlLiterals`, `AddRangeWithSqlLiterals`.
- `ManagedListPartitions`: `ResetValues`, `InitializeAsync`, `ForceReload`, `AddPartitionToAllTables`,
  `DropPartitionFromAllTables`, `DropPartitionFromAllTablesForValue`, bucket resolution against existing bounds,
  rebind/widen, the `IDatabaseInitializer` / `FeatureSchemaBase` plumbing, `PartitionMigrationStatus`,
  `TablePartitionStatus`.
- `ManagedRangePartitions`: `ApplyAsync`, `RollForwardAsync`, `DropAgedPartitionsAsync`, `ResolveManagedTables`.
- `PartitionValue.normalizeLiteral` (Weasel's `NormalizePartitionValue`) is ported and tested, ready for #6's read-back.

## API decisions and deviations

- **Partition values are values, not SQL.** Weasel stored every list value and range bound as SQL literal text built
  by `FormatSqlValue` (`'…'` spliced by hand, the CVE class). Here they are `PartitionValue`s: `Text` written with
  `SqlText.appendEscapedLiteral` (`quote_literal`, `E'…'` when there is a backslash), `Integer` with
  `appendNumber`, `Bool` as a keyword. `PartitionValue.of(any)` is `FormatSqlValue`: ints/longs/shorts/bytes as
  numbers, booleans as keywords, `OffsetDateTime`/`ZonedDateTime`/`Instant` as `'yyyy-MM-dd HH:mm:ss[.ffffff]+hh:mm'`,
  `LocalDateTime` as `'yyyy-MM-dd HH:mm:ss[.ffffff]'`, `LocalDate` ISO, anything else (text, uuid, decimal, enum)
  as text via `toString()`. Locale-independent.
- **Decimal / floating-point bounds are quoted** (`'1.5'`, which PostgreSQL coerces to the column type) where
  Weasel wrote bare `1.5`: `SqlText` writes runtime values only as escaped literals or longs.
- **Constructors take raw values.** `ListPartition("admin", "admin")` and `RangePartition("twenties", 20, 29)` take
  values through `PartitionValue.of`; in Weasel the same calls took SQL literals (`"'admin'"`). The primary
  constructors take `List<PartitionValue>` / `PartitionValue`.
- **Equality** compares normalized values (Weasel's `NormalizePartitionValue` semantics): an int 20 equals the text
  "20"; timestamps compare as UTC instants whatever offset they are rendered in.
- **Partition columns are identifiers.** Weasel's `PartitionBy*(columnOrExpressions)` wrote the strings raw; every
  use in Weasel and Marten is a plain column, so they go through `Identifier.of`. An expression partition key would
  need an explicit fragment API.
- **Names.** Partition tables are `<parent name>_<suffix>` in the parent's schema, through `Identifier.ofTruncated`
  (clipped to 63 bytes like PostgreSQL), written with `appendIdentifier`. `partitionTableNames` returns the same
  clipped names. Weasel lower-cased the parent name in `PartitionTableNames` but not in the DDL; here both use the
  parent's name as it is (identical for every lower-case table, which is every Marten table).
- **Quoting follows `quote_ident`** (port-wide rule): a suffix with `-`, `"` or upper case is quoted rather than
  rejected. List suffixes are still sanitized to `[a-z0-9_]` (Weasel's `SanitizeSuffix`), because that decides the
  partition table's name; hash and range suffixes are only lower-cased, as in Weasel, and safe because quoted.
- **Managed list partitions group by the sanitized suffix.** Weasel's `IListPartitionManager.Partitions()` grouped by
  the raw suffix, so `a-b` and `a_b` produced two `ListPartition`s for the one table `<t>_a_b` and `CREATE TABLE IF
  NOT EXISTS` silently dropped the second's values; its runtime path (`resolveBuckets`, weasel#391) already grouped
  by the sanitized suffix. The DDL path now agrees.
- **`ManagedListPartitions`** exposes `table` (the registry), `schemaObjects()`, `values` (the snapshot) and
  `publishValues` / `addValues` (copy-on-write, `@Volatile` snapshot, as weasel#583), the in-memory ends of
  `InitializeAsync` / `ResetValues`. A null suffix means the value lower-cased.
- **`ManagedRangePartitions`** takes a `java.time.Clock` for .NET's `TimeProvider`; `RollingWindowPolicy` works in
  `OffsetDateTime` (UTC) for `DateTimeOffset`; `FirstDayOfWeek` is a constructor parameter (an `init`-only property in
  C#); `TryParseSuffix(out)` returns `OffsetDateTime?`.
- **Exceptions.** `InvalidOperationException` is `IllegalStateException` (`check`), `ArgumentOutOfRangeException`
  is `IllegalArgumentException` (`require`).
- `expectedPartitions()` / `expectedRanges()` are public (private in Weasel), for #6 and for index DDL.
- `HashPartition` implements `Partition` (Weasel's had the method without the interface).
- The `HashPartitioning(columns, suffixes)` constructor, and the mutable `suffixes` property, replace C#'s
  `{ Columns = …, Suffixes = … }` initializer.

## Needs in Table.kt

Nothing blocking. For a later pass:

- `Table.partitionByHash(vararg columns)`/`suffixes` overloads to mirror Weasel's (only the `HashPartitioning` form
  exists, which is all this port needs).
- `IgnorePartitionsInMigration` belongs with deltas (#6).
- `StorageParameters.clause()` is a placeholder returning `""`; partitions append it (`appendFragment`) as Weasel
  does, so they pick up storage parameters once it is ported.
