# Porting the compliance suites

JasperFx.Events.ComplianceTests is the JVM store's specification (118 suites and 1,638 facts at JasperFx 3.35.0).
[COMPLIANCE_LEDGER.md](COMPLIANCE_LEDGER.md) lists every fact with its state and the build-plan node that ports it.
This page is how a suite is ported, so that the ledger can find the port and a reader can find the original. The
rules were settled with issue #23; change them here first, then in `tools/compliance_ledger.py`.

## Where a ported suite lives

- **Module and package:** the `marten` module's tests, `marten/src/test/kotlin/net/jasperfx/marten/compliance/`,
  package `net.jasperfx.marten.compliance`. There is no store-neutral compliance module on the JVM: the suites run
  against PostgreSQL only, so the C# suites' generic fixture parameters are dropped. A suite whose subject is another
  module's lives in that module's tests, in the same package (`ActivityCorrelationCompliance`, in
  `critterstack-micrometer`); the ledger reads every module.
- **One Kotlin file per C# suite file, with the same name:** `Suites/EventAppendCompliance.cs` becomes
  `EventAppendCompliance.kt`. A C# partial class spread over two files (`SoftDeleteCompliance.OrPredicates.cs`) is
  one Kotlin class, in the file of the class's name.
- **Classes keep their C# names.** `EventAppendCompliance<TFixture, TOperations, TQuerySession>` becomes
  `class EventAppendCompliance`. Where a C# file has a base class and leaves, both keep their names: the facts stay
  in the abstract base (`FetchForWritingComplianceBase`) and each leaf (`InlineFetchForWritingCompliance`,
  `StringKeyedAsyncFetchForWritingCompliance`) is a concrete subclass. A leaf is added when its node arrives; the
  ledger says "not yet under `Leaf`" until then.
- **Test types keep their C# names.** Events, aggregates and documents a suite file declares go in the suite's Kotlin
  file. Types several suites share go in `net.jasperfx.marten.compliance.model`.
- **Tests are Kotlin.** The Java path is proved by `marten-javac-it`, not by a second copy of each suite.
- **The fixture and its helpers** are in the same test source set, package `net.jasperfx.marten.compliance.fixture`.

## How a C# fact name becomes a JUnit name

- **The method name is the C# method name, character for character:** same case, same underscores, no backticks, no
  rewording and no `@DisplayName` in its place. `an_append_matching_the_query_still_conflicts` in
  `DcbAppendConditionCompliance.cs` is `fun an_append_matching_the_query_still_conflicts()` in
  `DcbAppendConditionCompliance.kt`. Searching either repository for the name finds the other side.
- **One JUnit method per C# fact.** Do not split a fact, and do not merge two.
- **A `[Theory]` is a `@ParameterizedTest` with the same name,** with one argument set per `[InlineData]` row, in the
  C# order (`@MethodSource` for `[MemberData]`). Enum arguments keep their C# member names.
- **The class's KDoc names its source:** the C# file and the JasperFx version it was ported from. Port the C# doc
  comment that states the rule a fact pins; it is part of the specification.
- **A compliance class holds only ported facts.** A JVM-only test goes in a class of its own, named for what it tests.
- **If a name cannot be kept,** the fact needs an `adapted` line in `ledger/facts.tsv` naming the JVM test. Expect
  none.

The ledger calls a fact **ported** when a method of its name exists in a test class named after the C# class that
declares it. That is all it checks, so:

- A fact is ported when it runs and asserts what the C# fact asserts. Never add an empty, `@Disabled` or always-skipped
  method to move a row.
- **A fact that is ported in part** carries a marker in the comments directly above its method and its
  annotations, and the ledger shows it:

  ```kotlin
  // compliance-ledger: waits daemon-core: the Async row
  @ParameterizedTest
  @EnumSource(ProjectionLifecycle::class, names = ["Live", "Inline"])
  fun create_handles_the_first_event_and_apply_only_the_rest(lifecycle: ProjectionLifecycle) { … }
  ```

  The node is a name from `ledger/nodes.tsv`. Use it for a theory row or an assertion that needs a later node.
- **A deliberate difference from .NET** is a line in `ledger/facts.tsv` (`out-of-scope` or `adapted`, with the
  reason), never a silently changed assertion.

## Capability gates

The C# facts skip on the fixture's `Supports…` flags (`Assert.SkipUnless(theFixture.SupportsTombstoneStream, …)`,
`[RequiresCapability]`). The ledger lists each fact's gates.

- A capability the JVM store always has: drop the gate.
- A capability that depends on the configuration under test (the append mode, the tag storage, tenant partitions):
  keep it as `Assumptions.assumeTrue(fixture.supportsX, "…")`, with the C# flag's name in camel case.
- A capability the JVM does not have yet: the fact is not ported yet. It stays deferred on its node.

## The shared fixture

In C# every fact calls `theFixture.ConfigureAsync(Configuration)`, which builds one store per configuration and
keeps it, then `CleanEventDataAsync()`, which empties it. The suites name about 170 schemas between them. The JVM keeps the
behaviour and cuts the number of schemas:

- **Four default stores, built once per test JVM and on first use:** one per stream identity (`AsGuid`, `AsString`)
  and enum storage (`AsInteger`, `AsString`). Their schemas are `compliance_guid`, `compliance_string`,
  `compliance_guid_enum_string` and `compliance_string_enum_string`.
- **A suite whose configuration only names a schema, picks a stream identity and registers event types uses the
  default store for its identity.** It gets no schema of its own; its event types are registered on that store.
  Compliance facts run on the integer-enum stores, Marten's default. The two string-enum stores are for the JVM's
  enum-storage tests and for Marten tests ported by name.
- **A suite whose configuration changes the schema or the store's behaviour** (conjoined tenancy, tag types,
  projections, partitioning, an append mode, metadata columns) declares that configuration once, as a value on the
  class's companion object, and asks the fixture for its store. The fixture keeps one store per configuration, in the
  schema the C# configuration names (`compliance_dcb`), so a .NET store and the JVM store can be pointed at the same
  schema by the interop harness.
- **Register only what the ported facts use.** Where a suite's C# configuration registers something a later node
  provides (the ledger says so under the suite's heading), leave it out until that node.
- **A theory over the projection lifecycle** (`AggregationConventionCompliance`'s `Live`, `Inline`, `Async`) is a
  `@ParameterizedTest` over `ProjectionLifecycle` with the rows the JVM has (`@EnumSource(names = ["LIVE",
  "INLINE"])`), and carries the marker for the row it leaves out (`waits daemon-core: the Async row`). The row
  picks the store: the Live row runs on the suite's default store, which registers the event types and no
  projection, and the Inline row calls `use(fixture)` with the store that keeps the suite's aggregates as inline
  snapshots (`ComplianceAggregationConventionsFixture`, `compliance_aggregation_conventions`).
- **A suite whose aggregates have `suspend` handlers** (`SelfAggregatingEvolveCompliance`) needs nothing more:
  `marten`'s tests have `jasperfx-kotlin` on their classpath for the generated `SuspendEvolver`. C#'s
  `Task EvolveAsync(IEvent e, IQuerySession session)` is `suspend fun evolveAsync(e: EventEnvelope<*>, session:
  ProjectionSession)`.
- **Every fact starts on an empty store:** the fixture deletes the store's event data and documents before each fact,
  as `CleanEventDataAsync()` does. Facts still use fresh stream ids and keys, as in C#.
- **One database, one class at a time** (in each test JVM; `-PtestLanes` runs several,
  each with its own database). The stores use the `Db` test fixture's DataSource (`weasel` testFixtures),
  so `SPIKE_DATABASE`, `-Dspike.pg=15` and lanes work unchanged. Nothing here is `@Tag("disruptive")`.
- **Axes.** The .NET fixtures run suites a second time under another configuration (append mode, tag storage, tenant
  partitions). The ledger's "Fixture axes" table says which the JVM runs. An axis run is a subclass of the suite
  class whose fixture sets the axis, in a schema with the axis's suffix (`_quick`, `_part`), as in C#.
  `AppendModeAxis.Quick` runs (#43): a suite on that axis is an abstract `…ComplianceBase<F>` with the default leaf
  under the suite's name and a `QuickAppend…Compliance` leaf, whose fixture is the default one's subclass with
  `EventAppendMode.QUICK` in `<schema>_quick`. A fact that asks for another configuration (`use(…)`) gets that
  configuration's twin under the axis through the leaf's `onAxis`. The facts gated on
  `SupportsEventTimestampOverrides` keep the gate (`supportsEventTimestampOverrides`), so they are skipped on the
  `Quick` leaves, as on Marten.

### The event suites' fixture (#8)

- `net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite<F>` is the base of every event suite: a
  `StoreContext<F>` of the test-support module (#35, `TEST_SUPPORT.md`), with `openSession()` (C#'s `OpenSession()`)
  and `shouldNotBeNull(value)`. C#'s `EventsFor(session)` is `session.events`, and
  `ShouldFailWithAsync(ComplianceExceptionKind.X, …)` is `assertThrows` on the exception of that kind
  (`ExistingStreamIdCollision` is `ExistingStreamIdCollisionException`).
- **The default stores are `ComplianceGuidFixture` (`compliance_guid`) and `ComplianceStringFixture`
  (`compliance_string`).** A suite that runs on one registers its event types in that fixture's `configure`, under a
  comment naming the suite. The two string-enum stores are added with the first test that needs them.
- **A configuration of its own is a `StoreFixture` subclass** in the schema the C# configuration names:
  `ComplianceStringStreamsFixture` (`compliance_string_streams`).
- **A fact that asks for another configuration than its suite's** (C#'s `await useAsync(_stringConfiguration)`)
  takes that configuration's fixture as a parameter of the test method, which the JUnit extension hands over, and
  calls `use(fixture)` first. The method's name stays the C# name.
- **Every fact starts on an empty store:** the base runs `deleteAllEventData()` and `deleteAllDocuments()` on the
  store before each fact, and `use(fixture)` does the same for the store it switches to.
- **A conventional aggregate** (C#'s `Create` / `Apply` methods) is a Kotlin class with `create` in its companion
  object and `apply` methods; its evolver comes from the KSP processor, which marten's test source set applies
  (`kspTest`). C#'s `decimal` is `BigDecimal`, compared with `compareTo`.

### The document suites' fixture (#36)

The document half of the fixture:

- `net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite<F>` is the base of every document suite: a
  `StoreContext<F>` of the test-support module (#35, `TEST_SUPPORT.md`), with `lightweightSession()`,
  `querySession()` and `persist(...)` (C#'s `LightweightSession()`, `QuerySession()` and `PersistAsync`). The store
  is built once per test run, on first use, and the sessions a fact opens are closed after it.
- **A configuration is a `StoreFixture` subclass** (public, with a no-argument constructor), in the schema the C#
  configuration names: `ComplianceDocumentsFixture` (`compliance_documents`), `ComplianceIdentityAssignmentFixture`
  (`compliance_identity_assignment`). A suite that adds something to the store (two commit listeners, say) declares
  its own fixture in its own file, and may share the schema of another: the tables are the same.
- **The #37 configurations:** `ComplianceRevisionsFixture` (`compliance_revisions`), `ComplianceConcurrencyFixture`
  (`compliance_concurrency`) and `ComplianceConjoinedDocumentsFixture` (`compliance_conjoined_docs`). A C# document
  that says what it is with a marker interface (`IRevisioned`, `IVersioned`) carries `@Version` on that member on
  the JVM, which has no marker interfaces; C#'s `MapVersionTo` is `versionMember(name)`, `UseOptimisticConcurrency`
  and `UseNumericRevisions` keep their names, and `Conjoined<T>()` is `multiTenanted()`. The base also has
  `lightweightSession(tenantId)`, `querySession(tenantId)` and `shouldNotBeNull(value)` (Shouldly's).
  `ComplianceSoftDeletesFixture` (`compliance_soft_deletes`), `ComplianceDocumentMetadataFixture`
  (`compliance_document_metadata`) and `ComplianceHierarchiesFixture` (`compliance_hierarchies`) are the second half:
  C#'s `ISoftDeleted` is `@SoftDeletedMetadata` and `@SoftDeletedAtMetadata` on the two members with
  `softDeleted()` in the configuration, `ITracked` is `@CorrelationIdMetadata`, `@CausationIdMetadata` and
  `@LastModifiedByMetadata` on the three (nullable) members, and `AddSubClass<TRoot, TSubClass>()` is
  `addSubClass(type)` on the root's mapping. `LoadExcludesSoftDeletedDocuments` is false, as on Marten's fixtures: a
  fact that branches on it runs the branch where a load by id returns the soft-deleted document.
- **Every fact starts with no documents:** the base runs `store.advanced.clean.deleteAllDocuments()` before each
  fact, C#'s `CleanDocumentDataAsync()`.
- **The suite's documents** (`ComplianceWidget`, `ComplianceGadget`, `ComplianceCoupon`, …) are in
  `net.jasperfx.marten.compliance.model`, with a `var` id that starts at the empty value, as the C# classes have a
  settable `Id` at its default.
- **Where C# hands a cancellation token**, the JVM has none: the fact is ported without it. Where a cancelled
  token is the point of the fact (a save that must not complete), the save is made to fail on the server, by a
  statement queued in the same unit of work, and the ledger says so on the fact's row.

## Keeping the ledger current

```bash
python3 tools/compliance_ledger.py <path to a JasperFx/jasperfx checkout> --check
```

- Run it after porting facts and commit the regenerated `COMPLIANCE_LEDGER.md` with them. `--check` fails when a
  fact has no state or a ledger line matches nothing.
- **Ownership is worked out from the C# source.** A suite belongs to a node (`ledger/suites.tsv`); a fact moves to a
  later node when its body uses something that node provides. `--audit` prints the source line behind every move.
  Read it after moving to a new JasperFx version, and correct a wrong move with a line in `ledger/facts.tsv`.
- **A suite JasperFx added after the pinned release** is ported at a tag, without moving the pin: a line in
  `ledger/ahead.tsv` names the suite, the tag and the node. The script reads the suite's facts at that tag
  (`git show`; nothing is checked out, so the tag must be fetched) and lists them in the ledger's last section,
  "Suites ported ahead of the pin"; `--check` fails when one is not ported. The one such suite today is
  `DocumentForeignKeyCompliance` (#42), at v3.38.1, the JasperFx release Marten 10.7.0 pins. The counts at the
  head of the ledger, and of this page, stay those of the pinned release.
- The files under `ledger/` are described in [ledger/README.md](ledger/README.md).
- The build plan assigned suites to nodes by suite name. Where the facts disagree, the ledger records it (the
  "Suites whose facts are not all on the plan's node" table); the plan's node briefs hold the detail of each node.
