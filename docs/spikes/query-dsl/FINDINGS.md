# Query DSL spike findings

**Date:** 2026-12-25. **Issue:** [#28](https://github.com/JasperFx/CritterStackOnTheJVM/issues/28). **Pull request:**
[#45](https://github.com/JasperFx/CritterStackOnTheJVM/pull/45), to be reviewed by the owner before anything here is
taken as decided. **Plan node:** `query-dsl-spike` of `jvm-marten`.

**Verdict: go.** The API below is the one to build on; nothing measured argues for another shape. What the verdict
rests on, and what it does not cover, is the next section.

**Legend.** Everything is **measured** unless it is marked *(inferred)* or *(proposed)*. Two machines measured:

- **The call-shape study** (the sections from "The call-shape study" down) was compiled and run by the repro in
  [`repro/`](repro) in the session that handed this spike over, and its kept outputs are
  [`repro/call-shapes.txt`](repro/call-shapes.txt) and [`repro/module-path.txt`](repro/module-path.txt).
- **Everything else** was measured in **a cloud container: 4 cores, 15 GB**, OpenJDK 25.0.5.1, Kotlin 2.5.0,
  Gradle 9.9.4, PostgreSQL 19.0 (the `latest` image) and 15.20 in Docker, .NET SDK 10.0.116, released Marten 10.7.0
  through the interop console, and the compliance suites of JasperFx at tag `v3.38.1`. The cost numbers are from
  that container and are labelled so again where they stand.

## Verdict: go

1. **The call shapes survive a real implementation.** The slice is built behind the two front doors the call-shape
   study settled (Kotlin property references, Java method references), with no compiler plugin, no KSP and no
   call into `kotlin-reflect`, and Java is not behind: every one of the 37 query shapes that build a statement builds **the
   same statement from its Kotlin form and from its Java form** (`LinqShapesTests`, `PlainJavaLinqShapesTests`, and
   the generator that sets them side by side).
2. **Marten's member and filter model ports onto what the store already has.** 99 queries, each the whole statement
   and the rows, against released Marten 10.7.0: **0 differences** over documents the JVM's storage wrote, 0 over
   documents Marten wrote, 0 with enums stored as strings. The three canonical queries are among them.
3. **Nothing in the storage, session, event or migration code had to change.** The slice is one package,
   `net.jasperfx.marten.query`, and the entry point is an extension and a static function. Outside the package the
   branch adds tests, test fixtures, a benchmark, one file and one dispatch line in the interop console, one row in
   the interop README and a short section in `CLAUDE.md`.
4. **The compliance suites can be written in it, from both languages.** Of the 214 facts, 46 are made only of shapes
   the slice builds today; 161 need calls the spike proposes and did not build, **every one of which compiles from
   Kotlin and from Java** as an opt-in member that refuses at the call; 7 have nothing to port. Four C# shapes have
   no JVM form that stands in ([the translation table](LINQ_TRANSLATION.md)).
5. **The cost is not in the API.** Building a query costs what resolving its members costs, and almost all of that
   is two introspections the store's serializer does afresh at every call. With both kept, a query is built in
   1.1 to 2.5 µs from Kotlin and 2.1 to 4.2 µs from Java, against 100 to 140 µs for the statement
   by hand on localhost ("Cost" below).

**What the verdict does not cover.** The SQL of the proposed calls (grouping, joins, aggregates, computed values,
operators over a page) is not written, so nothing says yet that those statements can equal Marten's; they are
the bulk of the 161 facts. Marten's LINQ front half is also where its own complexity sits. The go is for the shape
of the API and for the member and filter model under it, not a forecast of the remaining work.

**What would have meant "reshape", and did not happen:** a call shape the compiler could not check in one of the two
languages; a statement that could only equal Marten's by reaching into the storage; member names that could not be
resolved from what a reference carries; or a Java form that needed a generated class to say what Kotlin says.

## Where the spike stands

| Piece of the brief | State |
|---|---|
| Call shapes from Kotlin and from Java: what binds, what the compiler refuses | **Done** (handed over). 66 Kotlin and 58 Java shapes, under "The call-shape study" |
| Reading a Java method reference on the module path | **Done** (handed over), and the real reader is the one that works there |
| A ported slice of Marten's member and filter model, in a package of its own, with tests | **Done.** `net.jasperfx.marten.query`; "The slice" |
| Three canonical queries end to end, SQL and rows compared with Marten 10.7.0 through the interop console | **Done.** "The three canonical queries" |
| Naming through `serializer.jsonNames(type)`, with a renamed and a nested member | **Done.** "Naming" |
| Replace or sit beside the mapping's member naming | **Answered: beside, in front of it.** "Replace or beside" |
| The nine `Linq*Compliance` suites as a translation table | **Done**, for the 214 facts the suites hold at `v3.38.1` (the brief says 210). [`LINQ_TRANSLATION.md`](LINQ_TRANSLATION.md) |
| Cost (JMH time and allocations against the raw-JDBC floor) | **Done**, in the cloud container. "Cost" |
| What an IDE completes for each candidate | **Not measured:** no IDE was driven. The readings in the call-shape study are *(inferred)* from the types |
| Go or reshape verdict | **Go** |

## The API

### What a caller writes

Kotlin:

```kotlin
val late = session.query<Order>()
    .where((Order::address / Address::city eq "north") and (Order::lines any (Line::quantity gt 5)))
    .orderBy(Order::number.desc())
    .take(10)
    .toList()

val summaries = session.query<Order>()
    .select(OrderSummary::class.java, OrderSummary::customer from Order::customer, OrderSummary::number from Order::number)
    .toList()
```

Java, with javac alone:

```java
List<Order> late = Queries.query(session, Order.class)
    .where(member(Order::getAddress).then(Address::getCity).eq("north")
        .and(member(Order::getLines).any(member(Line::getQuantity).gt(5))))
    .orderBy(member(Order::getNumber).desc())
    .take(10)
    .toList();

List<OrderSummary> summaries = Queries.query(session, Order.class)
    .select(OrderSummary.class, bind(OrderSummary::getCustomer, member(Order::getCustomer)), bind(OrderSummary::getNumber, member(Order::getNumber)))
    .toList();
```

- **One path model, three ways to make a path.** A filter, an ordering and a projection take a `MemberPath<T, V>` or
  one of its typed sub-classes (`ComparablePath`, `StringPath`, `BooleanPath`, `CollectionPath`, `ObjectPath`), and
  the operators a path has are those of its type: a number has `gt` and no `startsWith`. Kotlin makes a path from a
  **property reference** (`Order::number`, nested with `/`), with the operators as infix extensions. Java makes one
  from a **method reference to the getter** through one factory, `Members.member(…)`, overloaded by what the getter
  returns, and nests with `.then(…)`. Both can write a **string path** of declared names
  (`Members.comparable(Order.class, "address.zip", …)`), the form a mapping already takes for an index.
- **A query is a value.** `DocumentQuery<T>` is immutable: `where`, `orderBy`, `skip`, `take` each answer a new one,
  and a query runs as often as it is asked (`toList()`). `toCommand()` hands over the statement and its parameters
  without running it, which is what the comparison with Marten reads. This is also the form a query plan needs: an
  object that takes a session and answers a result holds a function from a session to such a query.
- **The entry point is outside the session:** `session.query<T>()` is an extension, `Queries.query(session, type)` a
  static function. Nothing was added to `QuerySession`.
- **What is refused, and when.** The compiler refuses a value of another type than the member (except Kotlin's `eq`,
  `ne`, `isOneOf` and `contains` on a bare property reference, below), an operator the member's type does not have,
  a member of another class in a path, and a filter over another root. When the query is built: a path that names
  no stored member (the message lists the members the class declares), a value of another type handed to the
  lenient Kotlin forms, a lambda with a body or a Kotlin reference handed to the Java factory, and a shape outside
  the slice (`UnsupportedOperationException`, naming this document). **A shape the slice does not cover is never
  written as SQL nobody compared with Marten's.**

### Why this one

1. **It needs nothing but the compiler each language already has.** No KSP, no annotation processor, no compiler
   plugin, no generated class, no call into `kotlin-reflect` (the store's Jackson module brings that library to
   the class path whatever the API does): a property reference's `name` and a method reference's
   `SerializedLambda` carry all the API reads.
2. **Each language uses its own idiom for "this member",** and the two meet in one path model, so every operator
   is written once and both languages get it.
3. **Java is checked as far as Kotlin is, and in one place further:** the Java factory's overloads make every
   operator and value typed, where Kotlin's `eq` on a bare reference is checked when the query is built.
4. **It reduces to what the store already resolves:** a typed path is a dotted path of declared names, which
   `StoredMembers` and the serializer already turn into stored names, kinds and locators for indexes, duplicated
   fields and patches. The query side adds the table alias and the forms only a query needs.
5. **It leaves room.** A generated metamodel, if the owner wants one later, makes the same path objects; nothing in
   the model has to change for it.

### The candidates that were set aside

| Candidate | Why not |
|---|---|
| **A generated metamodel** (`Order_.address.city.eq("north")`) as the way in | It is the strictest and the shortest in Java, and it is the one candidate that needs a generator: an annotation processor for javac, and kapt or a second generator on KSP for Kotlin. The Java path must work with javac alone. It stays possible as a later layer over the same paths. Hand-written only, in the repro; nothing was generated |
| **A Java factory with one path class** (`path(Order::getNumber)`) | The value is checked and the operators are not: `startsWith` on a number, `gt` on an object and an `any` with a filter over the wrong class all compile (j07, j08, j14) |
| **Java factories named by kind** (`string(…)`, `number(…)`, `items(…)`) | They work, and they make the caller say what the compiler already knows; `number(Order::getName)` compiles (j35). They are the fallback if an overload of `member` ever turns out ambiguous. None did, for a `String`, an `int`, an `Integer`, a `boolean`, an enum, a `UUID`, a `BigDecimal`, a date, a nested object, a list, a set, a record's accessors and a Kotlin class's getters. Two types needed an overload of their own: `LocalDate` and `LocalDateTime` are comparable to a wider type than themselves |
| **A lambda that is run or read** (`where(o -> o.getNumber() > 5)`) | A lambda's body cannot be read without a compiler plugin or bytecode analysis, which is the LINQ provider this port set out not to need. A lambda handed to the factory is refused with a message that asks for a method reference |
| **A Kotlin reference handed to the Java factory, and the reverse** | Kotlin compiles a reference handed to a Java functional interface into a synthetic method of the calling file, and that is what the `SerializedLambda` names (k65, k66). Each language has its own front door, and the wrong one is refused when the query is built |
| **String paths as the only form** | They work from both languages and are checked only when the query is built. They stay as the escape hatch, for a member no reference reaches: a Kotlin member whose type is a value class seen from Java, a public field of a Java class |
| **Overloading `eq` for a comparison of two members** | With an `eq(MemberPath)` beside `eq(V)`, Java's `eq(null)` no longer compiles ("reference to eq is ambiguous", javac 25). The proposed names are `eqMember`, `neMember`, `gtMember`, `ltMember` |

## The slice

Package `net.jasperfx.marten.query` in the `marten` module, 2,000 lines in ten files, on the store's internal types
and changing none of them.

| Marten 10.7.0 | Here |
|---|---|
| `IQueryableMember` and the member classes of `Linq/Members` (`StringMember`, `SimpleCastMember`, `BooleanMember`, `EnumAsIntegerMember`, `EnumAsStringMember`, the date members, `ChildDocument`, `ChildCollectionMember`, `ValueCollectionMember`, `IdMember`), `DocumentQueryableMemberCollection` | `QueryMember`, `QueryMembers` (`QueryMembers.kt`), over the mapping's own `StoredMembers`, which already classifies a member as Marten's `CreateQueryableMember` does |
| `WhereClauseParser` and the method parsers the slice covers (string `StartsWith` / `EndsWith` / `Contains`, `IsOneOf` and `Contains` on a list, `Any`, a collection's `Contains`) | `FilterCompiler` (`FilterCompiler.kt`) |
| `ChildCollectionWhereClause.CompileFragment`: containment, an OR of containments, a JSONPath with a containment in front for a mixed AND, a correlated `EXISTS` | `FilterCompiler.any` |
| `MemberComparisonFilter`, `IsNullFilter`, `IsNotNullFilter`, `BooleanFieldIsTrue`, `BooleanFieldIsFalse`, `IsOneOfFilter`, the three string filters, `ContainmentWhereFilter`, `JsonPathExistsFilter`, `ExistsCollectionFilter`, `CollectionIsNotEmpty`, Weasel's `CompoundWhereFragment`, `NotWhereFragment` and `IReversibleWhereFragment` | `Fragments.kt`; the text of a JSONPath is built in `JsonPathText.kt` |
| `Statement.ParseWhereClause` with the storage's default filters (`ExcludeSoftDeletedFilter`, the tenant filter, the class filter of a hierarchy), `SelectorStatement`, `OrderByFragment`, paging, `SelectParser`'s `NewObject` and a scalar `Select` | `DocumentQuery.kt` |
| What a caller writes | `Paths.kt`, `Filter.kt`, `Members.kt` (the Java factory and the reader of a method reference), `KotlinDsl.kt` |

The slice covers: comparisons of a string, a number, a boolean, an enum under both storages, a `UUID`, the id, an
instant and a date; null tests of a member and of a nested object; `and`, `or`, `!`; several `where` calls;
`isOneOf` over strings, ints, longs and doubles; the three `LIKE` forms; a child collection's `any` with and
without a filter, in each of Marten's four strategies; `contains` on a collection of scalars; ordering, `skip`,
`take`; a projection into a class and of one scalar member; the tenant, soft-delete and hierarchy filters; an
identity session answering the document it holds. Rows are read by the storage's own `readSelected`, so a query
fills the identity map and the versions as a load does.

Tests: `DocumentQueryTests` (20, in `documents_query`), `LinqShapesTests` (3, in `documents_query_shapes`),
`PlainJavaQueryTests` (8) and `PlainJavaLinqShapesTests` (2) in `marten-javac-it`, `QueryDslInteropTests` (7) in
`interop`. The injection rules hold in the slice: a value is a bound parameter, a stored member name an escaped
literal, the schema an identifier; the gate reports no finding, and `a_value_is_a_bound_parameter_whatever_it_holds`,
`a_stored_name_with_a_quote_or_a_backslash_is_escaped` and `the_text_of_a_like_is_escaped` hold the three cases.

## The three canonical queries

Each is in `QueryFixtures` (the catalogue both runtimes run), over eight documents the JVM's document storage wrote
with `session.store`, in the schema `interop_query_dsl_jvm`. Marten 10.7.0 ran the same query with LINQ on the same
rows, and printed its statement through `ToCommand()`. The text below is `build/spike-results/query-dsl-interop.md`
as `QueryDslInteropTests` wrote it; rows are shown as `number:inner.number`.

### A nested member comparison

```kotlin
session.query<Target>().where(Target::inner / Inner::number gt 5)
```

```java
Queries.query(session, Target.class).where(member(Target::getInner).then(Inner::getNumber).gt(5))
```

```csharp
session.Query<Target>().Where(x => x.Inner.Number > 5)
```

- Marten: `select d.data from interop_query_dsl_jvm.mt_doc_interopquerytarget as d where CAST(d.data -> 'inner' ->> 'number' as integer) > :p0;` with `[5]`
- JVM: `select d.data from interop_query_dsl_jvm.mt_doc_interopquerytarget as d where CAST(d.data -> 'inner' ->> 'number' as integer) > ?` with `[5]`
- Marten's rows (5): 4:4, 5:5, 6:6, 7:7, 8:8
- The JVM's rows (5): 4:4, 5:5, 6:6, 7:7, 8:8

### A child-collection `any`

```kotlin
session.query<Target>().where(Target::children any (Child::number gt 5))
```

```java
Queries.query(session, Target.class).where(member(Target::getChildren).any(member(Child::getNumber).gt(5)))
```

```csharp
session.Query<Target>().Where(x => x.Children.Any(c => c.Number > 5))
```

- Marten: `select d.data from interop_query_dsl_jvm.mt_doc_interopquerytarget as d where jsonb_path_exists(d.data, '$.children[*] ? (@.number > $val1)', :p0);` with `[{"val1":5}]`
- JVM: `select d.data from interop_query_dsl_jvm.mt_doc_interopquerytarget as d where jsonb_path_exists(d.data, '$.children[*] ? (@.number > $val1)', ?)` with `[{"val1":5}]`
- Marten's rows (2): 6:6, 7:7
- The JVM's rows (2): 6:6, 7:7

The same query with `=` takes Marten's containment (`d.data -> 'children' @> ?`), an OR of equalities an OR of
containments, a mixed AND a containment in front of the JSONPath, and a boolean member a correlated `EXISTS`: the
catalogue's fifteen `any` queries cover Marten's four strategies, each equal to Marten's statement.

### A flat `select` projection

```kotlin
session.query<Target>().select(Summary::class.java, Summary::name from Target::name, Summary::number from Target::number)
```

```java
Queries.query(session, Target.class).select(Summary.class, bind(Summary::getName, member(Target::getName)), bind(Summary::getNumber, member(Target::getNumber)))
```

```csharp
session.Query<Target>().Select(x => new Summary { Name = x.Name, Number = x.Number })
```

- Marten: `select  (jsonb_build_object('name', d.data ->> 'name') || jsonb_strip_nulls(jsonb_build_object('number', CAST(d.data ->> 'number' as integer))))  as data from interop_query_dsl_jvm.mt_doc_interopquerytarget as d;` with `[]`
- JVM: `select  (jsonb_build_object('name', d.data ->> 'name') || jsonb_strip_nulls(jsonb_build_object('number', CAST(d.data ->> 'number' as integer))))  as data from interop_query_dsl_jvm.mt_doc_interopquerytarget as d` with `[]`
- Marten's rows (8): `{"name":"alpha","number":1}`, `{"name":"bravo","number":2}`, `{"name":"charlie","number":3}`, `{"name":"delta","number":4}`, `{"name":"echo","number":5}`, `{"name":"foxtrot","number":6}`, `{"name":"golf","number":7}`, `{"name":"hotel","number":8}`
- The JVM's rows (8): the same eight, in the same order

## The comparison with Marten

- **What is compared:** the whole statement, the parameters and the rows, for each of the 99 queries of the
  catalogue, in a query session. **What is brought together first, and nothing else:** Marten's placeholders (`:p0`)
  become `?`, and its closing `;` is dropped. `QueryComparison` says so where it does it.
- **Three runs, 0 differences each:** over the documents the JVM wrote; over documents Marten wrote in another
  schema; and with both stores keeping enums as strings.
- **Kept answers.** Marten's answers are kept under `marten-10-linq/queries.json` in marten's test fixtures, so
  `DocumentQueryTests` compares the statements with no .NET SDK present, and `QueryDslInteropTests` fails when the
  kept file is no longer what the console answers or was made by another Marten version.
- **One difference, outside the query session.** In a lightweight or an identity session Marten's select list is
  `select d.id, d.data` and the JVM's storage reads `select d.data`: the storage finds the id in the document. The
  rows are the same. `QueryDslInteropTests` pins it; making it equal means changing what the storage selects, which
  the spike did not touch.
- **Two of the console's queries have no JVM form** and are named here and not dropped: `select-anonymous` (an
  anonymous type; the JVM has none) and `tags-any-eq` (`x.Tags.Any(t => t == "c")`, a predicate on the element of
  a collection of scalars, which the spike proposes as `element()` and did not build). A test holds the list to
  these two.
- **Four points of text that had to be decided to be equal,** each a choice the owner can overrule: a `jsonb`
  parameter is bound as a `PGobject` behind a bare `?` (Marten binds `NpgsqlDbType.Jsonb` behind a bare `$1`; the
  store's `appendJsonb` would write `?::jsonb`); Marten's `@?` operator is written `@??`, pgJDBC's escape for a
  literal question mark, and reaches the server as `@?`; a projection strips nulls for the members of the result
  that are JVM primitives, the nearest twin of .NET's non-nullable value types; and the default filters are put
  together in Marten's order and spacing, which differs by the case (`DocumentQuery.where` lists them).

## Naming

**A reference carries a declared name, and the store's serializer says what that name is stored as.**

- A Kotlin property reference gives the property's name. A Java method reference gives a method, and the member is
  found among the keys of `serializer.jsonNames(type)`, which are the names the class declares: the method's own
  name (a record's accessor), or the name with `get` or `is` taken off by the JavaBeans rule. A method that is no
  stored member is refused with the members the class has.
- The path of declared names then goes through the store's own resolution (`StoredMembers.find`, on
  `StoreSerializer.memberSteps`), which gives each step's stored name: the value `jsonNames` reports for it.
- **A renamed member and a nested one,** in `a_renamed_member_and_a_nested_renamed_member_are_read_under_their_stored_names`:
  `Target::title`, declared with `@JsonProperty("display_name")`, is read as `d.data ->> 'display_name'`, and
  `Target::inner / Inner::zip`, declared `@JsonProperty("zip_code")`, as `d.data -> 'inner' ->> 'zip_code'`. Both
  are in the catalogue compared with Marten (`renamed-eq`, `nested-renamed-eq`, with `[JsonPropertyName]` on the
  .NET side), and `PlainJavaQueryTests` does the same from a bean's getter.
- **The store's casing is followed:** under `Casing.SNAKE_CASE`, `firstName` is `first_name` and
  `homeAddress.postalCode` is `home_address ->> 'postal_code'` (`the_stored_names_follow_the_stores_casing`).
- A stored name with a quote or a backslash is written as an escaped literal; one with a question mark is refused,
  since a statement cannot carry it as text.

## Replace or beside

**Beside, in front of it.** The mapping names a member for an index, a duplicated field, a foreign key, a patch and
a metadata member by a string path of declared names, checked when the store is built. The spike's typed paths
reduce to exactly that string, and the slice resolves it with the mapping's own code. So:

- **Keep the string path as the mapping's form.** It is what annotations can carry, what both languages can write,
  and what every existing test and document uses.
- **Let the mapping also take a typed path** where a caller prefers one: `index(Order::number)`,
  `duplicate(member(Order::getAddress).then(Address::getCity))`. That is an overload per method that hands the
  path's declared names to the existing one *(proposed, not built: it changes `DocumentMapping`, which the spike
  must not)*. The reader of a method reference would then be used at configuration time, where its cost does not
  matter.
- **Do not replace.** A typed path cannot say everything a string path can (a map entry, a member behind `Any`),
  and a replacement would touch every index, duplicated field and patch for no change in what is stored.
- **One thing the query side should take from the mapping and does not yet:** a member that has a duplicated field
  is read by Marten through its column (`d.<column>`, read in `DuplicatedField.cs`, not measured). The slice reads
  it through the document, which gives the same rows *(inferred)* and not the same statement. It is the first
  thing to port next, and it is why the catalogue has no duplicated field in it.

## The compliance suites

[`LINQ_TRANSLATION.md`](LINQ_TRANSLATION.md) gives each C# query shape of the nine suites in Kotlin and in Java,
and each of the 214 facts with the shapes it is made of. It is generated from two source files the build compiles
and from what their tests printed (`translation/generate.py`), so it cannot show a form that does not compile or a
statement the code does not write.

- **107 shapes:** 95 have a JVM form and 12 have none. Of the 95, **37 build a statement in the slice** (30 are
  compared with Marten through the catalogue, 7 are not), **5 are outside the slice** (the call exists and the
  slice's compiler refuses it), and **53 are proposed** and not built.
- **214 facts:** 46 are made only of built shapes, 161 need at least one proposed or outside-slice shape, and 7
  have nothing to port (they assert that Marten refuses a query the JVM's API cannot write). 12 facts have a part
  with no JVM form.
- **Every Kotlin form and every Java form compiles,** the Java ones with javac alone, and a built shape writes the
  same statement from both.

- **The proposed calls are in the API, as members marked `@ProposedQueryApi`** (`Proposed.kt`, and the members so
  marked in `Paths.kt`, `Members.kt` and `DocumentQuery.kt`). Kotlin callers must opt in; every one refuses at the
  call with `UnsupportedOperationException`. They are there so that the translation table is compiled and its types
  are checked from both languages. **They are a proposal of names and signatures, and nothing about their SQL is
  settled.** If the owner would rather not carry them in `main`, they come out as one file and the marked members.
- **The decisions the table rests on:** a computed value (`x.Number % 3`, `x.String.Length`, an indexed element, a
  date's year) is a path, so it is compared, ordered and projected with the calls a member has; a grouping and a
  join hand the callback a scope (`it.count()`, `it.left(Order::number)`), because Kotlin cannot infer an aggregate
  with no receiver and a join of a type with itself needs its sides named; an operator after a page starts a new
  query over that page (`asSource()`); `count()` answers a `long` and stands for `Count` and `LongCount`.
- **What has no JVM form:** an ordering by something that reads nothing from the document or by an `IComparer`; a
  second `OrderBy` taking over as the primary key (here it adds its keys after the first); the `DateTimeKind` of a
  projected date; and a `SelectMany` whose result selector reads the parent and the element. A jagged index
  (`x.Grid[0][1]`) has a Kotlin form and no typed Java form.
- **The mapping of facts to shapes was checked by a second reading** of all 214 rows against the suites, which
  corrected 45 rows and added three shapes. It is still a reading, not a port: a fact counted "on the slice" has
  shapes that build, and its harness is not ported.

## Cost

Measured with JMH (`./gradlew :spikes:jmh -Pjmh.includes=Query`: `QueryDslBenchmark.kt` and
`QueryBuildJavaBenchmark.java` in `spikes`) **in a cloud container: 4 cores, 15 GB, OpenJDK 25.0.5.1, PostgreSQL
19.0 in Docker on the same machine.** One fork, three warm-up and five measured iterations of one second (two
seconds with the database); the error is JMH's 99.9% interval over the five. The whole set was run twice and agreed
within those intervals. Nothing here was measured on the owner's hardware: **read the ratios, not the absolute
numbers.** The queries are the three canonical ones.

### Building a query, no database

Time and allocation per query. "Floor" is hand-written JDBC before the statement is sent: the text is a constant
and the value is at hand, so there is nothing to build. "The expression" is the caller's filter or bindings alone;
"to its statement" is the whole way from `session.query<T>()` to the text and its parameters (`toCommand()`).

| Query | Floor | Kotlin: the expression | Kotlin: to its statement | Java: the expression | Java: to its statement |
|---|---|---|---|---|---|
| nested comparison | 0.35 ns, 0 B | 24.9 ± 2.1 ns, 144 B | 22,339 ± 2,215 ns, 58,000 B | 733 ± 26 ns, 5,056 B | 55,251 ± 4,447 ns, 151,264 B |
| child-collection `any` | 0.34 ns, 0 B | 17.9 ± 3.3 ns, 144 B | 12,310 ± 570 ns, 38,256 B | 737 ± 7 ns, 5,056 B | 46,229 ± 6,006 ns, 128,800 B |
| flat `select` | 0.26 ns, 0 B | 19.8 ± 2.4 ns, 160 B | 2,614 ± 350 ns, 12,552 B | 1,574 ± 133 ns, 9,984 B | 60,217 ± 3,980 ns, 181,824 B |

- **The expression is cheap in Kotlin** (a few small objects) **and costs one read per method reference in Java:**
  396 ± 121 ns and 2,512 B each (`methodReferenceRead`; two in the first two queries, four in the projection). The
  read is the `ObjectOutputStream` the module-path study chose. A lookup keyed by the reference's class answers in
  1.9 ± 0.3 ns and allocates nothing (`methodReferenceCached`, a `ClassValue` in the benchmark). The spike did not
  build it: the member a lambda class names is derived from that class alone, so it would be one of the listed
  exceptions to the no-shared-mutable-state rule, which is the owner's to grant.
- **Almost all of the rest is two introspections in the store's serializer,** found with JMH's stack profiler and
  confirmed by taking them away:
  - `StoreSerializer.written(type)` asks Jackson to introspect the class at every call. `memberSteps` calls it for
    each step of a path, which until now happened only while a store is built (indexes, duplicated fields). Each
    introspection costs about 10 µs and 26 to 30 KB; the slice runs it twice for the nested comparison and once
    for the `any`. The projection goes through no object member and pays none.
  - `StoreSerializer.jsonNames(type)` introspects at every call too: 24,522 ± 4,157 ns and 69,240 B for the
    catalogue's document class (`jsonNamesOfOneClass`). The Java form asks it once for each method reference.

**With both kept** (a scratch copy with ten lines added to `StoreSerializer`: a `ClassLookup` in front of
`jsonNames` and a `KeyLookup` in front of `written`, as `membersByType` is beside them; **not in this branch**,
which must not change that file):

| Query | Kotlin: to its statement | Java: to its statement |
|---|---|---|
| nested comparison | 1,124 ± 93 ns, 5,704 B | 2,080 ± 384 ns, 11,112 B |
| child-collection `any` | 1,884 ± 163 ns, 8,576 B | 2,802 ± 114 ns, 13,984 B |
| flat `select` | 2,549 ± 182 ns, 12,552 B | 4,242 ± 147 ns, 23,272 B |

`jsonNames` then answers in 2.0 ± 0.1 ns. What is left is the members' locators, written afresh as strings each time
a member is resolved (the profiler's top frames for the projection are `SqlText.appendEscapedLiteral` under
`QueryMembers.queryMember` and under `StoredMembers.find`), and in Java the reads of the references. A lookup of
resolved members by type and path, owned by the store, would take the first away *(inferred, not measured)*.

### With the database

One connection, localhost. "By hand" is the same statement as a constant on a `PreparedStatement`, the same value,
and the rows read with the store's serializer; the benchmark checks that the text is the one the query writes and
that both return the same number of rows. "The query" is the Kotlin form built and run, `…toList()`, in a query
session.

| Query | By hand | The query, as the branch is | The query, with the two lookups kept |
|---|---|---|---|
| nested comparison (5 documents) | 140.1 ± 8.5 µs, 71,296 B | 185.8 ± 9.4 µs, 128,008 B | 157.0 ± 32.7 µs, 74,800 B |
| child-collection `any` (2 documents) | 113.7 ± 8.5 µs, 31,344 B | 146.8 ± 12.4 µs, 69,016 B | 126.2 ± 9.4 µs, 38,584 B |
| flat `select` (8 rows) | 103.8 ± 8.7 µs, 13,272 B | 115.8 ± 15.3 µs, 24,592 B | 117.5 ± 6.6 µs, 24,320 B |

(The by-hand numbers of the run with the lookups kept were 132.9 ± 4.6, 113.8 ± 13.6 and 102.3 ± 9.0 µs.)

- As the branch is, a query costs 12 to 46 µs more than the statement by hand, a tenth to a third of a round trip
  on localhost. With the two lookups kept it is 12 to 24 µs, of which the build is 1 to 2.5 µs.
- **The rest was not attributed.** It is in how a session runs a read and reads a document (the storage's
  `readSelected` against a bare `fromJson`, a second resolution of the members in `toList`), not in the query API
  *(inferred)*.
- Against a database that is not on the same machine every one of these differences is smaller in proportion.

**One thing about the environment.** The `spikes` JMH source set also holds the lookup benchmark (#27), and one of
its dependencies comes from a repository host the cloud environment's network does not allow. The query benchmarks
were run with a Gradle init script kept outside the repository that leaves that benchmark and its dependency out;
nothing in the build was changed for it, and on a machine that reaches the host the command above runs as written.

**What the numbers say about the verdict:** the API costs nanoseconds to write in Kotlin and under two microseconds
in Java; the statement costs one to four microseconds to build once the store keeps what it has already worked
out. The tens of microseconds measured today are a missing lookup in existing code, asked about in a comment on the
pull request, and not a property of the query model.

## Choices the owner can overrule

**The shape of the API**

1. Kotlin's form is property references with infix operators and `/` for nesting; Java's is method references
   through one factory, `Members.member`, overloaded by the getter's return type, with `.then(…)`; both have a
   string path. A generated metamodel is left for later.
2. The typed paths sit in front of the mapping's string paths; they do not replace them.
3. The slice is a package inside `marten` (`net.jasperfx.marten.query`), because it stands on the store's internal
   types. A module of its own would need those made public.
4. The entry point is an extension and a static function, named `query`. In the real thing it is presumably a
   member of `QuerySession`; `query(type)` does not clash by arity with the raw SQL call `query(type, sql, values…)`,
   whose name #41 left provisional until this spike. `Row2` and `Row3` are untouched: the slice projects into a
   named class or one scalar.
5. A query is immutable and public about its statement (`toCommand()`), which the comparison with Marten needs.

**What is checked where**

6. A lambda with a body, a Kotlin reference handed to the Java factory and a path that names no stored member are
   refused when the query is built, not silently read.
7. Kotlin's `eq`, `ne`, `isOneOf`, `contains` and a projection's `from` on a bare property reference take any value
   at compile time (a property reference is covariant in its value) and are checked when the query is built, with a
   message that names the two types and never the value. A nested path and every Java form are checked by the
   compiler.
8. An `Int` is taken for a `Long`, a `Double` and a `BigDecimal` member, as the literal `5` is in C#.
9. A Java method reference is turned into a member by its name among the keys of `jsonNames`: the method's own
   name, then the name with `get` or `is` taken off. A method that computes something is refused, since it is no
   stored member.
10. A method reference is read at every call; nothing is cached ("Cost").

**What equals Marten, and how**

11. A shape outside the slice is refused and never approximated.
12. A `jsonb` parameter is a `PGobject` behind a bare `?`, and `@?` is written `@??`, so the text equals Marten's.
13. A projection strips nulls for the members of the result that are JVM primitives.
14. The default filters (tenant, soft delete, class of a hierarchy) are put together in Marten's order and spacing.
15. In a session that tracks documents the select list stays the storage's (`d.data`), where Marten's is
    `d.id, d.data`.
16. `LIKE` is case-sensitive with the value escaped, as Marten's three string filters are.
17. A stored member name that holds a question mark is refused.

**The proposal**

18. The calls not built are in the API as members marked `@ProposedQueryApi` that refuse at the call, so that the
    translation table is compiled from both languages.
19. Their names: `eqMember`, `neMember`, `gtMember`, `ltMember` for a comparison of two members; one `count()` for
    `Count` and `LongCount`; `firstOrNull()` and `singleOrNull()` for the `OrDefault` forms; `size` for `Count`,
    `Count()` and `Length`; `isNullOrBlank` for `IsNullOrWhiteSpace`; `element()` for the element of a collection of
    scalars; `asSource()` to go on over a page; scopes for a grouping and a join.
20. A second `orderBy` adds its keys after the first, where LINQ's second `OrderBy` takes over as the primary key.
21. A filter and an ordering are written over the document's members before a `select`, never over the projected
    values after it.

**The harness**

22. Marten's answers are kept under `marten-10-linq/queries.json` in marten's test fixtures, guarded by the interop
    test, so the statements are compared in a build with no .NET SDK.
23. The interop console has one more command, `linq-calls`, and its own fixture documents (`InteropQuery*`).

## What was left out

- **The SQL of every proposed call:** the 53 proposed shapes of the translation table, that is grouping, joins,
  the terminal operators and aggregates, computed values, operators over a page, the string functions, `all`,
  `count`, `size` and an index on a collection, the parts of a date, `distinct` and `selectMany`. No statement of
  theirs is written or compared.
- **Five shapes outside the slice:** `isOneOf` over an enum, a decimal or a `UUID`; `contains` and `any` inside an
  `any`; a projection of a whole object or collection member; a projection of a date.
- **Seven built shapes not compared with Marten** (W17, W22, S02, C03, D02, D03, P04 in the translation table):
  they are made of compared parts or of a member kind the catalogue has no document for.
- **Duplicated fields as query members** ("Replace or beside"), dictionary members, an array member from Java
  (it falls to the object overload, j39k), a `float` member.
- **Marten's other query features:** includes, the full-text and ngram search operators, a patch by a where clause
  and a list element named by a predicate (both wait for this model, by `docs/marten/PATCHING.md` and
  `INDEXES.md`), a query as a batch item, a streamed result, statistics and paged lists, query plans as a type.
  Compiled queries are set aside by the owner's decision.
- **The compliance suites themselves:** no fact is ported and none runs. The translation table is a reading of
  them.
- **A cache of method references and of resolved members,** which needs a home in the store ("Cost").
- **What an IDE completes,** for either front door.
- **Cost beyond the three canonical queries,** and any measurement on the owner's hardware.

## The call-shape study

*As handed over, unchanged but for its heading levels. It was measured before the slice existed, on the stub API of
the repro; where the slice later decided a point, the sections above say so. Three names differ in the built API:
the repro's `typed(…)` and `path(…)` factories are `Members.member(…)`, its `selectInto` is `select(type, …)`, and
its `select` of two members into a `Row2` was not built.*

**Tools of the study.** JDK 25 (Temurin 25.0.5.1+2; `java` and `javac` 25.0.5.1). Kotlin 2.5.0:
`kotlin-compiler-embeddable` 2.5.0 (`K2JVMCompiler`), the compiler this repository's build uses, with
`kotlin-stdlib` 2.5.0. On the compiler's own class path only: `kotlin-reflect` 1.6.10, `kotlin-script-runtime`
2.5.0, `kotlin-daemon-embeddable` 2.5.0, `annotations` 23.0.0, `kotlinx-coroutines-core-jvm` 1.8.0. The shapes are
compiled with `-no-reflect` and run with **no `kotlin-reflect` on the class path**. No Gradle, no KSP, no compiler
plugin, no database.

### What the repro is

A stub API with no SQL in it: a `Filter<T>` that prints itself, a `MemberPath<T, V>` with typed sub-classes
(`ComparablePath`, `StringPath`, `CollectionPath`, `ObjectPath`), and three front doors onto them.

| Front door | Looks like | Where |
|---|---|---|
| Kotlin property references | `Target::inner / Inner::number gt 5` | extension functions on `KProperty1` in [`repro/api/Api.kt`](repro/api/Api.kt) |
| Java method references | `typed(JavaTarget::getInner).then(JavaInner::getNumber).gt(5)` | a `Serializable` getter read through `SerializedLambda`, [`repro/api/Paths.java`](repro/api/Paths.java) |
| A metamodel class | `Target_.inner.number.gt(5)` | written by hand in [`repro/model/Target_.java`](repro/model/Target_.java); nothing generates it |
| A string path, the escape hatch | `path(Target::class.java, "inner.number", Int::class.javaObjectType) gt 5` | `Api.kt` |

Each shape is one file with one expression (`repro/shapes/k/*.kt`, `repro/shapes/j/*.java`), compiled on its own, so
a refusal is that shape's and nobody else's. The model classes ([`repro/model/`](repro/model)) are a Kotlin class with
a value-class id, nullable members, an enum, nested objects, lists, an array and a set, a Kotlin sub-class, a Java
bean with a public field and a sub-class, and a Java record.

#### Running it again

From `docs/spikes/query-dsl/repro`, with a JDK 25 on the `PATH` and this repository built once (any Gradle task puts
the Kotlin 2.5.0 compiler in Gradle's module cache, which is where the script takes it from):

```bash
./build.sh > out/call-shapes.txt && diff out/call-shapes.txt call-shapes.txt
```

```bash
./module-path.sh > out/module-path.txt && diff out/module-path.txt module-path.txt
```

Both take a few seconds and write only under `repro/out/`, which Git ignores. The commands the first one runs, with
`$KC` the compiler's class path and `$STDLIB` the standard library's jar (both spelled out in
[`repro/build.sh`](repro/build.sh)):

```bash
# the stub API and the models
java -Xmx1g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 -nowarn \
    -cp "$STDLIB" -d out/base api/Api.kt model/Model.kt api/Paths.java model/*.java
javac -nowarn -cp "out/base:$STDLIB" -d out/base api/Paths.java model/*.java

# every Kotlin shape at once, to collect the refusals by file; then again without the refused files
java -Xmx1g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 -nowarn \
    -cp "out/base:$STDLIB" -d out/k-try shapes/k/*.kt 2> out/k.errors.log

# every Java shape, the same two passes
javac -Xmaxerrs 500 -cp "out/base:$STDLIB" -d out/j-try shapes/j/*.java 2> out/j.errors.log

# run what compiled, with no kotlin-reflect on the class path
javac -d out/run Run.java && java -cp "out/run:out/base:out/k:out/j:$STDLIB" Run
```

`Run.java` prints, for each line of `shapes/kotlin.txt` and `shapes/java.txt`, either the first error the compiler
gave for that file or what the expression evaluated to. One line can differ between two machines: `j08` prints an
object's identity hash.

### Settled: Kotlin property references

No compiler plugin, no KSP and no `kotlin-reflect`: a property reference's `name` is all the API reads, and it is the
name as declared (`isOpen`, `URL`; rows k50, k51).

1. **A comparison is checked by the compiler.** `Target::number gt 5` binds; `gt "x"` and `gt 5L` are refused (k02,
   k05); an `Int` literal against a `Long` member binds as a `Long` (k06); a nullable member compares with a
   non-null value (k07). `startsWith` on a number and `any` on a scalar are refused (k12, k38). This comes from the
   extension's bound: `infix fun <T, V : Comparable<V>> KProperty1<T, V?>.gt(value: V)`.
2. **`eq`, `ne`, `isOneOf`, `contains` and a projection's `from` on a bare reference are not checked.**
   `Target::number eq "x"`, `Target::number eq null`, `Target::number isOneOf listOf("a")`, `Target::tags contains 5`
   and `Summary::name from Target::number` all compile (k04, k09, k17, k37, k72): `KProperty1<T, out V>` is covariant
   in its value, so the compiler widens `V` until the call fits. **The value has to be checked against the member's
   type when the query is built**, with a message that names the member. This is the main weakness of the form.
   Two things are strict without that check: a nested path (next point) and the metamodel (k85).
3. **Nesting with `/` works and is checked.** `Target::inner / Inner::number gt 5`, a nullable parent and three levels
   bind (k20, k24, k25). `/` returns a `MemberPath`, which is invariant, so `Target::inner / Inner::number eq "x"` is
   refused (k22). A member of another class, a step through a scalar and a step through a list are refused (k23, k26,
   k27), all three with the same unhelpful message (`cannot infer type for type parameter 'V'`).
4. **`any` over a child collection** binds as an infix call taking a filter and as a call taking a lambda
   (`Target::children any (Child::number gt 5)`, `Target::children.any { Child::number gt 5 }`; k30, k31), over a
   list, an array and a set (k33, k34; the array needs an overload of its own with a `@JvmName`), with a compound
   filter inside (k35). A filter over another class is refused (k32).
5. **`and`, `or`, `!`** bind (k40, k42), and a filter over another root is refused both in `and` and in `where` (k43,
   k44). `Target::number gt 5 and (Target::name eq "a")` reads as intended (k41). A right-hand side with no
   parentheses was not tried; by Kotlin's rule for infix calls it would group from the left and not compile
   *(inferred)*.
6. **A hierarchy works.** `Sub::baseNumber gt 5` is a `Filter<Sub>` and is taken by a query on `Sub` (k45, k46, k53).
7. **A projection is typed.** `select(Target::name, Target::number)` is a `List<Row2<String, Int>>` (k70), and
   `selectInto(Summary::class.java, Summary::name from Target::name, …)` a `List<Summary>` (k71); the pairs are not
   checked against each other (k72, point 2).
8. **Three things compile that must be refused when the query is built**, each with a message of its own:
   - an **extension property** reference (`Target::computed`, k52): it has a name and is no member of the document;
   - a **Kotlin reference handed to the Java factory** (`Paths.path(Target::number)`, `Paths.path(JavaTarget::getNumber)`
     written in Kotlin; k65, k66): Kotlin compiles the reference to a synthetic method of the calling file, and that
     method (`…$lambda$0`, `…$getNumber`) is what `SerializedLambda` names, not the member. Kotlin code must use the
     Kotlin form;
   - the lenient values of point 2.
9. **A Java class seen from Kotlin.** A getter is a function reference (`JavaTarget::getNumber gt 5`, a
   `KFunction1`, k60) whose name is `getNumber` or `isOpen` (k64), so the prefix has to be taken off; a record
   accessor's name is the member's (k63). `JavaTarget::number` does not compile ("references to synthetic java
   properties" is unsupported, k61). A public field is a `KProperty1` and works as it is (k62).
10. **A gotcha for this repository's own fixtures:** with only a star import, `Target::number` does not resolve for a
    class named `Target`, because `kotlin.annotation.Target` wins in a callable reference (k00). An explicit
    `import …Target` fixes it. Marten's test document is called `Target`.
11. **The metamodel and the string path from Kotlin** are strict everywhere they were tried (k80 to k85, k90, k91).

| Shape | Expression | Bound to, or the compiler's refusal |
|---|---|---|
| `k00_class_named_target_star_import_only` | `` Target::number gt 5   // with `import m.*` only `` | `DOES NOT COMPILE: unresolved reference 'number'.` |
| `k01_ref_gt_int` | `Target::number gt 5` | `number > 5:Integer` |
| `k02_ref_gt_wrong_type` | `Target::number gt "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int' was expected.` |
| `k03_ref_eq_int` | `Target::number eq 5` | `number = 5:Integer` |
| `k04_ref_eq_wrong_type` | `Target::number eq "x"` | `number = x:String` |
| `k05_ref_gt_long_literal_on_int` | `Target::number gt 5L` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Long', but 'Int' was expected.` |
| `k06_ref_long_member_gt_int_literal` | `Target::long gt 5` | `long > 5:Long` |
| `k07_ref_nullable_gt` | `Target::nullableNumber gt 5` | `nullableNumber > 5:Integer` |
| `k08_ref_nullable_eq_null` | `Target::nullableNumber eq null` | `nullableNumber = null` |
| `k09_ref_notnull_eq_null` | `Target::number eq null` | `number = null` |
| `k10_ref_is_null` | `Target::nullableName.isNull()` | `nullableName is null` |
| `k11_ref_string_starts_with` | `Target::name startsWith "A"` | `name like A%` |
| `k12_ref_int_starts_with` | `Target::number startsWith "A"` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k13_ref_enum_eq` | `Target::color eq Color.RED` | `color = RED:Color` |
| `k14_ref_value_class_eq` | `Target::id eq TargetId(java.util.UUID(0, 1))` | `id = TargetId(value=00000000-0000-0000-0000-000000000001):TargetId` |
| `k15_ref_value_class_eq_raw_uuid` | `Target::id eq java.util.UUID(0, 1)` | `id = 00000000-0000-0000-0000-000000000001:UUID` |
| `k16_ref_is_one_of` | `Target::number isOneOf listOf(1, 2)` | `number in [1, 2]` |
| `k17_ref_is_one_of_wrong_type` | `Target::number isOneOf listOf("a")` | `number in [a]` |
| `k18_ref_decimal_gt` | `Target::amount gt java.math.BigDecimal.ONE` | `amount > 1:BigDecimal` |
| `k19_ref_boolean_eq` | `Target::isOpen eq true` | `isOpen = true:Boolean` |
| `k20_nested_gt` | `Target::inner / Inner::number gt 5` | `inner.number > 5:Integer` |
| `k21_nested_eq` | `Target::inner / Inner::name eq "x"` | `inner.name = x:String` |
| `k22_nested_eq_wrong_type` | `Target::inner / Inner::number eq "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int' was expected.` |
| `k23_nested_wrong_owner` | `Target::inner / Child::number gt 5` | `DOES NOT COMPILE: cannot infer type for type parameter 'V'. Specify it explicitly.` |
| `k24_nested_nullable_parent` | `Target::innerOrNull / Inner::number gt 5` | `innerOrNull.number > 5:Integer` |
| `k25_nested_three_levels` | `Target::inner / Inner::deeper / Deeper::level gt 5` | `inner.deeper.level > 5:Integer` |
| `k26_nested_through_scalar` | `Target::number / Inner::number gt 5` | `DOES NOT COMPILE: cannot infer type for type parameter 'V'. Specify it explicitly.` |
| `k27_nested_through_list` | `Target::children / Child::number gt 5` | `DOES NOT COMPILE: cannot infer type for type parameter 'V'. Specify it explicitly.` |
| `k30_any_infix` | `Target::children any (Child::number gt 5)` | `any(children: number > 5:Integer)` |
| `k31_any_lambda` | `Target::children.any { Child::number gt 5 }` | `any(children: number > 5:Integer)` |
| `k32_any_wrong_element` | `Target::children any (Target::number gt 5)` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k33_any_array` | `Target::childArray any (Child::number gt 5)` | `any(childArray: number > 5:Integer)` |
| `k34_any_set` | `Target::childSet any (Child::number gt 5)` | `any(childSet: number > 5:Integer)` |
| `k35_any_compound` | `Target::children any ((Child::number gt 5) and (Child::name eq "a"))` | `any(children: (number > 5:Integer and name = a:String))` |
| `k36_value_collection_contains` | `Target::tags contains "x"` | `tags contains x:String` |
| `k37_value_collection_contains_wrong_type` | `Target::tags contains 5` | `tags contains 5:Integer` |
| `k38_any_on_scalar` | `Target::number any (Child::number gt 5)` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k40_and` | `(Target::number gt 5) and (Target::name eq "a")` | `(number > 5:Integer and name = a:String)` |
| `k41_and_without_parentheses` | `Target::number gt 5 and (Target::name eq "a")` | `(number > 5:Integer and name = a:String)` |
| `k42_not` | `!(Target::number gt 5)` | `not number > 5:Integer` |
| `k43_and_other_root` | `(Target::number gt 5) and (Child::number gt 5)` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Filter<Child>', but 'Filter<Target>' was expected.` |
| `k44_where_other_root` | `Query<Target>().where(Child::number gt 5)` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Filter<Child>', but 'Filter<in Target>' was expected.` |
| `k45_where_base_member_on_sub` | `Query<Sub>().where(Sub::baseNumber gt 5)` | `query where baseNumber > 5:Integer` |
| `k46_where_own_member_on_sub` | `Query<Sub>().where(Sub::own eq "a")` | `query where own = a:String` |
| `k50_name_of_is_prefixed` | `nameOf(Target::isOpen)` | `isOpen` |
| `k51_name_of_upper_case` | `nameOf(Target::URL)` | `URL` |
| `k52_extension_property` | `Target::computed gt 5` | `computed > 5:Integer` |
| `k53_base_member_reference_type` | `(Sub::baseNumber gt 5).let { f: Filter<Sub> -> "Filter<Sub>: " + f }` | `Filter<Sub>: baseNumber > 5:Integer` |
| `k60_java_getter_function_reference` | `JavaTarget::getNumber gt 5` | `fn:getNumber > 5:Integer` |
| `k61_java_synthetic_property_reference` | `JavaTarget::number gt 5` | `DOES NOT COMPILE: the feature "references to synthetic java properties" is unsupported.` |
| `k62_java_public_field` | `JavaTarget::field gt 5` | `field > 5:Integer` |
| `k63_java_record_accessor` | `TargetRecord::number gt 5` | `fn:number > 5:Integer` |
| `k64_java_getter_name` | `nameOf(JavaTarget::getNumber) + " / " + nameOf(JavaTarget::isOpen) + " / " + nameOf(TargetRecord::number)` | `getNumber / isOpen / number` |
| `k65_java_method_reference_factory_from_kotlin` | `q.Paths.path(JavaTarget::getNumber).gt(5)` | `K65_java_method_reference_factory_from_kotlinKt#k65_java_method_reference_factory_from_kotlin$getNumber > 5:Integer` |
| `k66_java_factory_with_kotlin_property` | `q.Paths.path(Target::number).gt(5)` | `K66_java_factory_with_kotlin_propertyKt#k66_java_factory_with_kotlin_property$lambda$0 > 5:Integer` |
| `k70_select_two_members` | `Query<Target>().select(Target::name, Target::number).let { r: List<Row2<String, Int>> -> "List<Row2<String, Int>>" }` | `List<Row2<String, Int>>` |
| `k71_select_into` | `Query<Target>().selectInto(Summary::class.java, Summary::name from Target::name, Summary::number from Target::number).let { "List<Summary>" }` | `List<Summary>` |
| `k72_select_into_wrong_type` | `Query<Target>().selectInto(Summary::class.java, Summary::name from Target::number)` | `[]` |
| `k80_meta_gt` | `Target_.number gt 5` | `number > 5:Integer` |
| `k81_meta_gt_wrong_type` | `Target_.number gt "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int!' was expected.` |
| `k82_meta_nested` | `Target_.inner.number gt 5` | `inner.number > 5:Integer` |
| `k83_meta_any` | `Target_.children any (Target_.Child_.number gt 5)` | `any(children: number > 5:Integer)` |
| `k84_meta_string_op_on_number` | `Target_.number startsWith "A"` | `DOES NOT COMPILE: none of the following candidates is applicable:` |
| `k85_meta_eq_wrong_type` | `Target_.name eq 5` | `DOES NOT COMPILE: argument type mismatch: actual type is 'Int', but 'String' was expected.` |
| `k90_string_path` | `path(Target::class.java, "inner.number", Int::class.javaObjectType) gt 5` | `inner.number > 5:Integer` |
| `k91_string_path_wrong_value` | `path(Target::class.java, "inner.number", Int::class.javaObjectType) gt "x"` | `DOES NOT COMPILE: argument type mismatch: actual type is 'String', but 'Int' was expected.` |

### Settled: Java method references through a `Serializable` getter

The factory takes `interface Getter<T, V> extends Serializable { V get(T instance); }`; the lambda javac makes for it
carries a `SerializedLambda`, which names the class and the method the reference points at.

1. **The value's type is checked.** `path(JavaTarget::getNumber).gt(5)` binds; `gt("x")`, `gt(5L)` and `eq(5)` on a
   `String` member are refused (j02, j03, j05).
2. **With one path class the operations are not checked:** `startsWith` on a number, `gt` on an object and an
   `anyOf` with a filter over the wrong class all compile (j07, j08, j14).
3. **One factory overloaded by the getter's return type fixes that.** `typed(...)` has four overloads, taking a getter
   that returns a `String`, a `Comparable`, a `Collection` or anything else, and answering a `StringPath`, a
   `ComparablePath`, a `CollectionPath` or an `ObjectPath`. For an exact method reference javac picked the right one
   in every case tried: a `String`, an `int`, an `Integer`, a `boolean`, a nested object, a list of objects, a list
   of strings, a set, a record's accessors and a Kotlin class's getters (j30 to j32, j39a to j39l). The operations are
   then checked: `typed(JavaTarget::getInner).gt(…)` is refused (j39g). **An array falls to the object overload**
   (j39k) and needs an overload of its own. Factories with a name per kind (`string`, `number`, `items`; j33 to j38)
   work too and are the fallback if an overload ever turns out ambiguous; none did.
4. **Nesting is `.then(...)`,** overloaded the same way, and checked: a getter of another class is refused (j11; the
   message, `invalid method reference`, does not say why). Two levels of Java beans, of records and of Kotlin classes
   bind (j10, j18, j39e, j39f, j39h, j39i).
5. **`any`** binds as `typed(JavaTarget::getChildren).any(filter)` and as a static `any(getter, filter)`, and a
   filter over the wrong class is refused in both (j12, j13, j32, j37, j38).
6. **`and`** binds, and a filter over another root is refused (j15, j16).
7. **Records and Kotlin classes work from Java** (`TargetRecord::number`, `Target::getNumber`, `Target::isOpen`; j17,
   j19, j20). **A Kotlin member whose type is a value class cannot be referenced from Java:** its getter has a
   mangled name (j21). That member needs the string path or a metamodel.
8. **An inherited getter** referenced through the sub-class (`JavaSub::getNumber`) binds to a query on the sub-class
   (j22, j23), and `SerializedLambda` names the **declaring** class (`JavaTarget#getNumber`): the document type must
   come from the query, never from the reference.
9. **A lambda cannot be read.** `(JavaTarget t) -> t.getNumber()`, a chain `t.getInner().getNumber()` and a public
   field `t.field` compile and give `lambda$run$…` (j24, j25, j27): they must be refused when the query is built,
   with a message that asks for a method reference. A lambda with no parameter type does not compile (j26). So a
   public field of a Java class is not reachable by a method reference; it needs the string path or a metamodel.
10. **The same reference evaluated twice at one place is the same object** (j28): a non-capturing lambda is made once
    per call site. A cache from the lambda to its member is therefore possible; what it saves was not measured.
11. **The metamodel and the string path from Java** are strict everywhere they were tried (j40 to j47, j50, j51).

| Shape | Expression | Bound to, or the compiler's refusal |
|---|---|---|
| `j01_ref_gt` | `path(JavaTarget::getNumber).gt(5)` | `JavaTarget#getNumber > 5:Integer` |
| `j02_ref_gt_wrong_type` | `path(JavaTarget::getNumber).gt("x")` | `DOES NOT COMPILE: incompatible types: String cannot be converted to Integer` |
| `j03_ref_gt_long_on_int` | `path(JavaTarget::getNumber).gt(5L)` | `DOES NOT COMPILE: incompatible types: long cannot be converted to Integer` |
| `j04_ref_eq` | `path(JavaTarget::getName).eq("a")` | `JavaTarget#getName = a:String` |
| `j05_ref_eq_wrong_type` | `path(JavaTarget::getName).eq(5)` | `DOES NOT COMPILE: incompatible types: int cannot be converted to String` |
| `j06_ref_boolean` | `path(JavaTarget::isOpen).eq(true)` | `JavaTarget#isOpen = true:Boolean` |
| `j07_ref_string_op_on_number` | `path(JavaTarget::getNumber).startsWith("A")` | `JavaTarget#getNumber like A%` |
| `j08_ref_gt_on_object` | `path(JavaTarget::getInner).gt(new JavaTarget.JavaInner())` | `JavaTarget#getInner > m.JavaTarget$JavaInner@66cd51c3:JavaInner` |
| `j10_nested` | `path(JavaTarget::getInner).then(JavaTarget.JavaInner::getNumber).gt(5)` | `JavaTarget#getInner.JavaTarget$JavaInner#getNumber > 5:Integer` |
| `j11_nested_wrong_owner` | `path(JavaTarget::getInner).then(JavaTarget.JavaChild::getNumber).gt(5)` | `DOES NOT COMPILE: incompatible types: invalid method reference \| reason: actual and formal argument lists differ in length` |
| `j12_any_static` | `any(JavaTarget::getChildren, path(JavaTarget.JavaChild::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget$JavaChild#getNumber > 5:Integer)` |
| `j13_any_static_wrong_element` | `any(JavaTarget::getChildren, path(JavaTarget::getNumber).gt(5))` | `DOES NOT COMPILE: method any in class Paths cannot be applied to given types; \| reason: inference variable E has incompatible equality constraints JavaTarget,JavaChild` |
| `j14_any_member_unchecked` | `path(JavaTarget::getChildren).anyOf(path(JavaTarget::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget#getNumber > 5:Integer)` |
| `j15_and` | `path(JavaTarget::getNumber).gt(5).and(path(JavaTarget::getName).eq("a"))` | `(JavaTarget#getNumber > 5:Integer and JavaTarget#getName = a:String)` |
| `j16_and_other_root` | `path(JavaTarget::getNumber).gt(5).and(path(JavaTarget.JavaChild::getNumber).gt(5))` | `DOES NOT COMPILE: incompatible types: Filter<JavaChild> cannot be converted to Filter<JavaTarget>` |
| `j17_record_accessor` | `path(TargetRecord::number).gt(5)` | `TargetRecord#number > 5:Integer` |
| `j18_record_nested` | `path(TargetRecord::inner).then(TargetRecord.InnerRecord::name).eq("a")` | `TargetRecord#inner.TargetRecord$InnerRecord#name = a:String` |
| `j19_kotlin_class_getter` | `path(Target::getNumber).gt(5)` | `Target#getNumber > 5:Integer` |
| `j20_kotlin_is_getter` | `path(Target::isOpen).eq(true)` | `Target#isOpen = true:Boolean` |
| `j21_kotlin_value_class_member` | `path(Target::getId)` | `DOES NOT COMPILE: invalid method reference \| symbol: method getId() \| location: class Target` |
| `j22_inherited_getter` | `new Query<JavaTarget.JavaSub>("q").where(path(JavaTarget.JavaSub::getNumber).gt(5))` | `q where JavaTarget#getNumber > 5:Integer` |
| `j23_inherited_getter_explicit_root` | `new Query<JavaTarget.JavaSub>("q").where(Paths.<JavaTarget.JavaSub, Integer>path(JavaTarget.JavaSub::getNumber).gt(5))` | `q where JavaTarget#getNumber > 5:Integer` |
| `j24_explicit_lambda` | `path((JavaTarget t) -> t.getNumber()).gt(5)` | `NOT-A-METHOD-REFERENCE(lambda$run$d087e2a5$1) > 5:Integer` |
| `j25_lambda_with_a_chain` | `path((JavaTarget t) -> t.getInner().getNumber()).gt(5)` | `NOT-A-METHOD-REFERENCE(lambda$run$d087e2a5$1) > 5:Integer` |
| `j26_implicit_lambda` | `path(t -> t.getNumber()).gt(5)` | `DOES NOT COMPILE: cannot find symbol \| symbol: method getNumber() \| location: variable t of type Object` |
| `j27_public_field` | `path((JavaTarget t) -> t.field).gt(5)` | `NOT-A-METHOD-REFERENCE(lambda$run$d087e2a5$1) > 5:Integer` |
| `j28_same_reference_twice_is_one_object` | `sameLambda()` | `same object: true, same class: true` |
| `j30_typed_overload_string` | `typed(JavaTarget::getName).startsWith("A")` | `JavaTarget#getName like A%` |
| `j31_typed_overload_number` | `typed(JavaTarget::getNumber).gt(5)` | `JavaTarget#getNumber > 5:Integer` |
| `j32_typed_overload_collection` | `typed(JavaTarget::getChildren).any(typed(JavaTarget.JavaChild::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget$JavaChild#getNumber > 5:Integer)` |
| `j33_named_string` | `string(JavaTarget::getName).startsWith("A")` | `JavaTarget#getName like A%` |
| `j34_named_number` | `number(JavaTarget::getNumber).gt(5)` | `JavaTarget#getNumber > 5:Integer` |
| `j35_named_number_on_string_member` | `number(JavaTarget::getName).gt("a")` | `JavaTarget#getName > a:String` |
| `j36_named_string_on_number_member` | `string(JavaTarget::getNumber).startsWith("A")` | `DOES NOT COMPILE: incompatible types: bad return type in method reference \| int cannot be converted to String` |
| `j37_named_items_any` | `items(JavaTarget::getChildren).any(number(JavaTarget.JavaChild::getNumber).gt(5))` | `any(JavaTarget#getChildren: JavaTarget$JavaChild#getNumber > 5:Integer)` |
| `j38_named_items_wrong_element` | `items(JavaTarget::getChildren).any(number(JavaTarget::getNumber).gt(5))` | `DOES NOT COMPILE: incompatible types: Filter<JavaTarget> cannot be converted to Filter<JavaChild>` |
| `j39a_typed_overload_object` | `typed(JavaTarget::getInner)` | `object(JavaTarget#getInner)` |
| `j39b_typed_overload_boxed` | `typed(JavaTarget::getBoxed).gt(5)` | `JavaTarget#getBoxed > 5:Integer` |
| `j39c_typed_overload_boolean` | `typed(JavaTarget::isOpen).eq(true)` | `JavaTarget#isOpen = true:Boolean` |
| `j39d_typed_overload_value_collection` | `typed(JavaTarget::getTags).contains("x")` | `JavaTarget#getTags contains x:String` |
| `j39e_typed_nested` | `typed(JavaTarget::getInner).then(JavaTarget.JavaInner::getName).startsWith("A")` | `JavaTarget#getInner.JavaTarget$JavaInner#getName like A%` |
| `j39f_typed_nested_number` | `typed(JavaTarget::getInner).then(JavaTarget.JavaInner::getNumber).gt(5)` | `JavaTarget#getInner.JavaTarget$JavaInner#getNumber > 5:Integer` |
| `j39g_typed_gt_on_object` | `typed(JavaTarget::getInner).gt(new JavaTarget.JavaInner())` | `DOES NOT COMPILE: cannot find symbol \| symbol: method gt(JavaInner) \| location: class ObjectPath<JavaTarget,JavaInner>` |
| `j39h_typed_record` | `typed(TargetRecord::inner).then(TargetRecord.InnerRecord::number).gt(5)` | `TargetRecord#inner.TargetRecord$InnerRecord#number > 5:Integer` |
| `j39i_typed_kotlin_class` | `typed(Target::getInner).then(Inner::getName).startsWith("A")` | `Target#getInner.Inner#getName like A%` |
| `j39j_typed_kotlin_list` | `typed(Target::getChildren).any(typed(Child::getNumber).gt(5))` | `any(Target#getChildren: Child#getNumber > 5:Integer)` |
| `j39k_typed_kotlin_array` | `typed(Target::getChildArray)` | `object(Target#getChildArray)` |
| `j39l_typed_kotlin_set` | `typed(Target::getChildSet).any(typed(Child::getNumber).gt(5))` | `any(Target#getChildSet: Child#getNumber > 5:Integer)` |
| `j40_meta_gt` | `Target_.number.gt(5)` | `number > 5:Integer` |
| `j41_meta_gt_wrong_type` | `Target_.number.gt("x")` | `DOES NOT COMPILE: incompatible types: String cannot be converted to Integer` |
| `j42_meta_nested` | `Target_.inner.number.gt(5)` | `inner.number > 5:Integer` |
| `j43_meta_any` | `Target_.children.any(Target_.Child_.number.gt(5))` | `any(children: number > 5:Integer)` |
| `j44_meta_any_wrong_element` | `Target_.children.any(Target_.number.gt(5))` | `DOES NOT COMPILE: incompatible types: Filter<Target> cannot be converted to Filter<Child>` |
| `j45_meta_string_op` | `Target_.name.startsWith("A")` | `name like A%` |
| `j46_meta_string_op_on_number` | `Target_.number.startsWith("A")` | `DOES NOT COMPILE: cannot find symbol \| symbol: method startsWith(String) \| location: variable number of type ComparablePath<Target,Integer>` |
| `j47_meta_contains` | `Target_.tags.contains("x")` | `tags contains x:String` |
| `j50_string_path` | `ApiKt.path(JavaTarget.class, "inner.number", Integer.class).eq(5)` | `inner.number = 5:Integer` |
| `j51_string_path_wrong_value` | `ApiKt.path(JavaTarget.class, "inner.number", Integer.class).eq("x")` | `DOES NOT COMPILE: incompatible types: String cannot be converted to Integer` |

### Settled: reading the reference on the module path

`repro/api/Paths.java` reads the `SerializedLambda` by calling the lambda's private `writeReplace` reflectively. That
**fails when the application is a named module that does not open its package to the library**
(`InaccessibleObjectException`). Writing the lambda to an `ObjectOutputStream` whose
`replaceObject` captures the `SerializedLambda` **works in all three settings, with no `opens`**
([`repro/module-path/qlib/q/Names.java`](repro/module-path/qlib/q/Names.java)):

```
module app { requires qlib; }  ->  writeReplace by reflection: UNREADABLE (InaccessibleObjectException) ; through ObjectOutputStream: app/Main$Doc#getNumber
module app { requires qlib; opens app to qlib; }  ->  writeReplace by reflection: app/Main$Doc#getNumber ; through ObjectOutputStream: app/Main$Doc#getNumber
class path  ->  writeReplace by reflection: app/Main$Doc#getNumber ; through ObjectOutputStream: app/Main$Doc#getNumber
```

So the real implementation should read through `ObjectOutputStream`. Its cost against the reflective call was not
measured.

### The generated metamodel

`Target_` was written by hand to see what a generated class would give, and it gives the strictest checking of the
three in both languages, the shortest Java (`Target_.children.any(Target_.Child_.number.gt(5))`) and members a caller
can discover by completion *(inferred)*. Nothing was generated. What generating it takes *(inferred)*: a KSP
processor does not serve a build with javac alone, which the Java path must have (as `jasperfx-javac-it` and
`marten-javac-it` assert for the rest of the port), so Java needs an annotation processor, and Kotlin either the
same one through kapt or a second generator on KSP.

## Notes on Marten 10.7.0's LINQ back half (paths under `src/Marten`)

These notes were written from Marten's source before the slice existed. **What the catalogue covers has since been
printed by a running Marten 10.7.0 and compared** (comparisons, the four `any` strategies, a projection into an
object, the default filters); the two points where the source was read wrongly are corrected below. Anything the
catalogue does not cover is still read and not measured *(inferred)*.

- **How a member is classified:** `StoreOptions.MemberFactory.cs`, `CreateQueryableMember`. In order: a `string` is a
  `StringMember`; a registered child document type a `ChildDocument`; a dictionary a `DictionaryMember`; an enum
  `EnumAsIntegerMember` or `EnumAsStringMember` by the serializer's setting; `DateTime`, `DateTimeOffset`, `DateOnly`
  and `TimeOnly` their own members; an enumerable a `ValueCollectionMember` when its element is a simple or value
  type, else a `ChildCollectionMember`; then by the PostgreSQL type: `jsonb` is a `ChildDocument`, `boolean` a
  `BooleanMember`, any other known type a `SimpleCastMember`. The JVM's `StoredMembers` (#42) already mirrors this
  classification for indexes.
- **Locators** (`Linq/Members/`): the root is `d.data` (`DocumentQueryableMemberCollection`). `QueryableMember`:
  raw and typed locator `<parent raw> ->> '<name>'`, and a JSONB locator `CAST(<raw> as jsonb)`. `SimpleCastMember`,
  `BooleanMember`, `EnumAsIntegerMember`: typed locator `CAST(<raw> as <pg type>)`. `ChildDocument`: raw and typed
  `<parent raw> -> '<name>'`, with a null-test locator on `->>`. `ChildCollectionMember`: typed and JSONB locator
  `<parent raw> -> '<name>'`. The date and time members wrap the raw locator in `<schema>.mt_immutable_timestamp`,
  `mt_immutable_timestamptz`, `mt_immutable_date` and `mt_immutable_time`. `IdMember` is `d.id`; a duplicated field
  is `d.<column>` (`DuplicatedField.cs`).
- **A comparison:** `Linq/SqlGeneration/Filters/MemberComparisonFilter.cs` writes the member's typed locator, the
  operator and a parameter. So a nested comparison should read
  `CAST(d.data -> '<inner>' ->> '<number>' as integer) > $1`.
- **A child collection's `Any`:** `Linq/Members/ChildCollectionWhereClause.cs`, `CompileFragment`, picks the first
  strategy that fits:
  1. equality only, or an `AND` of equalities: **containment**. Measured: `d.data -> 'children' @> $1` with the
     `jsonb` parameter `[{"number":5}]`, on the collection and not on the document as first read
     (`ContainmentWhereFilter.cs`, usage `Collection`);
  2. an `OR` whose branches are each containment-eligible: an `OR` of containments;
  3. anything `JsonPathExistsFilter.TryBuild` takes:
     `jsonb_path_exists(d.data, '$.<collection>[*] ? (@.<member> > $val1)', $1)`, the parameter a `jsonb` object of
     the variables (`{"val1":5}`). `=` is written `==` (`CorrectJsonPathOperator`, `Linq/Parsing/LinqInternalExtensions.cs`),
     the variables are named `val1`, `val2`, … there too. For an `AND` that mixes equality with something else, at
     the document's root only, the equalities are also written as a containment in front of it
     (`<containment> and  <jsonpath>`, with two spaces after the `and`, measured), so a GIN index can prune. A null and a `DateTime` or `DateTimeOffset` value are
     not put into a JSONPath;
  4. else a correlated `EXISTS (SELECT 1 FROM (<element source>) AS d WHERE <inner>)`, the element source being
     `select elem.value as data from jsonb_array_elements(CAST(d.data ->> '<collection>' as jsonb)) as elem`
     (`ExistsCollectionFilter.cs`; the derived table is aliased `d` on purpose, so the inner filter's locators need
     no change). Measured for a boolean member of the element;
  5. else the older sub-query correlated on `ctid` (`SubQueryFilter.cs`).
  The canonical `any` with `>` lands on strategy 3, and the same query with `=` on strategy 1: both are compared.
  Strategy 5 was not reached by any query of the catalogue and is not ported.
- **A projection:** `Linq/Parsing/SelectParser.cs`. A `Select` to a new object is `NewObject` (from line 440):
  `jsonb_build_object('<key>', <locator>, …)`, the keys through `FormatCase(serializer.Casing)`. The statement is
  `select <selector> as data from <table> as d` (`Linq/SqlGeneration/SelectDataSelectClause.cs`).
- **A projection's nulls.** `NewObject` wraps in `jsonb_strip_nulls(…)` the pairs whose **target** member is a
  non-nullable value type (line 571), in three forms: all pairs stripped, none, or
  `(<kept> || jsonb_strip_nulls(<stripped>))`. .NET's "non-nullable value type" has no exact JVM twin: a Java
  primitive is the nearest, and it differs for a non-null `UUID`, enum or date target. The slice strips for a
  primitive, which gives Marten's statement for the catalogue's projections; it is a choice the owner can overrule.
- **jsonb parameters.** Marten binds the containment and the JSONPath variables as a parameter typed `jsonb`
  (`NpgsqlDbType.Jsonb`), so its text is a bare `$1`. The JVM's `CommandBuilder.appendJsonb` writes `?::jsonb`.
  Equal text needs either a bare `?` bound as a `PGobject` of type `jsonb`, or the comparison to normalise the cast
  away; the second hides a real difference in the statement. The slice does the first.
- **Read since and ported for the slice:** `Linq/Parsing/WhereClauseParser.cs`, `Linq/SqlGeneration/Statement.cs`,
  `SelectorStatement.cs`, `OrderByFragment.cs`, and the tenant and soft-delete default filters. **Not read:** the
  parsers and statements of grouping, joins, `SelectMany`, `Distinct`, the aggregates and the operators over a
  page, which the proposed calls need.

### What the JVM store already has for this (all read, none changed)

- `marten/…/storage/StoredMembers.kt`: `StoredMembers.find(documentType, path, purpose)` answers a `StoredMember`
  with the declared and the stored names, the kind (`StoredMemberKind`, the twin of Marten's member classes), the
  PostgreSQL type and the raw and typed locators. **The locators are written against a bare `data`,** with no `d.`
  in front: the query side has to put the alias on. It is `internal`.
- `marten/…/StoreSerializer.kt`: `jsonNames(type)` (public), and internally `memberSteps(type, path)`, which walks a
  dotted path of declared names and gives each step's stored name, type and accessor.
- `marten/…/storage/DocumentStorage.kt` and `MappedDocumentStorage.kt`: `selectAllSql` is
  `select d.data, <the columns read beside it> from <table> as d`, and `readSelected(rs)` reads such a row as a load
  does (identity map, version, metadata members). A load by id adds `and d.tenant_id = ?` for a conjoined type; a
  query will need the tenant, soft-delete and hierarchy filters Marten adds by default, which the raw SQL calls (#41)
  deliberately do not add.
- `marten/…/sessions/SqlQueries.kt` and `SessionImpl.kt`: `SessionImpl.read(QueryHandler<T>)` runs one handler;
  `SqlListHandler` and `DocumentElement.fromSelected` are the pieces #41 reads rows with.
- `weasel/…/CommandBuilder.kt`: `appendParameter` (typed overloads), `appendJsonb`, `appendEscapedLiteral`,
  `appendIdentifier`, and `sqlText()` / `parameterValue(i)` to read a built command back, which is what a
  `toCommand()`-style call for the comparison needs.
- **Rules that bind the slice:** the SQL injection gate (a value only as a parameter, a stored member name only as an
  escaped literal, `append(String)` only for SQL written in code; the gate reads test sources too), and no static
  cache (`NoSharedMutableStateTests`).

### Reading Marten and JasperFx

Marten at tag `V10.7.0` is what the port is measured against, and the compliance suites were read in JasperFx at
tag `v3.38.1` (`src/JasperFx.Events.ComplianceTests/Suites/Linq*Compliance.cs`). A local checkout may sit on another
commit; `git archive V10.7.0 src/Marten/Linq | tar -x -C <a scratch folder>` reads the tag without touching the
checkout.
