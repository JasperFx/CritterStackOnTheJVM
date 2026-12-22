package net.jasperfx.events;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Sequential UUIDs that sort in creation order in PostgreSQL: JasperFx's {@code SequentialGuid} (PostgreSQL order).
 * The 64 most significant bits are the .NET tick (100 ns since 0001-01-01 UTC), then a 6-byte worker id random per
 * generator, then a 16-bit sequence within the tick. PostgreSQL compares UUIDs byte by byte, which is that order.
 *
 * <p>Ticks match .NET's {@code DateTime.UtcNow.Ticks}, so ids from a JVM and a .NET process interleave by time.</p>
 */
public final class SequentialGuid {
    static final int SEQUENCE_BITS = 16;
    static final int MAX_SEQUENCE = (1 << SEQUENCE_BITS) - 1;
    static final long MAX_OFFSET = (1L << (63 - SEQUENCE_BITS)) - 1;
    static final int WORKER_ID_LENGTH = 6;

    /** .NET ticks at the Unix epoch. */
    static final long UNIX_EPOCH_TICKS = 621_355_968_000_000_000L;

    private static final SequentialGuid SHARED = new SequentialGuid();

    private final LongSupplier clock;
    private final long baseTick;
    private final long worker; // the 6 worker bytes, in the order they are compared, in the high 48 bits
    // (tick - baseTick) << 16 | sequence, one below the first id
    private final AtomicLong state = new AtomicLong(-1);
    private final Object overflowLock = new Object();
    private long overflowTick = Long.MIN_VALUE;
    private int overflowSequence;

    /** A generator with a random worker id on the system clock. */
    public SequentialGuid() {
        this(randomWorkerId(), null);
    }

    /** For tests: a fixed worker id and a clock of .NET ticks. */
    public SequentialGuid(byte[] workerId, LongSupplier ticks) {
        if (workerId == null || workerId.length != WORKER_ID_LENGTH) {
            throw new IllegalArgumentException("The worker id has to be " + WORKER_ID_LENGTH + " bytes");
        }
        this.clock = ticks;
        this.baseTick = now();
        long w = 0;
        for (var b : workerId) w = (w << 8) | (b & 0xFF);
        this.worker = w << 16;
    }

    /** The next id from the process-wide generator. */
    public static UUID nextPostgresOrder() {
        return SHARED.next();
    }

    /** .NET ticks for an instant. */
    public static long ticks(Instant instant) {
        return UNIX_EPOCH_TICKS + instant.getEpochSecond() * 10_000_000L + instant.getNano() / 100;
    }

    private static byte[] randomWorkerId() {
        var bytes = new byte[WORKER_ID_LENGTH];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private long now() {
        return clock != null ? clock.getAsLong() : ticks(Instant.now());
    }

    /** The next id from this generator. */
    public UUID next() {
        long offset = now() - baseTick;
        if (offset < 0) offset = 0;

        if (offset <= MAX_OFFSET) {
            long floor = offset << SEQUENCE_BITS;
            while (true) {
                long current = state.get();
                long candidate = floor > current ? floor : current + 1;
                // current + 1 past Long.MAX_VALUE goes negative: the counter is used up
                if (candidate < 0) break;
                if (state.compareAndSet(current, candidate)) {
                    return compose(baseTick + (candidate >> SEQUENCE_BITS), (int) (candidate & MAX_SEQUENCE));
                }
            }
        }
        return nextAfterOverflow(offset);
    }

    private UUID nextAfterOverflow(long offset) {
        synchronized (overflowLock) {
            // Every tick here is later than the last tick the counter can hold
            long tick = baseTick + Math.max(offset, MAX_OFFSET + 1);
            int sequence;
            if (tick <= overflowTick) {
                tick = overflowTick;
                if (overflowSequence == MAX_SEQUENCE) {
                    tick++;
                    sequence = 0;
                } else {
                    sequence = overflowSequence + 1;
                }
            } else {
                sequence = 0;
            }
            overflowTick = tick;
            overflowSequence = sequence;
            return compose(tick, sequence);
        }
    }

    private UUID compose(long tick, int sequence) {
        return new UUID(tick, worker | (sequence & 0xFFFF));
    }
}
