package sample;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** Explicit sessions from the store: the default way, and it works in every mode. */
@Service
public class OrderQueries {
    private final DocumentStore store;

    public OrderQueries(DocumentStore store) { this.store = store; }

    /** Null when there is no such order. */
    public Order find(UUID id) {
        try (QuerySession session = store.querySession()) { return session.load(Order.class, id); }
    }

    public List<? extends EventEnvelope<?>> history(UUID id) {
        try (QuerySession session = store.querySession()) { return session.getEvents().fetchStream(id); }
    }
}
