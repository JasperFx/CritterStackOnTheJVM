# SQL injection by construction (issue #1)

**Date:** 2026-12-21. **Issue:** [#1](https://github.com/JasperFx/CritterStackOnTheJVM/issues/1). Nothing from this
project is published while this holds anything open.

## The rule

A runtime value reaches SQL in one of three ways, and no others:

| What | How | Where |
|---|---|---|
| A value | a bound parameter: `CommandBuilder.appendParameter(…)` and the typed `bind*` calls, or `?` with `setObject` | `weasel` |
| A name: schema, table, column, sequence, index, function, partition, or anything derived from a tenant id | `Identifier.of(value)` / `DbObjectName(schema, name)`, written with `appendIdentifier(…)` | `weasel` |
| A literal that genuinely cannot be a parameter (for example plan-time partition pruning) | `appendEscapedLiteral(value)`, the one named escape hatch | `weasel` |

`append(String)` takes **SQL text written in this codebase**, never a runtime value. `SqlText` is the same API for text
built once and kept: cached statement text, and DDL from #5 on.

**SQL kept as a resource** (#32). Marten's function sources are classpath files under
`marten/src/main/resources/net/jasperfx/marten/schema/sql/`, with `{name}` holes where Marten's C# interpolates. A hole
is filled only through `SqlHoles`: a name as an `Identifier` (written quoted), a qualified name inside a string
literal (escaped like `quote_literal`), or a fragment of SQL written in this codebase. No runtime or stored value has
a way into a hole.

**Stored values are untrusted.** A tenant id, stream key or partition suffix read back from the database is as
dangerous as request input. Marten's identifier-class hole fired second-order, from a stored tenant id, during a
later schema apply.

## `Identifier`

- **Quoting:** exactly PostgreSQL's `quote_ident` / `format('%I')`. A name of lower-case letters, digits and `_`
  that does not start with a digit, and is not a reserved, column-name or type/function-name keyword, stays
  unquoted. So Marten's names (`mt_doc_target`, `public.mt_events`) are written as Marten writes them. Anything else
  is double-quoted, with every `"` doubled.
- **Keywords:** the list comes from PostgreSQL 18's `pg_get_keywords()`. PostgreSQL 15's list is a strict subset:
  18 adds the `json_*` functions, `merge_action` and `system_user`. On 15 those 13 names are quoted where 15's own
  `quote_ident` would not; a quoted lower-case name resolves to the same object.
- **Validation:** an empty name and a NUL are refused, and so is anything over 63 UTF-8 bytes. PostgreSQL would
  silently truncate the last of these, so two long names could collide. Everything else is legal and stays inside
  the name, quotes, semicolons, comment markers and newlines included.
- **`SqlLiterals.quoteLiteral`** (behind `appendEscapedLiteral`) is PostgreSQL's `quote_literal`. It doubles `'`.
  When the value contains a backslash, it doubles each one and writes an `E'…'` string, so the result reads back
  correctly whatever `standard_conforming_strings` is. NUL is refused.
- **Java:** all of it is a plain class and static methods. No Kotlin-only mechanism carries the safety.

## The build gate: `./gradlew sqlInjectionGate`

It is the `sql-gate` module, run over every module's `main`, `test`, `testFixtures` and `jmh` sources, and CI runs it
as its own job. A small lexer reads Kotlin and Java string literals (comments, char literals, `"…"`, `"""…"""`,
templates). It reports:

| Rule | What it catches |
|---|---|
| `QUOTED_TEMPLATE` | A value spliced inside SQL quotes. Single quotes: `'$x'`, `'" + x + "'`. Double quotes: `\"mt_seq_$tenant\"`, a raw-string `"…$x…"`, `\"" + x`. Both Marten classes; grepping for `'{` alone misses the identifier one. |
| `SQL_TEMPLATE` | A template anywhere in a string that reads as SQL. |
| `SQL_CONCAT` | SQL concatenated with a non-literal (Java, or Kotlin `+`). |
| `VARIABLE_APPEND` / `TEMPLATE_APPEND` | Where SQL is built (the file names `CommandBuilder` or `SqlText`): `append(…)` / `appendTemplate(…)` given anything but a plain literal. Local `StringBuilder`s are exempt. |

The exceptions are deliberate and visible:
- **One line:** a trailing `// sql-gate: <reason>`. A marker with no reason does not count.
- **A whole file:** `config/sql-gate-allowlist.txt`. It lists only `CommandBuilder.kt` and `SqlText.kt`, whose own
  `sql.append(text)` is the implementation.

The gate's rules are pinned by `:sql-gate:test`, in the Modules CI run: both quoting styles, templates,
concatenation, appends, and the prose, JSON and `StringBuilder` cases that must stay legal.

**Today's line exceptions:**
- Cached statement text built by `SqlText` from an `Identifier` (`UpsertDocument`, `OptimisticUpdate`).
- A constant (`InsertUser.SQL`).
- Test-written SQL in the test fixtures `RawStatement` and `TwoStatementHandler`.
- Two test schema names.
- The store (#32): `StoreCleaner`'s `DO` blocks, built by `SqlText` from `Identifier`s and escaped literals (the names
  to drop are read and formatted with `%I` by the server, never on this side); the one line of
  `mt_quick_append_events` that names the sequence inside `nextval('…')`; and test DDL written from literals.
- Spike 1's `executeBatchLiterals` JMH comparator, which measures literal-SQL batching on purpose, with generated
  UUIDs and constant JSON.

## The audit (spikes 1 to 3)

The gate's first run reported 87 findings, all now fixed.

**Production code:**
- `marten`: `UpsertDocument` and `OptimisticUpdate` interpolated their table (`insert into $table`,
  `update $table`). `LoadJson`, `CountRows` and the handler pipeline's snapshot read appended a table name string.
  These now take an `Identifier`; a `String` constructor validates it through `Identifier.of`.
- `Decider.snapshotTable` is an `Identifier`.
- `critterstack-spring-modulith` (then part of `critterstack-spring`, split by #11): Modulith's publication table is an `Identifier`
  (its schema, taken from Modulith's property, since #13).
- **Removed from the library:** `weasel`'s `RawStatement` and storage's `TwoStatementHandler` took arbitrary SQL, so
  they were an unsafe path in the API. They now live in the test fixtures, and `RawStatement` binds its values as
  parameters.

**Tests and fixtures:**
- About 70 places spliced UUIDs, pids, amounts and JSON into SQL (`'$id'`, `pg_terminate_backend($pid)`,
  `'{"m":"$marker"}'`). They now bind `?` parameters through `Db.scalarLong(sql, vararg)`, `Db.exec(sql, vararg)` and
  `Db.execOn(conn, sql, vararg)` (arrays become SQL arrays).
- Table names in test DDL go through `SqlText` and `Identifier`.

`jasperfx`, the KSP modules and the event model build no SQL.

## Tests

| Test class | What it pins | PostgreSQL |
|---|---|---|
| `IdentifierTests` (weasel) | `quote_ident` equality for every server keyword and a 400-case fuzz corpus: `'`, `"`, `\`, `;`, `--`, `/* */`, NUL refused, CR/LF/tab, control characters, non-ASCII BMP and astral. Each name round-trips through `CREATE TABLE` to `pg_class` / `pg_attribute` as exactly the raw value, and nothing the corpus carried executes. Also the 63-byte limit, multibyte included. | 18 and 15 |
| `SqlLiteralsTests` (weasel) | `quote_literal` equality over the same corpus plus backslash cases. Every literal reads back as the original value with `standard_conforming_strings` on and off. | 18 and 15 |
| `sql_injection_via_tenant_id_partition_suffix` (weasel) | Marten's CoreTests class of the same name, under its test names, ported to the layer it exercises here (an `Identifier` sequence name from a hostile tenant id). It covers CREATE, DROP, the second-order stored-suffix route, and both SQL positions (`nextval('…')` and a bare `FROM`). | 18 and 15 |
| `SqlInjectionGateTests` (sql-gate) | The gate's rules. | – |

**Not ported, and why:** Marten's `tenant_id_guard_rejects_ddl_unsafe_values` asserts a denylist guard. Marten
needed it because its sink built quoted names by hand. Here the sink quotes, so those values are legal and stay
inside the name, which the round trips prove. Only NUL is refused.

**To port as their features land, keeping their names:**
- `delete_all_for_tenant_sql_injection`, with tenant teardown;
- LINQ's `dictionary_key_sql_injection`, `dictionary_containskey_sql_injection_newtonsoft`,
  `full_text_regconfig_sql_injection`, `group_by_having_sql_injection` and `select_projection_constant_sql_injection`;
- `sql_injection_via_tenant_id_partition_suffix`'s store-level routes, with sharded tenancy and schema apply (#5, #6).
