package net.jasperfx.marten.sessions

import net.jasperfx.marten.storage.DocumentPatch
import net.jasperfx.marten.storage.DocumentStorageRegistry
import net.jasperfx.marten.storage.TopologicalOrder
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork

/**
 * The order a session's operations are written in when document types reference each other by foreign key (#42):
 * Marten's `UnitOfWork.Sort`, with its `StorageOperationByTypeComparer` and `StorageOperationWithDeletionsComparer`.
 *
 * Nothing moves unless the unit of work holds operations on two or more document tables and one of those tables
 * has a foreign key to another of them. Then:
 *
 * 1. the deletes come first, a referencing type's before the type it references;
 * 2. then the operations that name no document type (`queueSqlCommand`, `queueOperation`), as Marten places its SQL
 *    command;
 * 3. then every other write (store, insert, update, patch), a referenced type's before the types that reference it.
 *
 * The sort is stable, so operations of one rank keep the order the application made them in. A type is ranked by
 * its table: a sub-class has its hierarchy's rank, so the writes of one hierarchy keep their order among
 * themselves, which a foreign key from a table to itself needs. Marten ranks by the class and may move a sub-class's
 * writes past its root's.
 *
 * A store none of whose document types references another pays one volatile read for this.
 */
internal object OperationOrder {
    fun sort(unitOfWork: UnitOfWork, documents: DocumentStorageRegistry) {
        if (!documents.hasDocumentReferences) return
        val operations = unitOfWork.operations
        if (operations.size < 2) return

        // Marten #5730: one pass, and nothing allocated until a second table turns up
        var first: Class<*>? = null
        var tables: ArrayList<Class<*>>? = null
        for (i in operations.indices) {
            val table = tableOf(operations[i], documents) ?: continue
            if (first == null) {
                first = table
            } else if (table != first) {
                if (tables == null) tables = arrayListOf(first)
                if (table !in tables) tables.add(table)
            }
        }
        if (tables == null) return
        val held: List<Class<*>> = tables
        if (held.none { table -> documents.referencedTypes(table).any { it in held } }) return

        val ordered = TopologicalOrder.sort(held, documents::referencedTypes)
        val position = HashMap<Class<*>, Int>(ordered.size * 2)
        for (i in ordered.indices) position[ordered[i]] = i

        // Deletes below -1, the last of the order first; what names no type at -1; the writes at their type's place
        fun rank(operation: StorageOperation): Int {
            val index = tableOf(operation, documents)?.let(position::get) ?: return -1
            return if (operation is DocumentOperation && operation.kind == ChangeKind.DELETED) -2 - index else index
        }
        unitOfWork.sortWith(Comparator { x, y -> Integer.compare(rank(x), rank(y)) })
    }

    /** The type whose table [operation] writes: the hierarchy's own type for a sub-class. Null for an operation that names no document. */
    private fun tableOf(operation: StorageOperation, documents: DocumentStorageRegistry): Class<*>? = when (operation) {
        is DocumentOperation -> documents.identityTypeOf(operation.documentType)
        is DocumentPatch<*> -> documents.identityTypeOf(operation.patchedType)
        else -> null
    }
}
