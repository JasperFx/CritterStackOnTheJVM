package plainjava;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.Handles;
import net.jasperfx.projections.SingleStreamProjection;
import java.util.UUID;

/** No common sealed base: the handled events are declared with @Handles. */
@Handles({AccountEvents.Opened.class, AccountEvents.Deposited.class})
public class AuditProjection extends SingleStreamProjection<Long, UUID, Object> {
    @Override
    public Long evolve(Long count, UUID id, EventEnvelope<?> event) {
        return (count == null ? 0L : count) + 1;
    }
}
