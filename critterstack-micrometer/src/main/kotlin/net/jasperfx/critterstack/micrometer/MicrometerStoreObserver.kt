package net.jasperfx.critterstack.micrometer

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import net.jasperfx.marten.StoreOptions
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.StoreObserver

/**
 * [StoreObserver] (#10) as Micrometer observations and meters (#15). Set it on a store with
 * `StoreOptions.Builder.observer(...)`; the store binds it to its name ([forStore]), which becomes the tag `store.name`.
 *
 * - One observation, [COMMAND], for each command and each session save, from its first attempt to its outcome: a timer
 *   through Micrometer's meter handler and a span through its tracing handler, whichever the registry has. A failed
 *   attempt that is re-run is an event of it.
 * - [FLUSH_OPERATIONS] and [FLUSH_ROUND_TRIPS] for each flush, in any transaction.
 * - [EVENTS_REPLAYED], Marten's histogram, for each fetch for writing, with Marten's two tags and no other.
 * - A counter for each of the observer's callbacks about something that went wrong outside a command.
 *
 * **The observation opens no scope.** It is the child of whatever is current when the command starts, and nothing
 * becomes its child: the ids a session opened inside a command starts with ([TraceContextCorrelationSource]) are the
 * caller's, as for a session opened outside one, and a callback that never comes can leave no scope open on a
 * pooled thread.
 *
 * Thread-safe; one instance may serve several stores.
 */
class MicrometerStoreObserver private constructor(
    private val observations: ObservationRegistry,
    private val meters: MeterRegistry,
    private val storeName: String,
) : StoreObserver {
    /** Observations go to [observations] and the meters that are not an observation's to [meters]. */
    constructor(observations: ObservationRegistry, meters: MeterRegistry) : this(observations, meters, StoreOptions.DEFAULT_STORE_NAME)

    /** The commands running on a thread, innermost first. Every callback of a command comes on the thread that runs it. */
    private val running = ThreadLocal<Running?>()

    private val flushesOfUnitsOfWork = Flushes(CommandKind.UnitOfWork)
    private val flushesOfCommands = Flushes(CommandKind.Command)

    private val eventsReplayedByFetches: Meter.MeterProvider<DistributionSummary> =
        DistributionSummary.builder(EVENTS_REPLAYED).baseUnit("events")
            .description("Events read back and folded into the aggregate by a single fetchForWriting call").withRegistry(meters)

    override fun forStore(storeName: String): StoreObserver =
        if (storeName == this.storeName) this else MicrometerStoreObserver(observations, meters, storeName)

    override fun commandStarted(kind: CommandKind) {
        if (observations.isNoop) return
        running.set(Running(kind, running.get()))
    }

    override fun phaseStarted(phase: Phase, attempt: Int) {
        val command = running.get() ?: return
        when (phase) {
            Phase.Acquire -> {
                command.mode = TransactionMode.OWNED
                start(command)
            }
            Phase.Execute -> if (command.mode == null) {
                command.mode = TransactionMode.JOINED
                start(command)
            }
            Phase.AfterCommit -> command.afterCommit = true
            else -> {}
        }
        command.attempt = attempt
        command.context?.attempts = attempt
    }

    override fun flushed(kind: CommandKind, pages: Int, operations: Int) {
        (if (kind == CommandKind.UnitOfWork) flushesOfUnitsOfWork else flushesOfCommands).record(pages, operations)
        val command = running.get() ?: return
        if (command.kind != kind) return
        command.context?.let {
            it.flushed = true
            it.operations = operations
            it.roundTrips = pages
            it.outcome = null // an earlier attempt's
        }
    }

    override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) {
        val command = running.get() ?: return
        if (command.kind != kind) return
        if (command.mode == null) start(command) // it failed before it asked for a connection
        val context = command.context ?: return
        context.attempts = attempt
        context.outcome = outcome
        context.flushed = false
        // the event's counter is tagged with what the context holds now; an application's own convention is left alone
        if (context.defaultConvention) context.addLowCardinalityKeyValues(StoreCommandConvention.getLowCardinalityKeyValues(context))
        command.observation!!.event(ATTEMPT_FAILED)
    }

    override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) {
        val command = running.get() ?: return
        // The commit of a joined command's transaction, reported while another command runs, is not this one's
        if (command.kind != kind || !command.afterCommit) return
        command.context?.let {
            it.committed = true
            it.outcome = null
        }
        stop(command)
    }

    override fun commandFailed(kind: CommandKind, attempts: Int, outcome: Outcome, failure: Throwable) {
        val command = running.get() ?: return
        if (command.kind != kind) return
        command.context?.let {
            it.outcome = outcome
            it.failureType = failure.javaClass
            command.observation!!.error(StoreCommandFailure(failure, outcome))
        }
        stop(command)
    }

    /** The commit is somebody else's and may never come: the command's own work, and its observation, end here. */
    override fun commandHandedOver(kind: CommandKind, attempts: Int, elapsedNanos: Long) {
        val command = running.get() ?: return
        if (command.kind != kind) return
        command.context?.handedOver = true
        stop(command)
    }

    override fun fetchedForWriting(aggregateType: Class<*>, plan: String, eventsReplayed: Int) {
        // A composite with no registry in it drops every value: Spring Boot's, until an exporter is there
        if (meters is CompositeMeterRegistry && meters.registries.isEmpty()) return
        eventsReplayedByFetches.withTags("aggregate.type", aggregateType.canonicalName ?: aggregateType.name, "fetch.plan", plan)
            .record(eventsReplayed.toDouble())
    }

    override fun sequencePrefetchFailed(sequenceName: String, failure: Throwable) =
        counter(HILO_PREFETCH_FAILURES, "failures", "Background reservations of a HiLo block that failed", "sequence.name", sequenceName).increment()

    override fun eventAppendFunctionReplaced(found: String, expected: String) =
        counter(APPEND_FUNCTION_REPLACED, "migrations", "Migrations that replaced another form of the event append function").increment()

    override fun tombstoneWriteFailed(tombstones: Int, failure: Throwable) =
        counter(TOMBSTONES_FAILED, "events", "Tombstones of failed saves that were not written").increment(tombstones.toDouble())

    override fun eventSequencesUnfilled(events: Int, sqlState: String?) =
        counter(SEQUENCES_UNFILLED, "events", "Event sequence numbers failed saves may have left unfilled").increment(events.toDouble())

    private fun counter(name: String, unit: String, description: String, vararg tags: String): Counter =
        Counter.builder(name).baseUnit(unit).description(description).tags("store.name", storeName).tags(*tags).register(meters)

    private fun start(command: Running) {
        if (command.observation != null) return
        val context = StoreCommandContext(storeName, command.kind)
        context.transactionMode = command.mode
        command.context = context
        command.observation = Observation.createNotStarted(null, StoreCommandConvention, { context }, observations).start()
    }

    private fun stop(command: Running) {
        val outer = command.outer
        if (outer == null) running.remove() else running.set(outer)
        command.observation?.stop()
    }

    override fun toString(): String = "MicrometerStoreObserver($storeName)"

    /** One command on its thread, from [commandStarted] to its last callback. */
    private class Running(val kind: CommandKind, val outer: Running?) {
        var mode: TransactionMode? = null
        var attempt = 0
        var afterCommit = false
        var context: StoreCommandContext? = null
        var observation: Observation? = null
    }

    /** The two summaries of one kind of command, registered with the observer so that a flush looks nothing up. */
    private inner class Flushes(kind: CommandKind) {
        private val operations = summary(FLUSH_OPERATIONS, "operations", "Operations written by one flush", kind)
        private val roundTrips = summary(FLUSH_ROUND_TRIPS, "round_trips", "Round trips one flush took", kind)

        fun record(pages: Int, operations: Int) {
            this.operations.record(operations.toDouble())
            roundTrips.record(pages.toDouble())
        }

        private fun summary(name: String, unit: String, description: String, kind: CommandKind): DistributionSummary =
            DistributionSummary.builder(name).baseUnit(unit).description(description)
                .tags("store.name", storeName, "command.kind", StoreCommandConvention.kind(kind)).register(meters)
    }

    companion object {
        /** The observation of one command or session save: a timer of this name, and a span. */
        const val COMMAND: String = "marten.command"
        /** How many operations one flush wrote. */
        const val FLUSH_OPERATIONS: String = "marten.flush.operations"
        /** How many round trips one flush took: 1 unless the unit of work was paged. */
        const val FLUSH_ROUND_TRIPS: String = "marten.flush.round_trips"
        /** Marten's name: how many events one fetch for writing replayed ([StoreObserver.fetchedForWriting]). */
        const val EVENTS_REPLAYED: String = "marten.fetch_for_writing.events_replayed"
        /** [StoreObserver.sequencePrefetchFailed]. */
        const val HILO_PREFETCH_FAILURES: String = "marten.hilo.prefetch_failures"
        /** [StoreObserver.eventAppendFunctionReplaced]. */
        const val APPEND_FUNCTION_REPLACED: String = "marten.event.append_function_replaced"
        /** [StoreObserver.tombstoneWriteFailed]. */
        const val TOMBSTONES_FAILED: String = "marten.event.tombstones_failed"
        /** [StoreObserver.eventSequencesUnfilled]. */
        const val SEQUENCES_UNFILLED: String = "marten.event.sequences_unfilled"

        private val ATTEMPT_FAILED = Observation.Event.of("attempt.failed", "attempt failed")
    }
}
