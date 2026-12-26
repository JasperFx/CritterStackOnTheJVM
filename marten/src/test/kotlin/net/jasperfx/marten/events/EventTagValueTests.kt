package net.jasperfx.marten.events

import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import javax.sql.DataSource
import net.jasperfx.ConcurrencyException
import net.jasperfx.events.AmbiguousTagStreamException
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.DcbTag
import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventQuery
import net.jasperfx.events.EventTag
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TagValuePage
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.events.tags.TagValueSummary
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.registerTagType
import net.jasperfx.marten.compliance.CourseId
import net.jasperfx.marten.compliance.StudentCourseEnrollment
import net.jasperfx.marten.compliance.StudentDropped
import net.jasperfx.marten.compliance.StudentEnrolled
import net.jasperfx.marten.compliance.StudentId
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

data class BookingDay(val value: LocalDate)

data class DayRoomBooked(val guest: String, @DcbTag val day: BookingDay)

data class DayRoomCancelled(val guest: String, @DcbTag val day: BookingDay)

@Aggregate
class BookingDayLoad {
    var bookings: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: DayRoomBooked) { bookings++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: DayRoomCancelled) { bookings-- }
}

/** A folio's tag: its value is the identity of the folio's stream. */
data class FolioId(val value: UUID)

/** A guest's tag, a second stream identity, for the ambiguity rule. */
data class GuestId(val value: UUID)

/** A room's tag: a number cannot key a stream, so it stays a plain tag. */
data class RoomNumber(val value: Int)

data class FolioOpened(val folio: FolioId, val deposit: Int)

data class FolioCharged(val amount: Int)

data class FolioSettled(val total: Int)

data class GuestCheckedIn(val folio: FolioId, val guest: GuestId)

/** A boundary's view of one folio, folded from the events that carry its tag. */
@Aggregate
class FolioBalance {
    var deposit: Int = 0
    var charged: Int = 0

    fun apply(e: FolioOpened) { deposit = e.deposit }
    fun apply(e: FolioCharged) { charged += e.amount }
}

/** A plain single-stream snapshot, keyed by the folio's stream. */
class Folio {
    var id: UUID? = null
    var total: Int = 0
    var settled: Boolean = false

    fun apply(e: FolioCharged) { total += e.amount }
    fun apply(@Suppress("UNUSED_PARAMETER") e: FolioSettled) { settled = true }

    companion object {
        @JvmStatic fun create(e: FolioOpened): Folio = Folio().apply { total = e.deposit }
    }
}

/**
 * Day tags, tags that name a stream, and the listing of a tag's values (#51), in `events_tag_values` and
 * `events_tag_values_quick`. Marten's tests ported here, by their names (Marten 10.7.0,
 * `src/EventSourcingTests/Dcb`), each on tag tables:
 *
 * - `date_only_tags.cs`: 7 of 7, `nothing_depends_on_the_session_date_style` in [EventTagDateStyleTests].
 * - `stream_identity_tags.cs`: 5 of 7. The refusal at startup is `EventTagSchemaTests`' and the shared suite's; the
 *   usage descriptor is the diagnostics node's.
 * - `dcb_diagnostics_across_storage_modes.cs`: the two about reading an event's tags and listing values.
 */
@ResourceLock(Resources.LOCALE)
abstract class EventTagValueTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun tagged(session: DocumentSession, data: Any, vararg tags: Any): Event<*> =
        session.events.buildEvent(data).also { it.withTags(tags.asList()) }

    private fun open(tenant: String?): DocumentSession = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)

    private fun <T> read(tenant: String?, body: (QuerySession) -> T): T =
        (if (tenant == null) store.querySession() else store.querySession(tenant)).use(body)

    private fun valuesOf(page: TagValuePage) = page.values().map { it.value() }

    // =========== Marten: date_only_tags.cs

    private fun bookings(conjoined: Boolean, register: Boolean = true) = storeOptions { options ->
        options.events {
            if (conjoined) it.tenancyStyle(TenancyStyle.CONJOINED)
            it.addEventTypes(listOf(DayRoomBooked::class.java, DayRoomCancelled::class.java))
            // jasperfx#1451: without it, the type of the @DcbTag member is discovered from the event types
            if (register) it.registerTagType(BookingDay::class.java, "booking_day")
        }
    }

    private fun aDay() = BookingDay(LocalDate.of(2100, 1, 1).plusDays(ThreadLocalRandom.current().nextLong(0, 2_000_000)))

    private fun <T> underCulture(culture: String, action: () -> T): T {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(culture))
        try {
            return action()
        } finally {
            Locale.setDefault(before)
        }
    }

    private fun book(day: BookingDay, guest: String, tenant: String?) = open(tenant).use {
        it.events.startStream(UUID.randomUUID(), DayRoomBooked(guest, day))
        it.saveChanges()
    }

    private fun tenantOf(conjoined: Boolean): String? = if (conjoined) "tenant-a" else null

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_date_tag_written_under_one_culture_is_found_and_read_back_under_another(conjoined: Boolean) {
        bookings(conjoined)
        val tenant = tenantOf(conjoined)
        val day = aDay()
        underCulture(GERMANY) { book(day, "Alice", tenant) }

        val booked = underCulture(SAUDI_ARABIA) { read(tenant) { it.events.queryByTags(EventTagQuery().or(day), true) } }.single()

        assertEquals(DayRoomBooked("Alice", day), booked.data())
        assertEquals(listOf(EventTag(BookingDay::class.java, day)), booked.tags())
        assertTrue(read(tenant) { it.events.eventsExist(EventTagQuery().or(day)) })
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_date_tag_boundary_aggregates_under_a_calendar_with_another_year(conjoined: Boolean) {
        bookings(conjoined)
        val day = aDay()
        book(day, "Bob", tenantOf(conjoined))

        val load = underCulture(THAILAND) {
            read(tenantOf(conjoined)) { it.events.aggregateByTags(BookingDayLoad::class.java, EventTagQuery().or(day)) }
        }

        assertEquals(1, load!!.bookings)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_dcb_check_sees_a_conflict_written_under_another_culture(conjoined: Boolean) {
        bookings(conjoined)
        val tenant = tenantOf(conjoined)
        val day = aDay()
        book(day, "Carol", tenant)

        open(tenant).use { reader ->
            val boundary = underCulture(SAUDI_ARABIA) { reader.events.fetchForWritingByTags<BookingDayLoad>(EventTagQuery().or(day)) }
            underCulture(GERMANY) { book(day, "Dave", tenant) }
            boundary.appendOne(DayRoomBooked("Erin", day))
            underCulture(SAUDI_ARABIA) { assertThrows(DcbConcurrencyException::class.java) { reader.saveChanges() } }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun an_unrelated_day_is_not_a_conflict(conjoined: Boolean) {
        bookings(conjoined)
        val tenant = tenantOf(conjoined)
        val day = aDay()
        book(day, "Frank", tenant)

        open(tenant).use { writer ->
            val boundary = writer.events.fetchForWritingByTags<BookingDayLoad>(EventTagQuery().or(day))
            book(BookingDay(day.value.plusDays(1)), "Grace", tenant)
            boundary.appendOne(DayRoomCancelled("Frank", day))
            writer.saveChanges()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_tag_value_listing_shows_the_canonical_text_in_date_order(conjoined: Boolean) {
        bookings(conjoined)
        val tenant = tenantOf(conjoined)
        for (day in listOf(10, 2, 21)) underCulture(THAILAND) { book(BookingDay(LocalDate.of(1999, 3, day)), "Heidi", tenant) }

        val march = TagValueQuery.builder("BookingDay").prefix("1999-03").tenantId(tenant).build()
        assertEquals(listOf("1999-03-02", "1999-03-10", "1999-03-21"), valuesOf(underCulture(SAUDI_ARABIA) { store.advanced.fetchTagValues(march) }))
        assertEquals(listOf("1999-03-10", "1999-03-21"), valuesOf(store.advanced.fetchTagValues(march.toBuilder().after("1999-03-02").build())))
    }

    @Test
    fun a_date_tag_type_is_discovered_from_its_dcb_tag_member() {
        bookings(conjoined = false, register = false)
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(LocalDate::class.java, store.events.tags!!.types.single { it.registration.tagType() == BookingDay::class.java }.registration.simpleType())

        val day = aDay()
        book(day, "Liam", null)

        assertEquals(1, read(null) { it.events.queryByTags(EventTagQuery().or(day)) }.size)
    }

    /** .NET's two extreme days, which Marten stores and never finds again by a tag, are found and listed (#51). */
    @Test
    fun the_first_and_the_last_day_of_dotnet_are_found_and_listed() {
        bookings(conjoined = false)
        val days = listOf(BookingDay(LocalDate.of(1, 1, 1)), BookingDay(LocalDate.of(9999, 12, 31)))
        for (day in days) {
            book(day, "first", null)
            open(null).use {
                val boundary = it.events.fetchForWritingByTags<BookingDayLoad>(EventTagQuery().or(day))
                assertEquals(1, boundary.aggregate()!!.bookings)
                book(day, "second", null)
                boundary.appendOne(DayRoomBooked("late", day))
                assertThrows(DcbConcurrencyException::class.java) { it.saveChanges() }
            }
        }
        val query = TagValueQuery.builder("booking_day").pageSize(1).build()
        val first = store.advanced.fetchTagValues(query)
        assertEquals(listOf("0001-01-01"), valuesOf(first))
        assertEquals(listOf("9999-12-31"), valuesOf(store.advanced.fetchTagValues(query.toBuilder().after(first.nextAfter()).build())))
    }

    // =========== Marten: stream_identity_tags.cs

    private fun folios(primary: Boolean = false) = storeOptions { options ->
        options.events { events ->
            events.addEventTypes(listOf(FolioOpened::class.java, FolioCharged::class.java, FolioSettled::class.java, GuestCheckedIn::class.java))
            events.registerTagType(FolioId::class.java, "folio") { it.asStreamIdentity(primary) }
            events.registerTagType(GuestId::class.java, "guest") { it.asStreamIdentity() }
            events.registerTagType(RoomNumber::class.java, "room")
        }
        options.projections { it.snapshot(Folio::class.java, SnapshotLifecycle.INLINE) }
    }

    private fun of(folio: FolioId) = EventTagQuery().or(folio)

    private fun openFolio(deposit: Int): FolioId = FolioId(UUID.randomUUID()).also { folio ->
        open(null).use { session ->
            session.events.fetchForWritingByTags<FolioBalance>(of(folio)).appendOne(tagged(session, FolioOpened(folio, deposit), folio))
            session.saveChanges()
        }
    }

    private fun stream(id: UUID) = read(null) { it.events.fetchStream(id) }

    @Test
    fun a_boundary_appends_to_the_stream_the_tag_keys() {
        folios()
        val folio = openFolio(100)

        open(null).use { session ->
            val boundary = session.events.fetchForWritingByTags<FolioBalance>(of(folio))
            // Tagged with the folio and with a plain room tag: the folio's tag picks the stream
            boundary.appendOne(tagged(session, FolioCharged(25), folio, RoomNumber(101)))
            boundary.appendOne(tagged(session, FolioSettled(125), folio))
            session.saveChanges()
        }

        val events = stream(folio.value)
        assertEquals(listOf(FolioOpened::class.java, FolioCharged::class.java, FolioSettled::class.java), events.map { it.data().javaClass })
        assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })
        assertEquals(3L, read(null) { it.events.fetchStreamState(folio.value) }!!.version())

        val document = read(null) { it.load(Folio::class.java, folio.value) }!!
        assertEquals(125, document.total)
        assertTrue(document.settled)
    }

    @Test
    fun a_second_decision_over_the_same_tag_fails_the_dcb_check() {
        folios()
        val folio = openFolio(100)

        open(null).use { first ->
            open(null).use { second ->
                val firstBoundary = first.events.fetchForWritingByTags<FolioBalance>(of(folio))
                val secondBoundary = second.events.fetchForWritingByTags<FolioBalance>(of(folio))
                secondBoundary.appendOne(tagged(second, FolioCharged(10), folio))
                second.saveChanges()
                firstBoundary.appendOne(tagged(first, FolioCharged(20), folio))
                assertThrows(DcbConcurrencyException::class.java) { first.saveChanges() }
            }
        }

        assertEquals(2, stream(folio.value).size)
    }

    @Test
    fun a_writer_holding_the_stream_fails_its_own_version_check() {
        folios()
        val folio = openFolio(100)

        open(null).use { holder ->
            val stream = holder.events.fetchForWriting(Folio::class.java, folio.value)
            open(null).use { decider ->
                decider.events.fetchForWritingByTags<FolioBalance>(of(folio)).appendOne(tagged(decider, FolioCharged(5), folio))
                decider.saveChanges()
            }
            stream.appendOne(FolioCharged(7))
            assertThrows(ConcurrencyException::class.java) { holder.saveChanges() }
        }
    }

    @Test
    fun two_stream_identity_values_on_one_event_are_refused() {
        folios()
        val folio = openFolio(100)

        open(null).use { session ->
            val boundary = session.events.fetchForWritingByTags<FolioBalance>(of(folio))
            assertThrows(AmbiguousTagStreamException::class.java) {
                boundary.appendOne(tagged(session, GuestCheckedIn(folio, GuestId(UUID.randomUUID())), folio, GuestId(UUID.randomUUID())))
            }
        }
    }

    @Test
    fun the_primary_stream_identity_wins() {
        folios(primary = true)
        val folio = FolioId(UUID.randomUUID())
        val guest = GuestId(UUID.randomUUID())

        open(null).use { session ->
            session.events.fetchForWritingByTags<FolioBalance>(of(folio)).appendOne(tagged(session, GuestCheckedIn(folio, guest), guest, folio))
            session.saveChanges()
        }

        assertEquals(1, stream(folio.value).size)
        assertEquals(0, stream(guest.value).size)
    }

    // =========== Marten: dcb_diagnostics_across_storage_modes.cs

    private fun enrollments(conjoined: Boolean) = storeOptions { options ->
        options.events {
            if (conjoined) it.tenancyStyle(TenancyStyle.CONJOINED)
            it.addEventTypes(listOf(StudentEnrolled::class.java, StudentDropped::class.java))
            it.registerTagType(StudentId::class.java, "student") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
            it.registerTagType(CourseId::class.java, "course") { tag -> tag.forAggregate(StudentCourseEnrollment::class.java) }
        }
    }

    private fun append(data: Any, tenant: String, vararg tags: Any): Event<*> = open(tenant).use {
        val event = tagged(it, data, *tags)
        it.events.append(UUID.randomUUID(), event)
        it.saveChanges()
        it.events.load(event.id()) as Event<*>
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun an_event_read_with_its_tags_carries_every_tag(conjoined: Boolean) {
        enrollments(conjoined)
        val student = StudentId(UUID.randomUUID())
        val course = CourseId(UUID.randomUUID())
        val stored = append(StudentEnrolled("Alice", "Math"), "acme", student, course)
        val untagged = append(StudentDropped("moved"), "acme")

        read("acme") { session ->
            // Selected by one tag, carries both
            assertEquals(
                setOf(EventTag(StudentId::class.java, student), EventTag(CourseId::class.java, course)),
                session.events.queryByTags(EventTagQuery().or(course), true).single().tags()!!.toSet(),
            )
            // Not asked, not read
            assertNull(session.events.queryByTags(EventTagQuery().or(course), false).single().tags())

            val page = session.events.queryEvents(
                EventQuery.builder().sequenceFloor(stored.sequence()).sequenceCeiling(untagged.sequence()).includeTags(true).pageSize(10).build(),
            )
            assertEquals(2, page.events().single { it.sequence() == stored.sequence() }.tags()!!.size)
            assertEquals(0, page.events().single { it.sequence() == untagged.sequence() }.tags()!!.size)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun a_tag_type_lists_its_values_with_counts_and_pages(conjoined: Boolean) {
        enrollments(conjoined)
        val courses = List(3) { CourseId(UUID.randomUUID()) }
        val first = append(StudentEnrolled("A", "x"), "acme", courses[0])
        val last = append(StudentEnrolled("B", "x"), "acme", courses[0])
        append(StudentEnrolled("C", "x"), "acme", courses[1])
        append(StudentEnrolled("D", "x"), "acme", courses[2])
        // Another tenant's events count only when there are no tenants to tell apart
        append(StudentEnrolled("E", "x"), "globex", courses[2])

        val all = store.advanced.fetchTagValues(TagValueQuery.builder("course").tenantId("acme").pageSize(2).build())
        assertEquals(2, all.values().size)
        assertNotNull(all.nextAfter())
        val rest = store.advanced.fetchTagValues(TagValueQuery.builder("CourseId").tenantId("acme").pageSize(2).after(all.nextAfter()).build())
        assertEquals(1, rest.values().size)
        assertNull(rest.nextAfter())

        val listed = all.values() + rest.values()
        assertEquals(courses.map { it.value.toString() }.toSet(), listed.map { it.value() }.toSet())
        assertEquals(TagValueSummary(courses[0].value.toString(), 2, first.sequence(), last.sequence()), listed.single { it.value() == courses[0].value.toString() })
        assertEquals(if (conjoined) 1L else 2L, listed.single { it.value() == courses[2].value.toString() }.eventCount())

        val prefix = courses[1].value.toString().take(6).uppercase()
        assertTrue(courses[1].value.toString() in valuesOf(store.advanced.fetchTagValues(TagValueQuery.builder("course").tenantId("acme").prefix(prefix).build())))
    }

    // =========== the JVM's own

    /** Marten sends one command too. The listing is the first use of the event storage like any other read. */
    @Test
    fun a_listing_is_one_round_trip_and_leaves_archived_events_out() {
        enrollments(conjoined = false)
        assertEquals(TagValuePage.empty(), store.advanced.fetchTagValues(TagValueQuery.of("student")))
        val students = List(2) { StudentId(UUID.randomUUID()) }.sortedBy { it.value.toString() }
        val events = students.map { append(StudentEnrolled("A", "x"), "acme", it) }

        assertEquals(1, WireCounter.roundTripsOf { store.advanced.fetchTagValues(TagValueQuery.of("student")) })

        rows.update("mt_events", "is_archived = true", "where seq_id = ?", events[0].sequence())
        assertEquals(listOf(students[1].value.toString()), valuesOf(store.advanced.fetchTagValues(TagValueQuery.of("student"))))
    }

    /** Numbers are listed as numbers and not as text, and a position that is no value of the type is the server's refusal. */
    @Test
    fun values_are_ordered_in_the_type_of_the_tag() {
        folios()
        open(null).use { session ->
            for (room in listOf(101, 9, -3, 20)) session.events.append(UUID.randomUUID(), tagged(session, FolioCharged(1), RoomNumber(room)))
            session.saveChanges()
        }
        assertEquals(listOf("-3", "9", "20", "101"), valuesOf(store.advanced.fetchTagValues(TagValueQuery.of("room"))))
        assertEquals(listOf("20", "101"), valuesOf(store.advanced.fetchTagValues(TagValueQuery.builder("room").after("9").build())))
        assertEquals(listOf("101"), valuesOf(store.advanced.fetchTagValues(TagValueQuery.builder("room").prefix("1").pageSize(Int.MAX_VALUE).build())))
        val refused = assertThrows(SQLException::class.java) { store.advanced.fetchTagValues(TagValueQuery.builder("room").after("ground").build()) }
        assertEquals("22P02", refused.sqlState)
    }

    @Test
    fun a_store_with_no_event_tables_has_no_values_and_one_with_no_tag_types_no_tag() {
        enrollments(conjoined = false)
        val untouched: DocumentStore = storeOptions { options ->
            options.autoCreate(AutoCreate.NONE)
            options.events { it.registerTagType(StudentId::class.java, "student") }
        }
        assertEquals(TagValuePage.empty(), untouched.advanced.fetchTagValues(TagValueQuery.of("student")))

        storeOptions { }
        assertThrows(IllegalArgumentException::class.java) { store.advanced.fetchTagValues(TagValueQuery.of("student")) }
    }

    private companion object {
        const val GERMANY = "de-DE"
        const val SAUDI_ARABIA = "ar-SA-u-ca-islamic-umalqura-nu-arab"
        const val THAILAND = "th-TH-u-ca-buddhist-nu-thai"
    }
}

class EventTagValueTests : EventTagValueTestsBase("events_tag_values", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventTagValueTests : EventTagValueTestsBase("events_tag_values_quick", EventAppendMode.QUICK)

/** Connections that read a date day first. Marten's test takes `SQL,DMY`; pgJDBC closes a connection whose `DateStyle` is not ISO. */
private class DayFirstSessions(private val source: DataSource) : DataSource by source {
    override fun getConnection(): Connection = source.connection.also { connection ->
        connection.createStatement().use { it.execute("set datestyle = 'ISO, DMY'") }
    }
}

/** Marten's `date_only_tags.nothing_depends_on_the_session_date_style`, in the schema `events_tag_date_style`. */
class EventTagDateStyleTests : OneOffConfigurationsContext("events_tag_date_style") {
    private val dayFirst = DayFirstSessions(TestDataSource())

    override fun dataSource(): DataSource = dayFirst

    @Test
    fun nothing_depends_on_the_session_date_style() {
        storeOptions { it.events { events -> events.addEventType(DayRoomBooked::class.java).registerTagType(BookingDay::class.java, "booking_day") } }
        val day = BookingDay(LocalDate.of(2031, 7, 4))
        fun book(guest: String) = store.lightweightSession().use {
            it.events.startStream(UUID.randomUUID(), DayRoomBooked(guest, day))
            it.saveChanges()
        }
        book("Ivan")

        store.lightweightSession().use { reader ->
            assertEquals(listOf(EventTag(BookingDay::class.java, day)), reader.events.queryByTags(EventTagQuery().or(day), true).single().tags())
            val boundary = reader.events.fetchForWritingByTags<BookingDayLoad>(EventTagQuery().or(day))
            assertEquals(1, boundary.aggregate()!!.bookings)
            book("Judy")
            boundary.appendOne(DayRoomBooked("Ken", day))
            assertThrows(DcbConcurrencyException::class.java) { reader.saveChanges() }
        }

        assertEquals(listOf("2031-07-04"), store.advanced.fetchTagValues(TagValueQuery.builder("BookingDay").prefix("2031-07").build()).values().map { it.value() })
    }
}
