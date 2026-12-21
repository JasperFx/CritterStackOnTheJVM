# The Weasel port: PostgreSQL schema model and DDL (issue #5)

**Date:** 2026-12-21. **Issue:** [#5](https://github.com/JasperFx/CritterStackOnTheJVM/issues/5).
**Module:** `weasel`, packages `critterstack.weasel.tables` (and `.indexes`, `.partitioning`), `critterstack.weasel.functions`
and `critterstack.weasel.schema`. **Source:** Weasel at `5e58f00`. The local checkout was 26 commits behind its own
`origin/master`; the only unfetched change to this area is a TEXT→DATE column-conversion delta, which is #6.

Tables, columns, primary and foreign keys, check constraints, storage parameters, indexes (full-text included),
sequences, functions (and Weasel's upsert-function generator) and partitioning (hash, list, range, managed list and
range). Every object writes its DDL into `SqlText`, and every name goes through `Identifier` (issue #1). Marten's object
names and layouts are kept: `pkey_<table>_<cols>`, `fkey_…`, `idx_…`, partition naming, `CREATE TABLE IF NOT EXISTS`,
guarded foreign keys.

**Introspection, diffing and applying changes are issue #6.** Tests that read an object back from the database, compute a
delta or run a migration are not ported here. Each such test is listed in the notes below.

## Where the detail is

| Area | Notes (every .NET test class: ported, not ported and why; deviations) | Tests |
|---|---|---|
| Tables, columns, keys, check constraints, storage parameters, sequences, functions, names (Weasel.Postgresql.Tests and the PostgreSQL rows of Weasel.Core.Tests) | [port-notes-tables.md](port-notes-tables.md) | 231, 166 of them on PostgreSQL |
| Indexes and full-text indexes | [port-notes-indexes.md](port-notes-indexes.md) | 69 |
| Partitioning | [port-notes-partitioning.md](port-notes-partitioning.md) | 103 |

Test classes keep their C# names. Each test that executes DDL does so against PostgreSQL in a schema of its own
(`tbl_`, `idx_`, `part_`), then checks the catalog. They run in `./gradlew databaseLayerTest`, the database layer's
own test run, on PostgreSQL latest and 15.

## Deviations worth knowing

- **Quoting follows `quote_ident`.** Weasel left col-name keywords (`timestamp`, `between`), `$` and non-ASCII
  letters unquoted, and quoted every upper-case name. The port quotes exactly as PostgreSQL's `quote_ident` does,
  so DDL text differs only in quotes; a quoted lower-case name is the same object. `DbObjectName` equality is
  case-sensitive (Weasel's is not), because `"Foo"` and `foo` are different objects.
- **Values Weasel spliced by hand are escaped literals now:**
  - `defaultValueByString`;
  - a full-text index's regconfig;
  - storage parameter values;
  - list-partition values and range bounds (a tenant id among them: Marten's CVE class).

  Hostile-value tests prove that the DDL creates exactly one object holding the raw value and runs nothing injected.
- **Generated names are clipped to 63 bytes** (`Identifier.ofTruncated`), exactly as PostgreSQL clips them. A name the
  caller chose is refused when it is too long.
- **Bugs fixed while porting:**
  - **Index clause order:** Weasel's `TABLESPACE … WHERE … WITH (…)` is a PostgreSQL syntax error (proven by a
    test). The port uses PostgreSQL's order.
  - **Managed list partitions:** they are grouped by their sanitized suffix, so suffixes `a-b` and `a_b` no longer
    target the same table, and the second tenant's values are no longer lost.
  - **`partitionTableNames()`:** it keeps the parent's case, as the DDL does.
- **Concurrent index builds:** `TableIndex.toCreateSql(parent, concurrently)` means "a concurrent build is allowed".
  An index builds concurrently only if it is also marked concurrent, so CREATE TABLE scripts don't emit every index
  concurrently. Weasel's "the caller decides" form is `buildCreateSql(parent, concurrently)`, for #6's migrator.

## Decided (Jeremy, 2026-12-21)

Names with leading or trailing whitespace: "accept whitespace names like quote_ident". `Identifier.of` accepts them
and quotes them exactly as `quote_ident` does. Weasel's typo guard is not carried over.
