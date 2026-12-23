package net.jasperfx.marten.compliance.fixture

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.model.ComplianceCoupon
import net.jasperfx.marten.compliance.model.ComplianceGadget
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

    /** C#'s `PersistAsync`: store the documents in a session of their own and save. */
    protected fun persist(vararg documents: Any) {
        store.lightweightSession().use { session ->
            session.store(*documents)
            session.saveChanges()
        }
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

/** `DocumentIdentityAssignmentCompliance`'s configuration, without the int and long documents of the numeric ids node. */
class ComplianceIdentityAssignmentFixture : StoreFixture("compliance_identity_assignment") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceWidget::class.java)
    }
}
