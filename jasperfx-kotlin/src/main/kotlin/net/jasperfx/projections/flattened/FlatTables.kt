package net.jasperfx.projections.flattened

/**
 * Kotlin forms of a [FlatTableProjection]'s declarations, which read the event class from the type argument as
 * Marten's `Project<T>(...)` and `Delete<T>()` do. The forms that name the class are the ones Java calls, and do
 * the same.
 */

/** Writes values of an [E] to the table's columns, in the row of the event's stream. */
inline fun <reified E : Any> FlatTableProjection.project(noinline configure: (StatementMap<E>) -> Unit) =
    project(E::class.java) { configure(it) }

/** Writes values of an [E], in the row named by a member of the event. */
inline fun <reified E : Any> FlatTableProjection.project(
    primaryKeyMemberPath: String,
    noinline configure: (StatementMap<E>) -> Unit,
) = project(E::class.java, { configure(it) }, primaryKeyMemberPath)

/** Writes values of an [E], in the row the function names. */
inline fun <reified E : Any> FlatTableProjection.projectBy(
    noinline primaryKey: (E) -> Any?,
    noinline configure: (StatementMap<E>) -> Unit,
) = project(E::class.java, { configure(it) }, java.util.function.Function<E, Any?> { primaryKey(it) })

/** Deletes the row of the event's stream when an [E] is met. */
inline fun <reified E : Any> FlatTableProjection.delete() = delete(E::class.java)

/** Deletes the row named by a member of an [E]. */
inline fun <reified E : Any> FlatTableProjection.delete(primaryKeyMemberPath: String) =
    delete(E::class.java, primaryKeyMemberPath)

/** The value the function reads from the event is written to the column. */
inline fun <E : Any, reified V : Any> StatementMap<E>.map(columnName: String, noinline value: (E) -> V?) =
    map(columnName, V::class.java, java.util.function.Function<E, V?> { value(it) })
