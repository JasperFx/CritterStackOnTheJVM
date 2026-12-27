package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The JVM's own: JasperFx has no tests of {@code WatchedObservable} and {@code ConditionalWaiter}. */
class WatchedObservableTests {
    private sealed interface State { }
    private record Started(int number) implements State { }
    private record Stopped(int number) implements State { }

    private final SpyLogger logger = new SpyLogger();
    private final WatchedObservable<State> observable = new WatchedObservable<>(logger);

    @Test
    void every_observer_is_told_in_order_until_it_unsubscribes() throws Exception {
        var first = new CopyOnWriteArrayList<State>();
        var second = new CopyOnWriteArrayList<State>();
        Consumer<State> observer = first::add;
        var subscription = observable.subscribe(observer);
        observable.subscribe(observer); // told once
        observable.subscribe(second::add);
        observable.publish(new Started(1));
        observable.publish(new Stopped(2));
        waitFor(() -> second.size() == 2);
        subscription.close();
        observable.publish(new Started(3));
        waitFor(() -> second.size() == 3);
        assertEquals(List.of(new Started(1), new Stopped(2)), first);
        assertEquals(List.of(new Started(1), new Stopped(2), new Started(3)), second);
    }

    @Test
    void an_observer_that_throws_is_logged_and_the_others_are_told() throws Exception {
        var told = new CountDownLatch(2);
        observable.subscribe(state -> { throw new ArithmeticException(); });
        observable.subscribe(state -> told.countDown());
        observable.publish(new Started(1));
        observable.publish(new Started(2));
        await(told);
        assertTrue(logger.logged(ArithmeticException.class));
    }

    /** On .NET two subscriptions at the same time can lose one. */
    @Test
    void no_subscription_is_lost_when_many_come_at_once() throws Exception {
        var told = new CopyOnWriteArrayList<Integer>(); // captured, so that each lambda is an observer of its own
        var threads = IntStream.range(0, 500).mapToObj(i -> Thread.ofVirtual().start(() -> observable.subscribe(state -> told.add(i)))).toList();
        for (var thread : threads) thread.join();
        assertEquals(500, observable.observers());
        observable.close();
        assertEquals(0, observable.observers());
    }

    @Test
    void a_waiter_gets_the_first_state_that_matches_and_stops_listening() throws Exception {
        var waiter = new ConditionalWaiter<>(Stopped.class, state -> state.number() > 1, observable, Duration.ofSeconds(10));
        observable.publish(new Stopped(1));
        observable.publish(new Started(2));
        observable.publish(new Stopped(3));
        observable.publish(new Stopped(4));
        assertEquals(new Stopped(3), waiter.await());
        waitFor(() -> observable.observers() == 0);
    }

    /** On .NET a waiter whose time is up stays subscribed. */
    @Test
    void a_waiter_whose_time_is_up_says_so_and_stops_listening() throws Exception {
        var waiter = new ConditionalWaiter<>(Stopped.class, state -> true, observable, Duration.ofMillis(50));
        observable.publish(new Started(1));
        var thrown = assertThrows(TimeoutException.class, waiter::await);
        assertEquals("Did not reach the expected state or message in time", thrown.getMessage());
        waitFor(() -> observable.observers() == 0);
    }

    /** What an application hangs on the future runs elsewhere, so it cannot hold up the next state. */
    @Test
    void what_follows_a_waiter_does_not_hold_up_the_observable() throws Exception {
        var gate = new CountDownLatch(1);
        var following = new CountDownLatch(1);
        var told = new CountDownLatch(2);
        new ConditionalWaiter<>(Started.class, state -> true, observable, Duration.ofSeconds(10)).completion().thenAccept(state -> {
            following.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        observable.subscribe(state -> told.countDown());
        observable.publish(new Started(1));
        await(following);
        observable.publish(new Started(2));
        await(told);
        gate.countDown();
    }
}
