# Port notes: the migrator and database layer (issue #6)

**Date:** 2026-12-21. **Issue:** [#6](https://github.com/JasperFx/CritterStackOnTheJVM/issues/6) (schema introspection,
diff and apply), the migrator/database area. **Module:** `weasel`. **Source:** Weasel's `Weasel.Core` (`Migrator`,
`SchemaMigration`, `Migrations/*`, `MultiTenancy/*`) and `Weasel.Postgresql` (`PostgresqlMigrator`, `PostgresqlDatabase`,
`DatabaseWithTables`, `AdvisoryLock*`, `SchemaExistenceCheck`, `SchemaObjectsExtensions`, `SchemaUtils.DropSchema`,
`Migrations/*`, `Connections/*`, `MultiTenancy/*`).

Every test method of this area's Weasel test files is accounted for: 264 ported under their own names, 33 in
[`ledger/migrator-database.tsv`](ledger/migrator-database.tsv) (4 adapted, 29 n/a). Run them with
`./gradlew :weasel:test --tests 'critterstack.weasel.migrations.*' --tests 'critterstack.weasel.locks.*' --tests
'critterstack.weasel.tenancy.*'`, on PostgreSQL latest and 15 (`-Dspike.pg=15`).

## Where the code is

| Package | What | Weasel |
|---|---|---|
| `critterstack.weasel.schema` | `Migrator` (apply, scripts, templates, migration files, privileges, retries classification, fingerprint table name, provisioning timeout), `PostgresqlMigrator` (now its own file), `SchemaMigration` (batched determine, re-read, rollback, `toDropFileName`), `InsufficientDatabasePrivilegeException`, `SchemaExistenceCheck`, `SchemaObjects` (`SchemaObjectsExtensions`), `SchemaUtils.dropSchema`, `ExceptionChain` | `Migrator`, `PostgresqlMigrator`, `SchemaMigration`, … |
| `critterstack.weasel.migrations` | `Database` / `DatabaseBase` / `PostgresqlDatabase` / `DatabaseWithTables`, `FeatureSchema` / `FeatureSchemaBase`, `GlobalLock` / `AttainLockResult` / `ReconnectionOptions`, `SchemaFingerprint`, `TimedLock`, `DatabaseValidationException`, `DatabaseDescriptor` / `DatabaseId`, `Databases.applyAllConfiguredChangesWithRetries`, `DatabaseSpecification`, `PostgresqlDatabases` (exists / drop / kill / names), `SingleServerDatabaseCollection` | `Migrations/*`, `IDatabase`, `DatabaseExtensions`, `CommandExtensions` |
| `critterstack.weasel.connections` | `DataSourceFactory`, `DefaultDataSourceFactory`, `SingleDataSourceFactory`, `JdbcUrls` | `Connections/*`, `NpgsqlConnectionStringBuilder` |
| `critterstack.weasel.locks` | `AdvisoryLocks` (global session / transaction locks on a connection), `AdvisoryLock` (+ `AdvisoryLockOptions`, `AdvisoryLockHolder`, `AdvisoryLockConnection`) | `AdvisoryLockExtensions`, `AdvisoryLock`, `AdvisoryLockConnection` |
| `critterstack.weasel.tenancy` | `MasterTableTenancyBase`, `MasterTableTenancyOptions`, `MasterTenantTableDialect`, `PostgresqlMasterTenantTableDialect`, `MasterTenantStatus` / `Lookup` / `Resolution` | `MultiTenancy/*` |

Marten convergence: the fingerprint table `weasel_schema_fingerprints (fingerprint, applied_at)` and its legacy
`weasel_schema_fingerprint`, the 25-stamp cap, the SHA-256 (upper-case hex) over the objects' create DDL sorted by
qualified name; Marten's `mt_tenant_databases (tenant_id, connection_string, disabled)`; advisory lock keys as bigint
(classid/objid split for `pg_locks`); the guarded `DO` block for schema creation; the `.drop` file name.

## Changes to `schema/Migrator.kt` and `schema/SchemaMigration.kt` (for the merge)

Behaviour aligned with Weasel (each was a simplification in the #6 core):

- `Migrator.writeUpdate`: CREATE writes `schemaObject.writeCreateStatement` (was `delta.writeUpdate`); UPDATE
  `delta.writeUpdate`; INVALID drops and recreates the object, or throws `SchemaMigrationException` when
  `refuseDestructiveChanges` is set (weasel#600). Merged with the table area: a rebuild-in-place delta
  (`SchemaObjectDeltaWithRebuild`) rebuilds instead, and a creation holds back deferred foreign keys
  (`writeCreateWithoutDeferredForeignKeys`). The warning and the refusal use `DestructiveChange`'s wording.
- `SchemaMigration.writeAllRollbacks`: in `migrator.orderRollbacks(deltas)` order (Weasel's, not reversed); CREATE
  writes `schemaObject.writeDropStatement` (was `delta.writeRollback`); INVALID drops, then restores the previous state,
  unless it rebuilt in place, which rolls back with its reverse rebuild.
- `SchemaMigration.assertPatchingIsValid`: Weasel's rules. NONE no longer refuses creates or updates (nothing is applied
  under NONE anyway); an INVALID delta is refused by anything but ALL unless it rebuilds in place; CREATE_ONLY also
  refuses updates.
- `SchemaMigration.schemas` / `changedSchemas`: from every object's `allNames()`, with `public` left out (Weasel's
  `Schemas`). The migrator creates `schemas` before applying.
- `Migrator.applyAll(conn, migration, autoCreate, logger)` keeps its signature. It now logs each drop-and-recreate to
  `logger.destructiveChange` and calls `protected open fun executeDelta(migration, conn, autoCreate, logger)`. The old
  `protected open fun execute(conn, statements, logger)` and its JDBC transaction are gone: as in Weasel, each command
  runs as one implicit transaction (`isTransactional` governs scripts, `writeScript`).
- `PostgresqlMigrator` moved to `schema/PostgresqlMigrator.kt` (same package, same constructor) and is `open`.

Additions to `Migrator`: `defaultSchemaName`, `provisioningCommandTimeout`, `useSchemaFingerprinting`, `templates` /
`template(name)` / `readTemplates(dir)`, `fingerprintTableName`, `writeTemplatedFile`, `writeScript` (`ScriptStep`),
`toExecuteScriptLine`, `writeMigrationFile`, `executeDelta`, `executeRollback`, `orderRollbacks`, `splitIntoBatches`,
`maxParametersPerCommand`, `isInsufficientPrivilege`, `roleFor`, `translateMigrationFailure`,
`isTransientConnectionFailure`, `isConcurrentIntrospectionFailure`, `isSystemColumn`, `defaultJsonColumnType`,
`assertValidIdentifier` / `assertValidLocalIdentifier`, `generateDeleteAllSql`, `releaseConnectionPool`, the remaining
template tokens (`TABLENAME`, `COLUMNS`, `NON_ID_COLUMNS`, `METADATA_COLUMNS`), `DEFAULT_PROVISIONING_COMMAND_TIMEOUT`,
`describeDestructiveReason`.

Additions to `SchemaMigration`: `determine(conn, parameterBudget, objects)`, `determine(conn, migrator, objects)` (the
migration path: the migrator's budget, and a re-read while `isConcurrentIntrospectionFailure`), `rollbackAll`,
`batchByParameterBudget`, `toDropFileName`, `DEFAULT_PARAMETER_BUDGET`; `MigrationLogger.writingTo(PrintStream)`.
`determine(conn, objects)` is unchanged (one command).

New in `schema/PostgresqlMigrator.kt`: `ProvisioningSchemaObject` (`Extension` implements it, so its install runs as
its own command under the provisioning timeout), `SchemaObjectDeltaNeedingTransactionBlock` (`TableDelta` implements it
while it rebuilds partitioning, weasel#882) and `runsInOneTransaction(writer)` (Weasel's `RunsInOneTransaction`; the
flag is `SqlText.runsInOneTransaction`, set on the writers of a wrapped command and of a transactional script's `DO`
block). `buildMigrationCommands` writes the deferred foreign keys last, then flushes.

## Deviations

- **Blocking, one path.** No async/sync pairs: `findOrCreateDatabase`, `resolveTenant`, `applyAllConfiguredChanges…`
  are blocking calls (virtual-thread friendly: `TimedLock` is a semaphore, the advisory lock monitor never interrupts a
  thread in socket I/O). Weasel's synchronous twins (weasel#838, #839, #850) are the same call, so their
  "does not wait for the async lock" tests are n/a.
- **JDBC URL for the connection string.** Data source factories key on a JDBC URL; `JdbcUrls` parses one (multi-host
  included) and swaps its database. Credentials come from the factory's builder. A `Connection` carries no credentials,
  so `createDatabase(connection)` is not ported.
- **Provisioning timeout** is the statement's JDBC query timeout. JDBC has no connection-wide command timeout, so a
  statement's 0 means "not set" and takes the provisioning timeout; one that is set is only ever lengthened
  (`provisioningTimeoutSeconds`, Weasel's rule). A timed-out provisioning statement fails with 57014.
- **Schema creation** writes `CREATE SCHEMA IF NOT EXISTS <identifier>;` as a static statement inside the `DO` block,
  where Weasel `EXECUTE`d a string literal holding the name (which a `'` in the name broke). The existence check reads
  the unquoted name as an escaped literal. `SET ROLE` quotes the role (`"OCD_DBA"`).
- **Names are `Identifier`s everywhere**: database names in `CREATE` / `DROP DATABASE` (Weasel's drop was bare), the
  owner and tablespace, the role, the fingerprint table, the tenant table. Values are parameters (lock ids, database
  names in `pg_database` reads, tenant ids, connection strings); encoding and locales are escaped literals.
- **Identifier validation** is `Identifier`'s (empty, NUL, over 63 bytes), not Weasel's denylist (decision of
  2026-12-21). `assertValidIdentifier` also keeps `NameDataLength`'s character limit.
- **Database unavailable** (`AttainLockResult.DATABASE_NOT_AVAILABLE`) is 57P01 as in Weasel, plus class 08 and a closed
  connection, which is how pgJDBC reports a terminated session.
- **Advisory lock monitoring** probes each holding connection with `isValid` every 500 ms (Npgsql waits on the socket
  and notices at once). `AdvisoryLock.close` releases concurrently on virtual threads within `releaseTimeout`.
  A closed Hikari pool is Weasel's disposed data source: the first attempt throws `DataSourceClosedException` and the
  lock latches closed. Multi-host primary selection is the URL's `targetServerType=primary`.
- **Pool release** is Hikari's `softEvictConnections`; a data source that is not a pool has nothing to release.
- **Fingerprint stamp**: `create table` then `drop table` of the legacy table, both tolerated failures, on an
  autocommit connection (a failure inside a transaction would abort it).
- **Master-table tenancy**: the JasperFx `ITenantedSource` / `IDynamicTenantSource` members are plain methods (`find`,
  `refresh`, `allActive`, `allActiveByTenant`, `addTenant`, `removeTenant`); `UnknownTenantIdException`,
  `DisabledTenantException` and `DatabaseCardinality` live in `critterstack.weasel.tenancy` until core has the tenancy
  contracts. The application name is added to a JDBC URL as `ApplicationName`; anything else is left as it is. Weasel's
  Core test runs on SQLite; here it runs on PostgreSQL (`m6_tenancy.tenants`, the SQLite dialect's layout).
- **Not ported**: `IDatabaseSource`, the `IHost` extensions
  (`ClearAllTenantDatabaseRecordsAsync`), tenant assignment strategies and database pools (`ITenantDatabasePool`,
  `HashTenantAssignment`, …: no tests in this area), `FetchExistingTablesAsync` / `DefinitionForFunction` (wait for the
  table and function introspection).

## Tables and extensions in the tests

The tests declare real `Table`s (`M6.table(schema, name, column to type, …)`, the first column the primary key;
`namedTable` is Weasel's `NamedTable`) and the real `Extension`. The stand-ins `TestTable` and `TestExtension` are gone.
`assert_reports_unappliable_drift_as_validation_failure` arranges Weasel's drift (a NOT NULL column with no default).
`DatabaseWithTablesTests.apply_migration_creates_tables`, `detect_and_apply_schema_changes` and
`postgresql_master_tenant_table_dialect.the_rendered_table_is_the_one_weasels_migration_pipeline_would_build` run.
`batched_introspection_queries` is ported (schema `m6_batched`).
`creating_and_dropping_databases.all_defaults` is disabled as it is in Weasel (its `[Fact]` is commented out).

## Test isolation

Schemas, databases and the role are `m6_`-prefixed (`m6_least_privilege`, `M6MixedCase`); every database is dropped
afterwards. Advisory lock ids are in the 76,000,000 range. The fingerprint stamp lives in `m6_fingerprint_stamps`, not
`public` (the migrator's `defaultSchemaName`). Weasel's `public` row of `create_and_teardown_schemas` uses `m6_public`.
Connection loss is simulated in-process: an advisory lock's connection is aborted client side (`Connection.abort`)
instead of `pg_terminate_backend`, and `FlakyConnectionGlobalLock` reports the database unavailable instead of
terminating its own backend.
