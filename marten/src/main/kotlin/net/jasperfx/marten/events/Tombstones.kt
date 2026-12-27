package net.jasperfx.marten.events

import net.jasperfx.events.ArchivedStreamException
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.SequentialGuid
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.Tombstone
import net.jasperfx.marten.DocumentStore
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.RetryPolicy
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import java.sql.SQLException

/**
 * The tombstones of one store (#43): Marten's `EventGraph.TryCreateTombstoneBatch`, `EnqueueTombstones` and
 * `WaitForPendingTombstonesAsync`.
 *
 * A sequence is not transactional. A save that drew sequence numbers for its events and then failed has rolled the
 * events back and kept the numbers, and a reader that walks `mt_events` by `seq_id` (the async daemon's high-water
 * mark) waits at each hole until it gives up on it. So for every number such a save is known to have drawn, the
 * store writes a tombstone: an event of type `tombstone` at that `seq_id`, in the store's tombstone stream, with
 * the row Marten 10.7.0 writes.
 *
 * - **Only numbers the session knows, never a guessed one.** An event carries its sequence when the save read the
 *   answer of the statement that drew it. That is so whatever failed behind it: reading a later answer, a later page,
 *   the commit, a participant, and a later statement of the same round trip, whose answers [SequenceAnswers] keeps
 *   where the driver would drop them (#54). A number the save never read stays unfilled, and the store's observer is
 *   told (`eventSequencesUnfilled`): on a connection that does not unwrap to pgJDBC's, of an append the server
 *   refused after it had drawn, and of an attempt the retry rules replaced. With no number known nothing is written
 *   at all, the tombstone stream's row included.
 * - **In the background, never awaited.** The write runs on a virtual thread of its own, on a connection of its
 *   own, in a transaction of its own: the failed save's caller gets its exception at once, and a save that failed
 *   inside a transaction somebody else still holds does not wait on that transaction (marten#5688). The store
 *   keeps the thread on its list of background work, so [DocumentStore.close] waits for it (marten#6453) and the
 *   cleaners that restart the sequence wait for it first.
 * - **Attempted four times,** as JasperFx's `RetryBlock` attempts it: once, then after 50, 100 and 250
 *   milliseconds. A write that fails for good leaves the hole and is told to the store's observer
 *   (`tombstoneWriteFailed`); it fails nothing else.
 * - **A closed store writes none:** the hole stays, and the observer is told.
 *
 * Both statements end in `on conflict do nothing`, so a write is safe to repeat and a number that turns out to be
 * taken (a commit that reached the server although the client saw it fail) is left alone.
 */
internal class TombstoneWriter(private val store: DocumentStore) {
    /**
     * Marten's `tryApplyTombstoneEventsAsync`, for a save that failed with [failure]: queue a tombstone for every
     * sequence the events of [streams] carry, and tell the observer of the ones that may have been drawn and were
     * never read. [replaced] are the attempts at the save before its last one, when there were any. The events keep the
     * numbers, as in Marten, until the session saves again: a save clears them before it sends anything
     * (`SessionEvents.queue`), so no number is written a second time. Never throws.
     */
    fun enqueueFor(tenantId: String, streams: List<StreamAction>, failure: Throwable, replaced: ReplacedAttempts? = null) {
        try {
            val unread = unreadBy(streams, failure)
            replaced?.restore(streams)
            var known = 0
            for (stream in streams) for (event in stream.events()) if (event.sequence() != 0L) known++
            // Marten: "don't even try to save a tombstone if you don't know the sequence"
            if (known > 0) {
                val sequences = LongArray(known)
                var next = 0
                for (stream in streams) for (event in stream.events()) {
                    val sequence = event.sequence()
                    if (sequence != 0L) sequences[next++] = sequence
                }
                enqueue(tenantId, sequences)
            }
            replaced?.tell()
            tellUnfilled(unread, sqlStateOf(failure))
        } catch (e: Exception) {
            // The save's own failure is the one its caller is to see
            failed(0, e)
        }
    }

    /**
     * How many of the events that carry no sequence may have drawn one in the attempt that failed with [failure].
     *
     * Only a failure of the database counts (a `SQLException` among the causes, or a driver that turned out to lack a
     * method once it had sent the page): a save the store refused by itself sent nothing, or read every answer. And
     * the append function refuses a version that does not match, an archived stream and a start of a stored stream
     * before it draws anything, and the server runs no statement behind one it refused: so when [failure] names the
     * stream it was refused for, only the events of the streams ahead of it count, and of that stream too unless the
     * function refused it before its loop.
     */
    fun unreadBy(streams: List<StreamAction>, failure: Throwable): Int {
        if (sqlErrorOf(failure) == null && failure !== store.sequenceAnswers.unlinkedBy) return 0
        val refused = refusedStream(streams, failure)
        val state = sqlStateOf(failure)
        val drewNothing = failure is ExistingStreamIdCollisionException ||
            state == AppendEvents.VERSION_MISMATCH || state == AppendEvents.STREAM_ARCHIVED
        var events = 0
        for (stream in streams) {
            if (stream !== refused || !drewNothing) for (event in stream.events()) if (event.sequence() == 0L) events++
            if (stream === refused) break
        }
        return events
    }

    /** Tell the observer of [events] numbers nothing fills, when there are any. */
    fun tellUnfilled(events: Int, sqlState: String?) {
        if (events == 0) return
        try {
            store.options.observer.eventSequencesUnfilled(events, sqlState)
        } catch (_: Exception) {
            // An observer must never turn a handled failure into an unhandled one
        }
    }

    fun sqlStateOf(failure: Throwable): String? = sqlErrorOf(failure)?.sqlState

    /** The stream of [streams] the append function refused, when [failure] is one of its refusals; null when it names none. */
    private fun refusedStream(streams: List<StreamAction>, failure: Throwable): StreamAction? {
        val identity: Any
        val type: StreamActionType
        when (failure) {
            is ExistingStreamIdCollisionException -> { identity = failure.id() ?: return null; type = StreamActionType.START }
            is EventStreamUnexpectedMaxEventIdException -> { identity = failure.id() ?: return null; type = StreamActionType.APPEND }
            is ArchivedStreamException -> { identity = failure.id() ?: return null; type = StreamActionType.APPEND }
            else -> return null
        }
        val storage = store.events
        // the last of them: the same id under several tenants (#49) is several streams, the failure does not name the
        // tenant, and the numbers of a stream ahead of the refused one may have been drawn
        return streams.lastOrNull { it.actionType() == type && it.events().isNotEmpty() && storage.identityOf(it) == identity }
    }

    private fun sqlErrorOf(failure: Throwable): SQLException? {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth++ < MAX_CAUSES) {
            if (current is SQLException) return current
            current = current.cause
        }
        return null
    }

    private fun enqueue(tenantId: String, sequences: LongArray) {
        val background = store.database.background
        val thread = Thread.ofVirtual().name(THREAD_NAME).unstarted {
            try {
                write(tenantId, sequences)
            } finally {
                background.unregister(Thread.currentThread())
            }
        }
        val started = try {
            background.start(thread)
        } catch (_: RuntimeException) {
            false
        }
        if (!started) failed(sequences.size, IllegalStateException("The store is closed: the tombstones of a failed save are not written"))
    }

    private fun write(tenantId: String, sequences: LongArray) {
        var failure: Exception? = null
        for (attempt in 1..ATTEMPTS) {
            try {
                if (attempt > 1) Thread.sleep(pauseBefore(attempt))
                execute(tenantId, sequences)
                return
            } catch (e: InterruptedException) {
                // The store is closing and has waited its command timeout
                Thread.currentThread().interrupt()
                failure = e
                break
            } catch (e: Exception) {
                failure = e
                if (Thread.currentThread().isInterrupted) break
            }
        }
        failed(sequences.size, failure!!)
    }

    /** One attempt: the tombstone stream's row and the tombstones, in one composite, one round trip and one transaction. */
    private fun execute(tenantId: String, sequences: LongArray) {
        val storage = store.events
        val unitOfWork = UnitOfWork()
        unitOfWork.add(EstablishTombstoneStream(storage, tenantId))
        unitOfWork.add(AppendTombstones(storage, tenantId, sequences, unitOfWork))
        val executor = BatchExecutor(store.ownedTransactions, RetryPolicy.Once)
        executor.observer = store.options.observer
        executor.commandTimeoutMillis = store.options.commandTimeout.toMillis()
        executor.sqlLogger = store.sqlLogger
        executor.execute(unitOfWork)
    }

    private fun failed(tombstones: Int, failure: Throwable) {
        try {
            store.options.observer.tombstoneWriteFailed(tombstones, failure)
        } catch (_: Exception) {
            // An observer must never turn a handled failure into an unhandled one
        }
    }

    /** How many tombstone writes are in flight. */
    fun pending(): Int = store.database.background.inFlight(THREAD_NAME)

    /**
     * Marten's `WaitForPendingTombstonesAsync`: wait for the tombstone writes in flight, all together for at most
     * the store's command timeout. Never throws; false when one is still running.
     */
    fun awaitPending(): Boolean = store.database.background.await(THREAD_NAME)

    companion object {
        /** The name of every thread that writes tombstones. */
        const val THREAD_NAME = "marten-tombstones"

        /** How far down a failure's causes the database's error is looked for. */
        private const val MAX_CAUSES = 16

        /** The first attempt, and the three more JasperFx's `RetryBlock` makes (`MaximumAttempts`). */
        private const val ATTEMPTS = 4

        /** JasperFx's `RetryBlock.Pauses`, in milliseconds: the pause before the second, the third and the fourth attempt. */
        private fun pauseBefore(attempt: Int): Long = when (attempt) {
            2 -> 50L
            3 -> 100L
            else -> 250L
        }
    }
}

/**
 * Marten's `EstablishTombstoneStream`: the row of the store's tombstone stream, at version 0 with no type, unless it
 * is there. The tenant is the session's.
 */
internal class EstablishTombstoneStream(private val storage: EventStorage, private val tenantId: String) : StorageOperation, EventOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(storage.streamsTable).append(" (id, tenant_id, version, is_archived) values (")
        if (storage.isGuid) builder.appendParameter(storage.tombstoneStreamId) else builder.appendParameter(Tombstone.STREAM_KEY)
        builder.append(", ").appendParameter(tenantId).append(", 0, false) on conflict do nothing")
    }

    override fun toString(): String = "Establish the tombstone stream"
}

/**
 * The tombstones of one failed save, as one statement: for each sequence the row Marten 10.7.0's per-event insert
 * writes (`QuickAppendEventWithVersionOperation` over an `Event<Tombstone>`).
 *
 * - `seq_id` is the failed event's, and `version` is the same number, so that the tombstones of one stream never
 *   meet on the stream's `(stream_id, version)` key (marten#2260);
 * - `stream_id` is the tombstone stream's and `tenant_id` the session's;
 * - `type` and `mt_dotnet_type` are the tombstone's .NET names, `data` is `{}` and `bdata` null;
 * - `timestamp` is `-infinity`: Marten binds the event's timestamp, which nobody set, and Npgsql sends .NET's first
 *   instant so;
 * - `id` is a sequential Guid, and the metadata columns stay null.
 */
internal class AppendTombstones(
    private val storage: EventStorage,
    private val tenantId: String,
    sequences: LongArray,
    unitOfWork: UnitOfWork,
) : StorageOperation, EventOperation {
    private val count = sequences.size
    private val ids = unitOfWork.rentals.rentUuids(count)
    private val numbers = unitOfWork.rentals.rentLongs(count)
    private val mapping = storage.registry.eventMappingFor(Tombstone::class.java)

    init {
        for (i in 0 until count) {
            ids[i] = SequentialGuid.nextPostgresOrder()
            numbers[i] = sequences[i]
        }
    }

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(storage.eventsTable)
            .append(" (data, type, mt_dotnet_type, bdata, id, stream_id, version, timestamp, tenant_id, seq_id) select '{}'::jsonb, ")
            .appendParameter(mapping.eventTypeName()).append("::varchar, ")
            .appendParameter(mapping.javaTypeName()).append("::varchar, null, t.id, ")
        if (storage.isGuid) builder.appendParameter(storage.tombstoneStreamId) else builder.appendParameter(Tombstone.STREAM_KEY).append("::varchar")
        builder.append(", t.seq_id, '-infinity'::timestamptz, ").appendParameter(tenantId).append("::varchar, t.seq_id from unnest(")
            .appendParameter(ids).append(", ").appendParameter(numbers).append(") as t(id, seq_id) on conflict do nothing")
    }

    override fun toString(): String = "Append $count tombstones"
}
