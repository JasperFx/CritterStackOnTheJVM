package critterstack.events;

import static org.junit.jupiter.api.Assertions.*;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/**
 * JasperFx CoreTests/Core/SequentialGuidTests.cs, PostgreSQL order. Not ported: the SQL Server order (no SQL Server
 * target), and the obsolete {@code CombGuidIdGeneration}.
 */
class SequentialGuidTests {
    private static final byte[] WORKER = {1, 2, 3, 4, 5, 6};

    /** PostgreSQL compares UUIDs byte by byte: the msb, then the lsb, unsigned. */
    private static int comparePostgres(UUID x, UUID y) {
        var high = Long.compareUnsigned(x.getMostSignificantBits(), y.getMostSignificantBits());
        return high != 0 ? high : Long.compareUnsigned(x.getLeastSignificantBits(), y.getLeastSignificantBits());
    }

    private static void shouldIncreaseInPostgresOrder(List<UUID> ids) {
        for (var i = 1; i < ids.size(); i++) {
            if (comparePostgres(ids.get(i - 1), ids.get(i)) >= 0 || ids.get(i - 1).toString().compareTo(ids.get(i).toString()) >= 0) {
                fail("Id " + i + " (" + ids.get(i) + ") does not sort after id " + (i - 1) + " (" + ids.get(i - 1) + ")");
            }
        }
    }

    private static long tickOf(UUID postgresOrdered) {
        return postgresOrdered.getMostSignificantBits();
    }

    private static byte[] workerOf(UUID id) {
        var lsb = id.getLeastSignificantBits();
        var bytes = new byte[6];
        for (var i = 0; i < 6; i++) bytes[i] = (byte) (lsb >>> (56 - 8 * i));
        return bytes;
    }

    private static List<UUID> draw(SequentialGuid generator, int count) {
        var ids = new ArrayList<UUID>(count);
        for (var i = 0; i < count; i++) ids.add(generator.next());
        return ids;
    }

    @Test
    void ids_increase_in_postgres_order() {
        var ids = new ArrayList<UUID>();
        for (var i = 0; i < 100_000; i++) ids.add(SequentialGuid.nextPostgresOrder());
        shouldIncreaseInPostgresOrder(ids);
    }

    @Test
    void the_generator_instances_use_the_shared_generator() {
        // .NET's SequentialGuid.PostgresOrder instance; here, the registry's default stream id generator
        var generator = new EventRegistry().streamIdGenerator();
        var ids = new ArrayList<UUID>();
        for (var i = 0; i < 1000; i++) {
            ids.add(generator.get());
            ids.add(SequentialGuid.nextPostgresOrder());
        }
        shouldIncreaseInPostgresOrder(ids);
    }

    @Test
    void the_tick_is_the_most_significant_part_in_both_orders() {
        var tick = SequentialGuid.ticks(Instant.now());
        var generator = new SequentialGuid(WORKER, () -> tick);
        assertEquals(tick, tickOf(generator.next()));
    }

    @Test
    void the_worker_id_is_in_the_id_in_both_orders() {
        var generator = new SequentialGuid(WORKER, () -> 1000);
        assertArrayEquals(WORKER, workerOf(generator.next()));
    }

    @Test
    void the_shared_generator_uses_one_worker_id() {
        assertArrayEquals(workerOf(SequentialGuid.nextPostgresOrder()), workerOf(SequentialGuid.nextPostgresOrder()));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 4, 7})
    void the_worker_id_has_to_be_six_bytes(int length) {
        assertThrows(IllegalArgumentException.class, () -> new SequentialGuid(new byte[length], null));
    }

    @Test
    void ids_within_one_tick_increase_past_255() {
        var generator = new SequentialGuid(WORKER, () -> 5_000_000);
        var ids = draw(generator, 1000);
        shouldIncreaseInPostgresOrder(ids);
        assertEquals(List.of(5_000_000L), ids.stream().map(SequentialGuidTests::tickOf).distinct().toList());
    }

    @Test
    void a_full_sequence_rolls_over_into_the_next_tick() {
        final long tick = 5_000_000;
        var generator = new SequentialGuid(WORKER, () -> tick);
        var ids = draw(generator, SequentialGuid.MAX_SEQUENCE + 1 + 100);
        shouldIncreaseInPostgresOrder(ids);
        assertEquals(ids.size(), new HashSet<>(ids).size());
        assertEquals(tick, tickOf(ids.get(SequentialGuid.MAX_SEQUENCE)));
        assertEquals(tick + 1, tickOf(ids.get(SequentialGuid.MAX_SEQUENCE + 1)));

        var later = new ArrayList<>(ids);
        later.add(generator.next());
        shouldIncreaseInPostgresOrder(later);
    }

    @Test
    void a_clock_that_goes_backwards_does_not_go_back_in_order() {
        var now = new long[] {10_000_000L};
        var generator = new SequentialGuid(WORKER, () -> now[0]);
        var ids = new ArrayList<UUID>();
        for (var i = 0; i < 100; i++) {
            ids.add(generator.next());
            now[0] += i % 3 == 0 ? -1_000 : 700;
        }
        now[0] = 0;
        ids.add(generator.next());
        shouldIncreaseInPostgresOrder(ids);
    }

    @Test
    void a_generator_that_outlives_the_counter_range_keeps_increasing() {
        final long start = 1_000_000;
        var now = new long[] {start};
        var generator = new SequentialGuid(WORKER, () -> now[0]);
        var ids = new ArrayList<UUID>();

        ids.addAll(draw(generator, 10));
        now[0] = start + SequentialGuid.MAX_OFFSET;
        ids.addAll(draw(generator, 10));
        assertEquals(now[0], tickOf(ids.get(ids.size() - 1)));
        now[0] += 5;
        ids.addAll(draw(generator, 10));
        assertEquals(now[0], tickOf(ids.get(ids.size() - 1)));
        now[0] -= 3;
        ids.addAll(draw(generator, 10));
        ids.addAll(draw(generator, SequentialGuid.MAX_SEQUENCE));

        shouldIncreaseInPostgresOrder(ids);
        assertEquals(ids.size(), new HashSet<>(ids).size());
    }

    @Test
    void a_used_up_counter_carries_on_past_it() {
        final long start = 1_000_000;
        final long last = start + SequentialGuid.MAX_OFFSET;
        var now = new long[] {start};
        var generator = new SequentialGuid(WORKER, () -> now[0]);
        now[0] = last;
        var ids = draw(generator, SequentialGuid.MAX_SEQUENCE + 1 + 10);

        shouldIncreaseInPostgresOrder(ids);
        assertEquals(last, tickOf(ids.get(SequentialGuid.MAX_SEQUENCE)));
        assertEquals(last + 1, tickOf(ids.get(ids.size() - 1)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5})
    void processes_whose_worker_ids_differ_in_any_one_byte_draw_different_ids(int index) {
        final long tick = 7_000_000;
        var other = Arrays.copyOf(WORKER, 6);
        other[index]++;
        var one = new SequentialGuid(WORKER, () -> tick);
        var two = new SequentialGuid(other, () -> tick);
        var ids = new ArrayList<UUID>();
        for (var i = 0; i < 1000; i++) {
            ids.add(one.next());
            ids.add(two.next());
        }
        assertEquals(ids.size(), new HashSet<>(ids).size());
    }

    @Test
    void many_processes_at_the_same_moment_draw_different_ids() {
        final long tick = 7_000_000;
        var random = new SecureRandom();
        var generators = new ArrayList<SequentialGuid>();
        for (var i = 0; i < 200; i++) {
            var worker = new byte[6];
            random.nextBytes(worker);
            generators.add(new SequentialGuid(worker, () -> tick));
        }
        var ids = new ArrayList<UUID>();
        for (var i = 0; i < 500; i++) for (var g : generators) ids.add(g.next());
        assertEquals(ids.size(), new HashSet<>(ids).size());
    }

    @Test
    void the_same_worker_at_the_same_moment_collides() {
        final long tick = 7_000_000;
        assertEquals(new SequentialGuid(WORKER, () -> tick).next(), new SequentialGuid(WORKER, () -> tick).next());
    }

    @Test
    void each_generator_draws_its_own_random_worker_id() {
        assertFalse(Arrays.equals(workerOf(new SequentialGuid().next()), workerOf(new SequentialGuid().next())));
    }

    // JVM addition: ticks are .NET's, so ids from both runtimes interleave by time
    @Test
    void ticks_match_dot_net_ticks() {
        assertEquals(621_355_968_000_000_000L, SequentialGuid.ticks(Instant.EPOCH));
        assertEquals(637_134_336_000_000_000L, SequentialGuid.ticks(Instant.parse("2020-01-01T00:00:00Z")));
        assertEquals(637_134_336_000_000_001L, SequentialGuid.ticks(Instant.parse("2020-01-01T00:00:00.0000001Z")));
    }
}
