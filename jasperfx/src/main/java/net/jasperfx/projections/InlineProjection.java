package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;

/**
 * A projection applied in the save that appends its events. JasperFx's {@code IInlineProjection<TOperations>},
 * blocking.
 */
public interface InlineProjection {
    void apply(StorageOperations operations, List<StreamAction> streams);
}
