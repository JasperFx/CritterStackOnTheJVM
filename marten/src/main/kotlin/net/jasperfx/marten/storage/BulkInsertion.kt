package net.jasperfx.marten.storage

import net.jasperfx.marten.BulkInsertMode
import net.jasperfx.marten.StoreOptions
import net.jasperfx.weasel.AmbientTransactionDetector
import net.jasperfx.weasel.AmbientTransactionException
import net.jasperfx.weasel.BinaryCopy
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.CommandTimeouts
import net.jasperfx.weasel.DocumentAlreadyExistsException
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

/**
 * A store's bulk insert (#40): Marten's `BulkInsertion`. Documents go into their tables through `COPY`, outside any
 * session, so nothing of a session takes part: no listener is called, no identity map or version tracker learns of
 * the documents, and the columns a session fills are left empty.
 *
 * **The transaction** is Marten's: the call takes one connection of the store's data source and runs everything in
 * one transaction at read committed, every batch and, for a mixed collection, every table. Any failure rolls all of
 * it back, so a call that fails leaves nothing in the database; what it leaves is on the documents, which keep the
 * ids it assigned. It is attempted once: Marten runs a bulk insert outside its retries, and so does this. The batch
 * size is how many documents one `COPY` carries, and bounds neither the transaction nor what a failure undoes.
 *
 * Like every write that commits by itself, it is refused inside a Spring-managed transaction on the same data source
 * ([AmbientTransactionException]).
 *
 * **What the application sees.** Each statement is handed to the store's observer (`executing`) and written to the
 * SQL logger at debug level before it is sent: the `COPY` statement of each batch, and in the modes that go through a
 * temporary table the statements that create it and move its rows. None holds a value. No command is reported
 * started, committed or failed.
 *
 * **The time limit.** The store's command timeout bounds each statement around the copies (the temporary table, and
 * the move of its rows, which is one statement over every row of the call). It does not bound a `COPY`: pgJDBC's
 * copy takes no timeout ([BinaryCopy]).
 *
 * Shared by every thread of the store; a call keeps its state to itself.
 */
internal class BulkInsertion(
    private val options: StoreOptions,
    private val storages: DocumentStorageRegistry,
    private val sqlLogger: System.Logger,
) {
    /**
     * Load [documents] for [tenantId], which the store has already resolved. A null among them is skipped, as
     * Marten's `BulkInsertDocumentsAsync` skips it.
     */
    fun insert(tenantId: String, documents: Collection<*>, mode: BulkInsertMode, batchSize: Int) {
        require(batchSize >= 1) { "The batch size of a bulk insert is how many documents one COPY carries: it is at least 1, and $batchSize was given" }

        // By the table each document goes to, in the order the tables first appear. The runtime class picks the
        // storage, as in store; its table is checked under the AutoCreate rule here, before the copy's connection is
        // taken, and each id is assigned here, as store assigns it at the call.
        val groups = LinkedHashMap<DocumentBulkLoader<*>, ArrayList<Any>>()
        val byClass = HashMap<Class<*>, DocumentStorage<Any>>()
        for (document in documents) {
            if (document == null) continue
            val storage = byClass.getOrPut(document.javaClass) { storages.storageFor(document.javaClass) }
            storage.assignIdentity(document)
            groups.getOrPut(storage.bulkLoader()) { ArrayList() }.add(document)
        }
        if (groups.isEmpty()) return

        val dataSource = options.dataSource
        if (AmbientTransactionDetector.defaultDetector().transactionBoundTo(dataSource)) throw AmbientTransactionException()
        val run = Run()
        val versions = arrayOfNulls<Array<UUID?>?>(groups.size)
        val connection = dataSource.connection
        try {
            connection.autoCommit = false
            var index = 0
            for ((loader, group) in groups) {
                run.loader = loader
                versions[index++] = loader.load(connection, tenantId, group, mode, batchSize, run)
            }
            run.loader = null
            connection.commit()
        } catch (e: Throwable) {
            try {
                if (!connection.isClosed) connection.rollback()
            } catch (r: Throwable) {
                e.addSuppressed(r) // marten#6074: a rollback that fails never replaces the cause
            }
            throw run.translate(e, mode)
        } finally {
            try { connection.close() } catch (_: SQLException) { }
        }

        var index = 0
        for ((loader, group) in groups) loader.committed(group, versions[index++])
    }

    /** One call's statements: reported, then sent. */
    private inner class Run : BulkStatements {
        var loader: DocumentBulkLoader<*>? = null
        private var sql: String? = null
        private val timeoutMillis = options.commandTimeout.toMillis()

        private fun report(statement: String) {
            sql = statement
            options.observer.executing(statement)
            if (sqlLogger.isLoggable(System.Logger.Level.DEBUG)) sqlLogger.log(System.Logger.Level.DEBUG, statement)
        }

        override fun execute(connection: Connection, sql: String) {
            report(sql)
            connection.createStatement().use { statement ->
                CommandTimeouts.apply(statement, timeoutMillis)
                statement.execute(sql) // sql-gate: one of a bulk loader's own statements, written once by SqlText from the mapping's table name and literals
            }
        }

        override fun copy(connection: Connection, sql: String): BinaryCopy {
            report(sql)
            return BinaryCopy.begin(connection, sql)
        }

        /** What the caller gets for [e]: a driver failure wrapped as a session's is, with the statement that was running. */
        fun translate(e: Throwable, mode: BulkInsertMode): Throwable {
            if (e !is SQLException) return e
            val table = loader
            if (table != null && mode == BulkInsertMode.INSERTS_ONLY && table.isDuplicateId(e)) return DocumentAlreadyExistsException(
                "A bulk insert of ${table.documentType.name} in inserts-only mode met an id that is already stored, or the same id twice. " +
                    "Nothing was written. BulkInsertMode.IGNORE_DUPLICATES keeps a stored document and OVERWRITE_EXISTING replaces it",
                e, table.documentType, null)
            return CommandException(e.message ?: "The bulk insert failed", e, sql)
        }
    }
}
