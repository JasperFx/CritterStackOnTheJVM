package net.jasperfx.marten.sessions

import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamAction
import net.jasperfx.marten.events.EventOperation
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import java.util.UUID

/** A stream a session will write at its next save, with the session of its tenant: an entry of Marten's `WorkTracker.Streams`. */
internal class PendingStream(val action: StreamAction, val session: SessionImpl)

/**
 * `session.events` (#8): Marten's `EventStore` on a session. A start or an append is kept as a `StreamAction` until
 * the save, which prepares each one and writes it with one statement ([queue]); a read is one round trip at the call.
 */
internal class SessionEvents(private val session: SessionImpl) : EventStoreOperations {
    private val core: SessionCore get() = session.core
    private val storage: EventStorage get() = core.store.events

    // ---- reads ----

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamId: UUID): T? {
        core.assertOpen()
        storage.assertGuidIdentity()
        return aggregate(aggregateType, streamId, storage.streamEvents(streamId, null, session.tenantId))
    }

    override fun <T : Any> aggregateStream(aggregateType: Class<T>, streamKey: String): T? {
        core.assertOpen()
        storage.assertStringIdentity()
        return aggregate(aggregateType, streamKey, storage.streamEvents(null, streamKey, session.tenantId))
    }

    private fun <T : Any> aggregate(type: Class<T>, identity: Any, handler: QueryHandler<List<Event<*>>>): T? =
        storage.aggregate(type, identity, events(handler))

    override fun fetchStream(streamId: UUID): List<EventEnvelope<*>> {
        core.assertOpen()
        storage.assertGuidIdentity()
        return events(storage.streamEvents(streamId, null, session.tenantId))
    }

    override fun fetchStream(streamKey: String): List<EventEnvelope<*>> {
        core.assertOpen()
        storage.assertStringIdentity()
        return events(storage.streamEvents(null, streamKey, session.tenantId))
    }

    private fun events(handler: QueryHandler<List<Event<*>>>): List<Event<*>> {
        storage.ensureStorage()
        return session.read(handler) ?: emptyList()
    }

    // ---- starting a stream ----

    override fun startStream(aggregateType: Class<*>, id: UUID, vararg events: Any): StreamAction = start(aggregateType, id, events)
    override fun startStream(aggregateType: Class<*>, id: UUID, events: Iterable<*>): StreamAction = start(aggregateType, id, arrayOf(events))
    override fun startStream(aggregateType: Class<*>, streamKey: String, vararg events: Any): StreamAction = start(aggregateType, streamKey, events)
    override fun startStream(aggregateType: Class<*>, streamKey: String, events: Iterable<*>): StreamAction = start(aggregateType, streamKey, arrayOf(events))
    override fun startStream(id: UUID, vararg events: Any): StreamAction = start(null, id, events)
    override fun startStream(id: UUID, events: Iterable<*>): StreamAction = start(null, id, arrayOf(events))
    override fun startStream(streamKey: String, vararg events: Any): StreamAction = start(null, streamKey, events)
    override fun startStream(streamKey: String, events: Iterable<*>): StreamAction = start(null, streamKey, arrayOf(events))

    override fun startNewStream(aggregateType: Class<*>, vararg events: Any): StreamAction = startNew(aggregateType, events)
    override fun startNewStream(aggregateType: Class<*>, events: Iterable<*>): StreamAction = startNew(aggregateType, arrayOf(events))

    /** Marten's `startNewStream`: a sequential Guid, or a random one as text where streams are named by a string. */
    private fun startNew(aggregateType: Class<*>, events: Array<out Any>): StreamAction =
        if (storage.isGuid) start(aggregateType, storage.registry.streamIdGenerator().get(), events)
        else start(aggregateType, UUID.randomUUID().toString(), events)

    private fun start(aggregateType: Class<*>?, id: UUID, events: Array<out Any>): StreamAction {
        session.assertWritable()
        storage.assertGuidIdentity()
        storage.assertStreamId(id)
        return track(StreamAction.start(storage.registry, id, *events).aggregateType(aggregateType))
    }

    private fun start(aggregateType: Class<*>?, key: String, events: Array<out Any>): StreamAction {
        session.assertWritable()
        storage.assertStringIdentity()
        storage.assertStreamKey(key)
        return track(StreamAction.start(storage.registry, key, *events).aggregateType(aggregateType))
    }

    // ---- appending ----

    override fun append(streamId: UUID, vararg events: Any): StreamAction = appendTo(streamId, events)
    override fun append(streamId: UUID, events: Iterable<*>): StreamAction = appendTo(streamId, arrayOf(events))
    override fun append(streamKey: String, vararg events: Any): StreamAction = appendTo(streamKey, events)
    override fun append(streamKey: String, events: Iterable<*>): StreamAction = appendTo(streamKey, arrayOf(events))

    /** Marten's `EventGraph.Append`: the events join the action this session already has for the stream, if it has one. */
    private fun appendTo(id: UUID, events: Array<out Any>): StreamAction {
        session.assertWritable()
        storage.assertGuidIdentity()
        storage.assertStreamId(id)
        val existing = find { it.id() == id }
        return existing?.addEvents(wrap(events)) ?: track(StreamAction.append(storage.registry, id, *events))
    }

    private fun appendTo(key: String, events: Array<out Any>): StreamAction {
        session.assertWritable()
        storage.assertStringIdentity()
        storage.assertStreamKey(key)
        val existing = find { it.key() == key }
        return existing?.addEvents(wrap(events)) ?: track(StreamAction.append(storage.registry, key, *events))
    }

    private fun wrap(events: Array<out Any>): List<Event<*>> = events.map(storage.registry::buildEvent)

    private fun arrayOf(events: Iterable<*>): Array<Any> =
        events.map { it ?: throw NullPointerException("An event is null") }.toTypedArray()

    /** Marten's `TryFindStream`: the stream of that identity, of this session's tenant where events are per tenant. */
    private inline fun find(matches: (StreamAction) -> Boolean): StreamAction? {
        val streams = core.streams ?: return null
        for (pending in streams) {
            val action = pending.action
            if (matches(action) && (!storage.conjoined || action.tenantId() == session.tenantId)) return action
        }
        return null
    }

    private fun track(action: StreamAction): StreamAction {
        action.tenantId(session.tenantId)
        (core.streams ?: ArrayList<PendingStream>().also { core.streams = it }).add(PendingStream(action, session))
        return action
    }

    companion object {
        /** Event operations before every other one, in the order they were queued: Marten writes a save's events first. */
        val EVENTS_FIRST: Comparator<StorageOperation> = Comparator { a, b ->
            (if (a is EventOperation) 0 else 1) - (if (b is EventOperation) 0 else 1)
        }

        /**
         * Marten's `QuickEventAppender.registerOperationsForStreams`: for the streams of [core] that have events, the
         * lock statement when there are several, then each stream prepared (its tenant, its timestamps, the
         * session's metadata, the versions where they are known) and its append. Returns whether anything was
         * queued. A stream that fails to prepare leaves nothing of this save's event operations behind.
         */
        fun queue(core: SessionCore, unitOfWork: UnitOfWork): Boolean {
            val pending = core.streams ?: return false
            var writing: ArrayList<PendingStream>? = null
            for (stream in pending) if (stream.action.events().isNotEmpty()) (writing ?: ArrayList<PendingStream>().also { writing = it }).add(stream)
            val streams = writing ?: return false
            val storage = core.store.events
            storage.ensureStorage()
            try {
                storage.lockOperation(streams.map { it.action }, unitOfWork)?.let(unitOfWork::add)
                for (stream in streams) {
                    val action = stream.action
                    action.prepareEvents(action.expectedVersionOnServer() ?: 0L, storage.registry, null, stream.session.metadataContext)
                    unitOfWork.add(storage.appendOperation(action, unitOfWork))
                }
                // the snapshots of the inline projections, written after the events by the same composite
                InlineProjections.apply(core, streams)
            } catch (e: Throwable) {
                unqueue(unitOfWork)
                throw e
            }
            return true
        }

        /**
         * Take this save's event operations out again, and the snapshot writes of its inline projections: they are
         * built anew, from the streams, at the next save. A snapshot the save put into a session's identity map
         * goes too, so the next save reads the stored one and applies the events to it once.
         */
        fun unqueue(unitOfWork: UnitOfWork) {
            unitOfWork.removeIf { operation ->
                if (operation is EventOperation) return@removeIf true
                val projected = (operation as? DocumentOperation)?.projectedBy ?: return@removeIf false
                projected.forgetProjected(operation.documentType, operation.id!!)
                true
            }
        }
    }
}
