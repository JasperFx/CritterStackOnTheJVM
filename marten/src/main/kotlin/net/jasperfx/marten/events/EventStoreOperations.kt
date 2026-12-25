package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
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
