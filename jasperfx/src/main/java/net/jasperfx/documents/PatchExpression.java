package net.jasperfx.documents;

/**
 * A change to a stored document, made in place without loading it: JasperFx's {@code IPatchExpression<T>}. A session
 * hands one out for one document ({@code session.patch(type, id)}); every call adds an action and returns the same
 * expression, and the actions are applied in the order they were added, in one statement, when the session saves.
 * An expression with no action does nothing at the save.
 *
 * <p><b>Naming a member.</b> A {@code path} names a member of the document type by the names the class declares,
 * with a {@code .} between a member and a member of its value: {@code "inner.color"}. The store turns each name into
 * the name it is stored under (its serializer's casing and annotations) and refuses, when the action is added, a path
 * that names no member of the type. After a member that is a map, the next part of the path is a key, as it is
 * stored: {@code "countByRegion.north"}. A path cannot go through a list element, and it cannot name a key that
 * holds a {@code .}.
 *
 * <p><b>By stored name.</b> {@link #setByName}, {@link #deleteByName} and the old name given to {@link #rename}
 * take a name as it is stored, and nothing checks it or changes its case: they reach what the document type does not
 * declare, such as a member that was renamed or removed after documents were stored. These names are provisional: a
 * typed member reference is expected to take the plain names later.
 *
 * <p>An action that the type rules out is refused with an {@link IllegalArgumentException} when it is added: a path
 * that names no member, {@code increment} of a member that is not a number, {@code append}, {@code insert} or
 * {@code remove} on a member that is neither a collection nor a map. A value is not checked against the type of the
 * member it goes into. What follows a member declared as {@code Object} is not checked either.
 *
 * <p>The stored document decides the rest when the session saves. A document with that id that is not stored, is
 * soft-deleted, belongs to another tenant or is not of the type asked for is left alone, and that is not an error.
 *
 * @param <T> the document type
 */
public interface PatchExpression<T> {
    /**
     * Set the member at {@code path} to {@code value}; {@code null} stores a JSON null. Only the last part of the
     * path is written: where the stored document has no value, or a null, at a part before it, nothing changes.
     */
    PatchExpression<T> set(String path, Object value);

    /**
     * Set the top-level member stored as {@code name} to {@code value}, whether or not the document type declares
     * it. The name is used as it is given.
     */
    PatchExpression<T> setByName(String name, Object value);

    /** {@link #setByName(String, Object)} for a member of the value at {@code parentPath}, which is checked. */
    PatchExpression<T> setByName(String name, String parentPath, Object value);

    /**
     * Copy the stored value of the member at {@code path} to each of {@code destinations}, which are paths too. At
     * least one destination must be given. A destination's parents are created where the stored document has none.
     * The stored document must hold the member at {@code path} (a null counts): where it holds none, the save fails.
     */
    PatchExpression<T> duplicate(String path, String... destinations);

    /** Add one to the number at {@code path}: a member, or an entry of a map of numbers. */
    PatchExpression<T> increment(String path);

    /**
     * Add {@code increment} to the number at {@code path}: a member, or an entry of a map of numbers. A whole-number
     * member takes a whole number.
     */
    PatchExpression<T> increment(String path, Number increment);

    /** Add {@code element} at the end of the collection at {@code path}. */
    PatchExpression<T> append(String path, Object element);

    /**
     * Put {@code element} under {@code key} in the map at {@code path}, replacing what the key held. Nothing changes
     * where the stored document has no map there.
     */
    PatchExpression<T> append(String path, String key, Object element);

    /** {@link #append(String, Object)}, unless the collection already holds an element equal to {@code element}. */
    PatchExpression<T> appendIfNotExists(String path, Object element);

    /** {@link #append(String, String, Object)}, unless the map already has {@code key}. */
    PatchExpression<T> appendIfNotExists(String path, String key, Object element);

    /** Add {@code element} at the end of the collection at {@code path}. */
    PatchExpression<T> insert(String path, Object element);

    /**
     * Put {@code element} at position {@code index} of the collection at {@code path}, counted from zero; a position
     * past the end adds it at the end.
     */
    PatchExpression<T> insert(String path, Object element, int index);

    /** {@link #insert(String, Object)}, unless the collection already holds an element equal to {@code element}. */
    PatchExpression<T> insertIfNotExists(String path, Object element);

    /** {@link #insert(String, Object, int)}, unless the collection already holds an element equal to {@code element}. */
    PatchExpression<T> insertIfNotExists(String path, Object element, int index);

    /**
     * Take the first element equal to {@code element} out of the collection at {@code path}. Where the member at
     * {@code path} is a map, {@code element} is a key, as it is stored, and its entry is taken out.
     */
    PatchExpression<T> remove(String path, Object element);

    /** Take the first element equal to {@code element}, or every one, out of the collection at {@code path}. */
    PatchExpression<T> remove(String path, Object element, RemoveAction action);

    /**
     * Move the value stored as {@code oldName} to the member at {@code newPath}, which is checked; {@code oldName}
     * is the stored name the value has today, beside the new member, used as it is given. The stored document must
     * hold {@code oldName} (a null counts): where it holds none, the save fails.
     */
    PatchExpression<T> rename(String oldName, String newPath);

    /** Take the member at {@code path} out of the stored document. */
    PatchExpression<T> delete(String path);

    /**
     * Take the top-level member stored as {@code name} out of the stored document, whether or not the document type
     * declares it. The name is used as it is given.
     */
    PatchExpression<T> deleteByName(String name);

    /** {@link #deleteByName(String)} for a member of the value at {@code parentPath}, which is checked. */
    PatchExpression<T> deleteByName(String name, String parentPath);
}
