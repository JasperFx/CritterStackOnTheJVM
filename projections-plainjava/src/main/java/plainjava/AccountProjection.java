package plainjava;

import critterstack.projections.EventEnvelope;
import critterstack.projections.SingleStreamProjection;
import java.util.UUID;

/** The Java path: override evolve, switch over a sealed type. No annotation processor, no Kotlin. */
public class AccountProjection extends SingleStreamProjection<Account, UUID, AccountEvents> {
    @Override
    public Account evolve(Account snapshot, UUID id, EventEnvelope<? extends AccountEvents> event) {
        return switch (event.data()) {
            case AccountEvents.Opened o -> new Account(o.owner(), 0, 1);
            case AccountEvents.Deposited d -> new Account(snapshot.owner(), snapshot.balance() + d.amount(), snapshot.events() + 1);
            case AccountEvents.Closed c -> null; // delete
        };
    }
}
