package net.jasperfx.marten.testing

import net.jasperfx.weasel.testing.*
import net.jasperfx.weasel.*

import net.jasperfx.events.Event
import net.jasperfx.events.MetadataContext
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.marten.*
import net.jasperfx.marten.events.AppendEvents
import net.jasperfx.marten.events.SerializedEventBody
import java.time.Instant
import java.util.UUID

/**
 * The store's own append of a stream's events (`AppendEvents`, the operation a save queues), for a test that drives
 * a unit of work itself: the events come prepared as a save prepares them, and take their versions and sequences
 * from the function's answer.
 */
class StreamAppend internal constructor(private val operation: AppendEvents) : StorageOperation by operation {
    /** The stream the events go to. */
    val streamId: UUID get() = operation.stream.id()

    /** After success: the version of each event, in order. */
    val versions: List<Long> get() = operation.stream.events().map { it.version() }

    /** After success: the `seq_id` of each event, in order. */
    val sequences: List<Long> get() = operation.stream.events().map { it.sequence() }

    override fun toString(): String = operation.toString()
}

object Fixtures {
    fun json(i: Int) = """{"name":"user-$i","tags":["a","b"],"n":$i}"""

    /** Q1's commit shape: upserts to two tables, a quick append with array parameters, a version-check select. */
    fun commitShape(uow: UnitOfWork, stream: UUID = UUID.randomUUID(), events: Int = 3, expected: Long? = null): StreamAppend {
        uow.add(UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), json(1), UUID.randomUUID()))
        uow.add(UpsertDocument(PipelineStore.USER, UUID.randomUUID(), json(2), UUID.randomUUID()))
        val append = quickAppend(uow, stream, events, expected)
        uow.add(append)
        uow.add(assertStreamVersion(stream, (expected ?: 0L) + events))
        return append
    }

    private val defaultTenant = MetadataContext { StorageConstants.DEFAULT_TENANT_ID }

    /**
     * [events] events appended to [stream] through the store's own operation, with [expected] as the version the
     * stream must be at, or null for no check. The events are bodies written out already, as the command pipeline's
     * are, each with a timestamp of its own.
     */
    fun quickAppend(uow: UnitOfWork, stream: UUID, events: Int, expected: Long?): StreamAppend {
        val storage = PipelineStore.owner.events
        val action = StreamAction(stream, StreamActionType.APPEND).tenantId(StorageConstants.DEFAULT_TENANT_ID)
        if (expected != null) action.expectedVersionOnServer(expected)
        for (i in 0 until events) {
            action.addEvent(
                Event.of(SerializedEventBody("""{"member":"m$i","seq":$i}""")).eventTypeName("member_joined")
                    .timestamp(Instant.ofEpochMilli(1_700_000_000_000L + i)),
            )
        }
        // as a save prepares a stream it appends to: the version it expects is the version it takes the stream to be at
        action.prepareEvents(expected ?: 0L, storage.registry, null, defaultTenant)
        return StreamAppend(AppendEvents(storage, action, uow))
    }

    /** The store's own check that [stream] is at [expected] (Marten's `AssertStreamVersion`), as a save queues it. */
    fun assertStreamVersion(stream: UUID, expected: Long): StorageOperation =
        PipelineStore.owner.events.assertVersionOperation(
            StreamAction.forReference(stream, StorageConstants.DEFAULT_TENANT_ID).expectedVersionOnServer(expected),
        )

    /** The store's own read of a stream's version, as a fetch for writing reads it: 0 for a stream that is not stored. */
    fun streamVersion(stream: UUID): QueryHandler<Long> =
        PipelineStore.owner.events.streamVersion(stream, null, StorageConstants.DEFAULT_TENANT_ID, false)

    /** A unit of work whose `position` statement fails with `kind`; returns it, that index, and its SQL (Q2). */
    fun failingUow(position: String, kind: String): Triple<UnitOfWork, Int, String> {
        val existing = UUID.randomUUID()
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().add(InsertUser(PipelineStore.USER, existing, "{}", UUID.randomUUID(), null, null)))
        val stream = UUID.randomUUID()
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().also { it.add(Fixtures.quickAppend(it, stream, 1, null)) })
        val uow = UnitOfWork()
        val failing: StorageOperation = when (kind) {
            "unique violation" -> InsertUser(PipelineStore.USER, existing, "{}", UUID.randomUUID(), null, null)
            "check violation" -> InsertUser(PipelineStore.USER, UUID.randomUUID(), "{}", UUID.randomUUID(), null, -1)
            "function raising (MT003)" -> Fixtures.quickAppend(uow, stream, 2, expected = 99)
            else -> error(kind)
        }
        val fillers = listOf<StorageOperation>(
            UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), "{}", UUID.randomUUID()),
            InsertUser(PipelineStore.USER, UUID.randomUUID(), "{}", UUID.randomUUID(), null, null), // same table as two of the failures
            Fixtures.quickAppend(uow, UUID.randomUUID(), 1, null),              // same function as the third
        )
        val ops = when (position) {
            "first" -> listOf(failing) + fillers
            "middle" -> listOf(fillers[0], failing, fillers[1], fillers[2])
            else -> fillers + failing
        }
        ops.forEach { uow.add(it) }
        uow.build()
        return Triple(uow, ops.indexOf(failing), uow.pages[0].sql)
    }
}
