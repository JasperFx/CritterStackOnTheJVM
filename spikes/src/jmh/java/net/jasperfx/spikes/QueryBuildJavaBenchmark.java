package net.jasperfx.spikes;

import static net.jasperfx.marten.query.Members.bind;
import static net.jasperfx.marten.query.Members.member;

import java.util.concurrent.TimeUnit;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.query.ComparableGetter;
import net.jasperfx.marten.query.ComparablePath;
import net.jasperfx.marten.query.Queries;
import net.jasperfx.marten.testing.queries.InteropQueryChild;
import net.jasperfx.marten.testing.queries.InteropQueryInner;
import net.jasperfx.marten.testing.queries.InteropQuerySummary;
import net.jasperfx.marten.testing.queries.InteropQueryTarget;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * The query DSL spike (#28): the Java forms of {@code QueryBuildBenchmark}'s three queries (see
 * {@code QueryDslBenchmark.kt}). In Java a member is a method reference, and the library reads the method it names
 * from the reference's {@code SerializedLambda} at every call: {@code …Filter} and {@code …Build} pay for that read,
 * once for each member named.
 *
 * <p>{@code methodReferenceRead} is one such read alone. {@code methodReferenceCached} is what a cache keyed by the
 * reference's class would pay instead (a {@code ClassValue} lookup): the spike did not build one, and this is the
 * measurement behind that choice.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class QueryBuildJavaBenchmark {
    private BenchStore bench;
    private QuerySession session;
    private int number = 5;

    private final ClassValue<ComparablePath<InteropQueryTarget, Integer>> cache = new ClassValue<>() {
        @Override
        protected ComparablePath<InteropQueryTarget, Integer> computeValue(Class<?> type) {
            return member(InteropQueryTarget::getNumber);
        }
    };

    @Setup
    public void setup() {
        bench = new BenchStore();
        session = bench.getSession();
    }

    @TearDown
    public void tearDown() {
        bench.close();
    }

    @Benchmark
    public void methodReferenceRead(Blackhole bh) {
        bh.consume(member(InteropQueryTarget::getNumber));
    }

    @Benchmark
    public void methodReferenceCached(Blackhole bh) {
        ComparableGetter<InteropQueryTarget, Integer> getter = InteropQueryTarget::getNumber;
        bh.consume(cache.get(getter.getClass()));
    }

    @Benchmark
    public void nestedGtFilter(Blackhole bh) {
        bh.consume(member(InteropQueryTarget::getInner).then(InteropQueryInner::getNumber).gt(number));
    }

    @Benchmark
    public void nestedGtBuild(Blackhole bh) {
        bh.consume(Queries.query(session, InteropQueryTarget.class)
            .where(member(InteropQueryTarget::getInner).then(InteropQueryInner::getNumber).gt(number)).toCommand());
    }

    @Benchmark
    public void anyGtFilter(Blackhole bh) {
        bh.consume(member(InteropQueryTarget::getChildren).any(member(InteropQueryChild::getNumber).gt(number)));
    }

    @Benchmark
    public void anyGtBuild(Blackhole bh) {
        bh.consume(Queries.query(session, InteropQueryTarget.class)
            .where(member(InteropQueryTarget::getChildren).any(member(InteropQueryChild::getNumber).gt(number))).toCommand());
    }

    @Benchmark
    public void selectFlatFilter(Blackhole bh) {
        bh.consume(bind(InteropQuerySummary::getName, member(InteropQueryTarget::getName)));
        bh.consume(bind(InteropQuerySummary::getNumber, member(InteropQueryTarget::getNumber)));
    }

    @Benchmark
    public void selectFlatBuild(Blackhole bh) {
        bh.consume(Queries.query(session, InteropQueryTarget.class)
            .select(InteropQuerySummary.class,
                bind(InteropQuerySummary::getName, member(InteropQueryTarget::getName)),
                bind(InteropQuerySummary::getNumber, member(InteropQueryTarget::getNumber)))
            .toCommand());
    }
}
