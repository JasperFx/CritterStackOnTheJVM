# Raw SQL that reads: documents, scalars and rows (#41)

A session answers a question written in SQL: documents picked by a `where` the application wrote, a count, a row of
a document beside its total, the next value of a sequence. The SQL is the application's own; every value is a bound
parameter.

The reference is Marten 10.7.0 (`Linq/QueryHandlers/UserSuppliedQueryHandler.cs`, `AdvancedSqlQueryHandler.cs`,
`IAdvancedSql.cs`, `Internal/Sessions/QuerySession.Querying.cs`, `QuerySession.AdvancedSql.cs`,
`QuerySession.Sequences.cs`) and its tests (`DocumentDbTests/Reading/query_by_sql.cs`, `advanced_sql_query.cs`,
`DocumentDbTests/Bugs/advanced_sql_query_scalar_reference_types.cs`, `CoreTests/next_sequence_value_tests.cs`). The
places where the JVM's rule is its own are under "Where the JVM differs".

```java
List<User> millers = session.query(User.class, "where d.data ->> 'lastName' = ?", "Miller");
List<User> named   = session.query(User.class, "where d.data ->> 'lastName' = :name", Map.of("name", "Miller"));
List<Long> count   = session.query(Long.class, "select count(*) from app.mt_doc_user");

AdvancedSql sql = session.getAdvancedSql();
List<Row2<Order, Long>> page = sql.query(Order.class, Long.class,
    "select row(id, data, mt_version), row(count(*) over()) from app.mt_doc_order order by data ->> 'placedAt' limit 20");
try (Stream<Order> all = sql.stream(Order.class, "select id, data, mt_version from app.mt_doc_order")) { … }

int next = session.nextSequenceValue("app.invoice_numbers");
```

**Read this first: a query by SQL has no filter of the store's.** The store adds nothing to the application's SQL: no
tenant, no soft-delete condition, no class of a hierarchy. A session opened for one tenant reads every tenant's rows
of a conjoined table unless the SQL says `d.tenant_id = ?`. This is Marten's behaviour, measured below, and it is
under "Choices for the maintainer".

## The calls

| JVM | Marten |
|---|---|
| `session.query(type, sql, values…)` | `QueryAsync<T>(sql, parameters)` and `QueryAsync(type, sql, …)` |
| `session.query(type, placeholder, sql, values…)` | `QueryAsync<T>(placeholder, sql, parameters)` |
| `session.query(type, sql, Map<String, ?>)` | `QueryAsync<T>(sql, new { name = … })`, one anonymous object |
| `session.getAdvancedSql().query(type, …)`, with two types, with three | `AdvancedSql.QueryAsync<T>`, `<T1, T2>`, `<T1, T2, T3>` |
| `session.getAdvancedSql().stream(type, …)`, with two types, with three | `AdvancedSql.StreamAsync<T>`, `<T1, T2>`, `<T1, T2, T3>` |
| `batch.query(type, sql, …)`, the three forms | `IBatchedQuery.Query<T>(sql, parameters)` |
| `session.nextSequenceValue(name)`, `nextSequenceValueAsLong(name)` | `NextSequenceValue`, `NextSequenceValueAsLong` |

They are on `QuerySession`, so on every kind of session. Each form of the advanced calls has the same three ways of
giving values. Kotlin adds `session.query<User>(sql, …)` and `advancedSql.query<User>(sql, …)` /
`advancedSql.stream<User>(sql, …)`, which return a `List<User>` with no null in it (below).

The names `query`, `Row2` and `Row3` are provisional: the typed query (#28) will settle the entry point's name, and
may rename these with it.

Not here, by the maintainer's decision: SQL fragments inside a typed query (Marten's `MatchesSql` and its kin), JSON
streaming and query plans, which belong to the query nodes; a session's connection (#20); and raw SQL that writes,
which is `queueSqlCommand` (`SESSIONS.md`).

## A query by SQL: `session.query`

What the SQL is decides what happens. The text is trimmed first.

1. **A scalar type** (the list is under "Scalars") is read from the first column of each row. The SQL must be a whole
   select; a fragment with a scalar type is refused with `IllegalArgumentException` before anything is sent (Marten
   sends SQL that does not parse).
2. **A whole select** starts with `select`, or starts with `with` and has a `select` outside every parenthesis. Each
   row's first column is the JSON of one document, deserialized by the store's serializer. Nothing else happens: no
   identity map, no version, no listener, no metadata member. The type need not be a document.
3. **Anything else is a fragment**: the rest of a select the store starts. The store writes
   `select d.data, … from <schema>.<table> as d` with the columns a load reads, and adds the fragment:
   - a fragment that starts with `where` or `order` goes behind a space;
   - a fragment that holds ` where ` elsewhere goes behind a space too (a join: `, app.mt_doc_company as c where …`);
   - any other fragment goes behind ` where `: a bare condition.

   The table's alias is `d`. The rows are read as a load reads them: the document enters the identity map of an
   identity-map session (a document the map already holds is returned in the row's place), its version is tracked
   for the next write, its metadata members are set from the columns, and the session's listeners hear
   `documentLoaded`.

As in Marten, a fragment that starts with `limit`, `offset` or `group` gets ` where ` in front and fails on the
server; write `order by … limit …`, or a `where true limit …`.

The words are matched without regard to case.

## Advanced SQL: `session.getAdvancedSql()`

The SQL is always a whole statement, and each type says how its values are read:

- **a scalar** from one column;
- **a document** (a type the store maps, or a class with an id member, which is given the default mapping as at any
  first use) from the columns `id, data` and then the columns its mapping reads into members, in the mapping's
  order: `mt_doc_type` for a hierarchy, `mt_version` for a version or revision member, and the metadata columns that
  have a member. The `id` may be left out (below). A document read this way enters the session like a fragment's;
- **any other class** from one column of JSON.

**A document's columns, with the id or without it.** Marten reads a document from `id, data, …` on a lightweight
and an identity-map session and from `data, …`, with no id, on a query session; each refuses the other's list
(Marten's documentation: the id "must always be present, except for `QuerySession`"). The JVM reads either list on
every kind of session, so SQL written for a kind of session in .NET runs on that kind here. The rule that tells the
two apart:

- with plain columns, a first column of type `json` or `jsonb` is the data, and there is no id column; any other
  first column is the id, and the data follows it. The data column must be `json` or `jsonb`;
- in a `row(…)` value, as many fields as the list with the id, or more, is that list (the fields after it are left
  unread, as extra columns are); one field fewer is the list with no id.

A result that fits neither list is refused with an `IllegalArgumentException` that names both lists and the columns
the SQL gave (names and types, never a value). The id is read from the document itself in both cases, never from the
id column, so a document read with no id column enters the identity map and has its version tracked like any other.

With one type the values are the row's columns. With two or three types each is one `row(…)` value, in order, and
the result is a `Row2` or a `Row3`:

```sql
select row(a.id, a.data, a.mt_version), row(b.id, b.data, b.mt_version), row(count(*) over())
from app.mt_doc_order a left join app.mt_doc_customer b on …
```

This is Marten's SQL unchanged. The JVM reads each `row(…)` value from its text form, which the server writes the
same way for every type (`CompositeText` in `weasel`, tested against the server's own output).

`Row2<A, B>` has `first` and `second`, `Row3<A, B, C>` adds `third` (`getFirst()` in Java). A member is null where
the row value is null.

## One row at a time: `stream`

`advancedSql.stream(…)` returns a `java.util.stream.Stream` that reads from a server cursor, 256 rows a round trip,
so a result larger than memory can be walked.

**An open stream holds a connection.** Close it: use a try-with-resources.

- At read committed the stream has a connection of its own, taken from the pool when the stream opens and given back
  when the stream is closed, read to its last row, or fails. The session can run other reads meanwhile, each on
  another connection.
- At repeatable read or serializable the stream reads in the session's transaction, on its connection, and ends when
  the transaction does: at `saveChanges()` or `close()`.
- **Closing the session closes every stream it still has open** and gives their connections back.

Reading from a stream after it ended gives no more rows. Opening a stream counts as one request.

## Values and placeholders

Every value is bound as a parameter; none is ever part of the SQL's text. There are three ways to mark where they go.

- **`?`**, the default. `?` is a parameter where the driver takes it for one: outside a string literal, a quoted
  identifier, a dollar-quoted string and a comment. A literal question mark, for the `jsonb` operators, is written
  `??` (`data ?? 'key'`), the driver's own escape.
- **Another character**, given first: `session.query(User.class, '^', "where d.data ? 'tags' and d.id = ^", id)`.
  That character marks the parameters and `?` is then written as in SQL.
- **Names**: `:name` in the SQL and a `Map<String, ?>`. A name is a parameter when it is a key of the map; a name
  that is not stays in the SQL as written, and `::` is a cast. A name may be used more than once.

The number of values is checked against the number of placeholders before anything is sent:
`IllegalArgumentException`, "Wrong number of supplied parameters". A null is bound without a type, so where the
server cannot tell one the SQL says it: `?::text`, `:name::text is null`. An `Instant` is bound as a `timestamptz`.

One statement a call: a `;` at the end is dropped, and any other outside a literal is refused. A statement with a
string literal, a quoted identifier, a dollar quote or a block comment that never ends is refused, and one that ends
inside a `--` comment gets a line break, so that it cannot swallow the statement after it in the session's batch.

`queueSqlCommand` follows the same rules since #41: it gained the count check and the reading of literals and
comments.

## Scalars

`String`, `Integer`, `Long`, `Short`, `Boolean`, `Double`, `Float`, `BigDecimal`, `UUID`, `Instant`,
`OffsetDateTime`, `LocalDate`, `LocalDateTime`, `byte[]` and `InetAddress` (and the primitives, as their wrappers).
Any other type is a document or JSON.

A SQL null is a null element of the list: `select max(…)` over no rows gives a list holding one null, where Marten
gives the type's default (0 for an `int`). In Java the list is a `List<T>` that may hold nulls. Kotlin's
`query(type, …)` returns a `List<T?>`, and the reified `query<T>(…)` returns a `List<T>` and fails on a null element.

## In a batch

`batch.query(type, sql, …)` has the three forms and returns a `BatchResult<List<T>>`: the query rides in the batch's
one round trip with its loads. The rules are `session.query`'s. Marten's batch item takes classes only; the JVM's
takes a scalar type as well.

## The next value of a sequence

`nextSequenceValue(name)` returns an `int` and `nextSequenceValueAsLong(name)` a `long`, as Marten's: the `int` form
casts on the server and fails past the range of an `int` (SQLSTATE 22003).

The name is a value, never SQL: it is bound as a parameter and the server resolves it (`nextval(?::regclass)`), so a
hostile name fails as a name and nothing else. As text it is written as in SQL: `app.invoice_numbers`, with quotes
where the name needs them (`app."Invoice Numbers"`). As a `DbObjectName` each part is quoted for you.

## With a .NET store on the same schema

A query by SQL names the stored JSON's members and the tables as they are, so one text serves both runtimes when the
two stores give the members the same names (`JSON.md`): `data ->> 'LastName'` against a .NET store on its default
casing, where the JVM types carry `@JsonProperty`. The interop harness (`RawSqlInteropTests`, #24) runs the same text
with the same values through Marten's `QueryAsync` / `AdvancedSql` and the JVM's `query` / `advancedSql`, over
documents of which each side wrote half, on a lightweight, an identity-map and a query session: a plain table, a
conjoined-tenancy table, a hierarchy, a soft-deleted type and a Guid version. The rows are compared by the class
each side built, the id, a member, and the members each fills from a column. Both sides draw from one sequence.

### Measured against Marten 10.7.0

| Question | Marten 10.7.0 | JVM |
|---|---|---|
| A fragment on a conjoined-tenancy table, in a session for one tenant | every tenant's rows, on each kind of session | the same |
| A fragment on a soft-deleted type | deleted rows too, with the deleted member set from the column | the same |
| A fragment on a hierarchy's root | every class, each built as its own class | the same |
| A sub-class asked for, with a fragment that matches another class's row | `InvalidCastException` | `ClassCastException`, saying that no filter is added and naming `mt_doc_type` |
| Advanced SQL, `id, data, …` | read on a lightweight and an identity-map session, refused on a query session | read on each |
| Advanced SQL, `data, …` with no id | read on a query session, refused on the other two | read on each |
| Advanced SQL, a list missing a column the type reads into a member | refused | refused |
| The next value of a sequence whose name needs quotes, by object name | drawn: the object name quotes its parts | the same |

The tests pin Marten's side, so a Marten release that changes one of these fails the harness.

## Where the JVM differs from Marten 10.7.0

Each is a choice the maintainer can overrule.

- **What is a fragment.** `with` makes a whole select only as the first word; Marten looks for it anywhere, so a
  fragment whose literal says `with … select` is taken for a whole select there. A fragment that holds ` where `
  without starting with it goes behind a space; Marten appends it to the table's alias with none.
- **Placeholders are read as the driver reads them.** A `?`, or the other placeholder character, inside a string
  literal, a quoted identifier, a dollar quote or a comment is text. Marten splits the text at every occurrence, so a
  literal that holds the character counts as a parameter there. A literal `?` under the default is `??`, pgJDBC's
  escape; Npgsql has no such need.
- **Named parameters come in a `Map`,** matched exactly; Marten takes an anonymous object and matches its properties
  without regard to case. A null in a map has no declared type, where Marten types a null by its property: the SQL
  casts it (`:name::text`).
- **A wrong number of values** is an `IllegalArgumentException`; Marten's is an `InvalidOperationException`, with
  the same first words.
- **One statement, and nothing left open.** A `;` that is not at the end, and a literal, quoted identifier, dollar
  quote or block comment that never ends, are refused before anything is sent, and a statement that ends in a `--`
  comment gets a line break. The session sends its work as one batch, where such a statement would run into the
  next; Marten sends each as a command of its own.
- **A scalar type with a fragment** is refused before anything is sent; Marten sends SQL the server refuses.
- **A SQL null** is a null element; Marten gives the type's default.
- **Scalars are a fixed list** of fifteen types; Marten's are whatever Npgsql maps.
- **Advanced SQL reads a document with its id column or without it on every kind of session:** a superset of
  Marten, which reads one list on each kind (above).
- **A batch item takes a scalar type;** Marten's takes classes only.
- **A stream is a `java.util.stream.Stream`** that must be closed, read 256 rows a round trip; Marten's is an
  `IAsyncEnumerable`. Closing the session closes its streams.
- **`Row2` and `Row3`** stand for .NET's tuples, with nullable members, and `advancedSql` is a property
  (`getAdvancedSql()`), as `store.advanced` is.
- **`queueSqlCommand` changed with this:** it checks the number of values before anything is queued, and with
  another placeholder character it no longer alters a literal. Before, `'what?'` was stored as `'what??'` and
  `'a^b'` as `'a?b'` under the placeholder `^`.

Not differences: no filter on a query by SQL, the `row(…)` SQL, the `int` and `long` forms of the sequence call and
the name bound as a value are all Marten's.

## Choices for the maintainer

1. **No filter of the store's on a query by SQL,** as in Marten. The cost is the tenancy one at the top of this
   page: a fragment on a conjoined table reads every tenant unless it says `d.tenant_id = ?`. The alternative is a
   JVM rule of its own: the store adds the tenant condition (and the soft-delete and class conditions) to a
   fragment, which it can do only for a fragment, not for a whole select or advanced SQL.
2. **The advanced SQL surface:** `session.advancedSql` with `query` and `stream` for one, two and three types;
   `Row2` and `Row3` as the JVM's own types (`net.jasperfx.marten`); Marten's SQL with `row(…)` unchanged. There is
   no form that builds a result from a row with a function.
3. **One row at a time is a `java.util.stream.Stream`,** to be closed; an open stream holds a connection, and
   closing the session closes its streams. There is no callback form.
4. **The names** `session.query(type, sql, …)`, `Row2` and `Row3` are provisional until the typed query (#28)
   settles its entry point.
5. **Both column lists on every kind of session** in advanced SQL, where Marten takes one list on each kind.
6. **The hardening** under "One statement, and nothing left open".

## Marten's tests

Ported by name into `DocumentRawSqlTests` (`marten`), each on a lightweight and an identity-map session where it
queries documents. The SQL keeps Marten's shape with the JVM's JSON names (`lastName`) and schema-qualified table
names. Marten 10's `_async` twins have the same body as the synchronous test's on the JVM's one blocking path, so
each pair is one test.

| Marten test | JVM |
|---|---|
| **`DocumentDbTests/Reading/query_by_sql.cs`** | |
| `can_query_by_document_type` | ported |
| `query_by_one_parameter`, `query_by_one_parameter_async` | ported as `query_by_one_parameter` |
| `query_by_one_parameter_async_custom_placeholder` | ported |
| `query_ignores_case_of_where_keyword` | ported |
| `query_by_one_named_parameter` | ported, the anonymous object as a `Map` |
| `query_by_two_parameters` | ported |
| `query_by_two_named_parameters` | ported |
| `query_two_fields_by_one_named_parameter` | ported |
| `query_with_null_named_parameter_GH_3045` | ported, with the cast a map's null needs (`:lastName::text is null`) |
| `query_for_multiple_documents` | ported |
| `query_for_multiple_documents_with_ordering` | ported |
| `query_for_single_document` | ported |
| `query_for_single_document_where_clause_trimmed` | ported |
| `query_with_select_in_query` | ported |
| `query_with_select_in_query_async` | ported, with its scalar reads (`UUID`, `Instant`, `String`, `Integer`) |
| `get_sum_of_integers_asynchronously` | ported |
| `get_count_asynchronously` | ported |
| `can_query_using_with_select` | ported |
| `stream_query_by_one_parameter`, `stream_query_by_one_parameter_custom_placeholder` | not ported: JSON streaming stays with the query nodes |
| `query_with_matches_sql`, `query_with_matches_sql_custom_placeholder` | not ported: `MatchesSql` is a SQL fragment inside a typed query, which stays with the query nodes |
| **`DocumentDbTests/Reading/advanced_sql_query.cs`** | |
| `can_query_scalar` | ported |
| `can_query_multiple_scalars` | ported |
| `can_query_non_document_classes_from_json` | ported |
| `can_query_documents` | ported |
| `can_query_documents_and_will_set_metadata_on_result_documents` | ported |
| `can_query_multiple_documents_and_scalar` | ported |
| `can_query_with_parameters` | ported |
| `can_async_stream_multiple_documents_and_scalar` | ported, on a `Stream` |
| **`DocumentDbTests/Bugs/advanced_sql_query_scalar_reference_types.cs`** | |
| `can_query_single_bytea_scalar` | ported |
| `can_query_single_inet_scalar` | ported |
| `can_query_bytea_column_in_row_tuple` | ported |
| `can_stream_bytea_scalar` | ported |
| `can_query_single_bytea_scalar_via_raw_sql` | ported |
| **`CoreTests/next_sequence_value_tests.cs`** | |
| `next_sequence_value_returns_sequential_ints_with_qualified_string_name` | ported |
| `next_sequence_value_returns_sequential_ints_with_dbobjectname` | ported |
| `next_sequence_value_as_long_returns_sequential_longs_with_qualified_string_name` | ported |
| `next_sequence_value_as_long_returns_sequential_longs_with_dbobjectname` | ported |
| `next_sequence_value_as_long_handles_values_above_int32_max` | ported |
| `next_sequence_value_honors_start_value` | ported |

Of the 42 tests, 38 are ported as 37 (one pair merged) and 4 are not, for the two reasons above.

The JVM's own tests are beside them: the fragment rule, the filters a query by SQL does not have (a conjoined
table, a soft-deleted type, a hierarchy), how a row enters the session (identity map, version, metadata members,
listeners), both column lists on each kind of session, the placeholder rules, the batch, what a stream holds and
gives back, a hostile sequence name, and what `queueSqlCommand` gained. `CallerSqlTests` (`weasel`) tests the
scanner with no database and the readers of a `row(…)` value against the server's own output.
`PlainJavaRawSqlTests` (`marten-javac-it`) calls every form from plain Java.

## What is measured

- Everything under "Measured against Marten 10.7.0" is measured by `RawSqlInteropTests`, on PostgreSQL latest and
  15.
- The text of a `row(…)` value and each scalar's form in it are measured against the server
  (`CallerSqlTests`), on PostgreSQL latest and 15, in four session time zones for a `timestamptz`.
- That a stream holds one connection, gives it back at its end or when closed, and that closing the session gives
  every stream's connection back, is measured with a counting `DataSource` (`DocumentRawSqlTests`).
- The cost of a query by SQL beside a load is not measured: there is no benchmark here. *(inferred)* It is one
  statement in the session's batch, like a load.
