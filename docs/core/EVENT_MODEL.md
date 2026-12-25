# The core event model (issue #7)

**Date:** 2026-12-21. **Issue:** [#7](https://github.com/JasperFx/CritterStackOnTheJVM/issues/7). **Module:** `jasperfx`
(pure Java, no dependencies), package `net.jasperfx.events`, with Kotlin conveniences in `jasperfx-kotlin`.
**Source ported:** `JasperFx.Events` and `JasperFx` core (3.34.0), the database-free parts that the first storage
work needs.

## What is there

| JasperFx | JVM (`net.jasperfx.events`) | Notes |
|---|---|---|
| `IEvent<T>` / `IEvent` | `EventEnvelope<T>` / `EventEnvelope<?>` | Read-only. It is spike 3's projection parameter, moved here from `net.jasperfx.projections`, so projections and storage share one type. |
| `Event<T>` and the static `Event.For` / `AsEvent` / `AtTimestamp` / `WithHeader` / `WithTag(s)` | `Event<T>`, `Event.of(data)`, `Event.of(tenant, data)`, `atTimestamp`, `withHeader`, `withTag(s)`, `replaceTags` | Mutable, with fluent setters named like their getters (`Event.of(d).version(3).streamId(id)`). Equality is by id. Kotlin `asEvent()` is in `jasperfx-kotlin`. |
| `CloneEventWithNewData` / `WithData` | `Event.withData(newData)` | Copies id, sequence, version, stream, tenant, timestamp, headers, correlation and causation. |
| `StreamIdentity`, `EventAppendMode`, `EventNamingStyle`, `TenancyStyle` | Enums of the same names, constants in Java case | The ordinal order matches .NET, which stores enums as integers. |
| `StorageConstants.DefaultTenantId` | `StorageConstants.DEFAULT_TENANT_ID` = `*DEFAULT*` | The same tenant value Marten writes. |
| `EventTypeExtensions`, `ToTableAlias`, `SplitPascalCase` | `EventTypeNames` | The classic alias is the snake-cased simple name, Marten's `type` column (`InvoiceIssued` → `invoice_issued`). It uses the same regexes, culture-invariant. |
| `EventRegistry` (event mappings, type-name cache, aggregate aliases) | `EventRegistry` | The seams keep their roles: `aliasFor`, `findAggregateType`, `loadEventType`, `registerJavaTypeNames`. |
| `IEventType` / `EventTypeData<T>` | `EventMapping<T>` | |
| Marten's `MapEventType<T>(alias)` | `EventRegistry.mapEventType(type, alias)`, the `@EventTypeName` annotation, `eventMappingForAlias(alias)` | **Aliases decoupled from class names.** Two types may be mapped to one alias, as in Marten (#43): each is written under it, the type that took it first is the one found by the alias, and a store reads a row as the registered type its stored class name names (`registeredMappingForJavaName`, [events](../marten/EVENTS.md#event-type-names)). Until #43 an alias held by another type was refused. |
| `StreamAction`, `StreamActionType`, `IMetadataContext` | `StreamAction`, `StreamActionType`, `MetadataContext` | `prepareEvents` stamps version, sequence, id, tenant, timestamp and session metadata, and enforces the expected version. |
| `IEvent.CreateAggregateIdentitySource<TId>`, `EventIdentity.IdentityFor<T>` | `IdentitySource.forEvents(type)`, `StreamAction.identitySourceFor(type)`, `EventIdentity.identityFor(type, event)` | Guid / string stream identity and strong-typed ids. |
| `SequentialGuid` (PostgreSQL order) | `SequentialGuid` | Same layout: .NET ticks, a 6-byte worker id, a 16-bit sequence. JVM and .NET ids interleave by time. |
| `EmptyEventStreamException`, `EventStreamUnexpectedMaxEventIdException`, `UnknownEventTypeException` | Same names | Same messages. |
| Aggregation contracts | `SingleStreamProjection.evolve` / `evolveAsync`, `Evolver`, `Evolvers` (spike 3), plus the KSP conventions for Kotlin | Unchanged by this issue. Only `EventEnvelope`'s package moved, and the processor follows it. |

### JVM-shaped differences

- **`null` instead of .NET defaults.** A string-identified stream has a null `streamId()` (.NET: `Guid.Empty`). An
  unstamped event has a null `timestamp()` (.NET: `default(DateTimeOffset)`). Timestamps are `Instant`, and the
  registry's `Clock` replaces `TimeProvider`.
- **Erasure.** `eventType()` is the data's runtime class. A generic event type cannot be told apart by its argument:
  `Foo<String>` and `Foo<Integer>` share the alias `foo`, where .NET writes `Foo<string>`.
- **`mt_dotnet_type`.** A JVM store writes the binary class name there (`javaTypeName`). `resolveEventType` finds a
  registered type by its binary or canonical name. Names written by a .NET process never load on the JVM, and
  vice versa. The cross-runtime key is the alias in `type`, which is why aliases must be stable and decoupled.
  **The one exception is a JasperFx type both runtimes have:** `Tombstone` (#43) is stored under its .NET names,
  the alias `tombstone` (`JasperFx.Events.Tombstone` under the full naming style) and the `mt_dotnet_type`
  `JasperFx.Events.Tombstone, JasperFx.Events`, and a stored type name that ends in `.Tombstone` resolves to it
  where no alias is registered, which is Marten's rule. `Archived` will follow it on the archiving node.
- **Sealed event families.** `addEventType(sealedInterface)` registers the concrete permitted subclasses, as .NET
  registers a union's cases. Only concrete types are stored.
- **Strong-typed ids.** The supported shapes are a record with one `UUID`/`String` component, a Kotlin
  `@JvmInline value class` (through its `box-impl`), and a class with a public static `of`/`from` or a public
  constructor taking one. JDK types (`Long`, …) are refused rather than being matched by accident. Each wrapper is
  found once and then invoked through a method handle.
- **`StreamAction`.** Built-event factories take `Event`s. Sequences are a `PrimitiveIterator.OfLong` (no boxing;
  .NET: `Queue<long>`). `For` is `forEvents`, because `for` is a Java keyword.

### Shaped for the JSON and compliance work, not built

- **JSON (Jackson 3, owned by the library).** Event data is the application's own types, serialized PascalCase by
  the library's mapper to match .NET Marten. The model carries no JSON annotations. Metadata goes to columns, and
  headers are a plain `Map<String, Object>`, so the serializer layer can choose naming without touching these
  types. The enums keep .NET's order, so they can be stored as integers.
- **Compliance suites** (`JasperFx.Events.ComplianceTests`). The suites drive a store through `IEventRegistry` and
  the event surface. The relevant ones (`EventMetadataCompliance`, `GuidOptimisticConcurrencyCompliance`,
  `ConjoinedEventTenancyCompliance`, the string-identity and DCB tag suites) assert on exactly the members ported
  here: metadata, version and sequence, tenant, stream identity, aliases and tags. When they are ported they bind to
  `EventRegistry`, `StreamAction` and `EventEnvelope`. Automatic dirty checking is the one area that is not JVM spec.

## Tests: the ported specification

`./gradlew :jasperfx:test :jasperfx-kotlin:test` runs 124 tests (119 in `jasperfx`, 5 in `jasperfx-kotlin`), with no database. The
ported classes keep their original class and method names.

| .NET test class | Ported | Not ported, and why |
|---|---|---|
| `EventBasicsTests` (EventTests.cs) | 5/5, plus 4 JVM tests (default tenant, equality, tags) | – (`as_event` uses `Event.of`; Kotlin's `asEvent()` is tested in jasperfx-kotlin) |
| `determining_the_event_type_name_from_event_type` | 3 theories, 9/12 cases | The `Foo<string>` cases: the JVM erases generic event types |
| `EventRegistryDotNetNameTests` | 18/18, plus 1 JVM test (nested types by binary and canonical name) | – |
| `EventRegistryAggregateAliasTests` | 13/13 | – |
| `EventRegistryAssemblyVersionTests` | 0/9 | Assembly versions and strong naming have no JVM counterpart |
| `building_function_to_get_string_identity_from_ievent` | 9/9, plus 2 JVM tests | The two `readonly record struct` tests cover a class with `of` and a constructor-only class instead; Kotlin value classes are in jasperfx-kotlin |
| `StreamActionTests` | 11/11, plus 5 JVM tests (expected-version guard, quick append, headers and user name) | – |
| `overriding_event_metadata` | 6/6 | – |
| `EventExtensionsTests` | 2/4 | `unwrap_event_type` and `get_event_type_from_method` read handler parameter types at runtime; on the JVM the KSP processor does that at build time (spike 3) |
| `event_parameter_naming_convention` | 0/1 | The same: runtime handler discovery |
| `SequentialGuidTests` (CoreTests) | 15/17, plus 1 JVM test (.NET tick parity) | The SQL Server order and the obsolete `CombGuidIdGeneration` |
| `StringExtensionsTester` / `StringExtensionsCultureTester` (CoreTests) | 3, the alias cases, plus 8 JVM tests (acronyms, full name, suffixes, `@EventTypeName`, `mapEventType`, alias collisions, the registry's naming style, sealed families) | – |
| `KotlinEventTests` (new, jasperfx-kotlin) | 5 | – |

**Out of scope here, left for the issues that need them:**
- **Daemon:** `TenantIdSurfaceSerializationTests` (shard state, high water) and `EventSliceTests` (projection slices).
- **Not needed yet:** tag registration and rules (DCB), masking, upcasting, binary serialization, unions, tombstone
  actions, and `EventRecord` / `WithRecordMetadata` (reading a stored row into an event). The storage work will want
  the last of these.

## Follow-ups

- `weasel`'s spike 1 exception types predate this model. **Done with #8 for `ConcurrencyException`:** it is
  `net.jasperfx.ConcurrencyException` now, `EventStreamUnexpectedMaxEventIdException` derives from it as in JasperFx,
  and `ExistingStreamIdCollisionException` is beside it (`docs/marten/EVENTS.md`). There is one
  `EventStreamUnexpectedMaxEventIdException`, JasperFx's: `weasel`'s own class of that name is gone, and the
  spike-era event operations raise the `jasperfx` one. Still in `weasel`: `DocumentAlreadyExistsException`.
- `EventRecord` and its metadata mapping, when storage reads events back.
