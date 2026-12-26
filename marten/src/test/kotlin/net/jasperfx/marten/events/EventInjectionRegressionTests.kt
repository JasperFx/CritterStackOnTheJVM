package net.jasperfx.marten.events

import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventQuery
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.ProjectionLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

/** What a boundary folds the matches to. */
@Aggregate
class MatchTally {
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: MatchNoted) { count++ }
}

/**
 * Issue #1 for the event store (#43): a stream key, a tenant id, an event type name, a header's name and every
 * metadata value is stored data, and stored data is untrusted. Each reaches the database as a bound value, comes back
 * as it was handed over, and leaves the tables where they were.
 *
 * Marten has no test of this kind for events; these are the JVM's own. Guid stream ids cannot carry text.
 */
class EventInjectionRegressionTests : OneOffConfigurationsContext("events_injection") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    /** Text an interpolated statement, a quoted literal or a JSON path would trip over. */
    private val hostile = listOf(
        "k'; drop table mt_events; --",
        "\"quoted\" and 'single' and `backtick`",
        "back\\slash \\' and \\\" and a trailing \\",
        "dollar \$\$ quote \$tag\$ body \$tag\$",
        "question ? and ?? marks, :name and \$1",
        "comment /* opened, -- dashed and */ closed",
        "semi; select pg_sleep(10); commit;",
        "unicode \u00e9 \u4e2d\u6587 \uD83D\uDE00, a line\nbreak and a\ttab",
        "percent % underscore _ {brace} [bracket] ,comma\"} and \\u0027",
    )

    private fun assertTablesIntact() {
        assertNotNull(rows.columnType("mt_events", "seq_id"))
        assertNotNull(rows.columnType("mt_streams", "version"))
    }

    @Test
    fun a_stream_key_is_a_value_on_every_call_that_takes_one() {
        storeOptions { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) }.projections { p -> p.add(KeyedPartyProjection(), ProjectionLifecycle.LIVE) } }

        for (key in hostile) {
            store.lightweightSession().use { s ->
                s.events.startStream(KeyedParty::class.java, key, MembersJoined(1, "Bree", listOf("Strider")))
                s.saveChanges()
                s.events.append(key, MembersJoined(2, "Weathertop", listOf("Frodo")))
                s.saveChanges()
                s.events.appendExpectingVersion(key, 3, MembersDeparted(listOf("Frodo")))
                s.saveChanges()
                s.events.appendOptimistic(key, AEvent())
                s.saveChanges()
                s.events.appendExclusive(key, BEvent())
                s.saveChanges()

                val handle = s.events.fetchForWriting(KeyedParty::class.java, key)
                assertEquals(5L, handle.currentVersion())
                assertEquals(listOf("Strider", "Frodo"), handle.aggregate()!!.members)
                handle.appendOne(CEvent())
                s.saveChanges()

                val exclusive = s.events.fetchForExclusiveWriting(KeyedParty::class.java, key)
                exclusive.appendOne(DEvent())
                s.saveChanges()
            }

            store.querySession().use { q ->
                val events = q.events.fetchStream(key)
                assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L), events.map { it.version() })
                assertEquals(setOf(key), events.map { it.streamKey() }.toSet())
                assertEquals(listOf("Strider", "Frodo"), q.events.aggregateStream(KeyedParty::class.java, key)!!.members)
            }
            assertEquals(listOf<Any?>(key), rows.select("id", "mt_streams", "where id = ?", key).map { it[0] }, "the key is stored as it was given")
            assertEquals(7L, rows.select("count(*)", "mt_events", "where stream_id = ?", key)[0][0])
        }

        assertEquals(hostile.size.toLong(), rows.count("mt_streams"), "one stream for each key, and no other")
        assertTablesIntact()
    }

    @Test
    fun an_event_type_name_is_a_value() {
        val types = listOf(
            AEvent::class.java, BEvent::class.java, CEvent::class.java, DEvent::class.java, EEvent::class.java,
            QuestStarted::class.java, MembersJoined::class.java, MembersDeparted::class.java, IssueCreated::class.java,
        )
        val configure: (StoreOptions.Builder) -> Unit = { it.events { e -> types.forEachIndexed { i, type -> e.mapEventType(type, hostile[i]) } } }
        storeOptions(configure)

        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, types.map { it.getDeclaredConstructor().newInstance() })
        session.saveChanges()

        assertEquals(hostile, rows.select("type", "mt_events", "where stream_id = ? order by version", streamId).map { it[0] })
        assertEquals(types, session.events.fetchStream(streamId).map { it.data().javaClass })

        // a store that never appended finds each type by its name alone
        assertEquals(types.size, rows.update("mt_events", "mt_dotnet_type = null", "where stream_id = ?", streamId))
        val reader = separateStore { configure(it) }
        val read = reader.querySession().use { it.events.fetchStream(streamId) }
        assertEquals(types, read.map { it.data().javaClass })
        assertEquals(hostile, read.map { it.eventTypeName() })
        assertTablesIntact()
    }

    @Test
    fun a_header_name_and_every_metadata_value_is_a_value() {
        storeOptions { it.events { e -> e.enableAllMetadata() } }

        for (text in hostile) {
            val streamId = UUID.randomUUID()
            store.lightweightSession().use { s ->
                s.correlationId = text
                s.causationId = text
                s.lastModifiedBy = text
                s.setHeader(text, text)
                s.events.startStream(
                    streamId,
                    AEvent(),
                    Event.of(BEvent()).correlationId("own $text").causationId("own $text").userName("own $text").withHeader("own $text", "own $text"),
                )
                s.saveChanges()
            }

            val events = store.querySession().use { it.events.fetchStream(streamId) }
            assertEquals(text, events[0].correlationId())
            assertEquals(text, events[0].causationId())
            assertEquals(text, events[0].userName())
            assertEquals(mapOf<String, Any?>(text to text), events[0].headers())
            assertEquals("own $text", events[1].correlationId())
            assertEquals("own $text", events[1].causationId())
            assertEquals("own $text", events[1].userName())
            assertEquals(mapOf<String, Any?>("own $text" to "own $text", text to text), events[1].headers())

            val stored = rows.select("correlation_id, causation_id, user_name, headers ->> ?", "mt_events", "where stream_id = ? and version = 1", text, streamId).single()
            assertEquals(listOf<Any?>(text, text, text, text), stored, "the row holds the text as it was given, the header under its own name")
        }
        assertEquals(hostile.size * 2L, rows.count("mt_events"))
        assertTablesIntact()
    }

    @Test
    fun a_tenant_id_is_a_value() {
        for (tenant in hostile) {
            val streamId = UUID.randomUUID()
            store.lightweightSession(tenant).use { s ->
                s.events.startStream(streamId, QuestStarted("Tenant"))
                s.saveChanges()
                s.events.append(streamId, MembersJoined(1, "Bree", listOf("Strider")))
                s.saveChanges()
                assertEquals(setOf(tenant), s.events.fetchStream(streamId).map { it.tenantId() }.toSet())
            }
            assertEquals(listOf<Any?>(tenant, tenant), rows.select("tenant_id", "mt_events", "where stream_id = ? order by version", streamId).map { it[0] })
            assertEquals(tenant, rows.streamRow(streamId)!![2])
        }
        assertEquals(hostile.size.toLong(), rows.count("mt_streams"))
        assertTablesIntact()
    }

    /**
     * A tag's value (#51), on each path it takes: the append function's parameter, the insert of a second tag of one
     * type, the version rows, every read by tags, the tag filter of an event query, a boundary's fetch, its check and
     * the read of what moved it, the listing of a tag's values, and the deletion of the stream.
     * The tenant and the event's type name go with it into the same statements.
     */
    @ParameterizedTest
    @EnumSource(value = EventAppendMode::class, names = ["RICH"], mode = EnumSource.Mode.EXCLUDE)
    fun a_tag_value_is_a_value(mode: EventAppendMode) {
        storeOptions { options ->
            options.events { events ->
                events.appendMode(mode).tenancyStyle(TenancyStyle.CONJOINED).registerTagType(SeasonCode::class.java, "season")
                events.mapEventType(MatchNoted::class.java, hostile[0])
            }
        }

        for (text in hostile) {
            val streamId = UUID.randomUUID()
            val tags = setOf(SeasonCode(text), SeasonCode("again $text"))
            store.lightweightSession(text).use { s ->
                s.events.append(streamId, s.events.buildEvent(MatchNoted(text)).withTags(tags))
                s.saveChanges()
            }
            store.querySession(text).use { q ->
                for (tag in tags) {
                    val query = EventTagQuery().or(MatchNoted::class.java, tag)
                    assertEquals(tags, q.events.queryByTags(query, true).single().tags().map { it.value() }.toSet())
                    assertTrue(q.events.eventsExist(query))
                    assertEquals(1, q.events.queryEvents(EventQuery.builder().tagValue("season", tag.value).build()).totalCount())
                    assertEquals(1, q.events.queryEvents(EventQuery.builder().tagConditions(query).build()).totalCount())
                }
            }
            val decision = EventTagQuery().or(MatchNoted::class.java, SeasonCode(text)).or(SeasonCode("again $text"))
            store.lightweightSession(text).use { s ->
                val boundary = s.events.fetchForWritingByTags(MatchTally::class.java, decision)
                assertEquals(1, boundary.aggregate()!!.count)
                store.lightweightSession(text).use { other ->
                    other.events.append(streamId, other.events.buildEvent(MatchNoted("other")).withTags(tags))
                    other.saveChanges()
                }
                boundary.appendOne(s.events.buildEvent(MatchNoted("lost")).withTags(tags))
                val lost = assertThrows(DcbConcurrencyException::class.java) { s.saveChanges() }
                assertEquals(hostile[0], lost.conflictingEventType)
                assertEquals(tags, lost.conflictingTags.map { it.value() }.toSet())
            }
            store.lightweightSession(text).use { s ->
                s.events.fetchForWritingByTags(MatchTally::class.java, decision).appendOne(s.events.buildEvent(MatchNoted("won")).withTags(tags))
                s.saveChanges()
            }
            assertEquals(
                setOf(listOf<Any?>("season", text), listOf<Any?>("season", "again $text"), listOf<Any?>("season:${hostile[0]}", text), listOf<Any?>("season:${hostile[0]}", "again $text")),
                rows.select("tag_table, tag_value", "mt_dcb_tag_version", "where tenant_id = ?", text).toSet(),
            )
            val listing = TagValueQuery.builder("season").tenantId(text)
            assertEquals(setOf(text, "again $text"), store.advanced.fetchTagValues(listing.build()).values().map { it.value() }.toSet())
            assertEquals("again $text", store.advanced.fetchTagValues(listing.prefix("again $text").build()).values().single().value())
            val first = store.advanced.fetchTagValues(listing.prefix(null).pageSize(1).build())
            val second = store.advanced.fetchTagValues(listing.after(first.nextAfter()).build())
            assertEquals(setOf(text, "again $text"), (first.values() + second.values()).map { it.value() }.toSet())
            assertThrows(IllegalArgumentException::class.java) { store.advanced.fetchTagValues(TagValueQuery.of(text)) }
        }
        assertEquals(hostile.size * 6L, rows.count("mt_event_tag_season"))
        assertEquals(hostile.size * 4L, rows.count("mt_dcb_tag_version"))

        val streams = rows.select("id, tenant_id", "mt_streams", "where true")
        for ((id, tenant) in streams) store.advanced.clean.deleteSingleEventStream(id as UUID, tenant as String)
        assertEquals(0L, rows.count("mt_event_tag_season") + rows.count("mt_dcb_tag_version") + rows.count("mt_events"))
        assertTablesIntact()
    }
}
