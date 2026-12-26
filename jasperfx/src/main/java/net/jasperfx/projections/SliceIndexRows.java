package net.jasperfx.projections;

import java.util.List;

/** The slice index rows one batch of a projection adds. JasperFx's {@code SliceIndexRows}. */
public record SliceIndexRows(String projectionName, int projectionVersion, Class<?> identityType, List<SliceIndexEntry> entries) {
}
