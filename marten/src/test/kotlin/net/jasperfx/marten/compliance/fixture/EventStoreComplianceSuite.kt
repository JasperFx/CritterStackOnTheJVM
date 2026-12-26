package net.jasperfx.marten.compliance.fixture

import net.jasperfx.marten.compliance.ComplianceDepartmentProjection
import net.jasperfx.marten.compliance.ConsignmentDelivered
import net.jasperfx.marten.compliance.ConsignmentScanned
import net.jasperfx.marten.compliance.ConsignmentBooked
import net.jasperfx.marten.compliance.ComplianceConsignment
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EventStoreOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.AccountOpened
import net.jasperfx.marten.compliance.AppendLedgerCredited
import net.jasperfx.marten.compliance.AppendLedgerNoted
import net.jasperfx.marten.compliance.AppendLedgerOpened
import net.jasperfx.marten.compliance.AsyncEvolveAggregate
import net.jasperfx.marten.compliance.CampMade
import net.jasperfx.marten.compliance.CargoInspected
import net.jasperfx.marten.compliance.CargoLoaded
import net.jasperfx.marten.compliance.CargoUnloaded
import net.jasperfx.marten.compliance.ComplianceAccount
import net.jasperfx.marten.compliance.ConventionCounterWithCreate
import net.jasperfx.marten.compliance.ConventionCounterWithCreateAndDefaultCtor
import net.jasperfx.marten.compliance.ConventionCounterWithDefaultCtor
import net.jasperfx.marten.compliance.ConventionQuestParty
import net.jasperfx.marten.compliance.ConventionSomething
import net.jasperfx.marten.compliance.ConventionTaggedThing
import net.jasperfx.marten.compliance.ConventionVersioned
import net.jasperfx.marten.compliance.EmployeeDeparted
import net.jasperfx.marten.compliance.EmployeeHired
import net.jasperfx.marten.compliance.ExpeditionFinished
import net.jasperfx.marten.compliance.ExpeditionPlanned
import net.jasperfx.marten.compliance.ExpeditionStarted
import net.jasperfx.marten.compliance.ExplorerJoined
import net.jasperfx.marten.compliance.GuardLetterA
import net.jasperfx.marten.compliance.GuardLetterB
import net.jasperfx.marten.compliance.GuardLetterC
import net.jasperfx.marten.compliance.ImmutableAsyncEvolveAggregate
import net.jasperfx.marten.compliance.ImmutableIEventEvolveAggregate
import net.jasperfx.marten.compliance.ImmutableObjectEvolveAggregate
import net.jasperfx.marten.compliance.MilesWalked
import net.jasperfx.marten.compliance.MoneyDeposited
import net.jasperfx.marten.compliance.MoneyWithdrawn
import net.jasperfx.marten.compliance.MutableIEventEvolveAggregate
import net.jasperfx.marten.compliance.MutableObjectEvolveAggregate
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
import net.jasperfx.marten.compliance.StringComplianceAccount
import net.jasperfx.marten.compliance.StringLedger
import net.jasperfx.marten.compliance.StringLedgerAudited
import net.jasperfx.marten.compliance.StringLedgerEntryPosted
import net.jasperfx.marten.compliance.StringLedgerOpened
import net.jasperfx.marten.compliance.StringQuestPartyProjection
import net.jasperfx.marten.compliance.SuppliesLoaded
import net.jasperfx.marten.compliance.TrailAbandoned
import net.jasperfx.marten.compliance.TrailStarted
import net.jasperfx.marten.compliance.TypeMappingV2
import net.jasperfx.marten.compliance.VersionedParcel
import net.jasperfx.marten.compliance.WithdrawableParcel
import net.jasperfx.marten.compliance.CachedJournal
import net.jasperfx.marten.compliance.CachedLedger
import net.jasperfx.marten.compliance.ComplianceManifest
import net.jasperfx.marten.compliance.ComplianceManifestByKey
import net.jasperfx.marten.compliance.RecordingAggregateWriteCache
import net.jasperfx.marten.compliance.UncachedLedger
import net.jasperfx.marten.compliance.ComplianceTab
import net.jasperfx.marten.compliance.DrinkOrdered
import net.jasperfx.marten.compliance.StringComplianceTab
import net.jasperfx.marten.compliance.TabClosed
import net.jasperfx.marten.compliance.TabOpened
import net.jasperfx.marten.compliance.AssignmentSubmitted
import net.jasperfx.marten.compliance.CourseId
import net.jasperfx.marten.compliance.DepotId
import net.jasperfx.marten.compliance.HelpdeskTicket
import net.jasperfx.marten.compliance.ManifestId
import net.jasperfx.marten.compliance.RosterAnnouncement
import net.jasperfx.marten.compliance.RosterCourseId
import net.jasperfx.marten.compliance.RosterNoteAdded
import net.jasperfx.marten.compliance.RosterSeatReserved
import net.jasperfx.marten.compliance.RosterStudentFlagged
import net.jasperfx.marten.compliance.RosterStudentId
import net.jasperfx.marten.compliance.RosterTermId
import net.jasperfx.marten.compliance.RosterUpdated
import net.jasperfx.marten.compliance.RosterWingAssigned
import net.jasperfx.marten.compliance.RouteCode
import net.jasperfx.marten.compliance.RuleInvoiceEvent
import net.jasperfx.marten.compliance.RuleInvoiceId
import net.jasperfx.marten.compliance.RuleInvoiceRaised
import net.jasperfx.marten.compliance.RuleLineId
import net.jasperfx.marten.compliance.RuleLineInvoiced
import net.jasperfx.marten.compliance.RuleUnrelatedThingHappened
import net.jasperfx.marten.compliance.ShipperCode
import net.jasperfx.marten.compliance.BerthAssigned
import net.jasperfx.marten.compliance.BerthCode
import net.jasperfx.marten.compliance.DeckNumber
import net.jasperfx.marten.compliance.PassengerId
import net.jasperfx.marten.compliance.ShipId
import net.jasperfx.marten.compliance.ShipInspected
import net.jasperfx.marten.compliance.ShipLog
import net.jasperfx.marten.compliance.StayBooked
import net.jasperfx.marten.compliance.StayCancelled
import net.jasperfx.marten.compliance.StayDay
import net.jasperfx.marten.compliance.VoyageBoarded
import net.jasperfx.marten.compliance.VoyageBooked
import net.jasperfx.marten.compliance.VoyageCharged
import net.jasperfx.marten.compliance.VoyageId
import net.jasperfx.marten.compliance.VoyageLedger
import net.jasperfx.marten.compliance.StudentCourseEnrollment
import net.jasperfx.marten.compliance.StudentDropped
import net.jasperfx.marten.compliance.StudentEnrolled
import net.jasperfx.marten.compliance.StudentGraded
import net.jasperfx.marten.compliance.StudentId
import net.jasperfx.marten.compliance.TicketRaised
import net.jasperfx.marten.compliance.TicketTriaged
import net.jasperfx.marten.compliance.ToteDelivered
import net.jasperfx.marten.compliance.ToteNoted
import net.jasperfx.marten.compliance.ToteScanned
import net.jasperfx.marten.compliance.CourseSubscribed
import net.jasperfx.marten.compliance.InvoiceNumbered
import net.jasperfx.marten.compliance.InvoiceSeriesTag
import net.jasperfx.marten.compliance.InvoiceSeriesViewed
import net.jasperfx.marten.compliance.LoanBookReturned
import net.jasperfx.marten.compliance.LoanExtended
import net.jasperfx.marten.compliance.LoanReminderSent
import net.jasperfx.marten.compliance.LoanTag
import net.jasperfx.marten.compliance.SubscriptionCourseTag
import net.jasperfx.marten.compliance.SubscriptionStudentTag
import net.jasperfx.marten.compliance.UsernameClaimed
import net.jasperfx.marten.compliance.UsernameLookedUp
import net.jasperfx.marten.compliance.UsernameReleased
import net.jasperfx.marten.compliance.UsernameTag
import net.jasperfx.marten.compliance.WorkshopSeatTaken
import net.jasperfx.marten.compliance.WorkshopSeatsTag
import net.jasperfx.marten.compliance.WorkshopWaitlistJoined
import net.jasperfx.marten.compliance.WorkshopWaitlistTag
import net.jasperfx.marten.compliance.conventionEventTypes
import net.jasperfx.marten.events.DcbConflictScope
import net.jasperfx.marten.events.TestRows
import net.jasperfx.events.EventAppendMode
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SnapshotLifecycle
import java.util.UUID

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
    private var built: DocumentStore? = null

    /** The store of the configuration the fact last asked for ([use], [useStoreOf]), or the suite's own. */
    override val store: DocumentStore get() = built ?: (used ?: fixture).store

    override fun beforeTest() = clean(fixture.store)

    /**
     * C#'s `theFixture.ConfigureAsync(configuration)` followed by `CleanEventDataAsync()`, for a fact that runs on
     * another configuration than its suite's: the fact takes that configuration's fixture as a parameter, which
     * the JUnit extension hands over, and the rest of the fact works on its store.
     */
    protected fun use(configuration: StoreFixture) {
        val onAxis = onAxis(configuration)
        used = onAxis
        clean(onAxis.store)
    }

    /**
     * C#'s `ConfigureAsync(config => { baseConfiguration(config); … })`: the fact works on a store of its own, with the
     * settings of [configuration]'s store and [events] after them. The store is closed after the fact.
     */
    protected fun useStoreOf(configuration: StoreFixture, events: (EventStoreOptions.Builder) -> Unit) {
        val own = resources.add(onAxis(configuration).store.options.toBuilder().events { events(it) }.buildStore())
        built = own
        clean(own)
    }

    /**
     * The fixture a fact's [configuration] runs on in this leaf: itself, or, in a leaf that runs its suite a second
     * time under a fixture axis (C#'s `AppendModeAxis`), the twin of that configuration under the axis. A fact asks
     * for its configuration by the type its suite names, and the leaf answers with the store of its own run.
     */
    protected open fun onAxis(configuration: StoreFixture): StoreFixture = configuration

    private fun clean(store: DocumentStore) {
        store.advanced.clean.deleteAllEventData()
        store.advanced.clean.deleteAllDocuments()
    }

    /**
     * C#'s `SupportsEventTimestampOverrides`: the store keeps a timestamp the application set on an event. Not
     * under the `Quick` append mode, where the append function stamps its events with the server's `now()`.
     */
    protected val supportsEventTimestampOverrides: Boolean get() = store.options.events.appendMode != EventAppendMode.QUICK

    /** C#'s `AppendTaggedEventAsync`: [data] with [tags], appended to [streamId] and saved. */
    protected fun appendTaggedEvent(session: DocumentSession, streamId: UUID, data: Any, vararg tags: Any) {
        val event = session.events.buildEvent(data)
        event.withTags(tags.asList())
        session.events.append(streamId, event)
        session.saveChanges()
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
open class ComplianceGuidFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_guid")

    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.addEventTypes(
                listOf(
                    // LiveAggregationCompliance
                    TrailStarted::class.java, MilesWalked::class.java, TrailAbandoned::class.java,
                    // EventAppendCompliance
                    AppendLedgerOpened::class.java, AppendLedgerCredited::class.java, AppendLedgerNoted::class.java,
                ) + conventionEventTypes, // AggregationConventionCompliance, its live configuration
            )
        }
    }
}

/**
 * `AggregationConventionCompliance`'s inline configuration, in the schema `compliance_aggregation_conventions`: each
 * of the suite's aggregates kept as an inline snapshot. Its live configuration registers the event types and
 * nothing else, so the Live rows run on [ComplianceGuidFixture].
 */
class ComplianceAggregationConventionsFixture : StoreFixture("compliance_aggregation_conventions") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(conventionEventTypes) }
        options.projections {
            it.snapshot(ConventionCounterWithCreate::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ConventionCounterWithDefaultCtor::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ConventionCounterWithCreateAndDefaultCtor::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ConventionTaggedThing::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ConventionSomething::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ConventionVersioned::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ConventionQuestParty::class.java, SnapshotLifecycle.INLINE)
        }
    }
}

/** `EventMetadataCompliance`'s own configuration: the schema `compliance_event_metadata`, with headers on. */
open class ComplianceEventMetadataFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_event_metadata")

    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.headersEnabled(true)
            events.addEventTypes(listOf(ShipmentBooked::class.java, ShipmentDispatched::class.java))
        }
    }
}

/** Every optional column on (correlation and causation, user name, headers): the schema `compliance_event_metadata_all`. */
open class ComplianceEventMetadataAllFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_event_metadata_all")

    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.enableAllMetadata()
            events.addEventTypes(listOf(ShipmentBooked::class.java, ShipmentDispatched::class.java))
        }
    }
}

/** Every optional column off, Marten 10's default: the schema `compliance_event_metadata_none`. */
open class ComplianceEventMetadataNoneFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_event_metadata_none")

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

/** `EventTagReadCompliance`'s configuration, in the schema `compliance_event_tag_reads`: two tag types with no aggregate. */
open class ComplianceEventTagReadsFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_event_tag_reads")

    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(listOf(ToteScanned::class.java, ToteDelivered::class.java, ToteNoted::class.java))
            it.registerTagType(DepotId::class.java, "depot")
            it.registerTagType(RouteCode::class.java, "route")
        }
    }
}

/** The same with conjoined event tenancy, in `compliance_event_tag_reads_conjoined`. */
class ComplianceEventTagReadsConjoinedFixture : ComplianceEventTagReadsFixture("compliance_event_tag_reads_conjoined") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
    }
}

/**
 * `DcbTagAttributeCompliance`'s configuration, in the schema `compliance_dcb_tag_attribute`. `@DcbTag` registers no tag
 * type by itself. `RosterSectionMoved` is left out on purpose: its tag type is the unregistered one the refusal facts
 * need, and the store would find it on a known event type (jasperfx#1451).
 */
class ComplianceDcbTagAttributeFixture : StoreFixture("compliance_dcb_tag_attribute") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(
                listOf(
                    RosterUpdated::class.java, RosterNoteAdded::class.java, RosterSeatReserved::class.java,
                    RosterStudentFlagged::class.java, RosterAnnouncement::class.java,
                ),
            )
            it.registerTagType(RosterStudentId::class.java, "roster_student")
            it.registerTagType(RosterCourseId::class.java, "roster_course")
            it.registerTagType(RosterTermId::class.java, "roster_term")
        }
    }
}

/** jasperfx#1451: an event type with a `@DcbTag` member whose type nothing registers, in `compliance_dcb_tag_discovered`. */
class ComplianceDcbTagDiscoveredFixture : StoreFixture("compliance_dcb_tag_discovered") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.autoDiscoverTagTypes(true).addEventType(RosterWingAssigned::class.java) }
    }
}

/** `DcbTagRuleCompliance`'s base configuration, its event and tag types without a rule, in `compliance_dcb_tag_rule_types`. */
open class ComplianceDcbTagRuleTypesFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_dcb_tag_rule_types")

    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(listOf(RuleInvoiceRaised::class.java, RuleLineInvoiced::class.java, RuleUnrelatedThingHappened::class.java))
            it.registerTagType(RuleInvoiceId::class.java, "rule_invoice")
            it.registerTagType(RuleLineId::class.java, "rule_line")
        }
    }
}

/**
 * `DcbTagRuleCompliance`'s configuration, in the schema `compliance_dcb_tag_rules`: one rule per tag type. The first is
 * declared on the interface, so it reaches every event that belongs to an invoice without naming them one by one.
 */
class ComplianceDcbTagRulesFixture : ComplianceDcbTagRuleTypesFixture("compliance_dcb_tag_rules") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { events ->
            events.tagWith(RuleInvoiceEvent::class.java) { RuleInvoiceId(it.invoice) }
            events.tagWith(RuleLineInvoiced::class.java) { RuleLineId(it.line) }
        }
    }
}

/**
 * `DcbTagQueryAndConsistencyCompliance`'s configuration, in the schema `compliance_dcb`: each tag type has a table of
 * its own and the aggregate it bounds. C#'s `LiveAggregation<StudentCourseEnrollment>()` needs no call here.
 */
class ComplianceDcbFixture : StoreFixture("compliance_dcb") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(
                listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java, StudentDropped::class.java, StudentGraded::class.java),
            )
            it.registerTagType(StudentId::class.java, "student") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
            it.registerTagType(CourseId::class.java, "course") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
        }
    }
}

/** `DcbTagQueryAndConsistencyCompliance`'s store with a course tag that bounds no aggregate, in `compliance_dcb_unrouted`. */
class ComplianceDcbUnroutedFixture : StoreFixture("compliance_dcb_unrouted") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(
                listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java, StudentDropped::class.java, StudentGraded::class.java),
            )
            it.registerTagType(StudentId::class.java, "student") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
            it.registerTagType(CourseId::class.java, "course")
        }
    }
}

/**
 * `DcbAppendConditionCompliance`'s configuration, in the schema `compliance_dcb_append`: tag types that bound no
 * aggregate, and a single attempt at every write (C#'s `DisableWriteRetries`).
 */
open class ComplianceDcbAppendFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_dcb_append")

    override fun configure(options: StoreOptions.Builder) {
        options.resilience { it.writeMaxAttempts(1) }
        options.events {
            it.addEventTypes(
                listOf(
                    WorkshopSeatTaken::class.java, WorkshopWaitlistJoined::class.java, LoanBookReturned::class.java, LoanReminderSent::class.java,
                    LoanExtended::class.java, UsernameClaimed::class.java, UsernameReleased::class.java, UsernameLookedUp::class.java,
                    InvoiceNumbered::class.java, InvoiceSeriesViewed::class.java, CourseSubscribed::class.java,
                ),
            )
            it.registerTagType(WorkshopSeatsTag::class.java, "workshop_seats")
            it.registerTagType(WorkshopWaitlistTag::class.java, "workshop_waitlist")
            it.registerTagType(LoanTag::class.java, "loan")
            it.registerTagType(UsernameTag::class.java, "username")
            it.registerTagType(InvoiceSeriesTag::class.java, "invoice_series")
            it.registerTagType(SubscriptionCourseTag::class.java, "subscription_course")
            it.registerTagType(SubscriptionStudentTag::class.java, "subscription_student")
        }
    }
}

/** The same in the conflict scope that checks a tag's value alone, in `compliance_dcb_append_tag_value`. */
class ComplianceDcbAppendTagValueFixture : ComplianceDcbAppendFixture("compliance_dcb_append_tag_value") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.dcbConflictScope(DcbConflictScope.TAG_VALUE) }
    }
}

/**
 * jasperfx#1349: a projection keyed by a strong-typed identifier, and no `registerTagType` for it. Its own schema,
 * `compliance_dcb_discovered`, because a discovered tag type is a tag table.
 */
class ComplianceDcbDiscoveredFixture : StoreFixture("compliance_dcb_discovered") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.autoDiscoverTagTypes(true).addEventTypes(listOf(TicketRaised::class.java, TicketTriaged::class.java)) }
        options.projections { it.snapshot(HelpdeskTicket::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** `DcbConjoinedTenancyCompliance`'s configuration, in the schema `compliance_dcb_conjoined`. */
class ComplianceDcbConjoinedFixture : StoreFixture("compliance_dcb_conjoined") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.tenancyStyle(TenancyStyle.CONJOINED).addEventTypes(
                listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java, StudentDropped::class.java, StudentGraded::class.java),
            )
            it.registerTagType(StudentId::class.java, "student") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
            it.registerTagType(CourseId::class.java, "course") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
        }
    }
}

/** `DcbDateOnlyTagCompliance`'s configuration, in the schema `compliance_dcb_dateonly`. */
class ComplianceDcbDateOnlyFixture : StoreFixture("compliance_dcb_dateonly") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(listOf(StayBooked::class.java, StayCancelled::class.java)).registerTagType(StayDay::class.java, "stay_day")
        }
    }
}

private fun EventStoreOptions.Builder.addVoyageEvents(): EventStoreOptions.Builder = addEventTypes(
    listOf(VoyageBooked::class.java, VoyageCharged::class.java, VoyageBoarded::class.java, ShipInspected::class.java, BerthAssigned::class.java),
)

/** `DcbStreamIdentityTagCompliance`'s configuration, in the schema `compliance_stream_identity_tags`. */
class ComplianceStreamIdentityTagsFixture : StoreFixture("compliance_stream_identity_tags") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.addVoyageEvents()
            // The voyage's own events go to the voyage's stream
            events.registerTagType(VoyageId::class.java, "voyage") { it.asStreamIdentity() }
            events.registerTagType(PassengerId::class.java, "passenger") { it.asStreamIdentity() }
            // Routed the way it always was
            events.registerTagType(ShipId::class.java, "ship") { it.forAggregate(ShipLog::class.java) }
            // A number cannot key a stream: a plain tag
            events.registerTagType(DeckNumber::class.java, "deck")
        }
        options.projections { it.snapshot(VoyageLedger::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** The same suite with one primary stream identity, in `compliance_stream_identity_tags_primary`. */
class ComplianceStreamIdentityTagsPrimaryFixture : StoreFixture("compliance_stream_identity_tags_primary") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.addVoyageEvents()
            events.registerTagType(VoyageId::class.java, "voyage") { it.asStreamIdentity(true) }
            events.registerTagType(PassengerId::class.java, "passenger") { it.asStreamIdentity() }
        }
    }
}

/** The same suite with no stream identity declared, in `compliance_stream_identity_tags_undeclared`. */
class ComplianceStreamIdentityTagsUndeclaredFixture : StoreFixture("compliance_stream_identity_tags_undeclared") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addVoyageEvents().registerTagType(VoyageId::class.java, "voyage") }
    }
}

/** The same suite on a store of string keys, in `compliance_stream_identity_tags_string`. */
class ComplianceStreamIdentityTagsStringFixture : StoreFixture("compliance_stream_identity_tags_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { events ->
            events.streamIdentity(StreamIdentity.AS_STRING).addVoyageEvents()
                .registerTagType(BerthCode::class.java, "berth") { it.asStreamIdentity() }
        }
    }
}

/**
 * `TagValueListingCompliance`'s configuration, in the schema `compliance_tag_values`. The suffixes are not the types'
 * names, so that both ways to name a tag type are used.
 */
open class ComplianceTagValuesFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_tag_values")

    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(listOf(ToteScanned::class.java, ToteDelivered::class.java, ToteNoted::class.java))
                .registerTagType(DepotId::class.java, "depot").registerTagType(RouteCode::class.java, "route")
        }
    }
}

/** The same with conjoined event tenancy, in `compliance_tag_values_conjoined`. */
class ComplianceTagValuesConjoinedFixture : ComplianceTagValuesFixture("compliance_tag_values_conjoined") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
    }
}

/** The default store for string stream keys: the schema `compliance_string`. */
open class ComplianceStringFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_string")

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
open class ComplianceSnapshotLifecycleFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_snapshot_lifecycle")

    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(ParcelShipped::class.java, ParcelScanned::class.java, ParcelDelivered::class.java)) }
        options.projections { it.snapshot(ParcelSnapshot::class.java, SnapshotLifecycle.INLINE) }
    }
}

/**
 * `SnapshotLifecycleCompliance`'s extended configuration (jasperfx#1472), in the schema
 * `compliance_snapshot_lifecycle_ext`: four inline snapshots over the same parcel streams.
 */
open class ComplianceSnapshotLifecycleExtFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_snapshot_lifecycle_ext")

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
open class ComplianceFetchWritingFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_fetch_writing")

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

/** `StreamReadCompliance`'s configuration, in the schema `compliance_stream_reads`. */
class ComplianceStreamReadsFixture : StoreFixture("compliance_stream_reads") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(
                listOf(ExpeditionPlanned::class.java, SuppliesLoaded::class.java, CampMade::class.java, ExpeditionFinished::class.java),
            )
        }
    }
}

/**
 * `EventQueryCompliance`'s configuration, in the schema `compliance_event_query`: the correlation id, the causation
 * id and the user name are written (C#'s `EnableCorrelationTracking` and `EnableUserNameTracking`, as Marten's
 * fixture reads them), since a store answers a metadata filter only for a column it writes. The table
 * suffixes of the two tag types are not their class names, so that the facts can tell the two spellings apart.
 */
class ComplianceEventQueryFixture : StoreFixture("compliance_event_query") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventTypes(listOf(CargoLoaded::class.java, CargoInspected::class.java, CargoUnloaded::class.java))
            it.correlationIdEnabled(true)
            it.causationIdEnabled(true)
            it.userNameEnabled(true)
            it.registerTagType(ManifestId::class.java, "manifest")
            it.registerTagType(ShipperCode::class.java, "shipper")
        }
    }
}

/** `StreamQueryPlanCompliance`'s configuration, in the schema `compliance_stream_plans`. */
class ComplianceStreamPlansFixture : StoreFixture("compliance_stream_plans") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(ExpeditionStarted::class.java, ExplorerJoined::class.java)) }
    }
}

/** The same with string stream keys, in `compliance_stream_plans_string`. */
class ComplianceStreamPlansStringFixture : StoreFixture("compliance_stream_plans_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.streamIdentity(StreamIdentity.AS_STRING)
                .addEventTypes(listOf(ExpeditionStarted::class.java, ExplorerJoined::class.java))
        }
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

// ---- The append mode axis (C#'s AppendModeAxis, jasperfx#1467) ----
//
// The JVM's default mode is QuickWithServerTimestamps, which every suite runs in. Under Quick the suites below run a
// second time, each fixture in the schema of its default-mode twin with `_quick` after it, as in C#.

/** The default store for Guid stream ids under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_guid_quick`. */
class ComplianceGuidQuickFixture : ComplianceGuidFixture("compliance_guid_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** The default store for string stream keys under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_string_quick`. */
class ComplianceStringQuickFixture : ComplianceStringFixture("compliance_string_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** `EventMetadataCompliance`'s own configuration under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_event_metadata_quick`. */
class ComplianceEventMetadataQuickFixture : ComplianceEventMetadataFixture("compliance_event_metadata_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** Every optional metadata column on under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_event_metadata_all_quick`. */
class ComplianceEventMetadataAllQuickFixture : ComplianceEventMetadataAllFixture("compliance_event_metadata_all_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** Every optional metadata column off under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_event_metadata_none_quick`. */
class ComplianceEventMetadataNoneQuickFixture : ComplianceEventMetadataNoneFixture("compliance_event_metadata_none_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** `SnapshotLifecycleCompliance`'s configuration under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_snapshot_lifecycle_quick`. */
class ComplianceSnapshotLifecycleQuickFixture : ComplianceSnapshotLifecycleFixture("compliance_snapshot_lifecycle_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** `SnapshotLifecycleCompliance`'s extended configuration under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_snapshot_lifecycle_ext_quick`. */
class ComplianceSnapshotLifecycleExtQuickFixture : ComplianceSnapshotLifecycleExtFixture("compliance_snapshot_lifecycle_ext_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/** `FetchForWritingCompliance`'s inline, Guid-keyed configuration under the `Quick` append mode (C#'s `MartenQuickAppendComplianceFixture`), in `compliance_fetch_writing_quick`. */
class ComplianceFetchWritingQuickFixture : ComplianceFetchWritingFixture("compliance_fetch_writing_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}

/**
 * `SelfAggregatingEvolveCompliance`'s configuration, in the schema `compliance_evolve`: six self-aggregating types
 * with an `evolve` of their own, each an inline snapshot. No event type is registered, as in C#.
 */
class ComplianceEvolveFixture : StoreFixture("compliance_evolve") {
    override fun configure(options: StoreOptions.Builder) {
        options.projections {
            it.snapshot(MutableIEventEvolveAggregate::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(MutableObjectEvolveAggregate::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ImmutableIEventEvolveAggregate::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ImmutableObjectEvolveAggregate::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(AsyncEvolveAggregate::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(ImmutableAsyncEvolveAggregate::class.java, SnapshotLifecycle.INLINE)
        }
    }
}

/** `FetchLatestCompliance`'s inline, Guid-keyed configuration, in the schema `compliance_fetch_latest`. */
class ComplianceFetchLatestFixture : StoreFixture("compliance_fetch_latest") {
    override fun configure(options: StoreOptions.Builder) {
        options.projections { it.snapshot(ComplianceTab::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** Its live configuration, in `compliance_fetch_latest_live`: the tab is registered nowhere. */
class ComplianceFetchLatestLiveFixture : StoreFixture("compliance_fetch_latest_live") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(TabOpened::class.java, DrinkOrdered::class.java, TabClosed::class.java)) }
    }
}

/** Inline with string stream keys, in `compliance_fetch_latest_string`. */
class ComplianceFetchLatestStringFixture : StoreFixture("compliance_fetch_latest_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.snapshot(StringComplianceTab::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** Live with string stream keys, in `compliance_fetch_latest_live_string`. */
class ComplianceFetchLatestLiveStringFixture : StoreFixture("compliance_fetch_latest_live_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.streamIdentity(StreamIdentity.AS_STRING).addEventTypes(listOf(TabOpened::class.java, DrinkOrdered::class.java, TabClosed::class.java))
        }
    }
}

/** `AlwaysEnforceConsistencyCompliance`'s configuration, in the schema `compliance_enforce_consistency`. */
class ComplianceEnforceConsistencyFixture : StoreFixture("compliance_enforce_consistency") {
    override fun configure(options: StoreOptions.Builder) {
        options.projections { it.snapshot(ComplianceManifest::class.java, SnapshotLifecycle.INLINE) }
    }
}

/** The same with string stream keys, in `compliance_enforce_consistency_string`. */
class ComplianceEnforceConsistencyStringFixture : StoreFixture("compliance_enforce_consistency_string") {
    override fun configure(options: StoreOptions.Builder) {
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.snapshot(ComplianceManifestByKey::class.java, SnapshotLifecycle.INLINE) }
    }
}

/**
 * `AggregateWriteCacheCompliance`'s configuration, in the schema `compliance_aggregate_cache`. C#'s `CachedJournal` is
 * an asynchronous snapshot; until the daemon is built it is aggregated live here, and only its fact that is not about
 * that lifecycle runs. One cache is handed to every type, so that "not enrolled" is about the store's check.
 */
class ComplianceAggregateCacheFixture : StoreFixture("compliance_aggregate_cache") {
    internal val cache = RecordingAggregateWriteCache()

    override fun configure(options: StoreOptions.Builder) {
        options.projections {
            it.snapshot(CachedLedger::class.java, SnapshotLifecycle.INLINE)
            it.snapshot(UncachedLedger::class.java, SnapshotLifecycle.INLINE)
        }
        options.events {
            it.aggregateWriteCache(cache).cacheAggregatesForWriting(CachedLedger::class.java).cacheAggregatesForWriting(CachedJournal::class.java)
        }
    }
}

/**
 * `ConjoinedEventTenancyCompliance`'s configuration, in the schema `compliance_conjoined`: conjoined events, and the
 * inline snapshot of its consignment, a document of each tenant as C#'s fixture makes every document of a conjoined
 * store. Its asynchronous snapshot waits for the daemon, and is no projection here.
 */
class ComplianceConjoinedFixture : StoreFixture("compliance_conjoined") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.tenancyStyle(TenancyStyle.CONJOINED)
                .addEventTypes(listOf(ConsignmentBooked::class.java, ConsignmentScanned::class.java, ConsignmentDelivered::class.java))
        }
        options.allDocumentsAreMultiTenanted()
        options.projections { it.snapshot(ComplianceConsignment::class.java, SnapshotLifecycle.INLINE) }
    }
}

/**
 * `ConjoinedEventTenancyCompliance`'s multi-stream configuration, in the schema `compliance_conjoined_multi_stream`:
 * the department projection of `MultiStreamProjectionCompliance`, inline over conjoined events.
 */
class ComplianceConjoinedMultiStreamFixture : StoreFixture("compliance_conjoined_multi_stream") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.tenancyStyle(TenancyStyle.CONJOINED)
                .addEventTypes(listOf(EmployeeHired::class.java, EmployeeDeparted::class.java))
        }
        options.allDocumentsAreMultiTenanted()
        options.projections { it.add(ComplianceDepartmentProjection(), ProjectionLifecycle.INLINE) }
    }
}

/** `EventAppendCompliance`'s conjoined configuration, in the schema `compliance_event_append_conjoined`. */
open class ComplianceEventAppendConjoinedFixture protected constructor(schemaName: String) : StoreFixture(schemaName) {
    constructor() : this("compliance_event_append_conjoined")

    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.tenancyStyle(TenancyStyle.CONJOINED)
                .addEventTypes(listOf(AppendLedgerOpened::class.java, AppendLedgerCredited::class.java, AppendLedgerNoted::class.java))
        }
    }
}

/** The same under the `Quick` append mode, in `compliance_event_append_conjoined_quick`. */
class ComplianceEventAppendConjoinedQuickFixture : ComplianceEventAppendConjoinedFixture("compliance_event_append_conjoined_quick") {
    override fun configure(options: StoreOptions.Builder) {
        super.configure(options)
        options.events { it.appendMode(EventAppendMode.QUICK) }
    }
}
