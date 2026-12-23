package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

// The documents of the module's own tests.
internal data class Declared(val id: UUID = UUID.randomUUID(), var name: String = "")
internal data class Undeclared(val id: UUID = UUID.randomUUID(), var name: String = "")
/** Stored by one class only (MartenTestClearingTests), so its count on the shared store is that class's own. */
internal data class LeftAlone(val id: UUID = UUID.randomUUID(), var name: String = "")
internal data class Ledger(val id: UUID = UUID.randomUUID(), var owner: String = "", var balance: Int = 0)

/** A fixture of the tests' own, counting how often it is built and closed. */
class LedgerFixture : StoreFixture("marten_test_ledgers") {
    init { constructed.incrementAndGet() }

    override fun configure(options: StoreOptions.Builder) {
        options.document(Ledger::class.java) { it.useNumericRevisions(true) }
        options.registerDocumentType(Declared::class.java)
    }

    override fun initialize(store: DocumentStore) {
        store.advanced.clean.completelyRemoveAll()
    }

    override fun close() {
        closed.incrementAndGet()
        super.close()
    }

    companion object {
        val constructed = AtomicInteger()
        val closed = AtomicInteger()
    }
}

/** Reading the database directly, past the store. */
internal object Rows {
    fun count(schema: String, table: String): Long =
        StoreTesting.scalarLong(TestDataSource(), SqlText().append("select count(*) from ").appendIdentifier(DbObjectName(Identifier.of(schema), Identifier.of(table))).toString())

    fun exists(schema: String, table: String): Boolean = StoreTesting.relationExists(TestDataSource(), schema, table)
}
