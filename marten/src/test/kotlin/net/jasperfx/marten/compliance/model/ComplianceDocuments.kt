package net.jasperfx.marten.compliance.model

import net.jasperfx.marten.Version
import java.util.UUID

/** .NET's `Guid.Empty`: what a `Guid` id holds before anything sets it. */
val EMPTY_GUID: UUID = UUID(0L, 0L)

/**
 * The document types the document compliance suites share: JasperFx.Events.ComplianceTests' `ComplianceDocuments.cs`
 * (JasperFx 3.35.0). Each id is a settable member that starts at its type's empty value, as a C# property with a
 * setter does.
 */
class ComplianceWidget(
    var id: UUID = EMPTY_GUID,
    var name: String = "",
    var color: String = "",
    var weight: Int = 0,
)

/** A document keyed by a string. */
class ComplianceGadget(
    var id: String = "",
    var kind: String = "",
    var weight: Int = 0,
)

/**
 * A strong-typed identifier around a Guid: C#'s `readonly record struct CouponCode(Guid Value)`, a type wrapping
 * exactly one value.
 */
data class CouponCode(val value: UUID)

/** A document keyed by a strong-typed identifier. */
class ComplianceCoupon(
    var id: CouponCode = CouponCode(EMPTY_GUID),
    var description: String = "",
    var percentOff: Int = 0,
)

/**
 * A document with numeric revisions: C#'s `ComplianceLedgerEntry : IRevisioned`, whose `int Version` is the
 * revision. The JVM has no marker interface: the member is annotated [Version], and being an `Int` it is kept in an
 * `integer` column, as Marten keeps an `IRevisioned` one.
 */
class ComplianceLedgerEntry(
    var id: UUID = EMPTY_GUID,
    var customer: String = "",
    var amount: Int = 0,
    @Version var version: Int = 0,
)

/**
 * A document guarded by its Guid version: C#'s `ComplianceShipment : IVersioned`. The member is annotated
 * [Version], which a `UUID` member reads as optimistic concurrency.
 */
class ComplianceShipment(
    var id: UUID = EMPTY_GUID,
    var supplier: String = "",
    var status: String = "",
    @Version var version: UUID = EMPTY_GUID,
)

/**
 * A document whose Guid version is held in a member the configuration names: C#'s `CompliancePallet`, mapped with
 * `MapVersionTo(nameof(Etag))`. Nothing on the class says so.
 */
class CompliancePallet(
    var id: UUID = EMPTY_GUID,
    var carrier: String = "",
    var status: String = "",
    var etag: UUID = EMPTY_GUID,
)
