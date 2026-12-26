package net.jasperfx.projections;

import java.util.List;

/**
 * A projection that groups by event tags. A store reads the tag types to know which tags the projection's
 * events must be loaded with. JasperFx's {@code ITagGroupedProjection}.
 */
public interface TagGroupedProjection {
    List<Class<?>> identityTagTypes();
}
