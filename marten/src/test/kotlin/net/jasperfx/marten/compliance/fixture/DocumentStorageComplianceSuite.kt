package net.jasperfx.marten.compliance.fixture

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.ComplianceFkAuthor
import net.jasperfx.marten.compliance.ComplianceFkBoard
import net.jasperfx.marten.compliance.ComplianceFkCard
import net.jasperfx.marten.compliance.ComplianceFkComment
import net.jasperfx.marten.compliance.ComplianceFkInvoice
import net.jasperfx.marten.compliance.ComplianceFkIssue
import net.jasperfx.marten.compliance.ComplianceFkNoteCard
import net.jasperfx.marten.compliance.ComplianceFkProfile
import net.jasperfx.marten.compliance.ComplianceFkTaskCard
import net.jasperfx.marten.compliance.KilnCooled
import net.jasperfx.marten.compliance.KilnFired
import net.jasperfx.weasel.schema.CascadeAction
import net.jasperfx.marten.compliance.model.ComplianceArchivable
import net.jasperfx.marten.compliance.model.ComplianceAuditedNote
import net.jasperfx.marten.compliance.model.ComplianceBus
import net.jasperfx.marten.compliance.model.ComplianceCounter
import net.jasperfx.marten.compliance.model.ComplianceCoupon
import net.jasperfx.marten.compliance.model.ComplianceGadget
import net.jasperfx.marten.compliance.model.ComplianceLedgerEntry
import net.jasperfx.marten.compliance.model.CompliancePallet
import net.jasperfx.marten.compliance.model.ComplianceShipment
import net.jasperfx.marten.compliance.model.ComplianceTally
import net.jasperfx.marten.compliance.model.ComplianceTruck
import net.jasperfx.marten.compliance.model.ComplianceVehicle
import net.jasperfx.marten.compliance.model.CompliancePatchTarget
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture

/**
 * Base class of the document compliance suites: JasperFx.Events.ComplianceTests' `DocumentStorageComplianceSuite`
 * (JasperFx 3.35.0), on the test-support module's [StoreContext] (`docs/marten/COMPLIANCE_PORTING.md`, "The shared
 * fixture").
 *
 * A suite names its configuration as a [StoreFixture]: one store per configuration, built once per test run in the
 * schema the C# configuration names. Every fact starts on an empty store, as after C#'s `CleanDocumentDataAsync()`.
 * The C# suites' generic fixture parameter is dropped: the JVM suites run on this store and on PostgreSQL only.
 */
abstract class DocumentStorageComplianceSuite<F : StoreFixture> protected constructor(fixtureType: Class<F>) : StoreContext<F>(fixtureType) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    /** C#'s `LightweightSession()`. Closed after the fact unless the fact closes it. */
    protected fun lightweightSession(): DocumentSession = resources.add(store.lightweightSession())

    /** C#'s `QuerySession()`. Closed after the fact unless the fact closes it. */
    protected fun querySession(): QuerySession = resources.add(store.querySession())

    /** C#'s `LightweightSession(tenantId)`. */
    protected fun lightweightSession(tenantId: String): DocumentSession = resources.add(store.lightweightSession(tenantId))

    /** C#'s `QuerySession(tenantId)`. */
    protected fun querySession(tenantId: String): QuerySession = resources.add(store.querySession(tenantId))

    /** Shouldly's `ShouldNotBeNull()`: fails the fact when [value] is null, and hands it on otherwise. */
    protected fun <T : Any> shouldNotBeNull(value: T?): T = value ?: throw AssertionError("Expected a value, and there was none")

    /** C#'s `PersistAsync`: store the documents in a session of their own and save. */
    protected fun persist(vararg documents: Any) {
        store.lightweightSession().use { session ->
            session.store(*documents)
            session.saveChanges()
        }
    }
}

/**
 * `PendingStreamActionsCompliance`'s configuration. C#'s is the schema `compliance_documents` with string stream
 * keys; the JVM's other document suites share one store in that schema with Guid stream ids, so this one has a
 * schema of its own, `compliance_pending_streams`.
 */
class CompliancePendingStreamsFixture : StoreFixture("compliance_pending_streams") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceWidget::class.java)
        options.events { it.streamIdentity(StreamIdentity.AS_STRING).addEventTypes(listOf(KilnFired::class.java, KilnCooled::class.java)) }
    }
}

/**
 * The configuration most document suites share: the schema `compliance_documents` with the widget, the gadget and
 * the coupon. C# registers `CouponCode` as a value type; the JVM finds a type that wraps one value by itself.
 */
class ComplianceDocumentsFixture : StoreFixture("compliance_documents") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceWidget::class.java)
            .registerDocumentType(ComplianceGadget::class.java)
            .registerDocumentType(ComplianceCoupon::class.java)
    }
}

/**
 * `DocumentIdentityAssignmentCompliance`'s configuration: the schema `compliance_identity_assignment` with the widget
 * and the documents with an `int` and a `long` identity.
 */
class ComplianceIdentityAssignmentFixture : StoreFixture("compliance_identity_assignment") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceWidget::class.java)
            .registerDocumentType(ComplianceCounter::class.java)
            .registerDocumentType(ComplianceTally::class.java)
    }
}

/**
 * `NumericRevisionCompliance`'s configuration: the schema `compliance_revisions` with the ledger entry, whose
 * `@Version` member of type `Int` gives it numeric revisions (C#: `IRevisioned`).
 */
class ComplianceRevisionsFixture : StoreFixture("compliance_revisions") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceLedgerEntry::class.java)
    }
}

/**
 * `GuidOptimisticConcurrencyCompliance`'s configuration: the schema `compliance_concurrency` with the shipment
 * (C#: `UseOptimisticConcurrency<ComplianceShipment>()`), the pallet with its version mapped onto `etag`
 * (C#: `UseOptimisticConcurrency` and `MapVersionTo`), and the widget as the unguarded control.
 */
class ComplianceConcurrencyFixture : StoreFixture("compliance_concurrency") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(ComplianceShipment::class.java) { it.useOptimisticConcurrency(true) }
            .document(CompliancePallet::class.java) { it.useOptimisticConcurrency(true).versionMember("etag") }
            .registerDocumentType(ComplianceWidget::class.java)
    }
}

/**
 * `DocumentConjoinedTenancyCompliance`'s configuration: the schema `compliance_conjoined_docs` with the widget, the
 * gadget, the shipment (optimistic concurrency) and the ledger entry (numeric revisions), each with conjoined
 * tenancy.
 */
class ComplianceConjoinedDocumentsFixture : StoreFixture("compliance_conjoined_docs") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(ComplianceWidget::class.java) { it.multiTenanted() }
            .document(ComplianceGadget::class.java) { it.multiTenanted() }
            .document(ComplianceShipment::class.java) { it.multiTenanted().useOptimisticConcurrency(true) }
            .document(ComplianceLedgerEntry::class.java) { it.multiTenanted().useNumericRevisions(true) }
    }
}

/**
 * `SoftDeleteCompliance`'s configuration: the schema `compliance_soft_deletes` with the archivable, soft-deleted
 * (C#: `SoftDeleted<ComplianceArchivable>()`), and the widget, which is not.
 *
 * C#'s `LoadExcludesSoftDeletedDocuments` is false here, as in Marten's own fixtures: a load by id returns a
 * soft-deleted document, with its members saying so.
 */
class ComplianceSoftDeletesFixture : StoreFixture("compliance_soft_deletes") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(ComplianceArchivable::class.java) { it.softDeleted() }
            .registerDocumentType(ComplianceWidget::class.java)
    }
}

/**
 * `DocumentMetadataCompliance`'s configuration: the schema `compliance_document_metadata` with the audited note,
 * whose annotated members turn its tracking columns on (C#: `ITracked`), and the widget.
 */
class ComplianceDocumentMetadataFixture : StoreFixture("compliance_document_metadata") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceAuditedNote::class.java)
            .registerDocumentType(ComplianceWidget::class.java)
    }
}

/**
 * `DocumentHierarchyCompliance`'s configuration: the schema `compliance_hierarchies` with the vehicle and its two
 * sub-classes in one table (C#: `AddSubClass<ComplianceVehicle, ComplianceTruck>()` and the same for the bus).
 */
class ComplianceHierarchiesFixture : StoreFixture("compliance_hierarchies") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(ComplianceVehicle::class.java) {
            it.addSubClass(ComplianceTruck::class.java).addSubClass(ComplianceBus::class.java)
        }
    }
}

/**
 * `PatchingCompliance`'s configuration: the schema `compliance_patching` with the patch target, the widget, the
 * shipment under optimistic concurrency (C#: `UseOptimisticConcurrency<ComplianceShipment>()`) and the archivable,
 * soft-deleted (C#: `SoftDeleted<ComplianceArchivable>()`).
 */
class CompliancePatchingFixture : StoreFixture("compliance_patching") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(CompliancePatchTarget::class.java)
            .registerDocumentType(ComplianceWidget::class.java)
            .document(ComplianceShipment::class.java) { it.useOptimisticConcurrency(true) }
            .document(ComplianceArchivable::class.java) { it.softDeleted() }
    }
}

/**
 * `DocumentForeignKeyCompliance`'s configuration: the schema `compliance_foreign_keys` with the author, the issue
 * that references it and the comment that references it with a cascading delete (C#: `AddForeignKey<ComplianceFkIssue,
 * ComplianceFkAuthor>(nameof(ComplianceFkIssue.AuthorId))` and the same for the comment with `cascadeDeletes: true`).
 */
class ComplianceForeignKeysFixture : StoreFixture("compliance_foreign_keys") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceFkAuthor::class.java)
            .document(ComplianceFkIssue::class.java) { it.foreignKey("authorId", ComplianceFkAuthor::class.java) }
            .document(ComplianceFkComment::class.java) {
                it.foreignKey("authorId", ComplianceFkAuthor::class.java) { key -> key.onDelete = CascadeAction.CASCADE }
            }
    }
}

/** The identity configuration: `compliance_foreign_keys_identity`, the profile's id is its key to the author, cascading. */
class ComplianceForeignKeysIdentityFixture : StoreFixture("compliance_foreign_keys_identity") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceFkAuthor::class.java)
            .document(ComplianceFkProfile::class.java) {
                it.foreignKey("id", ComplianceFkAuthor::class.java) { key -> key.onDelete = CascadeAction.CASCADE }
            }
    }
}

/** The hierarchy configuration: `compliance_foreign_keys_hierarchy`, the card with two sub-classes and two keys. */
class ComplianceForeignKeysHierarchyFixture : StoreFixture("compliance_foreign_keys_hierarchy") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceFkAuthor::class.java)
            .registerDocumentType(ComplianceFkBoard::class.java)
            .document(ComplianceFkCard::class.java) {
                it.addSubClass(ComplianceFkTaskCard::class.java).addSubClass(ComplianceFkNoteCard::class.java)
                    .foreignKey("authorId", ComplianceFkAuthor::class.java)
                    .foreignKey("boardId", ComplianceFkBoard::class.java)
            }
    }
}

/**
 * The external configuration: `compliance_foreign_keys_external`, the invoice's `customerCode` is a key to
 * `compliance_fk_customers(code)`, a table the store does not own and this fixture creates before the store is used
 * (C#: `AddExternalForeignKey<ComplianceFkInvoice>(nameof(ComplianceFkInvoice.CustomerCode), ExternalTableName, "code")`).
 */
class ComplianceForeignKeysExternalFixture : StoreFixture("compliance_foreign_keys_external") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(ComplianceFkInvoice::class.java) { it.foreignKey("customerCode", null, EXTERNAL_TABLE_NAME, "code") }
    }

    override fun initialize(store: DocumentStore) {
        dataSource().connection.use { conn ->
            conn.createStatement().use { statement ->
                statement.execute("create schema if not exists compliance_foreign_keys_external")
                statement.execute("create table if not exists compliance_foreign_keys_external.compliance_fk_customers (code integer primary key)")
            }
        }
    }

    /** C#'s `InsertExternalRowsAsync(ExternalTableName, …)`: the rows a reference may point at, each once. */
    fun insertExternalRows(vararg codes: Int) {
        dataSource().connection.use { conn ->
            conn.prepareStatement("insert into compliance_foreign_keys_external.compliance_fk_customers (code) values (?) on conflict do nothing").use { ps ->
                for (code in codes) {
                    ps.setInt(1, code)
                    ps.executeUpdate()
                }
            }
        }
    }

    companion object {
        /** C#'s `DocumentForeignKeyCompliance.ExternalTableName`. */
        const val EXTERNAL_TABLE_NAME: String = "compliance_fk_customers"
    }
}
