package net.jasperfx.marten.sessions

import net.jasperfx.events.Event
import net.jasperfx.events.StreamAction
import net.jasperfx.marten.events.AggregateEvolver
import net.jasperfx.marten.events.SingleStreamSource
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.weasel.QueryHandler

/**
 * The inline projections of one save (#8, #50). They run when the save's streams have been prepared and before its
 * unit of work is built, so what they write is written by the composite that appends the events, after them.
 *
 * A single-stream projection is Marten's `JasperFxSingleStreamProjectionBase.ApplyAsync`. For each one and each stream
 * of the save that holds an event the projection handles (whatever aggregate type the stream was started with):
 *
 * 1. the stored snapshot is read for a stream that is appended to, never for one that is started. Every such read
 *    of the save goes in ONE round trip. A session that keeps an identity map for the type (an identity session,
 *    `useIdentityMapFor`) takes the document it holds and reads nothing, as Marten's identity-map storage does; a
 *    lightweight session always reads the row;
 * 2. the save's events are applied to it in order;
 * 3. a snapshot that comes out is given the stream's id and the version of the last event, and stored through its
 *    document storage at revision 0, which the statement turns into the stream's version; a null where a snapshot
 *    was stored deletes it, by the mapping's own delete; a null where there was none writes nothing.
 *
 * The version of the last event is the one the client can know before the save: the real one for a start, and 0
 * for a plain append, which `mt_quick_append_events` numbers on the server. So the JSON of a snapshot written by a
 * plain append holds 0 in its version member, as Marten's does, and `mt_version` holds the stream's version; a load
 * gives the member the column's value.
 */
internal object InlineProjections {
    /**
     * Run every inline projection of the store over [streams], each of which has events and has been prepared, in the
     * order they were registered: Marten's `ProcessEventsAsync`. Single-stream projections that were registered next
     * to one another read their snapshots together, in one round trip (Marten reads each projection's apart); any
     * other kind runs alone between them, since it may read what an earlier one queued.
     */
    fun apply(core: SessionCore, streams: List<PendingStream>) {
        val sources = core.store.options.projections.inline
        if (sources.isEmpty() || streams.isEmpty()) return
        core.projecting {
            var operations: SessionProjectionOperations? = null
            var actions: List<StreamAction>? = null
            var i = 0
            while (i < sources.size) {
                val source = sources[i]
                if (source is SingleStreamSource) {
                    var end = i + 1
                    while (end < sources.size && sources[end] is SingleStreamSource) end++
                    @Suppress("UNCHECKED_CAST")
                    snapshots(core, sources.subList(i, end) as List<SingleStreamSource>, streams)
                    i = end
                } else {
                    val all = actions ?: java.util.List.copyOf(streams.map { it.action }).also { actions = it }
                    source.buildForInline().apply(operations ?: streams[0].session.root.projectionOperations.also { operations = it }, all)
                    i++
                }
            }
        }
    }

    /** Queue the snapshot writes of [streams] for each of [sources]. */
    fun snapshots(core: SessionCore, sources: List<SingleStreamSource>, streams: List<PendingStream>) {
        var slices: ArrayList<Slice<*>>? = null
        for (source in sources) {
            @Suppress("UNCHECKED_CAST")
            val type = source.aggregateType() as Class<Any>
            val evolver = source.evolver
            var storage: DocumentStorage<Any>? = null
            for (stream in streams) {
                if (!appliesTo(evolver, stream.action.events())) continue
                val found = storage ?: core.store.documents.storageFor(type).also { storage = it }
                (slices ?: ArrayList<Slice<*>>().also { slices = it }).add(Slice(type, found, evolver, stream, core.store.events.isGuid))
            }
        }
        val all = slices ?: return
        var reads = false
        for (slice in all) if (slice.enlist(core)) reads = true
        if (reads) core.read()
        for (slice in all) slice.apply()
    }

    /** JasperFx's `AppliesTo`: a projection that names no event type takes every stream; a sub-class of a named type counts. */
    private fun appliesTo(evolver: AggregateEvolver<*>, events: List<Event<*>>): Boolean {
        val handled = evolver.handledEventTypes()
        if (handled.isEmpty()) return true
        for (event in events) {
            val data = event.data() ?: continue
            for (type in handled) if (type.isInstance(data)) return true
        }
        return false
    }

    /** One projection over one stream of the save: JasperFx's `EventSlice`. */
    private class Slice<T : Any>(
        private val type: Class<T>,
        private val storage: DocumentStorage<T>,
        private val evolver: AggregateEvolver<T>,
        stream: PendingStream,
        guid: Boolean,
    ) {
        private val action = stream.action
        private val session = stream.session
        private val identity: Any = storage.streamIdentityKey(if (guid) action.id() else action.key())
        private var stored: T? = null
        private var read: Capture<T>? = null

        /** Ask for the stored snapshot, unless the stream is new or the session's identity map holds the document. True when there is something to read. */
        fun enlist(core: SessionCore): Boolean {
            if (action.isStarting) return false
            // Marten reads through the session's own storage only with UseIdentityMapForAggregates, and otherwise
            // through one that tracks nothing
            if (core.store.options.events.useIdentityMapForAggregates) {
                stored = session.trackedDocumentsFor(type)?.get(identity)?.takeIf(type::isInstance)?.let(type::cast)
            }
            if (stored != null) return false
            val handler: QueryHandler<T> = storage.loadHandler(identity, session)
            read = Capture(handler).also { core.batch.enlist(it) }
            return true
        }

        fun apply() {
            val before: T? = stored ?: read?.value
            var snapshot: T? = before
            val events = action.events()
            for (event in events) snapshot = evolver.evolve(snapshot, identity, session.projectionSession, event)
            if (snapshot != null) {
                storage.setIdentity(snapshot, identity)
                storage.applyStreamVersion(snapshot, events[events.size - 1].version())
                session.storeProjected(type, storage, identity, snapshot)
            } else if (before != null) {
                session.deleteProjected(type, storage, identity)
            }
        }
    }
}
