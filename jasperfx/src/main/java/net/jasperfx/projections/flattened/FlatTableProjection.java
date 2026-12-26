package net.jasperfx.projections.flattened;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.ShardRole;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.internal.ClassLookup;
import net.jasperfx.projections.AsyncShard;
import net.jasperfx.projections.InlineProjection;
import net.jasperfx.projections.InvalidProjectionException;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.ProjectionBase;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteTableData;
import net.jasperfx.projections.ProjectionSource;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;

/**
 * A projection that writes the values of events to one table, a row per stream or per a member of the event.
 * Marten's {@code FlatTableProjection}, as a declaration with no database in it: the table and its columns, what
 * each event type writes ({@link #project}) or deletes ({@link #delete}), and Marten's names for the columns and
 * the functions. The store builds the table and one function per projected event type from the declaration, and
 * its session takes each event's {@link FlatTableStatement} through {@link FlatTableOperations}.
 *
 * <pre>{@code
 * public final class OrderTotals extends FlatTableProjection {
 *     public OrderTotals() {
 *         super("order_totals", SchemaNameSource.DOCUMENT_SCHEMA);
 *         table().addColumn("id", UUID.class).asPrimaryKey();
 *         project(OrderPlaced.class, map -> {
 *             map.map("amount");
 *             map.setValue("status", "open");
 *         });
 *         project(LineAdded.class, map -> map.incrementBy("amount"));
 *         delete(OrderCancelled.class);
 *     }
 * }
 * }</pre>
 *
 * <p>An event type that maps every column but the key makes its row or updates it; one that maps only some of
 * them only updates a row that is there ({@link StatementMap#isPartialMapping()}), as in Marten. Before the
 * projection applies events or names its table for a store, the store calls {@link #configureForStore}.
 */
public class FlatTableProjection extends ProjectionBase implements ProjectionSource, JasperFxProjection {
    private static final String SINGLE_COLUMN_PK_REQUIRED = "Flat table projections require a single column primary key";
    private static final String EMPTY_PROJECTION =
        "Empty flat table projections. Register event handlers by calling the project() or delete() methods";

    private final SchemaNameSource schemaNameSource;
    private final FlatTable table;
    private final ClassLookup<FlatTableEventHandler> handlers = new ClassLookup<>();
    private final List<FlatTableEventHandler> declared = new ArrayList<>();
    private StreamIdentity streamIdentity;

    /**
     * A table named {@code tableName} whose schema follows the store. Until a store is known the table is in
     * {@code public}, where it stays when the source is {@link SchemaNameSource#EXPLICIT}.
     */
    public FlatTableProjection(String tableName, SchemaNameSource schemaNameSource) {
        this("public", tableName, schemaNameSource);
    }

    /** A table in a schema the projection names itself. */
    public FlatTableProjection(String schemaName, String tableName) {
        this(schemaName, tableName, SchemaNameSource.EXPLICIT);
    }

    private FlatTableProjection(String schemaName, String tableName, SchemaNameSource schemaNameSource) {
        this.schemaNameSource = Objects.requireNonNull(schemaNameSource, "schemaNameSource");
        this.table = new FlatTable(schemaName, tableName);
    }

    public SchemaNameSource schemaNameSource() { return schemaNameSource; }

    /** The table being written to: declare its primary key here, and any column no event type's map declares. */
    public FlatTable table() { return table; }

    // ---- what each event type does

    /**
     * Writes values of an event type to the table's columns, in the row of the event's stream.
     *
     * @throws IllegalArgumentException when the type is an event envelope or is not a concrete class
     */
    public <T> void project(Class<T> eventType, Consumer<StatementMap<T>> configure) {
        addProjected(eventType, configure, null);
    }

    /** Writes values of an event type, in the row named by a member of the event. */
    public <T> void project(Class<T> eventType, Consumer<StatementMap<T>> configure, String primaryKeyMemberPath) {
        assertReceivedEventType(eventType);
        addProjected(eventType, configure, MemberPath.resolve(eventType, primaryKeyMemberPath)::read);
    }

    /** Writes values of an event type, in the row the function names. Nothing is read by reflection. */
    public <T> void project(Class<T> eventType, Consumer<StatementMap<T>> configure, Function<? super T, ?> primaryKey) {
        Objects.requireNonNull(primaryKey, "primaryKey");
        addProjected(eventType, configure, data -> primaryKey.apply(eventType.cast(data)));
    }

    private <T> void addProjected(Class<T> eventType, Consumer<StatementMap<T>> configure, Function<Object, Object> primaryKey) {
        assertReceivedEventType(eventType);
        includeType(eventType);

        var map = new StatementMap<>(this, eventType, primaryKey);
        configure.accept(map);
        addHandler(map);
    }

    /**
     * Deletes the row of the event's stream when an event of this type is met.
     *
     * @throws IllegalArgumentException when the type is an event envelope or is not a concrete class
     */
    public <T> void delete(Class<T> eventType) {
        addDeleter(eventType, null);
    }

    /** Deletes the row named by a member of the event. */
    public <T> void delete(Class<T> eventType, String primaryKeyMemberPath) {
        assertReceivedEventType(eventType);
        addDeleter(eventType, MemberPath.resolve(eventType, primaryKeyMemberPath)::read);
    }

    /** Deletes the row the function names. Nothing is read by reflection. */
    public <T> void delete(Class<T> eventType, Function<? super T, ?> primaryKey) {
        Objects.requireNonNull(primaryKey, "primaryKey");
        addDeleter(eventType, data -> primaryKey.apply(eventType.cast(data)));
    }

    private <T> void addDeleter(Class<T> eventType, Function<Object, Object> primaryKey) {
        assertReceivedEventType(eventType);
        includeType(eventType);
        addHandler(new EventDeleter<>(table, eventType, primaryKey));
    }

    // the last declaration for an event type is the one that counts, as in Marten
    private void addHandler(FlatTableEventHandler handler) {
        declared.removeIf(existing -> existing.eventType() == handler.eventType());
        declared.add(handler);
        handlers.put(handler.eventType(), handler);
    }

    private static void assertReceivedEventType(Class<?> eventType) {
        Objects.requireNonNull(eventType, "eventType");
        if (EventEnvelope.class.isAssignableFrom(eventType)) {
            throw new IllegalArgumentException(
                "EventEnvelope cannot be used as the event type in this usage. Please use the actual event type");
        }
        if (eventType.isInterface() || java.lang.reflect.Modifier.isAbstract(eventType.getModifiers())) {
            throw new IllegalArgumentException("The event type in this usage must be a specific concrete event type");
        }
    }

    /** What each event type does, in the order the types were declared. */
    public List<FlatTableEventHandler> handlers() { return List.copyOf(declared); }

    /** What the projection does for an event class, or null. The class is matched exactly, as in Marten. */
    public FlatTableEventHandler handlerFor(Class<?> eventType) { return handlers.get(eventType); }

    // ---- the store

    /**
     * What a store tells the projection before it uses it: its two schemas, of which the table moves to the
     * one its {@link #schemaNameSource()} names, and how its streams are identified, which is the primary key
     * of a row that is its stream. The table is then registered to be emptied by a rebuild. A store passes its
     * schema names as it holds them.
     */
    public void configureForStore(String documentSchemaName, String eventSchemaName, StreamIdentity streamIdentity) {
        this.streamIdentity = Objects.requireNonNull(streamIdentity, "streamIdentity");
        switch (schemaNameSource) {
            case DOCUMENT_SCHEMA -> table.moveToSchema(documentSchemaName);
            case EVENT_SCHEMA -> table.moveToSchema(eventSchemaName);
            case EXPLICIT -> { }
        }

        var cleanup = new DeleteTableData(table.qualifiedName());
        if (!options().cleanUps().contains(cleanup)) options().deleteDataInTableOnTeardown(table.qualifiedName());
    }

    /**
     * The statement one event gives, or null for an event type the projection does not handle.
     *
     * @throws IllegalStateException before {@link #configureForStore}
     */
    public FlatTableStatement statementFor(EventEnvelope<?> event) {
        var handler = handlers.get(event.eventType());
        if (handler == null) return null;
        if (streamIdentity == null) {
            throw new IllegalStateException(
                "Flat table projection '" + name() + "' was not configured for a store: call configureForStore first");
        }
        return handler.statementFor(event, streamIdentity);
    }

    /**
     * Queues the statement of each event the projection handles, in order.
     *
     * @throws IllegalStateException when the session cannot take a flat table's statements
     */
    @Override
    public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        FlatTableOperations target = null;
        for (var event : events) {
            var statement = statementFor(event);
            if (statement == null) continue;
            if (target == null) {
                if (!(operations instanceof FlatTableOperations flatTableOperations)) {
                    throw new IllegalStateException(
                        operations.getClass().getName() + " cannot write a flat table: it is not a FlatTableOperations");
                }
                target = flatTableOperations;
            }
            target.queueFlatTableStatement(table, event.eventType(), statement);
        }
    }

    // ---- the source

    @Override
    public void assembleAndAssertValidity() {
        var messages = new ArrayList<String>();
        if (table.primaryKeyColumns().size() != 1) messages.add(SINGLE_COLUMN_PK_REQUIRED);
        if (handlers.isEmpty()) messages.add(EMPTY_PROJECTION);
        if (!messages.isEmpty()) throw new InvalidProjectionException(messages);
    }

    @Override
    public SubscriptionType type() { return SubscriptionType.FLAT_TABLE_PROJECTION; }

    @Override
    public List<ShardName> shardNames() {
        return List.of(ShardName.compose(name(), version()));
    }

    @Override
    public Class<?> implementationType() { return getClass(); }

    @Override
    public List<AsyncShard> shards() {
        return List.of(new AsyncShard(options(), ShardRole.PROJECTION, ShardName.compose(name(), version()), this, this));
    }

    @Override
    public InlineProjection buildForInline() {
        return (operations, streams) -> {
            var events = new ArrayList<EventEnvelope<?>>();
            for (var stream : streams) events.addAll(stream.events());
            apply(operations, events);
        };
    }
}
