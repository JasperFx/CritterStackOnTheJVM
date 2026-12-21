package subjects

import critterstack.projections.EventEnvelope
import critterstack.projections.Evolver
import critterstack.projections.Evolvers
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.lang.invoke.LambdaMetafactory
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.function.BiConsumer

/**
 * Spike 3 Q3/Q5: per-event dispatch cost of a mutable aggregate, one event per op, cycling four event types.
 * B/op from -prof gc is what dispatch itself allocates (the aggregate mutates; envelopes are pre-built).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
open class DispatchBenchmark {
    private val id = UUID.randomUUID()
    private lateinit var events: Array<EventEnvelope<*>>
    private var i = 0
    private val meter = Meter()
    private lateinit var generated: Evolver<Meter>
    private lateinit var explicit: Evolver<Meter>
    private lateinit var discovered: ClassValue<BiConsumer<Meter, Any>?>

    @Setup
    fun setup() {
        events = arrayOf(
            EventEnvelope.of(Deposited(5), 1, 1, id), EventEnvelope.of(Withdrawn(2), 2, 2, id),
            EventEnvelope.of(Noted("n"), 3, 3, id), EventEnvelope.of(Closed, 4, 4, id),
        )
        generated = Evolvers.forAggregate(Meter::class.java)
        explicit = Evolvers.forProjection(ExplicitMeterProjection())
        discovered = runtimeDiscovery()
    }

    private fun next(): EventEnvelope<*> { val e = events[i]; i = (i + 1) and 3; return e }

    @Benchmark fun handWrittenWhen(bh: Blackhole) = bh.consume(HandWrittenMeter.evolve(meter, next()))

    @Benchmark fun generatedEvolver(bh: Blackhole) = bh.consume(generated.evolve(meter, id, next()))

    @Benchmark fun explicitEvolveAdapter(bh: Blackhole) = bh.consume(explicit.evolve(meter, id, next()))

    /** Optional Q3: reflection once at startup, then a LambdaMetafactory-built BiConsumer per event type. */
    @Benchmark fun runtimeDiscovery(bh: Blackhole) {
        val e = next()
        val data = e.data()!!
        discovered.get(data.javaClass)?.accept(meter, data)
        bh.consume(meter)
    }

    /** Builds one BiConsumer per single-argument `apply` (the two-argument shape is left out: same cost, more code). */
    private fun runtimeDiscovery(): ClassValue<BiConsumer<Meter, Any>?> {
        val lookup = MethodHandles.lookup()
        val table = HashMap<Class<*>, BiConsumer<Meter, Any>>()
        for (m in Meter::class.java.methods) {
            if (m.name != "apply" || m.parameterCount != 1) continue
            val target = lookup.unreflect(m)
            val site = LambdaMetafactory.metafactory(
                lookup, "accept", MethodType.methodType(BiConsumer::class.java),
                MethodType.methodType(Void.TYPE, Any::class.java, Any::class.java), target, target.type(),
            )
            @Suppress("UNCHECKED_CAST")
            table[m.parameterTypes[0]] = site.target.invoke() as BiConsumer<Meter, Any>
        }
        return object : ClassValue<BiConsumer<Meter, Any>?>() { override fun computeValue(type: Class<*>) = table[type] }
    }
}
