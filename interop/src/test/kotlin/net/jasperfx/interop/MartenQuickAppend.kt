package net.jasperfx.interop

import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.PgArrays
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.time.OffsetDateTime
import java.util.UUID

/** One event for [MartenQuickAppend]: the alias, the class name for `mt_dotnet_type`, and the JSON body. */
class NewEvent(val type: String, val javaType: String?, val json: String, val id: UUID = UUID.randomUUID())

/**
 * An append through Marten 10's REAL `mt_quick_append_events`, in the DEFAULT shape (QuickWithServerTimestamps, no
 * optional metadata, no tags):
 *
 *     mt_quick_append_events(stream uuid, stream_type varchar, tenantid varchar, event_ids uuid[], event_types varchar[],
 *         dotnet_types varchar[], bodies jsonb[], bdatas bytea[], timestamps timestamptz[], expected_version bigint)
 *         returns bigint[]   -- [final stream version, seq_1 .. seq_n]
 *
 * A harness-side stand-in, on weasel's command builder and unit of work. The spike's `QuickAppendEvents`
 * (marten/Operations.kt) calls a spike-only function with another signature and cannot call this one.
 *
 * EXTENSION POINT (issue #24): the node that builds the store's own append operation replaces this class with it, and
 * the checks that use it keep running unchanged. The `metadata` shape's function takes four more arrays
 * (causation_ids, correlation_ids, headers, user_names) before `timestamps`; nothing here sends them yet.
 */
class MartenQuickAppend(
    uow: UnitOfWork,
    val stream: UUID,
    val streamType: String?,
    val events: List<NewEvent>,
    val timestamp: OffsetDateTime,
    val expectedVersion: Long?,
    val tenantId: String = "*DEFAULT*",
) : StorageOperation {
    private val ids = uow.rentals.rentUuids(events.size)
    private val types = uow.rentals.rentStrings(events.size)
    private val javaTypes = uow.rentals.rentStrings(events.size)
    private val bodies = uow.rentals.rentStrings(events.size)
    private val timestamps = uow.rentals.rentStrings(events.size)
    private val decoded = LongArray(events.size + 1)

    /** After a successful execution: the stream's version, and each event's `seq_id`. */
    var version: Long = -1; private set
    val sequences = LongArray(events.size)

    init {
        events.forEachIndexed { i, e ->
            ids[i] = e.id; types[i] = e.type; javaTypes[i] = e.javaType; bodies[i] = e.json; timestamps[i] = timestamp.toString()
        }
    }

    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        // Unqualified: the function of the connection's current schema. Every value is a bound parameter.
        builder.append("select mt_quick_append_events(")
        builder.appendParameter(stream).append(", ")
        builder.appendParameter(streamType).append(", ")
        builder.appendParameter(tenantId).append(", ")
        builder.appendParameter(ids).append(", ")
        builder.appendParameter(types).append("::varchar[], ")
        builder.appendParameter(javaTypes).append("::varchar[], ")
        builder.appendJsonbArray(bodies).append(", ")
        builder.append("null::bytea[], ")
        builder.appendParameter(timestamps).append("::timestamptz[], ")
        if (expectedVersion == null) builder.append("null::bigint") else builder.appendParameter(expectedVersion)
        builder.append(")")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val rs = result.resultSet ?: run { failures.add(CommandException("mt_quick_append_events returned no result set", null)); return }
        if (!rs.next()) { failures.add(CommandException("mt_quick_append_events returned no row", null)); return }
        val n = PgArrays.decodeLongs(rs.getBytes(1), decoded)
        if (n != events.size + 1) { failures.add(CommandException("expected ${events.size + 1} elements, got $n", null)); return }
        version = decoded[0]
        for (i in events.indices) sequences[i] = decoded[i + 1]
    }

    /** MT003 is the function's own version check: Marten's `EventStreamUnexpectedMaxEventIdException`. */
    override fun transform(e: PSQLException): Throwable? =
        if (e.sqlState == "MT003") EventStreamUnexpectedMaxEventIdException(stream, null, expectedVersion ?: -1L, -1L, e) else null

    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean =
        sem.where?.contains("mt_quick_append_events") == true || sem.routine?.contains("mt_quick_append_events") == true

    override fun identifies(sem: ServerErrorMessage): Boolean = couldHaveRaised(sem) && sem.message?.contains(stream.toString()) == true
}
