package net.jasperfx.marten.events

import net.jasperfx.events.DcbTag
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventTag
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

data class TeamId(val value: UUID)
data class SeasonCode(val value: String)
data class MatchPlayed(val home: TeamId, val away: TeamId, val venue: String)
data class MatchNoted(val note: String)

data class IntTagId(val value: Int)
data class LongTagId(val value: Long)
data class ShortTagId(val value: Short)
data class DayTagId(val value: LocalDate)

data class EnrollmentStudentId(val value: UUID)
data class EnrollmentCourseId(val value: UUID)
data class EnrollmentUnregisteredId(val value: UUID)
data class StudentEnrolledInCourse(@DcbTag val student: EnrollmentStudentId, @DcbTag val course: EnrollmentCourseId, val note: String)

data class GroupId(val value: UUID)
data class GroupCreated(val id: GroupId, val name: String)
class TaggedGroup {
    var id: GroupId? = null
    var name: String = ""

    companion object {
        @JvmStatic fun create(e: GroupCreated): TaggedGroup = TaggedGroup().also { it.id = e.id; it.name = e.name }
    }
}

/**
 * What a save writes for the tags of its events (#51): the tag tables, the versions of `mt_dcb_tag_version`, and what
 * deleting a stream takes with it, under each append mode, in `events_tag_storage` and `events_tag_storage_quick`.
 *
 * Marten's tests ported here, by their names (Marten 10.7.0, `src/EventSourcingTests/Dcb`):
 *
 * - `dcb_multiple_tags_of_one_type_tests.cs`: 2 of 2.
 * - `Bug_5265_multiple_tags_of_one_type.cs`: 3 of 4 (the fourth is `hstore`'s).
 * - `Bug_5569_quick_append_sends_stale_pooled_tag_values.cs`: both, without the dirtied array pool, which .NET shares
 *   between every library in a process and the JVM's command builder does not.
 * - `Bug_5896_tag_writes_do_not_scan_mt_events.cs`: the two of the tag tables.
 * - `dcb_tag_members_across_storage_modes.cs`: 2 of 3 (the third is a bulk insert of events).
 * - `hstore_tag_value_types_tests.cs`: every value type, on the tag tables.
 * - `Bug_6342_tag_values_do_not_change_with_the_culture.cs`: with the JVM's default locale.
 * - `Bug_6078_operations_move_dcb_tag_versions.cs` and `deleting_tagged_events.cs`: the deletions through the cleaner
 *   that need no boundary.
 */
abstract class EventTagStorageTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun teams(conjoined: Boolean = false, scope: DcbConflictScope = DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE): DocumentStore = storeOptions { options ->
        options.events {
            if (conjoined) it.tenancyStyle(TenancyStyle.CONJOINED)
            it.dcbConflictScope(scope)
            it.addEventTypes(listOf(MatchPlayed::class.java, MatchNoted::class.java))
            it.registerTagType(TeamId::class.java, "team").registerTagType(SeasonCode::class.java, "season")
        }
    }

    private fun tagged(session: DocumentSession, data: Any, vararg tags: Any) = session.events.buildEvent(data).withTags(tags.asList())

    private fun eventsTaggedWith(tag: Any, tenant: String? = null): List<EventEnvelope<*>> =
        (if (tenant == null) store.querySession() else store.querySession(tenant)).use { it.events.queryByTags(EventTagQuery().or(tag)) }

    private fun version(table: String, value: Any, tenant: String = "*DEFAULT*"): Long? =
        rows.select("version", "mt_dcb_tag_version", "where tag_table = ? and tag_value = ? and tenant_id = ?", table, value.toString(), tenant).singleOrNull()?.get(0) as Long?

    // =========== Marten: dcb_multiple_tags_of_one_type_tests.cs

    @Test
    fun append_stores_every_tag_of_one_type() {
        teams()
        val streamId = UUID.randomUUID()
        val home = TeamId(UUID.randomUUID())
        val away = TeamId(UUID.randomUUID())
        session.events.startStream(streamId, MatchNoted("scheduled"))
        session.saveChanges()

        session.events.append(streamId, tagged(session, MatchPlayed(home, away, "Home"), home, away))
        session.saveChanges()

        assertEquals(1, eventsTaggedWith(home).size)
        assertEquals(1, eventsTaggedWith(away).size)
    }

    @Test
    fun start_stream_stores_every_tag_of_one_type() {
        teams()
        val home = TeamId(UUID.randomUUID())
        val away = TeamId(UUID.randomUUID())

        session.events.startStream(UUID.randomUUID(), tagged(session, MatchPlayed(home, away, "Home"), home, away))
        session.saveChanges()

        assertEquals(1, eventsTaggedWith(home).size)
        assertEquals(1, eventsTaggedWith(away).size)
    }

    // =========== Marten: Bug_5265_multiple_tags_of_one_type.cs

    @Test
    fun append_stores_three_tags_of_one_type_alongside_another_type() {
        teams()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, MatchNoted("scheduled"))
        session.saveChanges()

        // Three of one type plus one of another: the first of each type is per type, not per event
        val home = TeamId(UUID.randomUUID())
        val away = TeamId(UUID.randomUUID())
        val neutral = TeamId(UUID.randomUUID())
        val season = SeasonCode("2026")
        session.events.append(streamId, tagged(session, MatchPlayed(home, away, "Neutral ground"), home, away, neutral, season))
        session.saveChanges()

        for (tag in listOf(home, away, neutral, season)) assertEquals(1, eventsTaggedWith(tag).size, tag.toString())
    }

    @Test
    fun the_same_tag_value_twice_on_one_event_stores_one_row() {
        teams()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, MatchNoted("scheduled"))
        session.saveChanges()

        val team = TeamId(UUID.randomUUID())
        session.events.append(streamId, tagged(session, MatchPlayed(team, team, "Home"), team, team))
        session.saveChanges()

        assertEquals(1, eventsTaggedWith(team).size)
        assertEquals(1L, rows.count("mt_event_tag_team"))
    }

    @Test
    fun multiple_events_in_one_append_each_keep_their_tags() {
        teams()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, MatchNoted("scheduled"))
        session.saveChanges()

        val ids = List(4) { TeamId(UUID.randomUUID()) }
        session.events.append(
            streamId,
            tagged(session, MatchPlayed(ids[0], ids[1], "One"), ids[0], ids[1]),
            tagged(session, MatchPlayed(ids[2], ids[3], "Two"), ids[2], ids[3]),
        )
        session.saveChanges()

        assertEquals(
            listOf("One", "One", "Two", "Two"),
            ids.map { (eventsTaggedWith(it).single().data() as MatchPlayed).venue },
        )
    }

    // =========== Marten: Bug_5569_quick_append_sends_stale_pooled_tag_values.cs

    @Test
    fun untagged_append_succeeds_with_an_explicitly_registered_tag_type() {
        teams()
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(streamId, tagged(it, MatchNoted("first"), TeamId(UUID.randomUUID()))); it.saveChanges() }

        session.events.append(streamId, MatchNoted("second"))
        session.saveChanges()

        assertEquals(2, session.events.fetchStream(streamId).size)
        assertEquals(1L, rows.count("mt_event_tag_team"), "the untagged event took nothing from the tagged one")
    }

    @Test
    fun untagged_append_succeeds_with_a_tag_type_auto_discovered_from_a_projection() {
        storeOptions { options ->
            options.events { it.addEventTypes(listOf(MatchNoted::class.java, GroupCreated::class.java)) }
            options.projections { it.snapshot(TaggedGroup::class.java, SnapshotLifecycle.INLINE) }
        }
        assertEquals(listOf<Class<*>>(GroupId::class.java), store.events.registry.tagTypes().map { it.tagType() })

        val streamId = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(streamId, MatchNoted("first")); it.saveChanges() }
        session.events.append(streamId, MatchNoted("second"))
        session.saveChanges()

        assertEquals(2, session.events.fetchStream(streamId).size)
        assertEquals(0L, rows.count("mt_event_tag_group_id"))
    }

    // =========== Marten: Bug_5896_tag_writes_do_not_scan_mt_events.cs

    private fun tagInserts() = sql.statements().flatMap { it.split(";") }.filter { it.trimStart().startsWith("insert into") && it.contains("mt_event_tag_") }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun the_per_event_start_stream_route_finds_its_row_through_the_stream(conjoined: Boolean) {
        teams(conjoined)
        val team = TeamId(UUID.randomUUID())
        store.lightweightSession("tenant-a").use {
            it.events.startStream(UUID.randomUUID(), tagged(it, MatchNoted("started"), team))
            it.saveChanges()
        }

        // Only the Quick mode inserts a start's events one by one; the other sends their tags with the function
        val writes = tagInserts()
        assertEquals(quick, writes.isNotEmpty())
        assertTrue(writes.all { it.contains("e.stream_id = ") }, writes.toString())
        assertEquals("started", (eventsTaggedWith(team, "tenant-a").single().data() as MatchNoted).note)
    }

    @Test
    fun surplus_tags_of_one_type_find_their_row_through_the_stream() {
        teams()
        val first = TeamId(UUID.randomUUID())
        val second = TeamId(UUID.randomUUID())
        session.events.append(UUID.randomUUID(), tagged(session, MatchNoted("both"), first, second))
        session.saveChanges()

        val writes = tagInserts()
        assertEquals(1, writes.size, writes.toString())
        assertTrue(writes.single().contains("e.stream_id = "))
        for (team in listOf(first, second)) assertEquals(1, eventsTaggedWith(team).size)
    }

    // =========== Marten: dcb_tag_members_across_storage_modes.cs

    private fun enrollments() = storeOptions { options ->
        options.events {
            it.registerTagType(EnrollmentStudentId::class.java, "enr_student").registerTagType(EnrollmentCourseId::class.java, "enr_course")
        }
    }

    @Test
    fun dcb_tag_members_tag_an_ordinary_append() {
        enrollments()
        val student = EnrollmentStudentId(UUID.randomUUID())
        val course = EnrollmentCourseId(UUID.randomUUID())

        session.events.startStream(UUID.randomUUID(), StudentEnrolledInCourse(student, course, "first"))
        session.saveChanges()

        assertEquals(1, session.events.queryByTags(EventTagQuery().or(student)).size)
        assertEquals(1, session.events.queryByTags(EventTagQuery().or(course)).size)
    }

    @Test
    fun an_explicit_tag_of_an_unregistered_type_is_refused_rather_than_dropped() {
        enrollments()
        val event = tagged(session, MatchNoted("tagged by hand"), EnrollmentUnregisteredId(UUID.randomUUID()))

        val e = assertThrows(IllegalStateException::class.java) { session.events.startStream(UUID.randomUUID(), event) }
        assertTrue(e.message!!.contains("EnrollmentUnregisteredId"), e.message)
        assertTrue(e.message!!.contains("registerTagType"), e.message)
    }

    // =========== Marten: hstore_tag_value_types_tests.cs and Bug_6342_tag_values_do_not_change_with_the_culture.cs

    private fun everyValueType() = storeOptions { options ->
        options.events {
            it.addEventType(MatchNoted::class.java)
            it.registerTagType(TeamId::class.java, "guid_tag").registerTagType(SeasonCode::class.java, "string_tag")
                .registerTagType(IntTagId::class.java, "int_tag").registerTagType(LongTagId::class.java, "long_tag")
                .registerTagType(ShortTagId::class.java, "short_tag").registerTagType(DayTagId::class.java, "day_tag")
        }
    }

    private val everyTag: List<Any> = listOf(
        TeamId(UUID.fromString("0f08faed-2625-4c05-9a1e-642ffc17fc00")), SeasonCode("Case-Sensitive"),
        IntTagId(-42), LongTagId(-42_000_000_000L), ShortTagId(-42), DayTagId(LocalDate.of(2026, 2, 3)),
    )

    @ParameterizedTest
    @ValueSource(strings = ["", "ar-EG-u-nu-arab", "th-TH-u-ca-buddhist-nu-thai", "sv-SE"])
    fun a_tag_of_every_value_type_round_trips_whatever_the_locale(writtenUnder: String) {
        val before = Locale.getDefault()
        try {
            everyValueType()
            Locale.setDefault(Locale.forLanguageTag(writtenUnder))
            session.events.append(UUID.randomUUID(), tagged(session, MatchNoted("e1"), *everyTag.toTypedArray()))
            session.events.startStream(UUID.randomUUID(), tagged(session, MatchNoted("e2"), *everyTag.toTypedArray()))
            session.saveChanges()
            for (readUnder in listOf("", writtenUnder)) {
                Locale.setDefault(Locale.forLanguageTag(readUnder))
                store.querySession().use { query ->
                    for (tag in everyTag) {
                        assertEquals(2, query.events.queryByTags(EventTagQuery().or(tag)).size, "$tag under '$readUnder'")
                        assertTrue(query.events.eventsExist(EventTagQuery().or(tag)), "$tag under '$readUnder'")
                    }
                    val read = query.events.queryByTags(EventTagQuery().or(everyTag[0]), true)
                    for (event in read) assertEquals(everyTag.map { EventTag(it.javaClass, it) }, event.tags())
                }
            }
        } finally {
            Locale.setDefault(before)
        }
        assertEquals(
            listOf("0f08faed-2625-4c05-9a1e-642ffc17fc00", "Case-Sensitive", "-42", "-42000000000", "-42", "2026-02-03"),
            listOf("guid", "string", "int", "long", "short", "day").map { rows.select("value::text", "mt_event_tag_${it}_tag", "limit 1")[0][0] },
        )
    }

    @Test
    fun string_tag_preserves_case_sensitivity() {
        everyValueType()
        session.events.append(UUID.randomUUID(), tagged(session, MatchNoted("e1"), SeasonCode("Case")))
        session.saveChanges()

        assertEquals(1, eventsTaggedWith(SeasonCode("Case")).size)
        assertEquals(0, eventsTaggedWith(SeasonCode("case")).size)
        assertFalse(session.events.eventsExist(EventTagQuery().or(SeasonCode("CASE"))))
    }

    @Test
    fun events_exist_across_tag_types() {
        everyValueType()
        session.events.append(UUID.randomUUID(), tagged(session, MatchNoted("e1"), IntTagId(7)))
        session.saveChanges()

        assertTrue(session.events.eventsExist(EventTagQuery().or(SeasonCode("nobody")).or(IntTagId(7))))
        assertFalse(session.events.eventsExist(EventTagQuery().or(SeasonCode("nobody")).or(IntTagId(8))))
    }

    // =========== The rows, and what a save costs

    @Test
    fun a_save_moves_the_version_of_each_value_and_of_each_value_with_its_event_type() {
        teams()
        val team = TeamId(UUID.randomUUID())
        session.events.append(UUID.randomUUID(), tagged(session, MatchNoted("one"), team, SeasonCode("2026")), MatchNoted("untagged"))
        session.saveChanges()

        assertEquals(4L, rows.count("mt_dcb_tag_version"))
        val first = version("team", team.value)!!
        assertTrue(first >= 1_000_000_000_000_000L, "every version comes from the sequence")
        val typed = version("team:match_noted", team.value)!!
        assertNotNull(version("season", "2026"))
        assertNotNull(version("season:match_noted", "2026"))

        session.events.append(UUID.randomUUID(), tagged(session, MatchPlayed(team, team, "Home"), team))
        session.saveChanges()

        assertTrue(version("team", team.value)!! > first)
        assertEquals(typed, version("team:match_noted", team.value), "an event of another type leaves it")
        assertNotNull(version("team:match_played", team.value))
    }

    @Test
    fun a_store_that_checks_values_alone_writes_no_version_for_an_event_type() {
        teams(scope = DcbConflictScope.TAG_VALUE)
        val team = TeamId(UUID.randomUUID())
        session.events.append(UUID.randomUUID(), tagged(session, MatchNoted("one"), team))
        session.saveChanges()

        assertEquals(1L, rows.count("mt_dcb_tag_version"))
        assertNotNull(version("team", team.value))
    }

    @Test
    fun a_tagged_save_is_one_round_trip() {
        teams()
        store.storage.applyAllConfiguredChangesToDatabase()
        val home = TeamId(UUID.randomUUID())
        val away = TeamId(UUID.randomUUID())

        store.lightweightSession().use { plain ->
            plain.events.append(UUID.randomUUID(), MatchNoted("untagged"))
            val untagged = WireCounter.roundTripsOf { plain.saveChanges() }

            plain.events.append(UUID.randomUUID(), tagged(plain, MatchPlayed(home, away, "Home"), home, away, SeasonCode("2026")))
            plain.events.startStream(UUID.randomUUID(), tagged(plain, MatchNoted("started"), home, away))
            assertEquals(untagged, WireCounter.roundTripsOf { plain.saveChanges() }, "tags add no round trip")
        }
    }

    @Test
    fun a_failed_save_leaves_no_tag_and_no_version() {
        teams()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, MatchNoted("one"))
        session.saveChanges()

        val team = TeamId(UUID.randomUUID())
        store.lightweightSession().use { other ->
            other.events.startStream(streamId, tagged(other, MatchNoted("collides"), team))
            assertThrows(Exception::class.java) { other.saveChanges() }
        }

        assertEquals(0L, rows.count("mt_event_tag_team"))
        assertEquals(0L, rows.count("mt_dcb_tag_version"))
    }

    @Test
    fun tags_work_with_string_stream_keys() {
        storeOptions { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING).registerTagType(TeamId::class.java, "team") }
        }
        val first = TeamId(UUID.randomUUID())
        val second = TeamId(UUID.randomUUID())
        session.events.startStream("one", tagged(session, MatchNoted("started"), first, second))
        session.events.append("two", tagged(session, MatchNoted("appended"), first, second))
        session.saveChanges()

        assertEquals(listOf("one", "two"), eventsTaggedWith(first).map { it.streamKey() })
        assertEquals(listOf("one", "two"), eventsTaggedWith(second).map { it.streamKey() })

        store.advanced.clean.deleteSingleEventStream("one")
        assertEquals(listOf("two"), eventsTaggedWith(first).map { it.streamKey() })
    }

    @Test
    fun one_tag_value_in_two_tenants_is_two_boundaries() {
        teams(conjoined = true)
        val team = TeamId(UUID.randomUUID())
        val streamId = UUID.randomUUID()
        store.lightweightSession("one").use { one ->
            one.events.append(streamId, tagged(one, MatchNoted("first"), team))
            one.forTenant("two").events.append(streamId, tagged(one, MatchNoted("second"), team))
            one.saveChanges()
        }

        assertEquals("first", (eventsTaggedWith(team, "one").single().data() as MatchNoted).note)
        assertEquals("second", (eventsTaggedWith(team, "two").single().data() as MatchNoted).note)
        assertEquals(0, eventsTaggedWith(team, "three").size)
        assertEquals(listOf<Any?>("one", "two"), rows.select("tenant_id", "mt_event_tag_team", "order by tenant_id").map { it[0] })
        assertNotNull(version("team", team.value, "one"))
        assertNotNull(version("team", team.value, "two"))
    }

    /**
     * Every tag of an event made through `forTenant` is that tenant's, whether the append function writes it or a
     * statement behind it, for an append and for a start, and so are the versions the save moves. Marten 10.7.0 loses
     * the ones it writes behind the function (JasperFx/marten#6486) and moves another tenant's versions (#6484).
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun every_tag_of_an_event_of_another_tenant_is_that_tenants(started: Boolean) {
        teams(conjoined = true)
        val tags = List(3) { TeamId(UUID.randomUUID()) }
        store.lightweightSession().use { outer ->
            val red = outer.forTenant("red").events
            val event = red.buildEvent(MatchNoted("red")).withTags(tags + SeasonCode("2027"))
            if (started) red.startStream(UUID.randomUUID(), event) else red.append(UUID.randomUUID(), event)
            outer.saveChanges()
        }

        for (tag in tags) assertEquals(1, eventsTaggedWith(tag, "red").size)
        assertEquals(List(3) { listOf<Any?>("red") }, rows.select("tenant_id", "mt_event_tag_team"))
        assertEquals(listOf(listOf<Any?>("red")), rows.select("distinct tenant_id", "mt_dcb_tag_version"))
        assertEquals(8, rows.select("version", "mt_dcb_tag_version").size)
    }

    // =========== Marten: deleting_tagged_events.cs and Bug_6078_operations_move_dcb_tag_versions.cs

    @Test
    fun deleting_a_single_tagged_stream_through_the_cleaner() {
        teams()
        val doomed = UUID.randomUUID()
        val kept = UUID.randomUUID()
        val team = TeamId(UUID.randomUUID())
        session.events.startStream(doomed, tagged(session, MatchNoted("doomed"), team), tagged(session, MatchNoted("again"), team))
        session.events.startStream(kept, tagged(session, MatchNoted("kept"), team))
        session.saveChanges()

        store.advanced.clean.deleteSingleEventStream(doomed)

        assertEquals(1L, rows.count("mt_event_tag_team"))
        store.querySession().use {
            assertEquals(0, it.events.fetchStream(doomed).size)
            assertEquals(1, it.events.fetchStream(kept).size)
        }
    }

    // Marten: Bug_6078_operations_move_dcb_tag_versions.deleting_a_stream_without_a_tenant_deletes_it_in_every_tenant
    @Test
    fun deleting_a_stream_without_a_tenant_deletes_it_in_every_tenant() {
        teams(conjoined = true)
        val streamId = UUID.randomUUID()
        val team = TeamId(UUID.randomUUID())
        for (tenant in listOf("red", "blue")) {
            store.lightweightSession(tenant).use {
                it.events.startStream(streamId, tagged(it, MatchNoted("one"), team))
                it.saveChanges()
            }
        }

        store.advanced.clean.deleteSingleEventStream(streamId)

        for (table in listOf("mt_event_tag_team", "mt_streams", "mt_events")) assertEquals(emptyList<Any?>(), rows.select("1", table), table)
    }

    @Test
    fun deleting_a_single_tagged_stream_of_one_tenant_through_the_cleaner() {
        teams(conjoined = true)
        val streamId = UUID.randomUUID()
        val team = TeamId(UUID.randomUUID())
        for (tenant in listOf("one", "two")) {
            store.lightweightSession(tenant).use {
                it.events.startStream(streamId, tagged(it, MatchNoted(tenant), team), tagged(it, MatchNoted(tenant), team))
                it.saveChanges()
            }
        }

        store.advanced.clean.deleteSingleEventStream(streamId, "one")

        assertEquals(listOf<Any?>("two", "two"), rows.select("tenant_id", "mt_event_tag_team").map { it[0] })
        assertNull(version("team", team.value, "one"))
        assertNotNull(version("team", team.value, "two"))
        assertEquals(2, store.querySession("two").use { it.events.fetchStream(streamId).size })
    }

    @Test
    fun deleting_a_stream_takes_the_rows_of_tags_no_other_stream_carries() {
        teams()
        val mine = TeamId(UUID.randomUUID())
        val shared = SeasonCode("shared")
        val doomed = UUID.randomUUID()
        val survivor = UUID.randomUUID()
        session.events.startStream(doomed, tagged(session, MatchNoted("one"), mine, shared), tagged(session, MatchPlayed(mine, mine, "x"), shared))
        session.events.startStream(survivor, tagged(session, MatchNoted("one"), shared))
        session.saveChanges()
        val before = version("season", "shared")!!
        val typedBefore = version("season:match_noted", "shared")!!

        store.advanced.clean.deleteSingleEventStream(doomed)

        assertNull(version("team", mine.value))
        assertNull(version("team:match_noted", mine.value))
        assertNull(version("season:match_played", "shared"), "no event of that type carries it any more")
        assertTrue(version("season", "shared")!! > before, "what a boundary read is gone, so the version moves")
        assertTrue(version("season:match_noted", "shared")!! > typedBefore)

        store.querySession().use {
            assertNull(it.events.fetchStreamState(doomed))
            assertEquals(1, it.events.fetchStream(survivor).size)
        }
    }
}

class EventTagStorageTests : EventTagStorageTestsBase("events_tag_storage", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventTagStorageTests : EventTagStorageTestsBase("events_tag_storage_quick", EventAppendMode.QUICK)
