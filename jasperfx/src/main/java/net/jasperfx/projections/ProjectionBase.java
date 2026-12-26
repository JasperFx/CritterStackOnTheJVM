package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * What every projection of the multi-stream, event and composite families has: a name, a version, a lifecycle
 * and the options of its asynchronous shards. JasperFx's {@code ProjectionBase}.
 *
 * <p>The name and the version are part of the shard's name, which a store keeps in its progression table.
 */
public abstract class ProjectionBase extends EventFilterable implements PublishesTypes {
    private final List<Class<?>> publishedTypes = new ArrayList<>();
    private AsyncOptions options = new AsyncOptions();
    private String name;
    private int version = 1;
    private ProjectionLifecycle lifecycle = ProjectionLifecycle.ASYNC;

    protected ProjectionBase() {
        this.name = getClass().getSimpleName();
    }

    /** The options of this projection's asynchronous shards. */
    public AsyncOptions options() { return options; }

    /** Hands this projection another projection's options, for a wrapper that stands in for it. */
    protected void replaceOptions(AsyncOptions sourceOptions) {
        this.options = Objects.requireNonNull(sourceOptions, "sourceOptions");
    }

    /** The projection's name in the daemon. The simple name of the class unless set. */
    public String name() { return name; }

    public void name(String name) {
        this.name = Objects.requireNonNull(name, "name");
    }

    /**
     * The version of the projection's definition. A version other than 1 is a shard of its own beside the
     * earlier one, which is how a changed projection is deployed while the old one keeps running. 1 by default.
     */
    public int version() { return version; }

    /** @throws IllegalArgumentException when the version is negative */
    public void version(int version) {
        if (version < 0) throw new IllegalArgumentException("A projection version cannot be negative");
        this.version = version;
    }

    /** JasperFx's {@code OverwriteVersion}, for the code that reads a version from an annotation. */
    public void overwriteVersion(int version) {
        version(version);
    }

    /** See {@link AsyncOptions#gateSideEffectsBehindPriorVersion()}. */
    public boolean gateSideEffectsBehindPriorVersion() { return options.gateSideEffectsBehindPriorVersion(); }

    public void gateSideEffectsBehindPriorVersion(boolean value) { options.gateSideEffectsBehindPriorVersion(value); }

    /** When the projection runs. {@link ProjectionLifecycle#ASYNC} unless set. */
    public ProjectionLifecycle lifecycle() { return lifecycle; }

    public void lifecycle(ProjectionLifecycle lifecycle) {
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    }

    /**
     * Finishes the projection's configuration and checks it, when the projection is registered.
     *
     * @throws InvalidProjectionException when the projection cannot run as configured
     */
    public void assembleAndAssertValidity() {
    }

    /** Records a document type this projection writes. */
    protected void registerPublishedType(Class<?> publishedType) {
        publishedTypes.add(publishedType);
    }

    /** The document types this projection writes: the ones it registered and its options' storage types, once each. */
    @Override
    public Collection<Class<?>> publishedTypes() {
        var types = new LinkedHashSet<Class<?>>(publishedTypes);
        types.addAll(options.storageTypes());
        return List.copyOf(types);
    }
}
