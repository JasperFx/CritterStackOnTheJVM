package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.ShardRole;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.daemon.ApplyEventException;
import net.jasperfx.internal.ClassLookup;

/**
 * A projection that is handed each event with the session to write with, and does whatever it likes with it:
 * store a document, delete one, write nothing. JasperFx's {@code JasperFxEventProjectionBase}; a store's own
 * {@code EventProjection} extends it for the store's session.
 *
 * <p>There are two ways to write one, and a projection takes exactly one of them:
 * <ul>
 *   <li>override {@link #apply(StorageOperations, EventEnvelope)} and switch over the event's data;</li>
 *   <li>register a handler per event class in the constructor with {@link #project}, {@link #projectEvent},
 *       {@link #create} or {@link #createFromEvent}.</li>
 * </ul>
 * The handlers are the JVM form of JasperFx's conventional {@code Project}, {@code Create} and {@code Transform}
 * methods, which .NET finds by reflection and dispatches with generated code. Nothing is found by convention
 * here: a handler is registered by the class of the event it takes, and a handler for an interface or a base
 * class takes every event whose data is one.
 *
 * <p>The event types the projection reads are the classes of its handlers, of {@link Handles} on the class and
 * of {@link #includeType}. A projection that overrides {@code apply} and declares none reads every event. The
 * document types of its {@code create} handlers are its published types, which a rebuild clears first unless
 * {@link #deletePublishedTypesOnTeardown(boolean)} is turned off.
 *
 * @param <OPS> the store's session type, which the store hands to {@link #apply(StorageOperations, List)}
 */
public abstract class EventProjectionBase<OPS extends StorageOperations> extends ProjectionBase
    implements ProjectionSource, JasperFxProjection {

    private final Class<OPS> operationsType;
    private final List<Handler<OPS>> handlers = new ArrayList<>();
    private final ClassLookup<Handler<OPS>> handlerByEventClass = new ClassLookup<>();
    // what the lookup holds for an event class no handler takes
    private final Handler<OPS> none = new Handler<>(Void.class, (event, operations) -> { });
    private final boolean overridesApply;
    private ProjectionExceptions projectionExceptions = new ProjectionExceptions();

    private record Handler<OPS>(Class<?> eventType, BiConsumer<EventEnvelope<?>, OPS> action) {
    }

    /** @param operationsType the store's session type, which every session handed to this projection is */
    protected EventProjectionBase(Class<OPS> operationsType) {
        this.operationsType = Objects.requireNonNull(operationsType, "operationsType");
        var canonical = getClass().getCanonicalName();
        name(canonical != null ? canonical : getClass().getName());

        try {
            overridesApply = getClass().getMethod("apply", StorageOperations.class, EventEnvelope.class).getDeclaringClass()
                != EventProjectionBase.class;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- handlers, registered in the constructor

    /** An event whose data is an {@code E} is handed to the handler with the session. */
    protected <E> void project(Class<E> eventType, BiConsumer<? super E, ? super OPS> handler) {
        Objects.requireNonNull(handler, "handler");
        addHandler(eventType, (event, operations) -> handler.accept(eventType.cast(event.data()), operations));
    }

    /** An event whose data is an {@code E} is handed to the handler, with its metadata, and the session. */
    @SuppressWarnings("unchecked")
    protected <E> void projectEvent(Class<E> eventType, BiConsumer<? super EventEnvelope<E>, ? super OPS> handler) {
        Objects.requireNonNull(handler, "handler");
        addHandler(eventType, (event, operations) -> handler.accept((EventEnvelope<E>) event, operations));
    }

    /**
     * An event whose data is an {@code E} makes a document, which is stored. JasperFx's conventional
     * {@code Create} and {@code Transform}. The document type is a published type of the projection.
     */
    protected <E, D> void create(Class<E> eventType, Class<D> documentType, Function<? super E, ? extends D> create) {
        Objects.requireNonNull(create, "create");
        publish(documentType);
        addHandler(eventType, (event, operations) -> storeCreated(operations, create.apply(eventType.cast(event.data()))));
    }

    /** As {@link #create}, from the event with its metadata. */
    @SuppressWarnings("unchecked")
    protected <E, D> void createFromEvent(
        Class<E> eventType, Class<D> documentType, Function<? super EventEnvelope<E>, ? extends D> create) {
        Objects.requireNonNull(create, "create");
        publish(documentType);
        addHandler(eventType, (event, operations) -> storeCreated(operations, create.apply((EventEnvelope<E>) event)));
    }

    private void publish(Class<?> documentType) {
        Objects.requireNonNull(documentType, "documentType");
        if (!publishedTypes().contains(documentType)) registerPublishedType(documentType);
    }

    private void storeCreated(OPS operations, Object document) {
        if (document != null) storeEntity(operations, document);
    }

    private void addHandler(Class<?> eventType, BiConsumer<EventEnvelope<?>, OPS> action) {
        Objects.requireNonNull(eventType, "eventType");
        for (var handler : handlers) {
            if (handler.eventType() == eventType) {
                throw new IllegalArgumentException(
                    getClass().getName() + " already has a handler for " + eventType.getName());
            }
        }
        handlers.add(new Handler<>(eventType, action));
        handlerByEventClass.clear();
        if (!includedEventTypes().contains(eventType)) includeType(eventType);
    }

    /** Stores a document a {@code create} handler made, through the store's session. */
    protected abstract void storeEntity(OPS operations, Object entity);

    // ---- applying

    /**
     * Applies one event. Override this to write the projection as one method; left alone, it hands the event to
     * the handler registered for its data, and an event with no handler is passed over.
     */
    public void apply(OPS operations, EventEnvelope<?> event) {
        var handler = handlerFor(event.data().getClass());
        if (handler != null) handler.action().accept(event, operations);
    }

    private Handler<OPS> handlerFor(Class<?> dataType) {
        var found = handlerByEventClass.computeIfAbsent(dataType, type -> {
            for (var handler : handlers) {
                if (handler.eventType() == type) return handler;
            }
            for (var handler : handlers) {
                if (handler.eventType().isAssignableFrom(type)) return handler;
            }
            return none;
        });
        return found == none ? null : found;
    }

    /**
     * Applies a page of events in order. A failure is wrapped in an {@link ApplyEventException} that names the
     * event and this projection, unless the projection's {@link #projectionExceptions()} call it transient.
     *
     * @throws ClassCastException when the session is not the store's session type
     */
    @Override
    public final void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        var session = operationsType.cast(operations);
        for (var event : events) {
            try {
                apply(session, event);
            } catch (RuntimeException e) {
                if (projectionExceptions.isExceptionTransient(e)) throw e;
                throw new ApplyEventException(event, e, getClass());
            }
        }
    }

    /** Reads what a page's events refer to before they are applied. Nothing unless overridden. */
    public void enrichEvents(ProjectionSession session, List<EventEnvelope<?>> events) {
    }

    private void applyInline(StorageOperations operations, List<StreamAction> streams) {
        var events = new ArrayList<EventEnvelope<?>>();
        for (var stream : streams) events.addAll(stream.events());
        enrichEvents(operations, events);
        apply(operations, events);
    }

    /** Which failures of this projection are transient. An instance of its own unless a store hands it its own. */
    public ProjectionExceptions projectionExceptions() { return projectionExceptions; }

    public void projectionExceptions(ProjectionExceptions projectionExceptions) {
        this.projectionExceptions = Objects.requireNonNull(projectionExceptions, "projectionExceptions");
    }

    // ---- what the projection is

    /** The store's session type. */
    public Class<OPS> operationsType() { return operationsType; }

    @Override
    public SubscriptionType type() { return SubscriptionType.EVENT_PROJECTION; }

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
        return this::applyInline;
    }

    /**
     * Whether a rebuild clears the documents of the projection's published types first. True by default; turn
     * it off for a projection that writes into storage a rebuild must not empty.
     */
    public boolean deletePublishedTypesOnTeardown() { return options().deletePublishedTypesOnTeardown(); }

    public void deletePublishedTypesOnTeardown(boolean value) { options().deletePublishedTypesOnTeardown(value); }

    // an event projection can publish several document types, and a subclass's constructor runs after this one,
    // so the teardown targets are registered when the projection is, and only once
    private void registerPublishedTypesForTeardown() {
        if (!deletePublishedTypesOnTeardown()) return;

        for (var publishedType : List.copyOf(publishedTypes())) {
            if (options().storageTypes().contains(publishedType)) continue;
            options().deleteViewTypeOnTeardown(publishedType);
        }
    }

    /**
     * @throws InvalidProjectionException when the projection both overrides {@code apply} and registers handlers,
     *                                    or does neither
     */
    @Override
    public final void assembleAndAssertValidity() {
        registerPublishedTypesForTeardown();

        for (var type : HandledEvents.of(getClass())) {
            if (!includedEventTypes().contains(type)) includeType(type);
        }

        if (overridesApply) {
            if (!handlers.isEmpty()) {
                throw new InvalidProjectionException(
                    "Event projections can be written by either overriding the apply() method or by registering handlers, but not both");
            }
        } else if (handlers.isEmpty()) {
            throw new InvalidProjectionException("EventProjection " + getClass().getName()
                + " has no valid projection operations. Override apply(operations, event), or register handlers in"
                + " the constructor with project(...), projectEvent(...), create(...) or createFromEvent(...).");
        }
    }
}
