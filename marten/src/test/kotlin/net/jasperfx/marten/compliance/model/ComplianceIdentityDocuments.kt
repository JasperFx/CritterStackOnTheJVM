package net.jasperfx.marten.compliance.model

/**
 * The identity documents of JasperFx.Events.ComplianceTests' `ComplianceIdentityDocuments.cs` (JasperFx 3.35.0)
 * that the JVM stores today: the string-backed pair. The `int` and `long` backed ones (`BillNumber` and
 * `ComplianceBill`, `ParcelNumber` and `ComplianceParcel`, `ComplianceCounter`, `ComplianceTally`) come with numeric
 * ids.
 */

/** A strong-typed identifier wrapping a string: C#'s `readonly record struct VoucherCode(string Value)`. Never assigned by a store. */
data class VoucherCode(val value: String)

/** A document keyed by [VoucherCode]. */
class ComplianceVoucher(
    var id: VoucherCode = VoucherCode(""),
    var description: String = "",
)
