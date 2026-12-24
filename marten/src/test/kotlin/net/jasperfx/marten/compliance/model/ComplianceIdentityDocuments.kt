package net.jasperfx.marten.compliance.model

/**
 * The identity documents of JasperFx.Events.ComplianceTests' `ComplianceIdentityDocuments.cs` (JasperFx 3.35.0): the
 * strong-typed identifiers over an `int`, a `long` and a `string` with their documents, and the documents with a
 * plain `int` and a plain `long` identity.
 */

/** A strong-typed identifier wrapping an int: C#'s `readonly record struct BillNumber(int Value)` (jasperfx#1471). */
data class BillNumber(val value: Int)

/** A document keyed by [BillNumber]. Left at default, the store assigns it. */
class ComplianceBill(
    var id: BillNumber = BillNumber(0),
    var customer: String = "",
)

/** A strong-typed identifier wrapping a long: C#'s `readonly record struct ParcelNumber(long Value)` (jasperfx#1471). */
data class ParcelNumber(val value: Long)

/** A document keyed by [ParcelNumber]. Left at default, the store assigns it. */
class ComplianceParcel(
    var id: ParcelNumber = ParcelNumber(0L),
    var destination: String = "",
)

/** A strong-typed identifier wrapping a string: C#'s `readonly record struct VoucherCode(string Value)`. Never assigned by a store. */
data class VoucherCode(val value: String)

/** A document keyed by [VoucherCode]. */
class ComplianceVoucher(
    var id: VoucherCode = VoucherCode(""),
    var description: String = "",
)

/** A document with a plain `int` identity, for the assignment facts (jasperfx#1471). */
class ComplianceCounter(
    var id: Int = 0,
    var name: String = "",
)

/** A document with a plain `long` identity, for the assignment facts (jasperfx#1471). */
class ComplianceTally(
    var id: Long = 0L,
    var name: String = "",
)
