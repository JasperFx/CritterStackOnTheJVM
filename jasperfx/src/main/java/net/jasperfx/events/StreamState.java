package net.jasperfx.events;

import java.time.Instant;
import java.util.UUID;

/**
 * What an event store keeps about one stream, apart from its events: JasperFx's {@code StreamState}. A session's
 * {@code fetchStreamState} returns one, or null for a stream that is not stored.
 *
 * <p>An archived stream has a state too, with {@link #isArchived()} true: the state is the stream's row, and
 * archiving keeps the row.
 *
 * @param id the stream's id, or null in a store whose streams are named by a string (JasperFx gives an empty Guid
 *     there)
 * @param key the stream's key, or null in a store whose streams are named by a {@code UUID}
 * @param version the stream's version: the version of its last event
 * @param aggregateType the aggregate type the stream was started as, or null: for a stream started with no type,
 *     and for one whose type this store has not registered (a stream another deployment wrote still reports its
 *     version and its times)
 * @param lastTimestamp when the stream was last appended to
 * @param created when the stream was started
 * @param isArchived true for an archived stream
 * @param compactedVersion the version through which the stream's events were folded into a compaction snapshot,
 *     and 0 for a stream that was never compacted
 */
public record StreamState(
        UUID id,
        String key,
        long version,
        Class<?> aggregateType,
        Instant lastTimestamp,
        Instant created,
        boolean isArchived,
        long compactedVersion) {
}
