package net.jasperfx.events;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Where a job over a range of events is: the sequence it resumes after and the one it stops after. JasperFx's
 * {@code EventRangeCursor}.
 */
public record EventRangeCursor(String tenantId, long resumeAfter, long stopAfter) {
    /** True when the job has nothing left to read. */
    public boolean isComplete() { return resumeAfter >= stopAfter; }

    /**
     * Reads a cursor from the store's marks: the ceiling under the key, captured and stored when there is none
     * yet, and the cursor stored beside it, 0 when there is none.
     */
    public static EventRangeCursor fromMarks(EventDatabase database, String ceilingKey, String tenantId, LongSupplier captureCeiling) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(captureCeiling, "captureCeiling");

        var stored = database.fetchEventRangeMark(ceilingKey, tenantId);
        long ceiling = stored != null ? stored : database.trySetEventRangeMark(ceilingKey, tenantId, captureCeiling.getAsLong());

        var cursor = database.fetchEventRangeMark(EventRangeMarks.cursorKey(ceilingKey), tenantId);
        return new EventRangeCursor(tenantId, cursor != null ? cursor : 0, ceiling);
    }
}
