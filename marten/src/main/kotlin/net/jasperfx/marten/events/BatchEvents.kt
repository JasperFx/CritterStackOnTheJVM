package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamState
import net.jasperfx.marten.BatchQueryPlan
import net.jasperfx.marten.BatchResult
import net.jasperfx.marten.QueryBatch
import net.jasperfx.marten.QueryPlan
import net.jasperfx.marten.QuerySession
import java.time.Instant
import java.util.UUID

/**
 * The event reads of a batch (#44, `docs/marten/EVENTS.md`): Marten's `IBatchedQuery.Events`. Each call enlists the
 * statement the same call of [QueryEventStore] sends, and the batch sends them all in one round trip. The answer is
 * read from the [BatchResult] once the batch has run.
 *
 * A call is checked where it is made: one with the other identity's id fails as the session's call does.
 */
interface BatchEvents {
    /** The event with [eventId], or null: [QueryEventStore.load]. */
    fun load(eventId: UUID): BatchResult<EventEnvelope<*>?>

    /** The state of the stream [streamId], or null: [QueryEventStore.fetchStreamState]. */
    fun fetchStreamState(streamId: UUID): BatchResult<StreamState?>

    /** The state of the stream [streamKey], or null: [QueryEventStore.fetchStreamState]. */
    fun fetchStreamState(streamKey: String): BatchResult<StreamState?>

    /** The events of the stream [streamId]: [QueryEventStore.fetchStream]. */
    fun fetchStream(streamId: UUID): BatchResult<List<EventEnvelope<*>>>

    /** The events of the stream [streamId] up to [version]. */
    fun fetchStream(streamId: UUID, version: Long): BatchResult<List<EventEnvelope<*>>>

    /** The events of the stream [streamId] within Marten's three bounds; 0 and null are no bound. */
    fun fetchStream(streamId: UUID, version: Long, timestamp: Instant?, fromVersion: Long): BatchResult<List<EventEnvelope<*>>>

    /** The events of the stream [streamKey]: [QueryEventStore.fetchStream]. */
    fun fetchStream(streamKey: String): BatchResult<List<EventEnvelope<*>>>

    /** The events of the stream [streamKey] up to [version]. */
    fun fetchStream(streamKey: String, version: Long): BatchResult<List<EventEnvelope<*>>>

    /** The events of the stream [streamKey] within Marten's three bounds; 0 and null are no bound. */
    fun fetchStream(streamKey: String, version: Long, timestamp: Instant?, fromVersion: Long): BatchResult<List<EventEnvelope<*>>>
}

/**
 * A stream's state as a query plan: Marten's `FetchStreamStatePlan`. Run alone
 * (`session.queryByPlan(new FetchStreamStatePlan(id))`) it is [QueryEventStore.fetchStreamState]; in a batch
 * (`batch.queryByPlan(…)`) it is one statement of the batch's round trip.
 */
class FetchStreamStatePlan private constructor(private val streamId: UUID?, private val streamKey: String?) :
    QueryPlan<StreamState?>, BatchQueryPlan<StreamState?> {

    /** The state of the stream named by a `UUID`. */
    constructor(streamId: UUID) : this(streamId, null)

    /** The state of the stream named by a string. */
    constructor(streamKey: String) : this(null, streamKey)

    override fun fetch(session: QuerySession): StreamState? =
        if (streamKey != null) session.events.fetchStreamState(streamKey) else session.events.fetchStreamState(streamId!!)

    override fun fetch(batch: QueryBatch): BatchResult<StreamState?> =
        if (streamKey != null) batch.events.fetchStreamState(streamKey) else batch.events.fetchStreamState(streamId!!)
}

/**
 * A stream's events as a query plan, whole or within Marten's three bounds: Marten's `FetchStreamPlan`. Run alone it
 * is [QueryEventStore.fetchStream]; in a batch it is one statement of the batch's round trip. 0 and null are no
 * bound.
 */
class FetchStreamPlan private constructor(
    private val streamId: UUID?,
    private val streamKey: String?,
    private val version: Long,
    private val timestamp: Instant?,
    private val fromVersion: Long,
) : QueryPlan<List<@JvmSuppressWildcards EventEnvelope<*>>>, BatchQueryPlan<List<@JvmSuppressWildcards EventEnvelope<*>>> {
    // @JvmSuppressWildcards: Java reads the plan's answer as List<EventEnvelope<?>>, the type the calls return

    /** The events of the stream named by a `UUID`, within the bounds given. */
    @JvmOverloads
    constructor(streamId: UUID, version: Long = 0, timestamp: Instant? = null, fromVersion: Long = 0) :
        this(streamId, null, version, timestamp, fromVersion)

    /** The events of the stream named by a string, within the bounds given. */
    @JvmOverloads
    constructor(streamKey: String, version: Long = 0, timestamp: Instant? = null, fromVersion: Long = 0) :
        this(null, streamKey, version, timestamp, fromVersion)

    override fun fetch(session: QuerySession): List<EventEnvelope<*>> =
        if (streamKey != null) session.events.fetchStream(streamKey, version, timestamp, fromVersion)
        else session.events.fetchStream(streamId!!, version, timestamp, fromVersion)

    override fun fetch(batch: QueryBatch): BatchResult<List<EventEnvelope<*>>> =
        if (streamKey != null) batch.events.fetchStream(streamKey, version, timestamp, fromVersion)
        else batch.events.fetchStream(streamId!!, version, timestamp, fromVersion)
}
