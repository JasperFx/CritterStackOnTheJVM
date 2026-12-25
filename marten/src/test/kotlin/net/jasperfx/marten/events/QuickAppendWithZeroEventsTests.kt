package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class FunctionPing(var n: Int = 0)

/**
 * `mt_quick_append_events` called with no events, and with one event behind a writer that has not committed (#43),
 * in the schema `events_append_zero_events`: Marten 10.7.0's `Bug_5539_quick_append_with_zero_events`, by name.
 * As in Marten the two writers are raw connections calling the function itself, because no path of the store calls
 * it with no events: the hazard was in the function, and the store's function is Marten's source. Marten's test
 * runs under `Quick`; here the call is the one of the leaf's mode, with the timestamps under the default mode and
 * without them under `Quick`.
 */
abstract class QuickAppendWithZeroEventsTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun configure() {
        storeOptions { options -> options.events { it.addEventType(FunctionPing::class.java) } }
        store.storage.applyAllConfiguredChangesToDatabase()
    }

    /** The function as the store calls it for an append with no metadata, with [eventCount] events. */
    private fun quickAppend(connection: Connection, streamId: UUID, eventCount: Int): Array<*> {
        // under the Quick mode the function takes no timestamps: it stamps each event with now()
        val sql = rows.functionCall("mt_quick_append_events",
            if (quick) "?, null, '*DEFAULT*', ?::uuid[], ?::varchar[], ?::varchar[], ?::jsonb[], null::bytea[]"
            else "?, null, '*DEFAULT*', ?::uuid[], ?::varchar[], ?::varchar[], ?::jsonb[], null::bytea[], ?::timestamptz[]")
        fun texts(value: () -> String) = connection.createArrayOf("text", Array<Any>(eventCount) { value() })
        return connection.prepareStatement(sql).use { statement ->
            statement.setObject(1, streamId)
            statement.setArray(2, texts { UUID.randomUUID().toString() })
            statement.setArray(3, texts { "function_ping" })
            statement.setArray(4, texts { FunctionPing::class.java.name })
            statement.setArray(5, texts { "{}" })
            if (!quick) statement.setArray(6, texts { Instant.now().toString() })
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getArray(1).array as Array<*>
            }
        }
    }

    /** `mt_streams.version` and the highest version among the stream's events. */
    private fun readVersions(streamId: UUID): Pair<Long, Long> = Pair(
        (rows.select("version", "mt_streams", "where id = ?", streamId)[0][0] as Number).toLong(),
        (rows.select("max(version)", "mt_events", "where stream_id = ?", streamId)[0][0] as Number).toLong(),
    )

    private fun backendPid(connection: Connection): Int =
        connection.prepareStatement("select pg_backend_pid()").use { s -> s.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }

    private fun waitUntilBlockedOrDone(backendPid: Int, pending: CompletableFuture<*>): Boolean {
        repeat(200) {
            if (pending.isDone) return true
            val waiting = dataSource().connection.use { c ->
                c.prepareStatement("select wait_event_type from pg_stat_activity where pid = ?").use { s ->
                    s.setInt(1, backendPid)
                    s.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
            }
            if (waiting == "Lock") return true
            Thread.sleep(50)
        }
        return pending.isDone
    }

    private fun seed(streamId: UUID) {
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, FunctionPing(1), FunctionPing(2), FunctionPing(3))
            session.saveChanges()
        }
    }

    // =========== Marten: EventSourcingTests/Bugs/AppendConcurrency/Bug_5539_quick_append_with_zero_events.cs

    @Test
    fun a_concurrent_zero_event_append_cannot_lower_the_stream_version() {
        configure()
        val streamId = UUID.randomUUID()
        seed(streamId)
        assertEquals(Pair(3L, 3L), readVersions(streamId))

        dataSource().connection.use { a ->
            dataSource().connection.use { b ->
                // Writer A appends two events through the function and holds its transaction open, so its update of
                // mt_streams holds the row lock.
                a.autoCommit = false
                quickAppend(a, streamId, 2)

                // Writer B calls it with no events on the same stream in its own transaction.
                val backendB = backendPid(b)
                b.autoCommit = false
                val bTask = CompletableFuture.supplyAsync { quickAppend(b, streamId, 0) }

                // the interleaving is made, not hoped for: B is blocked on A's row lock, or has returned
                assertTrue(waitUntilBlockedOrDone(backendB, bTask), "Writer B neither blocked on the row lock nor completed")

                a.commit()
                assertEquals(Pair(5L, 5L), readVersions(streamId))

                bTask.get(60, TimeUnit.SECONDS)
                b.commit()
            }
        }

        // the whole bug in one assertion: before marten#5539 this was (3, 5)
        assertEquals(Pair(5L, 5L), readVersions(streamId))

        // and what a stream suffered from it: the next ordinary append computes its version from the stream's row
        store.lightweightSession().use { after ->
            after.events.append(streamId, FunctionPing(6))
            after.saveChanges()
        }
        assertEquals(Pair(6L, 6L), readVersions(streamId))
    }

    @Test
    fun a_concurrent_single_event_append_waits_and_lands_after_the_first() {
        configure()
        val streamId = UUID.randomUUID()
        seed(streamId)

        dataSource().connection.use { a ->
            dataSource().connection.use { b ->
                a.autoCommit = false
                quickAppend(a, streamId, 2)

                val backendB = backendPid(b)
                b.autoCommit = false
                val bTask = CompletableFuture.supplyAsync { quickAppend(b, streamId, 1) }

                // since marten#6066 B blocks at the function's first statement, the version read, which locks the row
                assertTrue(waitUntilBlockedOrDone(backendB, bTask), "Writer B never blocked on writer A")

                a.commit()

                // B read the version A committed, so its event goes in after A's
                val versions = bTask.get(60, TimeUnit.SECONDS)
                assertEquals(6L, (versions[0] as Number).toLong())
                b.commit()
            }
        }
        assertEquals(Pair(6L, 6L), readVersions(streamId))
    }
}

/** In the JVM's default append mode, `QuickWithServerTimestamps`. */
class QuickAppendWithZeroEventsTests : QuickAppendWithZeroEventsTestsBase("events_append_zero_events", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same tests under the `Quick` append mode, in `events_append_zero_events_quick`: the `Quick` rows of Marten's theories. */
class QuickQuickAppendWithZeroEventsTests : QuickAppendWithZeroEventsTestsBase("events_append_zero_events_quick", EventAppendMode.QUICK)
