package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.util.UUID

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
}
