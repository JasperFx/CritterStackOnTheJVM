package net.jasperfx.marten.compliance.fixture

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.AccountOpened
import net.jasperfx.marten.compliance.AppendLedgerCredited
import net.jasperfx.marten.compliance.AppendLedgerNoted
import net.jasperfx.marten.compliance.AppendLedgerOpened
import net.jasperfx.marten.compliance.ComplianceAccount
import net.jasperfx.marten.compliance.GuardLetterA
import net.jasperfx.marten.compliance.GuardLetterB
import net.jasperfx.marten.compliance.GuardLetterC
import net.jasperfx.marten.compliance.MilesWalked
import net.jasperfx.marten.compliance.MoneyDeposited
import net.jasperfx.marten.compliance.MoneyWithdrawn
import net.jasperfx.marten.compliance.ParcelDelivered
import net.jasperfx.marten.compliance.ParcelLabelPrinted
import net.jasperfx.marten.compliance.ParcelRoute
import net.jasperfx.marten.compliance.ParcelScanned
import net.jasperfx.marten.compliance.ParcelShipped
import net.jasperfx.marten.compliance.ParcelSnapshot
import net.jasperfx.marten.compliance.ParcelWithdrawn
import net.jasperfx.marten.compliance.SelfAggregatingStringQuest
import net.jasperfx.marten.compliance.ShipmentBooked
import net.jasperfx.marten.compliance.ShipmentDispatched
import net.jasperfx.marten.compliance.TypeMappingV2
import net.jasperfx.marten.compliance.StringComplianceAccount
import net.jasperfx.marten.compliance.StringLedger
import net.jasperfx.marten.compliance.StringLedgerAudited
import net.jasperfx.marten.compliance.StringLedgerEntryPosted
import net.jasperfx.marten.compliance.StringLedgerOpened
import net.jasperfx.marten.compliance.StringQuestPartyProjection
import net.jasperfx.marten.compliance.TrailAbandoned
import net.jasperfx.marten.compliance.TrailStarted
import net.jasperfx.marten.compliance.VersionedParcel
import net.jasperfx.marten.compliance.WithdrawableParcel
import net.jasperfx.marten.events.TestRows
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SnapshotLifecycle

/**
 * Base class of the event compliance suites: JasperFx.Events.ComplianceTests' `EventStoreComplianceSuite`
 * (JasperFx 3.35.0), on the test-support module's [StoreContext] (`docs/marten/COMPLIANCE_PORTING.md`, "The shared
 * fixture").
 *
 * A suite names the store of its configuration as a [StoreFixture]: one of the default stores
 * ([ComplianceGuidFixture], [ComplianceStringFixture]) when its C# configuration only names a schema, picks a stream
 * identity and registers event types, or a fixture of its own in the schema the C# configuration names. Every fact
 * starts on an empty store, as after C#'s `CleanEventDataAsync()`. The C# suites' generic fixture parameters are
 * dropped: the JVM suites run on this store and on PostgreSQL only.
 */
abstract class EventStoreComplianceSuite<F : StoreFixture> protected constructor(fixtureType: Class<F>) : StoreContext<F>(fixtureType) {
    private var used: StoreFixture? = null

    /** The store of the configuration the fact last asked for ([use]), or the suite's own. */
    override val store: DocumentStore get() = (used ?: fixture).store

    override fun beforeTest() = clean(fixture.store)

    /**
     * C#'s `theFixture.ConfigureAsync(configuration)` followed by `CleanEventDataAsync()`, for a fact that runs on
     * another configuration than its suite's: the fact takes that configuration's fixture as a parameter, which
     * the JUnit extension hands over, and the rest of the fact works on its store.
     */
    protected fun use(configuration: StoreFixture) {
        used = configuration
        clean(configuration.store)
    }

    private fun clean(store: DocumentStore) {
        store.advanced.clean.deleteAllEventData()
        store.advanced.clean.deleteAllDocuments()
    }

    /** C#'s `OpenSession()`: a lightweight session on the default tenant. Closed after the fact unless the fact closes it. */
    protected fun openSession(): DocumentSession = resources.add(store.lightweightSession())

    /** Shouldly's `ShouldNotBeNull()`: fails the fact when [value] is null, and hands it on otherwise. */
    protected fun <T : Any> shouldNotBeNull(value: T?): T = value ?: throw AssertionError("Expected a value, and there was none")
}

/**
 * The default store for Guid stream ids: the schema `compliance_guid`. A suite whose C# configuration only names a
 * schema and registers event types runs here, with its event types registered on this store.
 */
class ComplianceGuidFixture : StoreFixture("compliance_guid") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.addEventTypes(
                listOf(
                    // LiveAggregationCompliance
                    TrailStarted::class.java, MilesWalked::class.java, TrailAbandoned::class.java,
                    // EventAppendCompliance
                    AppendLedgerOpened::class.java, AppendLedgerCredited::class.java, AppendLedgerNoted::class.java,
                ),
            )
        }
    }
}

/** `EventMetadataCompliance`'s own configuration: the schema `compliance_event_metadata`, with headers on. */
class ComplianceEventMetadataFixture : StoreFixture("compliance_event_metadata") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.headersEnabled(true)
            events.addEventTypes(listOf(ShipmentBooked::class.java, ShipmentDispatched::class.java))
        }
    }
}

/** Every optional column on (correlation and causation, user name, headers): the schema `compliance_event_metadata_all`. */
class ComplianceEventMetadataAllFixture : StoreFixture("compliance_event_metadata_all") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.enableAllMetadata()
            events.addEventTypes(listOf(ShipmentBooked::class.java, ShipmentDispatched::class.java))
        }
    }
}

/** Every optional column off, Marten 10's default: the schema `compliance_event_metadata_none`. */
class ComplianceEventMetadataNoneFixture : StoreFixture("compliance_event_metadata_none") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events -> events.addEventTypes(listOf(ShipmentBooked::class.java, ShipmentDispatched::class.java)) }
    }
}

/** `EventTypeMappingCompliance`'s own configuration: the schema `compliance_event_type_mapping`, with no event type registered. */
class ComplianceEventTypeMappingFixture : StoreFixture("compliance_event_type_mapping")

/** The same for string stream keys: the schema `compliance_event_type_mapping_string`. */
class ComplianceEventTypeMappingStringFixture : StoreFixture("compliance_event_type_mapping_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
    }
}

/** `EventTypeMappingCompliance`'s `_aliased` configuration: a renamed type mapped onto the name its events were stored under. */
class ComplianceEventTypeMappingAliasedFixture : StoreFixture("compliance_event_type_mapping_aliased") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.mapEventType(TypeMappingV2.CargoRelabelled::class.java, TypeMappingV2.CargoRelabelled.STORED_NAME) }
    }
}

/** The default store for string stream keys: the schema `compliance_string`. */
class ComplianceStringFixture : StoreFixture("compliance_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.streamIdentity(StreamIdentity.AS_STRING).addEventTypes(
                listOf(
                    // EventAppendCompliance
                    AppendLedgerOpened::class.java, AppendLedgerCredited::class.java, AppendLedgerNoted::class.java,
                ),
            )
        }
    }
}

/**
 * `StringStreamIdentityCompliance`'s configuration, in the schema `compliance_string_streams`: string keys, and
 * `StringLedger` kept as an inline snapshot.
 */
class ComplianceStringStreamsFixture : StoreFixture("compliance_string_streams") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.streamIdentity(StreamIdentity.AS_STRING).addEventTypes(
                listOf(StringLedgerOpened::class.java, StringLedgerEntryPosted::class.java, StringLedgerAudited::class.java),
            )
        }
        options.projections { it.snapshot(StringLedger::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** `SnapshotLifecycleCompliance`'s configuration, in the schema `compliance_snapshot_lifecycle`: one inline snapshot. */
class ComplianceSnapshotLifecycleFixture : StoreFixture("compliance_snapshot_lifecycle") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(ParcelShipped::class.java, ParcelScanned::class.java, ParcelDelivered::class.java)) }
        options.projections { it.snapshot(ParcelSnapshot::class.java, SnapshotLifecycle.INLINE) }
    }
}

/**
 * `SnapshotLifecycleCompliance`'s extended configuration (jasperfx#1472), in the schema
 * `compliance_snapshot_lifecycle_ext`: four inline snapshots over the same parcel streams.
 */
class ComplianceSnapshotLifecycleExtFixture : StoreFixture("compliance_snapshot_lifecycle_ext") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(
                listOf(
                    ParcelShipped::class.java, ParcelScanned::class.java, ParcelDelivered::class.java,
                    ParcelLabelPrinted::class.java, ParcelWithdrawn::class.java,
                ),
            )
        }
        options.projections {
            it.snapshot(ParcelSnapshot::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ParcelRoute::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(VersionedParcel::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(WithdrawableParcel::class.java, SnapshotLifecycle.INLINE)
        }
    }
}

/**
 * `StringIdentitySingleStreamCompliance`'s configuration, in the schema `compliance_string_id`: string keys, an
 * inline projection with an explicit `evolve` and an inline self-aggregating snapshot.
 */
class ComplianceStringIdFixture : StoreFixture("compliance_string_id") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections {
            it.add(StringQuestPartyProjection(), ProjectionLifecycle.INLINE)
            it.snapshot(SelfAggregatingStringQuest::class.java, SnapshotLifecycle.INLINE)
        }
    }
}

/** `FetchForWritingCompliance`'s inline, Guid-keyed configuration, in the schema `compliance_fetch_writing`. */
class ComplianceFetchWritingFixture : StoreFixture("compliance_fetch_writing") {
    override fun configure(options: StoreOptions.Builder) {
        options.projections { it.snapshot(ComplianceAccount::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** `StringKeyedFetchForWritingCompliance`'s configuration, in `compliance_fetch_writing_string`. */
class ComplianceFetchWritingStringFixture : StoreFixture("compliance_fetch_writing_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.snapshot(StringComplianceAccount::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** `LiveFetchForWritingCompliance`'s configuration, in `compliance_fetch_writing_live`: the account is aggregated live. */
class ComplianceFetchWritingLiveFixture : StoreFixture("compliance_fetch_writing_live") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(AccountOpened::class.java, MoneyDeposited::class.java, MoneyWithdrawn::class.java)) }
    }
}

/**
 * `EventFailureCategoryCompliance`'s configuration, in `compliance_failures`, with the C# fixture's two data seams:
 * no call of the store can make a stored event unreadable or its type unknown, so each changes the row underneath
 * the store, with Marten's fixture's statements.
 */
class ComplianceFailuresFixture : StoreFixture("compliance_failures") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(AccountOpened::class.java, MoneyDeposited::class.java, MoneyWithdrawn::class.java)) }
    }

    private val rows = TestRows({ dataSource() }, { schemaName })

    /** C#'s `MakeEventUnreadableAsync`: the body of the event at [sequence] becomes a JSON string. */
    fun makeEventUnreadable(sequence: Long) {
        check(rows.update("mt_events", "data = '\"unreadable\"'::jsonb", "where seq_id = ?", sequence) == 1) { "no event at that sequence" }
    }

    /** C#'s `MakeEventTypeUnknownAsync`: the event at [sequence] names a type, and a class, nothing here has. */
    fun makeEventTypeUnknown(sequence: Long) {
        val changed = rows.update(
            "mt_events", "type = 'compliance_unknown', mt_dotnet_type = 'ComplianceTests.NotThere, ComplianceTests'", "where seq_id = ?", sequence,
        )
        check(changed == 1) { "no event at that sequence" }
    }
}

/** `StreamIdentityGuardCompliance`'s configuration, in the schema `compliance_stream_identity_guard`. */
class ComplianceStreamIdentityGuardFixture : StoreFixture("compliance_stream_identity_guard") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(GuardLetterA::class.java, GuardLetterB::class.java, GuardLetterC::class.java)) }
    }
}

/** The same with string stream keys, in `compliance_stream_identity_guard_string`. */
class ComplianceStreamIdentityGuardStringFixture : StoreFixture("compliance_stream_identity_guard_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.streamIdentity(StreamIdentity.AS_STRING)
                .addEventTypes(listOf(GuardLetterA::class.java, GuardLetterB::class.java, GuardLetterC::class.java))
        }
    }
}

/** `StringKeyedLiveFetchForWritingCompliance`'s configuration, in `compliance_fetch_writing_live_string`. */
class ComplianceFetchWritingLiveStringFixture : StoreFixture("compliance_fetch_writing_live_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.streamIdentity(StreamIdentity.AS_STRING)
                .addEventTypes(listOf(AccountOpened::class.java, MoneyDeposited::class.java, MoneyWithdrawn::class.java))
        }
    }
}
