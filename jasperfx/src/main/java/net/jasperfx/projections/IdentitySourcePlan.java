package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.List;

/**
 * Where a store reads the events of one identity of a projection: which of the stream, the tags and the slice
 * index to read, and how. JasperFx's {@code IdentitySourcePlan}.
 *
 * @param stream        whether to read the identity's stream
 * @param tagTypes      the tag types to read by
 * @param sliceIndex    whether to read the slice index
 * @param asRecorded    whether the indexed events are the identity's as they are, without grouping again
 * @param acrossTenants whether a scan reads every tenant's events
 */
public record IdentitySourcePlan(
    IdentityAccess access, boolean stream, List<Class<?>> tagTypes, boolean sliceIndex, boolean asRecorded, boolean acrossTenants) {

    public IdentitySourcePlan {
        tagTypes = List.copyOf(tagTypes);
    }

    public static IdentitySourcePlan forStream(IdentityAccess access) {
        return new IdentitySourcePlan(access, true, List.of(), false, false, false);
    }

    public static IdentitySourcePlan scanOnly(IdentityAccess access) {
        return new IdentitySourcePlan(access, false, List.of(), false, false, false);
    }

    /** The sources read, in the order they are read: a scan alone when the access is not exact. */
    public List<IdentityEventSource> sources() {
        if (!access.exact()) return List.of(IdentityEventSource.SCAN);

        var sources = new ArrayList<IdentityEventSource>(3);
        if (stream) sources.add(IdentityEventSource.STREAM);
        if (!tagTypes.isEmpty()) sources.add(IdentityEventSource.TAG);
        if (sliceIndex) sources.add(IdentityEventSource.SLICE_INDEX);
        return sources;
    }
}
