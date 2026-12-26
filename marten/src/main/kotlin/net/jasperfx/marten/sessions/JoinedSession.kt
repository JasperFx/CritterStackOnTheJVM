package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionOptions
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.TransactionStrategy
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A [DocumentSession] inside a transaction a framework manages, and what the framework's integration needs to end it
 * well: `critterstack-spring`'s transaction-bound session is built on this.
 *
 * **For framework integrations, not for applications.** An application's own session never joins a transaction (#19):
 * open one from the store, or use the session its framework's integration provides.
 *
 * The integration opens one per transaction, hands [session] to the application, calls [saveForCommit] once just
 * before the commit and [close] once the transaction is over. The transaction itself, its connection and what must
 * wait for its commit all come from the [TransactionStrategy], which must not own its transactions
 * (`ownsTransaction()` false). Like a session, it belongs to one thread at a time.
 */
class JoinedSession private constructor(private val impl: SessionImpl, private val lifetime: JoinedLifetime) : AutoCloseable {
    /**
     * The session. Its `saveChanges()` writes what is queued, in one round trip, and commits nothing. The versions
     * the save wrote reach the documents at once, so that the same transaction can store them again; the listeners'
     * `afterCommit` waits for the commit.
     */
    val session: DocumentSession get() = impl

    /** True while a write is queued that no save has sent. */
    val hasPendingWork: Boolean get() = impl.core.hasPendingWork

    /**
     * Why the transaction must not commit, or null: a save in it failed, or a rollback to a savepoint undid work that
     * had been queued before the savepoint. The integration refuses the commit, whatever the application did with
     * the exception.
     */
    val failure: Throwable? get() = lifetime.failure

    /**
     * The save at the end of the transaction: one round trip for everything queued, none when nothing is. Afterwards
     * the session still reads and refuses every write, with [reason] as the message, since nothing would save it.
     */
    fun saveForCommit(reason: String) {
        lifetime.finalSave = true
        try {
            impl.saveChanges()
        } finally {
            impl.core.sealedBecause = reason
        }
    }

    /** Refuse every write from here on, with [reason] as the message. */
    fun seal(reason: String) {
        impl.core.sealedBecause = reason
    }

    /** What is queued now, for [rollbackTo]: taken when a savepoint is created in the transaction. */
    fun savepoint(): Savepoint {
        val core = impl.core
        val operations = Collections.newSetFromMap(IdentityHashMap<StorageOperation, Boolean>())
        operations.addAll(core.pendingOperations())
        val streams = IdentityHashMap<PendingStream, Int>()
        core.streams?.forEach { streams[it] = it.action.events().size }
        return Savepoint(lifetime.saves, core.hasPendingWork, operations, streams, lifetime.failure)
    }

    /**
     * The transaction was rolled back to a savepoint: drop what was queued since [savepoint]. Null stands for a
     * savepoint older than the session, before which it had queued nothing.
     *
     * - What was queued before the savepoint stays queued. The documents of the dropped writes leave the identity map.
     * - A save sent since then has been undone by the server, and the session forgets every document and version it
     *   knew. When that save also carried work queued before the savepoint, that work is gone, so [failure] is set.
     * - An aggregate fetched for writing whose events went with the savepoint is read again by the next `fetchLatest`.
     * - Events added since then to a stream that already had some cannot be taken out of it: [failure] is set.
     */
    fun rollbackTo(savepoint: Savepoint?) {
        val from = savepoint ?: NOTHING
        val core = impl.core
        val sessions = listOf(impl) + (core.nested?.values ?: emptyList())
        if (lifetime.saves != from.saves) {
            core.discardPendingWork()
            sessions.forEach(SessionImpl::forgetEverything)
            sessions.forEach(SessionImpl::forgetRolledBackEvents)
            lifetime.failure = from.failure ?: if (!from.pending) null else IllegalStateException(
                "A nested transaction called saveChanges() and was rolled back, and the save also carried work the outer transaction " +
                    "had queued before it. That work is undone, so the outer transaction cannot commit. Call saveChanges() before " +
                    "starting a nested transaction that saves by itself.")
            return
        }
        for (operation in ArrayList(core.pendingOperations())) {
            if (operation !in from.operations && operation is DocumentOperation) sessions.forEach { it.forgetWrite(operation) }
        }
        if (core.pendingOperations().isNotEmpty()) core.unitOfWork.removeIf { it !in from.operations }
        core.streams?.removeIf { it !in from.streams }
        sessions.forEach(SessionImpl::forgetRolledBackEvents)
        val grown = core.streams?.any { it.action.events().size != from.streams[it] } == true
        lifetime.failure = from.failure ?: if (!grown) null else IllegalStateException(
            "A nested transaction was rolled back after it added events to a stream the outer transaction was already appending to. " +
                "The events cannot be taken out of that append, so the outer transaction cannot commit.")
    }

    /** End the session: what is still queued is dropped, and nothing is sent. The transaction is the framework's. */
    override fun close() = impl.close()

    override fun toString(): String = "JoinedSession($impl)"

    /** What a session had queued at one moment of its transaction. */
    class Savepoint internal constructor(
        internal val saves: Int,
        internal val pending: Boolean,
        internal val operations: Set<StorageOperation>,
        internal val streams: Map<PendingStream, Int>,
        internal val failure: Throwable?,
    )

    companion object {
        private val NOTHING = Savepoint(0, false, emptySet(), emptyMap(), null)

        /**
         * A session of [store] in the transactions of [strategy], with the tracking, tenant, timeout, listeners and
         * concurrency checks of [options]. Their isolation level has to be the default, because the transaction's is
         * the framework's to set.
         */
        @JvmStatic
        fun open(store: DocumentStore, options: SessionOptions, strategy: TransactionStrategy): JoinedSession {
            require(!strategy.ownsTransaction()) { "$strategy commits its own transactions; a joined session needs one that does not" }
            requireDefaultIsolation(options)
            val (session, lifetime) = store.openJoinedSession(options, strategy)
            return JoinedSession(session, lifetime)
        }

        /** Refuse [options] that ask for an isolation level: the transaction's is set where the transaction starts. */
        @JvmStatic
        fun requireDefaultIsolation(options: SessionOptions) = require(options.isolationLevel == IsolationLevel.READ_COMMITTED) {
            "A session in a framework's transaction cannot choose ${options.isolationLevel}: set the isolation level where the transaction " +
                "starts (in Spring, @Transactional(isolation = ...))"
        }
    }
}
