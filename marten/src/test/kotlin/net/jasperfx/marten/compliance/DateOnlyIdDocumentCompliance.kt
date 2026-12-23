package net.jasperfx.marten.compliance

import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Locale

/** C#'s `default(DateOnly)`: the value a settable day id holds until it is set. */
private val DEFAULT_DAY: LocalDate = LocalDate.of(1, 1, 1)

/** A one-per-day read model keyed by the day itself (jasperfx#1453). */
class ComplianceDailyTotal(
    var id: LocalDate = DEFAULT_DAY,
    var amount: BigDecimal = BigDecimal.ZERO,
    var orders: Int = 0,
)

/** A strong-typed identifier around a day. */
data class ComplianceLedgerDay(val value: LocalDate)

/** A one-per-day document keyed by a strong-typed day. */
class ComplianceDayLedger(
    var id: ComplianceLedgerDay = ComplianceLedgerDay(DEFAULT_DAY),
    var note: String = "",
)

/** The suite's configuration: `compliance_dateonly_ids` with the two documents. */
class ComplianceDateOnlyIdsFixture : StoreFixture("compliance_dateonly_ids") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceDailyTotal::class.java)
            .registerDocumentType(ComplianceDayLedger::class.java)
    }
}

/**
 * jasperfx#1453 phase 2: day document identities (.NET's `DateOnly`, the JVM's `LocalDate`), raw and wrapped by a
 * strong-typed identifier. A day id is always assigned (no store generates one) and its text, wherever an id has to
 * be text, is `yyyy-MM-dd`, whatever the culture.
 *
 * The cultures are the hard ones: `de-DE` writes dates differently, and `ar-SA` and `th-TH` use another calendar.
 * On the JVM a culture is the default `Locale`; the two calendar locales carry their calendar as an extension
 * (`-u-ca-`), which is what would change a date's text here.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DateOnlyIdDocumentCompliance.cs`, JasperFx 3.35.0. The suite's
 * gate, `SupportsDateOnlyIds`, is dropped: this store has day ids.
 */
class DateOnlyIdDocumentCompliance :
    DocumentStorageComplianceSuite<ComplianceDateOnlyIdsFixture>(ComplianceDateOnlyIdsFixture::class.java) {
    private fun <T> underCulture(cultureName: String, action: () -> T): T {
        val culture = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(CULTURES.getValue(cultureName)))
        try {
            return action()
        } finally {
            Locale.setDefault(culture)
        }
    }

    private fun <T : Any> load(type: Class<T>, id: Any): T? = store.querySession().use { it.load(type, id) }

    @Test
    fun a_document_keyed_by_a_day_round_trips() {
        val day = LocalDate.of(2026, 12, 17)
        persist(ComplianceDailyTotal(id = day, amount = BigDecimal("120.5"), orders = 3))

        val loaded = load(ComplianceDailyTotal::class.java, day)!!
        assertEquals(day, loaded.id)
        assertEquals(0, loaded.amount.compareTo(BigDecimal("120.5")))
        assertEquals(3, loaded.orders)
    }

    @Test
    fun written_under_one_culture_and_read_under_another() {
        val day = LocalDate.of(2026, 3, 1)

        underCulture("de-DE") {
            persist(ComplianceDailyTotal(id = day, orders = 7))
        }

        val loaded = underCulture("ar-SA") { load(ComplianceDailyTotal::class.java, day) }
        assertEquals(7, loaded!!.orders)

        assertNotNull(underCulture("th-TH") { load(ComplianceDailyTotal::class.java, day) })
    }

    @Test
    fun a_document_keyed_by_a_day_is_deleted() {
        val day = LocalDate.of(2026, 12, 19)
        val total = ComplianceDailyTotal(id = day, orders = 1)
        persist(total)

        lightweightSession().use { session ->
            session.delete(total)
            session.saveChanges()
        }

        assertNull(load(ComplianceDailyTotal::class.java, day))
    }

    @Test
    fun a_document_keyed_by_a_strong_typed_day_round_trips() {
        val day = ComplianceLedgerDay(LocalDate.of(2026, 12, 20))

        underCulture("th-TH") {
            persist(ComplianceDayLedger(id = day, note = "closed"))
        }

        val loaded = underCulture("ar-SA") { load(ComplianceDayLedger::class.java, day) }
        assertEquals(day, loaded!!.id)
        assertEquals("closed", loaded.note)
    }

    private companion object {
        /** .NET's culture names as the JVM's language tags: the two that use another calendar name it. */
        val CULTURES: Map<String, String> = mapOf(
            "de-DE" to "de-DE",
            "ar-SA" to "ar-SA-u-ca-islamic-umalqura",
            "th-TH" to "th-TH-u-ca-buddhist",
        )
    }
}
