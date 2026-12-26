package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentMapping;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.EventStoreOptions;
import net.jasperfx.marten.StoreOptions;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;

import java.util.List;

/**
 * How the store is configured. Read-only: it has no operation that changes anything, and it sends nothing to the
 * database. It names the application's classes and tables, and never the connection's URL or user.
 */
@Endpoint(id = "critterstack")
public class CritterStackEndpoint {
    private final DocumentStore store;
    private final TransactionMode transactionMode;

    public CritterStackEndpoint(DocumentStore store, TransactionMode transactionMode) {
        this.store = store;
        this.transactionMode = transactionMode;
    }

    @ReadOperation
    public StoreDescriptor store() {
        StoreOptions options = store.getOptions();
        EventStoreOptions events = options.getEvents();
        return new StoreDescriptor(options.getStoreName(), options.getDatabaseSchemaName(), options.getAutoCreate().name(), transactionMode.name(),
            new EventsDescriptor(events.getDatabaseSchemaName(), events.getStreamIdentity().name(), events.getTenancyStyle().name(), events.getAppendMode().name(),
                events.getEventTypes().stream().map(Class::getName).sorted().toList()),
            options.getDocumentMappings().stream().map(CritterStackEndpoint::describe).toList());
    }

    private static DocumentDescriptor describe(DocumentMapping<?> mapping) {
        return new DocumentDescriptor(mapping.getDocumentType().getName(), mapping.getAlias(), mapping.getTableName().getQualifiedName(), mapping.getTenancyStyle().name());
    }

    /** The store. {@code documents} are the registered types; a type first used later is not among them. */
    public record StoreDescriptor(String storeName, String databaseSchemaName, String autoCreate, String transactionMode, EventsDescriptor events, List<DocumentDescriptor> documents) { }

    public record EventsDescriptor(String databaseSchemaName, String streamIdentity, String tenancyStyle, String appendMode, List<String> eventTypes) { }

    public record DocumentDescriptor(String type, String alias, String table, String tenancyStyle) { }
}
