package net.jasperfx.critterstack.micrometer

import io.micrometer.common.KeyValue
import io.micrometer.common.KeyValues
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationConvention
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import java.sql.SQLException

/** Whose transaction a command ran in, as far as a [net.jasperfx.weasel.StoreObserver] can tell. */
enum class TransactionMode {
    /** The store committed it: owned (A) and Spring-started (B) transactions, and one a session holds until its save. */
    OWNED,

    /** The transaction outlives the command, and somebody else ends it: a joined one (C) or a caller's connection. */
    JOINED,
}

/**
 * What is known about one command while it is observed: the context of the observation
 * [MicrometerStoreObserver.COMMAND]. An `ObservationHandler`, a filter or a `GlobalObservationConvention` of the
 * application's own reads it. It holds no stream id, no tenant id and no document or event.
 */
class StoreCommandContext internal constructor(
    /** The name of the store (`StoreOptions.storeName`). */
    val storeName: String,
    val kind: CommandKind,
) : Observation.Context() {
    /** Null until the first attempt asked for a connection, or began in a transaction it was given. */
    var transactionMode: TransactionMode? = null
        internal set

    /** The attempt that is running, or the last one: 1 for a command that was not re-run. 0 before the first. */
    var attempts: Int = 0
        internal set

    /** How the last failed attempt was classified; null while none has failed, and again once the command committed. */
    var outcome: Outcome? = null
        internal set

    /** True once the command committed. */
    var committed: Boolean = false
        internal set

    /** True once the command returned in a transaction somebody else has yet to end. */
    var handedOver: Boolean = false
        internal set

    /** True once the writes of the last attempt were all sent and accepted. */
    var flushed: Boolean = false
        internal set

    /** The operations the last flush wrote. */
    var operations: Int = 0
        internal set

    /** The round trips the last flush took. */
    var roundTrips: Int = 0
        internal set

    /** The class of what the command failed with, or null. */
    var failureType: Class<out Throwable>? = null
        internal set

    /** Whether the key values are [StoreCommandConvention]'s, and not a global convention's of the application. */
    internal var defaultConvention = false
}

/**
 * The key values of a command's observation. The low-cardinality ones are tags of its timer, so every value comes from
 * a fixed set; the counts are high-cardinality, so they reach a span and never a meter.
 */
internal object StoreCommandConvention : ObservationConvention<StoreCommandContext> {
    private const val NONE = KeyValue.NONE_VALUE

    override fun supportsContext(context: Observation.Context): Boolean = context is StoreCommandContext

    override fun getName(): String = MicrometerStoreObserver.COMMAND

    override fun getContextualName(context: StoreCommandContext): String = when (context.kind) {
        CommandKind.UnitOfWork -> "marten unit of work"
        CommandKind.Command -> "marten command"
    }

    override fun getLowCardinalityKeyValues(context: StoreCommandContext): KeyValues {
        context.defaultConvention = true
        return lowCardinality(context)
    }

    private fun lowCardinality(context: StoreCommandContext): KeyValues = KeyValues.of(
        "command.attempts", attempts(context.attempts),
        "command.kind", kind(context.kind),
        "command.outcome", outcome(context),
        "exception", context.failureType?.let { it.simpleName.ifEmpty { it.name } } ?: NONE,
        "store.name", context.storeName,
        "transaction.mode", when (context.transactionMode) {
            TransactionMode.OWNED -> "owned"
            TransactionMode.JOINED -> "joined"
            null -> NONE
        },
    )

    override fun getHighCardinalityKeyValues(context: StoreCommandContext): KeyValues =
        if (!context.flushed) KeyValues.empty()
        else KeyValues.of("flush.operations", context.operations.toString(), "flush.round_trips", context.roundTrips.toString())

    fun kind(kind: CommandKind): String = when (kind) {
        CommandKind.UnitOfWork -> "unit_of_work"
        CommandKind.Command -> "command"
    }

    fun outcome(context: StoreCommandContext): String {
        val failed = context.outcome
        return when {
            context.committed -> "committed"
            failed != null -> outcome(failed)
            context.handedOver -> "handed_over"
            else -> NONE
        }
    }

    fun outcome(outcome: Outcome): String = when (outcome) {
        Outcome.NotStarted -> "not_started"
        Outcome.RolledBack -> "rolled_back"
        Outcome.DiedUncommitted -> "died_uncommitted"
        Outcome.StaleSnapshot -> "stale_snapshot"
        Outcome.Conflict -> "conflict"
        Outcome.Deterministic -> "deterministic"
        Outcome.Unknown -> "unknown"
    }

    /** The number of attempts is a setting of the application's (`maxAttempts`), so a tag of it needs an end. */
    fun attempts(attempts: Int): String = when {
        attempts <= 0 -> NONE
        attempts < 10 -> attempts.toString()
        else -> "10+"
    }
}

/**
 * What a failed command's observation is given as its error, in place of the exception itself. A tracing handler writes
 * an error's message onto the span (Brave as the tag `error`), and the messages of the store and of PostgreSQL name
 * stream ids and document ids (`Key (id)=(…) already exists`). This one's message is the exception's class, the
 * outcome and the SQLSTATE; its stack trace is the exception's own frames. The exception reaches the caller untouched.
 */
class StoreCommandFailure internal constructor(failure: Throwable, outcome: Outcome) :
    RuntimeException(describe(failure, outcome), null) {
    init { stackTrace = failure.stackTrace }

    /** The frames are the failure's: taking this thread's first would be thrown away. */
    override fun fillInStackTrace(): Throwable = this

    private companion object {
        fun describe(failure: Throwable, outcome: Outcome): String {
            val state = sqlState(failure)
            val text = failure.javaClass.name + " (" + StoreCommandConvention.outcome(outcome)
            return if (state == null) "$text)" else "$text, SQLSTATE $state)"
        }

        fun sqlState(failure: Throwable): String? {
            var cause: Throwable? = failure
            var depth = 0
            while (cause != null && depth++ < 16) {
                if (cause is SQLException && cause.sqlState != null) return cause.sqlState
                cause = cause.cause
            }
            return null
        }
    }
}
