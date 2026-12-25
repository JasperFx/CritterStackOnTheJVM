package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStream
import net.jasperfx.events.StreamAction
import java.util.UUID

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

    /** [aggregateStream] for a store whose streams are named by a string: Marten's `AggregateStreamAsync<T>(string)`. */
    fun <T : Any> aggregateStream(aggregateType: Class<T>, streamKey: String): T?

    /**
     * The events of the stream [streamId] in the order they were appended, archived ones left out; empty for a
     * stream that is not stored: Marten's `FetchStreamAsync(Guid)` with no bound. One round trip. An event another
     * runtime wrote is read by its alias, so its type must be registered (`events { it.addEventType(…) }`); an alias
     * no registered type has, on a row whose `mt_dotnet_type` names no class either, fails with
     * `UnknownEventTypeException`. The bounds (a version, a time), the stream's state and the queries are the reads
     * node's.
     */
    fun fetchStream(streamId: UUID): List<EventEnvelope<*>>

    /** [fetchStream] for a store whose streams are named by a string. */
    fun fetchStream(streamKey: String): List<EventEnvelope<*>>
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
}

/** `session.events.aggregateStream<Trip>(id)`. */
inline fun <reified T : Any> QueryEventStore.aggregateStream(streamId: UUID): T? = aggregateStream(T::class.java, streamId)

/** `session.events.aggregateStream<Trip>(key)`. */
inline fun <reified T : Any> QueryEventStore.aggregateStream(streamKey: String): T? = aggregateStream(T::class.java, streamKey)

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
