package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.EventStream
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamState
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import java.time.Instant
import java.util.UUID
import java.util.function.Consumer

/**
 * The event store as a session reads it: Marten's `IQueryEventStore`, the part the first event slice has (#8).
 * `session.events` on a query session.
 *
 * A stream is named by a `UUID` or by a `String`, whichever the store's `events.streamIdentity` says; the calls of
 * the other kind fail with an `IllegalStateException`, as Marten's fail.
 */
interface QueryEventStore {
    /**
     * The aggregate of [aggregateType] built from the events of the stream [streamId], or null when the stream has
     * no event: Marten's `AggregateStreamAsync<T>(Guid)`. One round trip, and nothing is stored.
     *
     * The events are applied by the projection registered for the type (`projections { it.add(projection, LIVE) }`),
     * and otherwise by the evolver the KSP processor generated for its conventional methods. An archived event is
     * left out.
     */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: UUID): T?

    /** [aggregateStream] as the stream was at [version]: null when the stream never reached that version. */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: UUID, version: Long): T?

    /**
     * [aggregateStream] within the bounds Marten's `AggregateStreamAsync<T>(Guid, long version = 0, DateTimeOffset?
     * timestamp = null, T? state = null, long fromVersion = 0)` takes, in Marten's order. One round trip.
     *
     * - [version]: the events up to that version. A version the stream has not reached gives null, whatever [state] is.
     * - [timestamp]: the events stamped no later, as [fetchStream] filters them.
     * - [state]: the aggregate the events are applied to, in place of a new one: a snapshot the application kept.
     *   When the bounds read no event, [state] itself is returned.
     * - [fromVersion]: the events from that version on: the version after the one [state] was built at.
     *
     * 0 and null are no bound.
     */
    fun <T : Any> aggregateStream(
        aggregateType: Class<T>,
        streamId: UUID,
        version: Long = 0,
        timestamp: Instant? = null,
        state: T? = null,
        fromVersion: Long = 0,
    ): T?

    /** [aggregateStream] for a store whose streams are named by a string: Marten's `AggregateStreamAsync<T>(string)`. */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamKey: String): T?

    /** [aggregateStream] of a stream named by a string, as the stream was at [version]. */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamKey: String, version: Long): T?

    /** [aggregateStream] of a stream named by a string, within Marten's bounds. */
    fun <T : Any> aggregateStream(
        aggregateType: Class<T>,
        streamKey: String,
        version: Long = 0,
        timestamp: Instant? = null,
        state: T? = null,
        fromVersion: Long = 0,
    ): T?

    /** [aggregateStream] with the stream named by a value of a declared stream id type; see [fetchStream]. */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: Any): T?

    /** [aggregateStream] by a declared stream id type, as the stream was at [version]. */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: Any, version: Long): T?

    /** [aggregateStream] by a declared stream id type, within Marten's bounds. */
    fun <T : Any> aggregateStream(
        aggregateType: Class<T>,
        streamId: Any,
        version: Long = 0,
        timestamp: Instant? = null,
        state: T? = null,
        fromVersion: Long = 0,
    ): T?

    /**
     * The aggregate of [aggregateType] as it last was: Marten's `AggregateStreamToLastKnownAsync<T>(Guid)`. Where
     * [aggregateStream] gives null because the stream's last events deleted the aggregate (an `evolve` or an `apply`
     * that returns null, a `shouldDelete`), this gives the aggregate built from the longest run of the stream's
     * first events that leaves one. Null for a stream with no event, and when no event ever made an aggregate. One
     * round trip.
     */
    fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: UUID): T?

    /**
     * [aggregateStreamToLastKnown] within the two bounds Marten's takes (`long version = 0, DateTimeOffset? timestamp
     * = null`): the events up to [version], stamped no later than [timestamp]. A version the stream has not
     * reached gives null.
     */
    fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: UUID, version: Long = 0, timestamp: Instant? = null): T?

    /** [aggregateStreamToLastKnown] for a store whose streams are named by a string. */
    fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamKey: String): T?

    /** [aggregateStreamToLastKnown] of a stream named by a string, within Marten's two bounds. */
    fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamKey: String, version: Long = 0, timestamp: Instant? = null): T?

    /** [aggregateStreamToLastKnown] with the stream named by a value of a declared stream id type; see [fetchStream]. */
    fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: Any): T?

    /** [aggregateStreamToLastKnown] by a declared stream id type, within Marten's two bounds. */
    fun <T : Any> aggregateStreamToLastKnown(aggregateType: Class<T>, streamId: Any, version: Long = 0, timestamp: Instant? = null): T?

    /**
     * The events of the stream [streamId] in the order they were appended, archived ones left out; empty for a
     * stream that is not stored: Marten's `FetchStreamAsync(Guid)` with no bound. One round trip. An event another
     * runtime wrote is read by its alias, so its type must be registered (`events { it.addEventType(…) }`); an alias
     * no registered type has, on a row whose `mt_dotnet_type` names no class either, fails with
     * `UnknownEventTypeException`.
     *
     * An event marked as skipped is left out with the archived ones, so an archived stream reads as empty. The
     * events of the tombstone stream (the events that fill the sequence numbers of a failed save) are read like any
     * other stream's, and are never among the events of another stream.
     */
    fun fetchStream(streamId: UUID): List<EventEnvelope<*>>

    /**
     * The events of the stream [streamId] up to and including [version]: Marten's `FetchStreamAsync(Guid, version)`.
     * A [version] of 0 is no bound.
     */
    fun fetchStream(streamId: UUID, version: Long): List<EventEnvelope<*>>

    /**
     * The events of the stream [streamId] within the bounds, Marten's
     * `FetchStreamAsync(Guid, version, timestamp, fromVersion)` with its parameters in its order:
     *
     * - [version]: no event of a later version (0 is no bound);
     * - [timestamp]: no event stamped after it (null is no bound; an event stamped exactly then is in);
     * - [fromVersion]: no event of an earlier version (0 is no bound).
     *
     * The bounds are joined with "and", in one statement and one round trip. In Kotlin they can be named:
     * `fetchStream(id, fromVersion = 3)`. A time is compared as the events table holds it, to the microsecond.
     */
    fun fetchStream(streamId: UUID, version: Long = 0, timestamp: Instant? = null, fromVersion: Long = 0): List<EventEnvelope<*>>

    /** [fetchStream] for a store whose streams are named by a string. */
    fun fetchStream(streamKey: String): List<EventEnvelope<*>>

    /** [fetchStream] up to a version, for a store whose streams are named by a string. */
    fun fetchStream(streamKey: String, version: Long): List<EventEnvelope<*>>

    /** [fetchStream] within bounds, for a store whose streams are named by a string. */
    fun fetchStream(streamKey: String, version: Long = 0, timestamp: Instant? = null, fromVersion: Long = 0): List<EventEnvelope<*>>

    /**
     * [fetchStream] with the stream named by a value of a declared stream id type (`events.streamIdType`): a type
     * of the application's own that wraps one `UUID` or one `String`, whichever names this store's streams. The
     * stream read is the one the wrapped value names, and everything else is as for that value: what the writes
     * take, the reads take. A `UUID` or a `String` held in a variable of a wider type is taken too. **Any other
     * argument is refused** (`IllegalArgumentException`, naming its type and never its value) before anything is
     * sent: a number, an event, a collection of ids.
     *
     * One event is loaded by its own id, a `UUID`, and by nothing else ([load]).
     */
    fun fetchStream(streamId: Any): List<EventEnvelope<*>>

    /** [fetchStream] up to a version, with the stream named by a value of a declared stream id type. */
    fun fetchStream(streamId: Any, version: Long): List<EventEnvelope<*>>

    /** [fetchStream] within bounds, with the stream named by a value of a declared stream id type. */
    fun fetchStream(streamId: Any, version: Long = 0, timestamp: Instant? = null, fromVersion: Long = 0): List<EventEnvelope<*>>

    /**
     * What the store keeps about the stream [streamId] apart from its events (its version, the aggregate type it
     * was started as, when it was started and last appended to, whether it is archived), or null for a stream that
     * is not stored: Marten's `FetchStreamStateAsync(Guid)`. One round trip, and no event is read.
     *
     * An archived stream's state is returned, with `isArchived` true. The aggregate type is null for a stream
     * started with no type and for one whose type this store has not registered.
     */
    fun fetchStreamState(streamId: UUID): StreamState?

    /** [fetchStreamState] for a store whose streams are named by a string: Marten's `FetchStreamStateAsync(string)`. */
    fun fetchStreamState(streamKey: String): StreamState?

    /** [fetchStreamState] with the stream named by a value of a declared stream id type; see [fetchStream]. */
    fun fetchStreamState(streamId: Any): StreamState?

    /**
     * The event with the id [eventId], with its metadata, or null when there is none: Marten's `LoadAsync(Guid)`.
     * One round trip.
     *
     * An archived event and one marked as skipped are returned (the event says `isArchived`), as in Marten.
     *
     * Under conjoined tenancy the event is the session's tenant's: the id of another tenant's event answers null,
     * as an id no event has, and the default tenant's session reads the default tenant's events only. Marten
     * 10.7.0 loads an event of any tenant (JasperFx/marten#6464).
     */
    fun load(eventId: UUID): EventEnvelope<*>?

    /**
     * [load] for an event known to be a [eventType]: Marten's `LoadAsync<T>(Guid)`. The type is registered as an
     * event type, as an append registers it. An event of another type fails with `ClassCastException`, as Marten's
     * fails with `InvalidCastException`; it is never read as null.
     */
    fun <T : Any> load(eventType: Class<T>, eventId: UUID): EventEnvelope<T>?

    /**
     * One page of the events of every stream that [query] matches, by sequence ascending, with the number of
     * events it matches across every page: Marten's `QueryEventsAsync(EventQuery)`. One round trip, where Marten
     * sends the count and the page as two commands.
     *
     * ```
     * val page = session.events.queryEvents(EventQuery.builder().streamId(id.toString()).pageSize(20).build())
     * ```
     *
     * The filters are combined with AND. Archived events are left out; events marked as skipped and tombstones
     * are returned, as in Marten. On a store with conjoined tenancy the events are the session's tenant's unless
     * the query names a tenant, which then replaces the session's.
     *
     * The stream filter is text. On a store of Guid ids it is a `UUID`'s text in any form .NET's `Guid.TryParse`
     * takes; on a store of string keys it is the key. A text of the other kind matches nothing, as in Marten.
     *
     * A filter on the correlation id, the causation id or the user name is refused with
     * `UnsupportedOperationException` when the store does not write that column
     * ([net.jasperfx.marten.EventStoreOptions.metadata]), and is never answered unfiltered. A page number below
     * 1 is page 1; a page past the end is empty and keeps the total, and so is a page of size 0. A negative page size
     * is refused with `IllegalArgumentException`.
     */
    fun queryEvents(query: EventQuery): PagedEvents

    /**
     * The events that carry the tags [query] asks for, whatever stream they are in, by sequence ascending: Marten's
     * `QueryByTagsAsync(EventTagQuery)`. One round trip.
     *
     * ```
     * val events = session.events.queryByTags(EventTagQuery.forTag(course).or(student))
     * ```
     *
     * An event is returned once, however many conditions it meets. Archived events and events marked as skipped are
     * left out. On a store with conjoined tenancy the events are the session's tenant's. The tags of the events are
     * not read: their `tags()` is null.
     *
     * A query with no condition is refused with `IllegalArgumentException`, and a tag of a type the store has no
     * registration for with `IllegalStateException`.
     */
    fun queryByTags(query: EventTagQuery): List<EventEnvelope<*>>

    /**
     * [queryByTags], and with [includeTags] each event carries all of its tags, those it was not selected by too, and
     * an empty list when it has none: Marten's `QueryByTagsAsync(EventTagQuery, bool)`. Still one round trip, where
     * Marten sends a second query for the tags.
     */
    fun queryByTags(query: EventTagQuery, includeTags: Boolean): List<EventEnvelope<*>>

    /**
     * The aggregate of [aggregateType] built from the events [queryByTags] returns, or null when there is none:
     * Marten's `AggregateByTagsAsync<T>`. One round trip, and nothing is stored or checked. To decide on the aggregate
     * and append, see `fetchForWritingByTags`.
     *
     * The events can be of several streams, so the aggregate's id member is left as the fold made it.
     */
    fun <T : Any> aggregateByTags(aggregateType: Class<T>, query: EventTagQuery): T?

    /**
     * Whether [queryByTags] would return an event: Marten's `EventsExistAsync`. One round trip that reads no event.
     *
     * With conditions over tags of several types an event with any one of them counts. Marten 10.7.0 answers true
     * there only for an event that carries a tag of each type.
     */
    fun eventsExist(query: EventTagQuery): Boolean
}

/**
 * The event store as a session writes it: Marten's `IEventStoreOperations`, the part the first event slice has (#8).
 * `session.events` on a document session.
 *
 * Nothing is sent at these calls. `saveChanges()` writes each stream's events with one call of the store's
 * `mt_quick_append_events`, in the same composite and the same round trip as the session's documents, the event
 * statements first. An event is any object: its class is registered at its first append, and its alias (the `type`
 * column) is what another runtime reads it by.
 *
 * Every call that takes events comes twice: with the events one by one, and with a collection of them. A collection
 * handed to the first form would be one event.
 */
interface EventStoreOperations : QueryEventStore {
    /**
     * [data] wrapped as the event the store appends for it, to set metadata on before it is handed to
     * `startStream` or `append`: Marten's `BuildEvent`. The event carries its type's alias; its id, timestamp,
     * correlation id, causation id, user name and headers can be set, and a value set here is kept over the
     * session's. Nothing is queued by this call. An event that is already wrapped is returned as it is.
     */
    fun buildEvent(data: Any): Event<*>

    /**
     * Start the stream [id] with [events], as a stream of [aggregateType]: Marten's `StartStream<T>(Guid, …)`. The
     * stream's `type` column holds the aggregate's alias. A stream of that id already stored fails the save with
     * `ExistingStreamIdCollisionException`. At least one event is required (`EmptyEventStreamException`).
     */
    fun startStream(aggregateType: Class<*>, id: UUID, vararg events: Any): StreamAction
    fun startStream(aggregateType: Class<*>, id: UUID, events: Iterable<*>): StreamAction

    /** [startStream] for a store whose streams are named by a string. */
    fun startStream(aggregateType: Class<*>, streamKey: String, vararg events: Any): StreamAction
    fun startStream(aggregateType: Class<*>, streamKey: String, events: Iterable<*>): StreamAction

    /** Start the stream [id] with no aggregate type: its `type` column is null. Marten's `StartStream(Guid, …)`. */
    fun startStream(id: UUID, vararg events: Any): StreamAction
    fun startStream(id: UUID, events: Iterable<*>): StreamAction

    /** Start the stream [streamKey] with no aggregate type. */
    fun startStream(streamKey: String, vararg events: Any): StreamAction
    fun startStream(streamKey: String, events: Iterable<*>): StreamAction

    /**
     * [startStream] with the stream named by a value of a declared stream id type (`events.streamIdType`): a type
     * of the application's own that wraps one `UUID` or one `String`, whichever names this store's streams. The
     * stream's id is the value it wraps, and everything else is as for that value. A `UUID` or a `String` held in
     * a variable of a wider type is taken too. **Any other argument is refused** (`IllegalArgumentException`,
     * naming its type): with this form a call that leaves the stream id out compiles, and its first event stands
     * where the id is expected.
     */
    fun startStream(aggregateType: Class<*>, streamId: Any, vararg events: Any): StreamAction
    fun startStream(aggregateType: Class<*>, streamId: Any, events: Iterable<*>): StreamAction
    fun startStream(streamId: Any, vararg events: Any): StreamAction
    fun startStream(streamId: Any, events: Iterable<*>): StreamAction

    /**
     * Start a stream of [aggregateType] under a new id, which the returned action carries (`id()`, or `key()` in a
     * store whose streams are named by a string, where it is a random `UUID` as text): Marten's
     * `StartStream<T>(…)`.
     */
    fun startNewStream(aggregateType: Class<*>, vararg events: Any): StreamAction
    fun startNewStream(aggregateType: Class<*>, events: Iterable<*>): StreamAction

    /**
     * Append [events] to the stream [streamId], starting it when it is not stored: Marten's `Append(Guid, …)`. No
     * version is expected, so two sessions appending to one stream both succeed, in the order their commits take
     * the stream's row. The events' versions and sequences are known after the save.
     */
    fun append(streamId: UUID, vararg events: Any): StreamAction
    fun append(streamId: UUID, events: Iterable<*>): StreamAction

    /** [append] for a store whose streams are named by a string. */
    fun append(streamKey: String, vararg events: Any): StreamAction
    fun append(streamKey: String, events: Iterable<*>): StreamAction

    /** [append] with the stream named by a value of a declared stream id type; see [startStream]. */
    fun append(streamId: Any, vararg events: Any): StreamAction
    fun append(streamId: Any, events: Iterable<*>): StreamAction

    /**
     * Append [events] to the stream [streamId], expecting it to be at [expectedVersion] **after** the append:
     * Marten's `Append(Guid, long, …)`. The save fails with `EventStreamUnexpectedMaxEventIdException` when the
     * stream is at another version than [expectedVersion] less the events this session has for the stream, and
     * writes nothing. An expected version below that number of events is refused here (`IllegalArgumentException`),
     * before the events join the session: a refused call leaves the session as it was. Marten 10.7.0 refuses once
     * the events are with the session's stream, and its next save stores them (measured).
     *
     * It has a name of its own, where Marten overloads `Append`: beside `append(stream, vararg events)` a call
     * with an `Int` version would compile in Kotlin and append the number as an event.
     */
    fun appendExpectingVersion(streamId: UUID, expectedVersion: Long, vararg events: Any): StreamAction
    fun appendExpectingVersion(streamId: UUID, expectedVersion: Long, events: Iterable<*>): StreamAction

    /** [appendExpectingVersion] for a store whose streams are named by a string. */
    fun appendExpectingVersion(streamKey: String, expectedVersion: Long, vararg events: Any): StreamAction
    fun appendExpectingVersion(streamKey: String, expectedVersion: Long, events: Iterable<*>): StreamAction

    /** [appendExpectingVersion] with the stream named by a value of a declared stream id type; see [startStream]. */
    fun appendExpectingVersion(streamId: Any, expectedVersion: Long, vararg events: Any): StreamAction
    fun appendExpectingVersion(streamId: Any, expectedVersion: Long, events: Iterable<*>): StreamAction

    /**
     * Append [events] to the stream [streamId] only if nothing else writes to it before this session saves:
     * Marten's `AppendOptimistic(Guid, …)`. **Reads the stream's version now,** in one round trip, and the save
     * checks it: a stream that moved in between fails the save with `EventStreamUnexpectedMaxEventIdException`. A
     * stream that is not stored is refused here, with `NonExistentStreamException`.
     */
    fun appendOptimistic(streamId: UUID, vararg events: Any): StreamAction
    fun appendOptimistic(streamId: UUID, events: Iterable<*>): StreamAction

    /** [appendOptimistic] for a store whose streams are named by a string. */
    fun appendOptimistic(streamKey: String, vararg events: Any): StreamAction
    fun appendOptimistic(streamKey: String, events: Iterable<*>): StreamAction

    /** [appendOptimistic] with the stream named by a value of a declared stream id type; see [startStream]. */
    fun appendOptimistic(streamId: Any, vararg events: Any): StreamAction
    fun appendOptimistic(streamId: Any, events: Iterable<*>): StreamAction

    /**
     * Append [events] to the stream [streamId] holding its row locked until this session saves: Marten's
     * `AppendExclusive(Guid, …)`. **Reads the stream's version now with `for update`,** in a transaction the
     * session keeps, with its connection, until `saveChanges()` or `close()`, as an exclusive fetch for writing
     * does: other writers of the stream wait. A read that waits longer than the command timeout, as it does while
     * another transaction holds the stream, fails with `StreamLockedException`; a stream that is not stored with
     * `NonExistentStreamException`.
     */
    fun appendExclusive(streamId: UUID, vararg events: Any): StreamAction
    fun appendExclusive(streamId: UUID, events: Iterable<*>): StreamAction

    /** [appendExclusive] for a store whose streams are named by a string. */
    fun appendExclusive(streamKey: String, vararg events: Any): StreamAction
    fun appendExclusive(streamKey: String, events: Iterable<*>): StreamAction

    /** [appendExclusive] with the stream named by a value of a declared stream id type; see [startStream]. */
    fun appendExclusive(streamId: Any, vararg events: Any): StreamAction
    fun appendExclusive(streamId: Any, events: Iterable<*>): StreamAction

    /**
     * The stream [id] and its aggregate of [aggregateType], to decide on and append to: Marten's
     * `FetchForWriting<T>(Guid)`. One round trip. The handle carries the aggregate (null for a stream that is not
     * stored) and the stream's version; events appended to it are written by `saveChanges()`, which fails with a
     * `ConcurrencyException` (`EventStreamUnexpectedMaxEventIdException`) when the stream has moved since the fetch.
     * A handle of a stream that is not stored starts it.
     *
     * How the aggregate is built follows the type's registration: a type an inline projection keeps
     * (`projections { it.snapshot(type, INLINE) }` or `add(projection, INLINE)`) is loaded as the document it is;
     * any other is built from the stream's events, as `aggregateStream` builds it.
     *
     * A read that times out, as it does while another transaction holds the stream locked, fails with
     * `StreamLockedException`.
     */
    fun <T : Any> fetchForWriting(aggregateType: Class<T>, id: UUID): EventStream<T>

    /** [fetchForWriting] for a store whose streams are named by a string. */
    fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamKey: String): EventStream<T>

    /**
     * [fetchForWriting] for a caller that knows which version it decided on: Marten's
     * `FetchForWriting<T>(Guid, long)`. A stream at another version fails here, with a `ConcurrencyException`.
     */
    fun <T : Any> fetchForWriting(aggregateType: Class<T>, id: UUID, expectedVersion: Long): EventStream<T>
    fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamKey: String, expectedVersion: Long): EventStream<T>

    /**
     * [fetchForWriting] with the stream named by the aggregate's own strong-typed id, or by a value of a declared
     * stream id type (`events.streamIdType`): Marten's `FetchForWriting<T, TId>(TId)`. An aggregate's id is its
     * stream's, so the type of the aggregate's id member needs no declaration here. A `UUID` or a `String` held in
     * a variable of a wider type is taken too; any other argument is refused (`IllegalArgumentException`, naming
     * its type and never its value) before anything is sent. Every fetch below takes the same.
     */
    fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamId: Any): EventStream<T>
    fun <T : Any> fetchForWriting(aggregateType: Class<T>, streamId: Any, expectedVersion: Long): EventStream<T>

    /**
     * [fetchForWriting] with the stream's row locked (`for update`) until the session is saved or closed: Marten's
     * `FetchForExclusiveWriting<T>(Guid)`. Another exclusive fetch of the stream, and any append to it, waits for
     * this session; a fetch that waits longer than the command timeout fails with `StreamLockedException`.
     *
     * **From this call until `saveChanges()` or `close()` the session holds a connection and a transaction**, also
     * at read committed, where it otherwise holds nothing between calls; and that save is attempted once. Save or
     * close the session soon. A stream that is not stored has no row to lock.
     */
    fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, id: UUID): EventStream<T>
    fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, streamKey: String): EventStream<T>
    fun <T : Any> fetchForExclusiveWriting(aggregateType: Class<T>, streamId: Any): EventStream<T>

    /**
     * [fetchForWriting] for several streams of one aggregate type, a handle for each in the order of [streamIds]:
     * Marten's `FetchManyForWriting<T>`. **One round trip, not one for each stream,** for up to 127 streams
     * (a round trip carries at most 255 statements, and a stream takes two); none for no streams, which gives no
     * handles. The save writes the events of every handle and checks each stream at its own
     * version: one stream that moved fails the save, and nothing is written.
     *
     * [streamIds] holds what [fetchForWriting] takes: `UUID`s, string keys, or the aggregate's strong-typed ids. A
     * null and a stream named twice are refused with `IllegalArgumentException`.
     */
    fun <T : Any> fetchManyForWriting(aggregateType: Class<T>, streamIds: Collection<*>): List<EventStream<T>>

    /**
     * A **dynamic consistency boundary**: the events that carry the tags [query] asks for, whatever stream they are in,
     * the aggregate of [aggregateType] they make, and a way to append what is decided from it. Marten's
     * `FetchForWritingByTags<T>`. One round trip.
     *
     * ```
     * val seats = session.events.fetchForWritingByTags<CourseSeats>(EventTagQuery.forTag(course))
     * if (seats.aggregate()!!.free > 0) seats.appendOne(StudentEnrolled(course, student))
     * session.saveChanges()
     * ```
     *
     * **`saveChanges()` checks the boundary in the round trip that appends:** when somebody has appended an event with
     * one of the query's tags since this call, it fails with `DcbConcurrencyException` and writes nothing. A condition
     * that names event types is broken by events of those types only
     * ([net.jasperfx.marten.events.DcbConflictScope]). The boundary guards every event the session appends in that
     * save, through the handle or not; a save that appends none checks nothing.
     *
     * Nothing is locked until the save. The events are those of [queryByTags] that the aggregate handles. No event is
     * an empty boundary: a null aggregate, and a save that fails when a first event has appeared.
     *
     * The query is refused as [queryByTags] refuses it, and a type nothing says how to aggregate at this call.
     */
    fun <T : Any> fetchForWritingByTags(aggregateType: Class<T>, query: EventTagQuery): EventBoundary<T>

    /**
     * The aggregate of the stream [id] as its committed events leave it, or null for a stream that is not stored:
     * Marten's `FetchLatest<T>(Guid)`, a read only. An aggregate an inline projection keeps is loaded as the
     * document it is; any other is built from the stream's events. One round trip.
     *
     * With `events.useIdentityMapForAggregates` (the default) a session that has fetched the stream for writing
     * reads nothing: it answers from what it holds. **A live aggregate then has the events appended through the
     * handle, saved or not;** an inline one has them once they are saved. It does not see what other sessions
     * wrote since the fetch.
     */
    fun <T : Any> fetchLatest(aggregateType: Class<T>, id: UUID): T?
    fun <T : Any> fetchLatest(aggregateType: Class<T>, streamKey: String): T?
    fun <T : Any> fetchLatest(aggregateType: Class<T>, streamId: Any): T?

    /**
     * [fetchLatest] with the events this session has pending for the stream applied: Marten's `ProjectLatest<T>`.
     * Nothing is saved or kept by the call, and the next save writes what it would have written without it. A
     * pending event has no version, no timestamp and none of the session's metadata yet; [projectLatestForCommit]
     * is for an aggregate that reads them.
     */
    fun <T : Any> projectLatest(aggregateType: Class<T>, id: UUID): T?
    fun <T : Any> projectLatest(aggregateType: Class<T>, streamKey: String): T?
    fun <T : Any> projectLatest(aggregateType: Class<T>, streamId: Any): T?

    /**
     * The aggregate exactly as the next save leaves it: Marten's `ProjectLatestForCommit<T>`. The stream's pending
     * events are given their versions, timestamps and session metadata now, and the save keeps them, so an
     * aggregate that copies an event's metadata has the values that are stored.
     *
     * - A stream that moved since fails the save as usual. **One whose expected version this session changes after
     *   this call fails it with [InvalidStreamOperationException]:** call this again after the last change.
     * - A plain `append`, whose versions are not known before the save, is refused (`IllegalStateException`), and
     *   so is any call under `EventAppendMode.QUICK`, where the server stamps each event. A refusal changes nothing.
     */
    fun <T : Any> projectLatestForCommit(aggregateType: Class<T>, id: UUID): T?
    fun <T : Any> projectLatestForCommit(aggregateType: Class<T>, streamKey: String): T?
    fun <T : Any> projectLatestForCommit(aggregateType: Class<T>, streamId: Any): T?

    /**
     * Fetch the stream [id] for writing, hand it to [writing] to append to, and save: Marten's
     * `WriteToAggregate<T>`. **The save is the session's,** with whatever else it has pending. What [writing] throws
     * comes out as it is, and nothing is saved.
     */
    fun <T : Any> writeToAggregate(aggregateType: Class<T>, id: UUID, writing: Consumer<EventStream<T>>)
    fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamKey: String, writing: Consumer<EventStream<T>>)
    fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamId: Any, writing: Consumer<EventStream<T>>)

    /** [writeToAggregate] of a stream that must be at [expectedVersion], or the call fails with a `ConcurrencyException`. */
    fun <T : Any> writeToAggregate(aggregateType: Class<T>, id: UUID, expectedVersion: Long, writing: Consumer<EventStream<T>>)
    fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamKey: String, expectedVersion: Long, writing: Consumer<EventStream<T>>)
    fun <T : Any> writeToAggregate(aggregateType: Class<T>, streamId: Any, expectedVersion: Long, writing: Consumer<EventStream<T>>)

    /** [writeToAggregate] with the stream locked from the fetch to the save, as [fetchForExclusiveWriting] locks it. */
    fun <T : Any> writeExclusivelyToAggregate(aggregateType: Class<T>, id: UUID, writing: Consumer<EventStream<T>>)
    fun <T : Any> writeExclusivelyToAggregate(aggregateType: Class<T>, streamKey: String, writing: Consumer<EventStream<T>>)
    fun <T : Any> writeExclusivelyToAggregate(aggregateType: Class<T>, streamId: Any, writing: Consumer<EventStream<T>>)
}

/** `session.events.aggregateStream<Trip>(id)`, and with Marten's bounds by name: `aggregateStream<Trip>(id, version = 3)`. */
inline fun <reified T : Any> QueryEventStore.aggregateStream(
    streamId: UUID,
    version: Long = 0,
    timestamp: Instant? = null,
    state: T? = null,
    fromVersion: Long = 0,
): T? = aggregateStream(T::class.java, streamId, version, timestamp, state, fromVersion)

/** `session.events.aggregateStream<Trip>(key)`, and with Marten's bounds by name. */
inline fun <reified T : Any> QueryEventStore.aggregateStream(
    streamKey: String,
    version: Long = 0,
    timestamp: Instant? = null,
    state: T? = null,
    fromVersion: Long = 0,
): T? = aggregateStream(T::class.java, streamKey, version, timestamp, state, fromVersion)

/** `session.events.aggregateStreamToLastKnown<Trip>(id)`, and with Marten's two bounds by name. */
inline fun <reified T : Any> QueryEventStore.aggregateStreamToLastKnown(streamId: UUID, version: Long = 0, timestamp: Instant? = null): T? =
    aggregateStreamToLastKnown(T::class.java, streamId, version, timestamp)

/** `session.events.aggregateStreamToLastKnown<Trip>(key)`, and with Marten's two bounds by name. */
inline fun <reified T : Any> QueryEventStore.aggregateStreamToLastKnown(streamKey: String, version: Long = 0, timestamp: Instant? = null): T? =
    aggregateStreamToLastKnown(T::class.java, streamKey, version, timestamp)

/** [QueryEventStore.load] with the event type from the call site: `session.events.load<TripStarted>(eventId)`. */
inline fun <reified T : Any> QueryEventStore.load(eventId: UUID): EventEnvelope<T>? = load(T::class.java, eventId)

/** `session.events.startStream<Trip>(id, started)`. */
inline fun <reified T : Any> EventStoreOperations.startStream(id: UUID, vararg events: Any): StreamAction =
    startStream(T::class.java, id, *events)

/** `session.events.startStream<Trip>(key, started)`. */
inline fun <reified T : Any> EventStoreOperations.startStream(streamKey: String, vararg events: Any): StreamAction =
    startStream(T::class.java, streamKey, *events)

/** `session.events.fetchForWriting<Trip>(id)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForWriting(id: UUID): EventStream<T> = fetchForWriting(T::class.java, id)

/** `session.events.fetchForWriting<Trip>(key)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForWriting(streamKey: String): EventStream<T> = fetchForWriting(T::class.java, streamKey)

/** `session.events.fetchForWriting<Trip>(id, 3)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForWriting(id: UUID, expectedVersion: Long): EventStream<T> =
    fetchForWriting(T::class.java, id, expectedVersion)

/** `session.events.fetchForWriting<Trip>(key, 3)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForWriting(streamKey: String, expectedVersion: Long): EventStream<T> =
    fetchForWriting(T::class.java, streamKey, expectedVersion)

/** `session.events.fetchForExclusiveWriting<Trip>(id)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForExclusiveWriting(id: UUID): EventStream<T> =
    fetchForExclusiveWriting(T::class.java, id)

/** `session.events.fetchForExclusiveWriting<Trip>(key)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForExclusiveWriting(streamKey: String): EventStream<T> =
    fetchForExclusiveWriting(T::class.java, streamKey)

/** `session.events.fetchForWriting<Payment>(paymentId)`, by the aggregate's strong-typed id. */
inline fun <reified T : Any> EventStoreOperations.fetchForWriting(streamId: Any): EventStream<T> = fetchForWriting(T::class.java, streamId)

/** `session.events.fetchForWriting<Payment>(paymentId, 3)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForWriting(streamId: Any, expectedVersion: Long): EventStream<T> =
    fetchForWriting(T::class.java, streamId, expectedVersion)

/** `session.events.fetchForExclusiveWriting<Payment>(paymentId)`. */
inline fun <reified T : Any> EventStoreOperations.fetchForExclusiveWriting(streamId: Any): EventStream<T> =
    fetchForExclusiveWriting(T::class.java, streamId)

/** `session.events.fetchManyForWriting<Trip>(listOf(first, second))`. */
inline fun <reified T : Any> EventStoreOperations.fetchManyForWriting(streamIds: Collection<*>): List<EventStream<T>> =
    fetchManyForWriting(T::class.java, streamIds)

/** `session.events.fetchLatest<Trip>(id)`, by a `UUID`, a string key or the aggregate's strong-typed id. */
inline fun <reified T : Any> EventStoreOperations.fetchLatest(streamId: Any): T? = fetchLatest(T::class.java, streamId)

/** `session.events.projectLatest<Trip>(id)`. */
inline fun <reified T : Any> EventStoreOperations.projectLatest(streamId: Any): T? = projectLatest(T::class.java, streamId)

/** `session.events.projectLatestForCommit<Trip>(id)`. */
inline fun <reified T : Any> EventStoreOperations.projectLatestForCommit(streamId: Any): T? = projectLatestForCommit(T::class.java, streamId)

/** `session.events.writeToAggregate<Trip>(id) { it.appendOne(ended) }`. */
inline fun <reified T : Any> EventStoreOperations.writeToAggregate(streamId: Any, writing: Consumer<EventStream<T>>) =
    writeToAggregate(T::class.java, streamId, writing)

/** `session.events.writeToAggregate<Trip>(id, 3) { it.appendOne(ended) }`. */
inline fun <reified T : Any> EventStoreOperations.writeToAggregate(streamId: Any, expectedVersion: Long, writing: Consumer<EventStream<T>>) =
    writeToAggregate(T::class.java, streamId, expectedVersion, writing)

/** `session.events.writeExclusivelyToAggregate<Trip>(id) { it.appendOne(ended) }`. */
inline fun <reified T : Any> EventStoreOperations.writeExclusivelyToAggregate(streamId: Any, writing: Consumer<EventStream<T>>) =
    writeExclusivelyToAggregate(T::class.java, streamId, writing)

/** `session.events.aggregateByTags<CourseCapacity>(EventTagQuery.forTag(course))`. */
inline fun <reified T : Any> QueryEventStore.aggregateByTags(query: EventTagQuery): T? = aggregateByTags(T::class.java, query)

/** `session.events.fetchForWritingByTags<CourseSeats>(EventTagQuery.forTag(course))`. */
inline fun <reified T : Any> EventStoreOperations.fetchForWritingByTags(query: EventTagQuery): EventBoundary<T> =
    fetchForWritingByTags(T::class.java, query)
