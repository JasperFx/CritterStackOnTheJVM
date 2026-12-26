# JSON: one fixed Jackson configuration (issue #31)

The store writes every value in the form a .NET Marten 10 store writes it in: numbers, dates, times, offsets,
durations, UUIDs, nulls and collections. Names are the JVM's own: a member and an enum constant are stored under the
name they are declared with (`taskId`, `IN_PROGRESS`), where a default .NET store holds `TaskId` and `InProgress`.
A .NET store shares the data when the two sides are set, or annotated, to give the same names
([below](#sharing-a-database-with-a-net-store)). JSON is not pluggable: there is one serializer, built by the store
from two settings, and no way to hand the store a mapper.

```java
DocumentStore store = StoreOptions.builder(dataSource)
    .serialization(json -> json
        .enumStorage(EnumStorage.AS_STRING)      // default AS_INTEGER
        .casing(Casing.CAMEL_CASE)               // default DEFAULT
        .addModule(new MoneyModule()))           // for a type the application does not own
    .buildStore();

StoreSerializer serializer = store.getSerializer();
String json = serializer.toJson(order);
Order order = serializer.fromJson(json, Order.class);
```

Everything here marked **measured** was compared with released Marten 10.7.0 through the interop harness
(`interop/README.md`), on PostgreSQL latest and 15. Anything else is marked *(inferred)*.

## What the done condition measured

`MemberTypeRoundTripTests` (interop) runs a fixture of every supported member type, as one event and one document.
The fixture exists three times with the same values: `MemberTypes.cs` in .NET, a Kotlin class and a Java record on
the JVM (`marten/src/testFixtures`, `net.jasperfx.marten.testing.membertypes`). It runs under four pairs of settings
that give both sides the same names:

| Pair | The JVM store | The .NET store |
|---|---|---|
| `jvm-default` | the defaults | `Casing.CamelCase` |
| `jvm-default-string-enums` | `AS_STRING` | `EnumStorage.AsString`, `Casing.CamelCase` |
| `jvm-camel` | `CAMEL_CASE` | `Casing.CamelCase` |
| `jvm-snake-string-enums` | `AS_STRING`, `SNAKE_CASE` | `EnumStorage.AsString`, `Casing.SnakeCase` |

For each pair, **measured**:

1. The raw JSON the JVM serializer writes is, token for token, the raw JSON Marten's serializer writes: the same
   members, every number in the same digits, every string the same value.
2. The JVM reads the rows .NET wrote into the Kotlin class and into the Java record, and writes them back the same.
3. .NET Marten reads the rows the JVM wrote, through its own session, and finds its own fixture's values.
4. `data::text` of the `mt_events` row and of the `mt_doc_*` row the JVM wrote **equals, byte for byte**, that of the
   rows .NET wrote.

What the fixture's twins carry for it:

- **Members: no annotation.** The JVM names are the names a camel-case .NET store stores.
- **Enums: the .NET names.** The fixture stores enums as strings in two pairs and has a dictionary keyed by an enum
  in all four, and .NET stores `InProgress` and `High` there. The Kotlin twin declares its constants in that spelling
  (`enum class OrderStatus { New, InProgress, OnHold }`); the Java twin keeps `IN_PROGRESS` and names each constant
  with `@JsonProperty("InProgress")`. **Without one or the other, a string enum and an enum dictionary key do not
  match a .NET store** (`IN_PROGRESS` against `InProgress`); enums stored as integers match with nothing added.

`MemberTypeMatrixTests` (`:marten:test`) repeats 1 and 2 against Marten's answers kept as files
(`marten/src/testFixtures/resources/marten-10-json/`), so the shape is checked where there is no .NET SDK. The
harness fails when a kept answer is no longer what Marten answers.

**A .NET store on its default casing** (`TaskId`) is not one of the four pairs: no JVM setting stores those names.
It is covered by the harness's smaller fixtures (four events and a document, enums as integers), whose JVM twins
name every member with `@JsonProperty("TaskId")`: `DotnetWritesJvmReadsTests` and `JvmWritesDotnetReadsTests` read
and write them against a default .NET store in both directions, and compare the JSON token for token (**measured**;
not as `data::text` bytes).

The JVM rows are written by JVM stores through their sessions (`session.events.startStream`, `session.store`), which
take their JSON from `store.serializer`. Until #43 they were written by the harness's own stand-ins for the append
and the upsert, with JSON from the same serializer.

## The two settings

The settings are Marten's two, with Marten's names. What differs from Marten is the starting point: the names are
the JVM type's own.

> **Decided by the owner, 2026-12-23**: "Switch to JVM names", and "Let's use idiomatic naming and casing for Java
> or Kotlin types if that conflicts with Marten naming". The first delivery of this node stored Marten's names by
> default (`taskId` as `TaskId`, `IN_PROGRESS` as `InProgress`); that was reversed. The rule is general: where an
> idiomatic Java or Kotlin name or casing conflicts with Marten's, the JVM form is the default. The value forms
> (numbers, dates, times and the rest) stay Marten's.

### `casing`: Marten's `Casing`

| Value | `taskId` is stored as | Rule |
|---|---|---|
| `DEFAULT` | `taskId` | The member name as declared. (Marten's default also stores the name as declared, which in .NET is `TaskId`) |
| `CAMEL_CASE` | `taskId` | `JsonNamingPolicy.CamelCase`, applied to the declared name. It changes only a name that starts with an upper-case letter, so for idiomatic JVM names it stores what `DEFAULT` stores |
| `SNAKE_CASE` | `task_id` | `JsonNamingPolicy.SnakeCaseLower`, applied to the declared name |

- The two policies are System.Text.Json's own algorithms, ported, and checked against .NET for 50 names
  (**measured**: `MartenNamingTests`, and the harness checks the kept answers): `URLValue` becomes `urlValue` and
  `url_value`, `sha512Hash` becomes `sha512_hash`.
- **A member is stored under the name it is declared with, whatever its letters**: `xCoordinate`, `aBTest`,
  `isOpen`, `URL`, in a Kotlin class and in a Java record (unit-tested; no bean-property mangling).
- **Names are matched exactly** on read, as in System.Text.Json and as a query against the stored JSON does. A
  member in another letter case is another member: `TaskId` in a row is not `taskId`.
- A **dictionary key** is never renamed. **Measured** in Marten too.
- A name given with **`@JsonProperty("…")`** is kept under every casing, as `[JsonPropertyName]` is. **Measured.**
- Two Jackson behaviours to know. A Kotlin property whose name starts with an underscore (`_count`) is not written
  unless it is named with `@JsonProperty` (unit-tested). A Java bean getter `isActive()` is the property `active`
  to Jackson *(inferred)*; a Kotlin property and a record component `isActive` are `isActive` (**measured**).

### `enumStorage`: Marten's `EnumStorage`

| Value | `Status.IN_PROGRESS` is stored as | |
|---|---|---|
| `AS_INTEGER` | `1` | The ordinal. Marten's default. The JVM enum and its .NET twin must declare their members in the same order |
| `AS_STRING` | `"IN_PROGRESS"` | The constant's name as declared. A constant declared `InProgress` (Kotlin's conventions allow it) is stored as `InProgress` |

- A **dictionary key** that is an enum is its name in both modes (`"IN_PROGRESS"`). **Measured**: Marten does this
  too, with its own declared name.
- **Either form is read in either mode**, so a store can change the setting and still read what it wrote. A name is
  read in any letter case (`in_progress`), as Marten's `JsonStringEnumConverter` reads it.
- An unknown name or an ordinal out of range is an error, never a null. `InProgress` is unknown to a constant
  declared `IN_PROGRESS`.
- A constant named with `@JsonProperty("…")` is stored by that name, as a value and as a dictionary key (Marten's
  `[JsonStringEnumMemberName]`), and an enum with a `@JsonValue` member is stored by that value: the JVM twin of a
  .NET enum with explicit values.
- `serializer.storedEnumValue(constant)` is what is stored for a constant, for the query model.

## Sharing a database with a .NET store

The values need nothing: every pair below stores the same numbers, dates and times. The names need the two stores to
agree.

| The .NET store's casing | The JVM store | Members | Proven |
|---|---|---|---|
| `Casing.CamelCase` | `DEFAULT` (or `CAMEL_CASE`) | match with no annotation | **measured**, the whole fixture, byte for byte |
| `Casing.SnakeCase` | `SNAKE_CASE` | match with no annotation | **measured** with enums as strings, the whole fixture, byte for byte; with enums as integers *(inferred)* |
| `Casing.Default` (`TaskId`) | any | `@JsonProperty("TaskId")` on every member | **measured** on the harness's smaller fixtures, both directions, token for token |

- **Recommended for a new shared database: the .NET store sets `Casing.CamelCase`**
  (`opts.UseSystemTextJsonForSerialization(casing: Casing.CamelCase)`) and the JVM store keeps its defaults.
- **A .NET store that already holds data on its default casing cannot simply switch**: its stored rows keep
  `TaskId` *(inferred)*. A JVM application joining that database names its members with `@JsonProperty`. There is no
  JVM setting that stores .NET's names; whether to offer one is an open question for the owner.
- **Enums stored as strings, and dictionaries keyed by an enum**, hold the declared name on each side:
  `IN_PROGRESS` here, `InProgress` there. They match only when the JVM constant carries the .NET name, by
  `@JsonProperty("InProgress")` or by being declared `InProgress` (**measured** both ways). Enums stored as
  integers, the default on both sides, match as they are.
- **A name whose second letter is upper case** does not survive the policies the same way on both sides: .NET's
  `ABTest` is `abTest` and `ab_test`, the JVM's `aBTest` is `aBTest` and `a_b_test` (**measured** for the policy,
  unit-tested for the store). Name such a member with `@JsonProperty`.
- `@JsonProperty("…")` here and `[JsonPropertyName("…")]` there always agree, under every casing.

## Member types

Every row is in the fixture and **measured** in both directions, unless it says otherwise.

| JVM type | .NET twin | Stored |
|---|---|---|
| `String` | `string` | a string. The JVM writes non-ASCII characters as they are, System.Text.Json writes `\u…` escapes; both are the same JSON string and the same `jsonb` |
| `char`, `Char` | `char` | a one-character string |
| `boolean` | `bool` | `true`, `false` |
| `byte`, `short`, `int`, `long` | `sbyte`, `short`, `int`, `long` | a number; a `long` beyond 2^53 is still a number, exact |
| Kotlin `UByte`, `UShort`, `UInt`, `ULong` | `byte`, `ushort`, `uint`, `ulong` | a number. `UByte` and `ULong` are in the fixture; `UShort` and `UInt` *(inferred)*. In Java use the next wider type (`short` for `byte`, `BigInteger` for `ulong`) |
| `BigInteger` | `BigInteger` | a number of any length |
| `float`, `double` | `float`, `double` | .NET's digits, below |
| `BigDecimal` | `decimal` | a number with its scale, never an exponent: `12.50`, `0.000` |
| `UUID` | `Guid` | lower case with dashes |
| an enum | an enum | by `enumStorage`: its ordinal, or its name as declared |
| `Instant` | `DateTime` (UTC) | `2026-03-04T05:06:07.12Z` |
| `OffsetDateTime`, `ZonedDateTime` | `DateTimeOffset` | `2026-03-04T05:06:07.123+02:00`; UTC is `+00:00`, never `Z`. A `ZonedDateTime` keeps its offset and loses its zone's name (`ZonedDateTime` is not in the fixture: unit-tested only) |
| `LocalDateTime` | `DateTime` (unspecified) | `2026-03-04T05:06:00` |
| `LocalDate` | `DateOnly` | `2026-03-09` |
| `LocalTime` | `TimeOnly` | `13:14:15.0160000`, or `08:30:00` |
| `Duration` | `TimeSpan` | `1.02:03:04.0050000`, `00:00:30`, `-1.00:00:00.0010000` |
| `byte[]`, `ByteArray` | `byte[]` | Base64, `""` when empty |
| `URI` | `Uri` | a string |
| a nullable member | a nullable member | `null` is written, never left out |
| `List`, `Set`, an array, nested and with nulls | `List<T>`, `HashSet<T>`, `T[]`, `IReadOnlyList<T>` | an array |
| `Map<String, V>`, and keys that are `UUID`, `int` or an enum | `Dictionary<K, V>` | an object; keys as strings, unchanged by the casing |
| `Map<String, Object>` | `Dictionary<string, object?>` | whatever the values are. Read back, a whole number is a `Long` and a fraction a `Double` |
| a nested class, data class or record | a class or record | an object |
| a sealed type with `@JsonTypeInfo(use = NAME, property = "$type")` and `@JsonSubTypes` | `[JsonPolymorphic]` with `[JsonDerivedType]` | an object with the discriminator. Its name and values are not renamed by the casing, and it is read wherever `jsonb` put it |
| a type with no members, a Kotlin `object` | an empty class | `{}` (unit-tested only). A Kotlin `object` is read back as the one instance |

### Numbers

PostgreSQL's `jsonb` keeps a number's digits: `3.0` and `3` are different stored values. So a `double` and a `float`
are written as System.Text.Json writes them, at the generator, wherever they come from (a member, an array, a
`Map<String, Object>` value). **Measured** values:

| | Written |
|---|---|
| a whole number | `3`, never `3.0` |
| the shortest digits that read back as the same value | `0.1`, `0.3333333333333333` |
| a `double` needing more than 17 digits before the point | `1E+17`, `1.2345678901234568E+20`; `10000000000000000` is still plain |
| a `float` needing more than 9 | `1E+09`; `100000000` is still plain |
| a value below 0.0001 | `1E-05`, `1.5E-07`; `0.0001` and `0.00015` are still plain |
| the extremes | `1.7976931348623157E+308`, `5E-324`, `3.4028235E+38`, `1E-45` |
| negative zero | `-0`. `jsonb` stores `0` for it, from either runtime, and the JVM reads the text `-0` as `0.0` |

Every finite `double` and `float` reads back as itself (`DotNetNumbersTests`, 600,000 values). **`NaN` and the
infinities are refused** with a message: they are not JSON numbers, and System.Text.Json refuses them too
*(inferred for System.Text.Json)*.

### Dates and times

- Text, never a number. Seconds are always written.
- A date-time's fraction has the digits it needs and no trailing zeros. A time of day and a duration have seven
  digits or none, which is .NET's 100 ns tick.
- **Nanoseconds.** The JVM holds nine digits, .NET seven. A date-time keeps all nine when the JVM writes it, so the
  JVM loses nothing; **measured**, Marten reads such a value and drops the last two digits without rounding. A
  `LocalTime` and a `Duration` are cut to seven digits on write, because .NET's `TimeOnly` and `TimeSpan` formats
  have no more.
- **A date-time without an offset read into an `Instant` or `OffsetDateTime` is taken as UTC.** .NET reads it in the
  machine's local time zone; the JVM store does not copy that.
- A text with an offset read into a `LocalDateTime` keeps its date and time as written and drops the offset.
- A year outside 0000 to 9999 is written as ISO-8601 has it (`+12345-…`). .NET's types stop at 9999.

## What is read leniently, and what is not

- A member the class does not have is skipped: an older or newer writer, or the other runtime.
- A member the JSON does not have takes the Kotlin parameter's default. Without a default, a nullable member is
  `null` and a number or a boolean is zero or `false`, in Kotlin and in a Java record alike. Any other Kotlin member
  that cannot be null is an error: a `String` added to a stored Kotlin type needs a default or a `?`. A Java record
  has no nullability to enforce, and gets `null`.
- A stored `null` stays a `null`. For a Kotlin member that cannot be null it is an error; it is never swapped for a
  default or an empty collection. For a primitive (`int`, Kotlin `Int`) it is read as zero, where System.Text.Json
  refuses it *(inferred for System.Text.Json)*: Jackson cannot tell a missing primitive from a null one, and a
  missing one has to be zero for a record that gained a member.
- Strict JSON only: no comments, trailing commas, single quotes, unquoted names or `NaN`, as in System.Text.Json.
- Whatever the store can write, it reads: there is no limit on the length of a string, a number or a name.
  (Jackson's defaults stop at 20,000,000 characters, 1,000 digits and 50,000 characters.)

## What the application may change

- **Annotations on its own types work**: Jackson's own, which the store does not filter. Tested here:
  `@JsonProperty` on a member and on an enum constant, `@JsonIgnore`, `@JsonValue`, and `@JsonTypeInfo` with
  `@JsonSubTypes`. An annotation changes what is stored, so a .NET twin needs the matching attribute.
  `serializer.jsonNames(type)` reports the stored name of every member, `@JsonProperty` names included: that is
  what the query model reads.
- **Modules, for types it does not own**: `serialization(json -> json.addModule(module))`.
  **A module must not change how members or enums are named, and must not replace the store's forms for numbers,
  dates, times and durations.** Those are what queries are written against and what a .NET store sharing the
  database reads. Jackson 3
  gives a module no way to replace the naming strategy, but a module can still rename through an annotation
  introspector, a mix-in or a serializer modifier, and it is registered after the store's own module, so its
  serializer for a type the store handles would win. Nothing can check that for every module: the check is the
  application's own round trip against its stored data, or against .NET Marten as the interop harness does.
- **JSON that is not stored by the store**: `store.serializer.withModules(modules)` is a second serializer with the same
  settings, those modules added and a mapper of its own. The store's does not change. Spring Modulith's publications are
  written with one (#13).
- **Nothing else.** There is no callback on the mapper and the mapper is not handed out. The store never uses the
  application's Spring `JsonMapper` bean, and it never discovers modules from the classpath (`findAndAddModules` is
  not called; `StoreSerializerTests` checks the exact list).

## Why Jackson 3

- **It is Spring Boot 4's line.** Spring Boot 4 manages `tools.jackson` 3.x, and the Spring integration is the
  first framework integration. On Jackson 2 the store would bring a second Jackson into every Spring Boot 4
  application, with its own modules and its own CVE stream.
- **The store's types meet the application's.** `addModule` takes a `tools.jackson.databind.JacksonModule`, and the
  application annotates its events and documents. Both have to be the Jackson the application already has. The
  annotations are the same on both lines (`com.fasterxml.jackson.annotation`).
- **java.time is in `jackson-databind` 3.** Jackson 2 needs the separate JSR-310 module; in 3 there is nothing to
  register, and the store only overrides the forms that differ from .NET's.
- **Its defaults moved, in both directions.** In 3.1.9 dates are text and an unknown member is skipped by default,
  which is what the store wants; members are sorted by name and an enum is written with `toString()` by default,
  which it does not. So the store sets every feature it depends on, on or off, whatever the default: an
  application's dependency management picks the Jackson version, and a changed default must not change what is
  stored.
- **Immutable mappers.** A Jackson 3 `JsonMapper` cannot be reconfigured after it is built, which is what "the
  store owns its mapper" needs.

The version is `tools.jackson:jackson-bom:3.1.9`, the one the interop harness already used. `jackson-databind` is an
`api` dependency of `marten` (the settings take a module, the application annotates its types);
`jackson-module-kotlin` is an implementation dependency, registered by the store by name. No dependency beyond
Jackson and its Kotlin module was added.

## Where the JVM and .NET differ

| | JVM | .NET Marten 10 |
|---|---|---|
| Nesting | writes and reads 1,000 levels (Jackson's default; 72 tested, the rest *inferred*) | reads 64 (System.Text.Json's default, which Marten does not raise). **Measured**: 63 levels are read, 72 are refused |
| Fraction of a second in a date-time | nine digits | seven; reads nine and drops two (**measured**) |
| A date-time without an offset | read as UTC | read in the machine's local zone *(inferred)* |
| `decimal` | `BigDecimal` has no limit | 28 to 29 significant digits; a longer number is refused on read *(inferred)* |
| An enum's integer | the ordinal | the declared value. The same for an enum without explicit values; otherwise `@JsonValue` |
| A member's name | as declared: `taskId` | as declared: `TaskId` |
| A string enum's name, an enum dictionary key | as declared: `IN_PROGRESS` | as declared: `InProgress` |
| Characters outside ASCII, and `"`, `<`, `>`, `&`, `'` | written as they are | written as `\u…` escapes. The same value once in `jsonb` (**measured**) |
| A `Map<String, Object>` value | `Long`, `Double`, `String`, `Boolean`, `List`, `Map` | `JsonElement` |
| Order of an object's members | declaration order | declaration order. `jsonb` re-orders both |

## For later nodes

- **Event and document storage** take JSON from `store.serializer`. Sessions, the unit of work, document storage
  and the query model were not touched here.
- **The query model** reads names from `serializer.jsonNames(type)` and enum values from
  `serializer.storedEnumValue(constant)`.
- **A setting for .NET's names** (`taskId` as `TaskId`, `IN_PROGRESS` as `InProgress`) was the first delivery's
  default and was removed with the owner's decision. Whether to offer it as an opt-in is the owner's to decide; it
  is not built.
- **Binary serialization** is a later phase.
- **No benchmark was run** for this node, on the owner's instruction. The serializer's cost per event is not
  measured: the number generator decorates every generator, and a `double` goes through `BigDecimal` to find .NET's
  digits. That path should be measured, and tightened if it shows, before the append path is tuned.
- **System.Text.Json source generation, `[JsonExtensionData]` and custom converters** on the .NET side were not
  looked at.

## Where it lives

| | |
|---|---|
| `marten/…/Serialization.kt` | `EnumStorage`, `Casing`, `SerializationOptions` and its builder |
| `marten/…/StoreSerializer.kt` | the public serializer: `toJson`, `fromJson`, `jsonNames`, `storedEnumValue` |
| `marten/…/json/StoreMapper.kt` | the one mapper configuration, every feature pinned; the store's module |
| `marten/…/json/MartenNaming.kt` | member names under each casing: System.Text.Json's two policies |
| `marten/…/json/DotNetNumbers.kt`, `DotNetTime.kt` | .NET's number and time forms |
| `marten/src/test/…` | `StoreSerializerTests`, `MemberTypeMatrixTests`, `MartenNamingTests`, `DotNetNumbersTests`, `DotNetTimeTests` |
| `interop/…/MemberTypeRoundTripTests.kt` | the done condition, against released Marten |
| `marten-javac-it` | the settings and the serializer from plain Java, with Java records |
