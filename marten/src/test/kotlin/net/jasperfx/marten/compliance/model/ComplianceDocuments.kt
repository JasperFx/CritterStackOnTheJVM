package net.jasperfx.marten.compliance.model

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
