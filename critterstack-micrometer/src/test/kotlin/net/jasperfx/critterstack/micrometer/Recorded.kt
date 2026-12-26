package net.jasperfx.critterstack.micrometer

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import io.micrometer.observation.ObservationRegistry

/** An observation registry with Micrometer's own meter handler, the long task timer included, and every context seen. */
class Recorded(tracing: TestTracing? = null) {
    val meters: MeterRegistry = SimpleMeterRegistry()
    val started = ArrayList<StoreCommandContext>()
    val stopped = ArrayList<StoreCommandContext>()
    val observations: ObservationRegistry = tracing?.observations() ?: ObservationRegistry.create()
    val observer = MicrometerStoreObserver(observations, meters)

    /** Keeps the context of every command it is told of. */
    val handler: ObservationHandler<Observation.Context>
        get() = object : ObservationHandler<Observation.Context> {
            override fun supportsContext(context: Observation.Context) = context is StoreCommandContext
            override fun onStart(context: Observation.Context) { synchronized(started) { started += context as StoreCommandContext } }
            override fun onStop(context: Observation.Context) { synchronized(started) { stopped += context as StoreCommandContext } }
        }

    init {
        observations.observationConfig()
            .observationHandler(DefaultMeterObservationHandler.builder(meters).includeActiveObservationLongTaskTimer(true).build())
            .observationHandler(handler)
    }

    /** `kind/mode/outcome/attempts/exception` of every timer, with its count. */
    fun commands(): Map<String, Long> = meters.find(MicrometerStoreObserver.COMMAND).timers().associate { timer ->
        listOf("command.kind", "transaction.mode", "command.outcome", "command.attempts", "exception").joinToString("/") { timer.id.getTag(it)!! } to timer.count()
    }

    /** Observations that were started and not stopped. */
    fun active(): Int = meters.find(MicrometerStoreObserver.COMMAND + ".active").longTaskTimers().sumOf { it.activeTasks() }

    /** Every tag value of every meter, and every key value of every observation. */
    fun values(): List<String> = meters.meters.flatMap { m -> m.id.tags.map { it.value } } + stopped.flatMap { c -> c.allKeyValues.map { it.value } }
}
