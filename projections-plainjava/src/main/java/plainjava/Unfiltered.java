package plainjava;

import critterstack.projections.EventEnvelope;
import critterstack.projections.SingleStreamProjection;
import java.util.UUID;

/** Neither sealed nor declared: every event reaches it, and the store cannot filter. */
public class Unfiltered extends SingleStreamProjection<Long, UUID, Object> {
    @Override
    public Long evolve(Long count, UUID id, EventEnvelope<?> event) {
        return (count == null ? 0L : count) + 1;
    }
}
