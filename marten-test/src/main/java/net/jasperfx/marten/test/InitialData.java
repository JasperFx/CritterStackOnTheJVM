package net.jasperfx.marten.test;

import net.jasperfx.marten.DocumentStore;

/**
 * A set of data a test run starts from: Marten's {@code IInitialData}. A fixture names its sets
 * ({@link StoreFixture#initialData()}); they are stored when the fixture's store is first built and again by every
 * reset ({@link StoreData#resetAllData}).
 *
 * <pre>{@code
 * InitialData users = store -> {
 *     try (DocumentSession session = store.lightweightSession()) {
 *         session.store(new User("ada"), new User("bob"));
 *         session.saveChanges();
 *     }
 * };
 * }</pre>
 *
 * <p>A set is responsible for not duplicating its own data: give its documents fixed ids, or store them with
 * {@code store}, which replaces.
 */
@FunctionalInterface
public interface InitialData {
    /** Store this set's data in {@code store}. */
    void populate(DocumentStore store) throws Exception;
}
