package net.jasperfx.projections;

import java.util.Objects;
import net.jasperfx.events.daemon.ActionType;

/**
 * What a projection decided for one document after a slice's events: the snapshot and what to do with it.
 * .NET returns the pair as a tuple.
 *
 * @param snapshot the document after the events; null when there is none
 */
public record SnapshotAction<S>(S snapshot, ActionType action) {
    public SnapshotAction {
        Objects.requireNonNull(action, "action");
    }

    public static <S> SnapshotAction<S> store(S snapshot) {
        return new SnapshotAction<>(snapshot, ActionType.STORE);
    }

    public static <S> SnapshotAction<S> delete(S snapshot) {
        return new SnapshotAction<>(snapshot, ActionType.DELETE);
    }

    public static <S> SnapshotAction<S> nothing(S snapshot) {
        return new SnapshotAction<>(snapshot, ActionType.NOTHING);
    }
}
