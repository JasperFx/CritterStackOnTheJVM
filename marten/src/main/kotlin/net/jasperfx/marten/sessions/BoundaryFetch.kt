package net.jasperfx.marten.sessions

import net.jasperfx.events.Event
import net.jasperfx.events.tags.EventBoundary
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TaggedEventBoundary
import net.jasperfx.marten.events.BoundaryEvents
import net.jasperfx.marten.events.BoundaryRead
import net.jasperfx.marten.events.CaptureTagVersions
import net.jasperfx.marten.events.CapturedTagVersion
import net.jasperfx.marten.events.EventStorage
import net.jasperfx.marten.events.PendingBoundaries
import net.jasperfx.weasel.BatchedQuery

/**
 * One `fetchForWritingByTags` (#51), of the session or of a batch: Marten's `FetchForWritingByTagsHandler`. The versions
 * of the tags and then the events, in one round trip; the save that appends checks the versions.
 */
internal class BoundaryFetch<T : Any>(
    private val session: SessionImpl,
    private val events: SessionEvents,
    private val type: Class<T>,
    query: EventTagQuery,
) {
    private val storage: EventStorage = session.core.store.events
    private val boundary: BoundaryRead
    private val versions: Capture<List<CapturedTagVersion>>
    private val read: Capture<List<Event<*>>>

    init {
        session.assertWritable()
        boundary = storage.boundary(type, query, session.tenantId)
        // a query over registered tag types has been resolved, so the store has tags
        versions = Capture(CaptureTagVersions(storage.tags!!, boundary))
        read = Capture(BoundaryEvents(storage, boundary))
    }

    /** The versions first: see [CaptureTagVersions]. */
    fun enlist(batch: BatchedQuery) {
        storage.ensureStorage()
        batch.enlist(versions)
        batch.enlist(read)
    }

    fun complete(): EventBoundary<T> {
        val selected = read.value ?: emptyList()
        val aggregate = storage.aggregateTagged(type, selected, session.projectionSession)
        boundary.read(selected)
        val core = session.core
        (core.boundaries ?: PendingBoundaries().also { core.boundaries = it }).capture(versions.value ?: emptyList())
        return TaggedEventBoundary(events.boundaryStreams, storage.registry, aggregate, selected)
    }
}
