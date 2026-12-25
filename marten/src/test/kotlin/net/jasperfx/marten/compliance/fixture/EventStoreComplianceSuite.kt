package net.jasperfx.marten.compliance.fixture

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.AppendLedgerCredited
import net.jasperfx.marten.compliance.AppendLedgerNoted
import net.jasperfx.marten.compliance.AppendLedgerOpened
import net.jasperfx.marten.compliance.MilesWalked
import net.jasperfx.marten.compliance.StringLedgerAudited
import net.jasperfx.marten.compliance.StringLedgerEntryPosted
import net.jasperfx.marten.compliance.StringLedgerOpened
import net.jasperfx.marten.compliance.TrailAbandoned
import net.jasperfx.marten.compliance.TrailStarted
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture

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
 * `StringStreamIdentityCompliance`'s configuration, in the schema `compliance_string_streams`. The C# configuration
 * also keeps `StringLedger` as an inline snapshot; that registration arrives with the inline snapshots.
 */
class ComplianceStringStreamsFixture : StoreFixture("compliance_string_streams") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.streamIdentity(StreamIdentity.AS_STRING).addEventTypes(
                listOf(StringLedgerOpened::class.java, StringLedgerEntryPosted::class.java, StringLedgerAudited::class.java),
            )
        }
    }
}
