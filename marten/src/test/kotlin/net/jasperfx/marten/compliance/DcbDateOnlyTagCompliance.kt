package net.jasperfx.marten.compliance

import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.EventTag
import net.jasperfx.events.DcbTag
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.marten.compliance.fixture.ComplianceDcbDateOnlyFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.fetchForWritingByTags
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

data class StayDay(val value: LocalDate)

data class StayBooked(val guest: String, @get:DcbTag val day: StayDay)

data class StayCancelled(val guest: String, @get:DcbTag val day: StayDay)

@Aggregate
class StayDayLoad {
    var bookings: Int = 0

    fun apply(@Suppress("UNUSED_PARAMETER") e: StayBooked) { bookings++ }

    fun apply(@Suppress("UNUSED_PARAMETER") e: StayCancelled) { bookings-- }
}

/**
 * jasperfx#1453: a day as a tag, wrapped as [StayDay]. It is stored as a `date`, and wherever it has to be text (the
 * version keys of the boundary's check, the tag value listing) that text is `yyyy-MM-dd`, whatever the locale of the
 * process that wrote or reads it. JasperFx.Events.ComplianceTests' `Suites/DcbDateOnlyTagCompliance.cs` at JasperFx
 * 3.35.0.
 *
 * C#'s cultures are the JVM's default locales: `de-DE` writes dates and numbers differently, and `ar-SA` and `th-TH`
 * are given the calendar .NET gives them, which the JVM takes from the locale's `ca` key. The fact of a projection
 * keyed by the day waits for the projections identified by a tag.
 */
@ResourceLock(Resources.LOCALE)
class DcbDateOnlyTagCompliance : EventStoreComplianceSuite<ComplianceDcbDateOnlyFixture>(ComplianceDcbDateOnlyFixture::class.java) {
    /** A day nothing else in the suite uses. */
    private fun aDay() = StayDay(LocalDate.of(2100, 1, 1).plusDays(ThreadLocalRandom.current().nextLong(0, 2_000_000)))

    private fun <T> underCulture(culture: String, action: () -> T): T {
        val locale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(culture))
        try {
            return action()
        } finally {
            Locale.setDefault(locale)
        }
    }

    private fun book(day: StayDay, guest: String) = openSession().use { session ->
        session.events.startStream(UUID.randomUUID(), StayBooked(guest, day))
        session.saveChanges()
    }

    @Test
    fun a_date_tag_written_under_one_culture_is_found_under_another() {
        val day = aDay()
        underCulture(GERMANY) { book(day, "Alice") }

        val events = underCulture(SAUDI_ARABIA) { openSession().events.queryByTags(EventTagQuery().or(day), true) }

        val booked = events.single()
        assertEquals(StayBooked("Alice", day), booked.data())
        assertTrue(shouldNotBeNull(booked.tags()).contains(EventTag(StayDay::class.java, day)))
    }

    @Test
    fun a_date_tag_is_read_back_as_the_tag_type() {
        val day = aDay()
        book(day, "Bob")

        val aggregate = underCulture(THAILAND) { openSession().events.aggregateByTags(StayDayLoad::class.java, EventTagQuery().or(day)) }

        assertEquals(1, shouldNotBeNull(aggregate).bookings)
    }

    @Test
    fun the_dcb_check_sees_a_conflict_written_under_another_culture() {
        val day = aDay()
        book(day, "Carol")

        val reader = openSession()
        val boundary = underCulture(SAUDI_ARABIA) { reader.events.fetchForWritingByTags<StayDayLoad>(EventTagQuery().or(day)) }

        // Another process, with another culture, books the same day before the first one saves
        underCulture(GERMANY) { book(day, "Dave") }

        boundary.appendOne(StayBooked("Erin", day))
        underCulture(SAUDI_ARABIA) { assertThrows<DcbConcurrencyException> { reader.saveChanges() } }
    }

    @Test
    fun an_unrelated_day_is_not_a_conflict() {
        val day = aDay()
        book(day, "Frank")

        val writer = openSession()
        val boundary = writer.events.fetchForWritingByTags<StayDayLoad>(EventTagQuery().or(day))

        book(StayDay(day.value.plusDays(1)), "Grace")

        boundary.appendOne(StayCancelled("Frank", day))
        writer.saveChanges()
    }

    @Test
    fun the_tag_value_listing_shows_the_canonical_text_in_date_order() {
        for (dayOfMonth in listOf(10, 2, 21)) underCulture(THAILAND) { book(StayDay(LocalDate.of(1999, 3, dayOfMonth)), "Heidi") }

        val march = TagValueQuery.builder("StayDay").prefix("1999-03").build()
        val page = underCulture(SAUDI_ARABIA) { store.advanced.fetchTagValues(march) }
        assertEquals(listOf("1999-03-02", "1999-03-10", "1999-03-21"), page.values().map { it.value() })

        val next = store.advanced.fetchTagValues(march.toBuilder().after("1999-03-02").build())
        assertEquals(listOf("1999-03-10", "1999-03-21"), next.values().map { it.value() })
    }

    private companion object {
        const val GERMANY = "de-DE"
        const val SAUDI_ARABIA = "ar-SA-u-ca-islamic-umalqura-nu-arab"
        const val THAILAND = "th-TH-u-ca-buddhist-nu-thai"
    }
}
