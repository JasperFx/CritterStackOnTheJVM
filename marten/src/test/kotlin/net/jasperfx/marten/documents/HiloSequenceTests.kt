package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.HiloSequenceAdvanceToNextHiAttemptsExceededException
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.load
import net.jasperfx.marten.nextId
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import javax.sql.DataSource

@JvmInline internal value class TubNo(val value: Int)

/** A nullable value class over a primitive: Kotlin boxes it, so the member is a `TubNo` and not an `int`. */
internal class Tub(var id: TubNo? = null, var label: String = "")

/** A pool that hands its connections out with autocommit off, as some are configured to. */
private class AutoCommitOff(private val inner: DataSource) : DataSource by inner {
    override fun getConnection(): Connection = inner.connection.also { it.autoCommit = false }
}

/**
 * The HiLo sequences of stores built for one test each (#38), in a schema of this class's own: when `mt_hilo` and
 * `mt_get_next_hi` are created, what a reservation survives, and how it fails. The calls on documents are in
 * [DocumentNumericIdTests].
 */
class HiloSequenceTests : OneOffConfigurationsContext("documents_hilo") {
    private fun tableExists(name: String) = StoreTesting.relationExists(TestDataSource(), schemaName, name)

    private fun functionExists(name: String): Boolean = StoreTesting.scalarLong(TestDataSource(),
        "select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname = ?", schemaName, name) > 0

    /** Wait for the prefetch in flight on each of [of]'s sequences, so that `hi_value` and the next block are known. */
    private fun settle(of: DocumentStore = store) = of.database.sequences.awaitPrefetches()

    private fun hiValue(entity: String): Long? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select hi_value from ").appendIdentifier(DbObjectName(schemaName, "mt_hilo"))
            .append(" where entity_name = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from the test's schema name and literals
            ps.setString(1, entity)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }

    @Test
    fun a_store_with_no_numeric_id_never_creates_mt_hilo() {
        storeOptions { it.registerDocumentType(Part::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertTrue(tableExists("mt_doc_part"))
        assertFalse(tableExists("mt_hilo"))
        assertFalse(functionExists("mt_get_next_hi"))
    }

    @Test
    fun a_registered_numeric_id_brings_the_table_and_the_function_with_the_schema() {
        storeOptions { it.registerDocumentType(Barrel::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertTrue(tableExists("mt_hilo"))
        assertTrue(functionExists("mt_get_next_hi"))
        assertNull(hiValue("Barrel"), "the row is the first reservation's")
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_type_nobody_registered_gets_its_sequence_at_first_use() {
        storeOptions { }
        assertFalse(tableExists("mt_hilo"))

        val crate = Hamper(label = "first use")
        session.store(crate)
        session.saveChanges()

        assertEquals(1, crate.id)
        assertTrue(tableExists("mt_hilo"))
        settle()
        assertEquals(1L, hiValue("Hamper"), "hi 0 is the block held, hi 1 the one prefetched")
        assertEquals("first use", store.querySession().use { it.load<Hamper>(1)!!.label })
    }

    @Test
    fun removing_everything_starts_the_sequences_again_on_a_new_table() {
        storeOptions { it.registerDocumentType(Hamper::class.java) }
        session.store(Hamper(label = "one"), Hamper(label = "two"))
        session.saveChanges()

        store.advanced.clean.completelyRemoveAll()
        assertFalse(tableExists("mt_hilo"))

        val again = Hamper(label = "one again")
        store.lightweightSession().use { it.store(again); it.saveChanges() }
        assertEquals(1, again.id)
        settle()
        assertEquals(1L, hiValue("Hamper"))
    }

    @Test
    fun completely_removing_one_type_leaves_its_sequence() {
        storeOptions { it.registerDocumentType(Hamper::class.java) }
        session.store(Hamper(label = "one"))
        session.saveChanges()
        assertTrue(tableExists("mt_doc_hamper"))

        settle()
        store.advanced.clean.completelyRemove(Hamper::class.java)
        assertFalse(tableExists("mt_doc_hamper"))
        assertTrue(tableExists("mt_hilo"))
        assertEquals(1L, hiValue("Hamper"), "the row is left as it was: hi 0 was held and hi 1 prefetched")

        // The cleaner resets the store's schema checks, and with them the block it holds and the one it prefetched:
        // the ids go on from the next block, never from 1 again
        val next = Hamper(label = "two")
        store.lightweightSession().use { it.store(next); it.saveChanges() }
        assertEquals(2001, next.id)
    }

    @Test
    fun a_nullable_value_class_over_an_int_is_boxed_by_kotlin_and_mapped_as_the_wrapper_it_then_is() {
        storeOptions { it.registerDocumentType(Tub::class.java) }
        val tub = Tub(label = "boxed")
        session.store(tub)
        session.saveChanges()

        assertEquals(TubNo(1), tub.id)
        assertEquals("boxed", store.querySession().use { it.load<Tub>(TubNo(1))!!.label })
    }

    @Test
    fun a_reservation_commits_by_itself_on_a_pool_that_hands_out_connections_with_autocommit_off() {
        storeOptions { it.registerDocumentType(Barrel::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        val other = resources.add(StoreOptions.builder(AutoCommitOff(TestDataSource())).databaseSchemaName(schemaName)
            .autoCreate(AutoCreate.NONE).registerDocumentType(Barrel::class.java).buildStore())
        val first = other.lightweightSession().use { it.nextId<Barrel>() }
        settle(other)

        assertEquals(1L, first)
        assertEquals(1L, hiValue("Barrel"), "committed, the block and the one prefetched after it: a reservation rolled back with " +
            "its connection would be handed out twice")
        assertEquals(2001L, store.lightweightSession().use { it.nextId<Barrel>() }, "so another store gets the block after them")
    }

    @Test
    fun a_session_holding_a_transaction_reserves_on_another_connection_and_closing_it_keeps_the_gap() {
        storeOptions { it.registerDocumentType(Barrel::class.java).registerDocumentType(Part::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        val barrel = Barrel(label = "never saved")
        store.lightweightSession(SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).build()).use { serializable ->
            // the first read opens the session's transaction, which it holds until it saves or closes
            assertFalse(serializable.checkExists(Barrel::class.java, 1L))
            serializable.store(barrel)
            assertEquals(1L, barrel.id)
            assertNotNull(hiValue("Barrel"), "visible to another connection at once: not part of the session's transaction")
        }

        settle()
        assertEquals(1L, hiValue("Barrel"), "and not rolled back with it: hi 0 was held, hi 1 prefetched")
        val next = Barrel(label = "saved")
        store.lightweightSession().use { it.store(next); it.saveChanges() }
        assertEquals(2L, next.id)
        assertNull(store.querySession().use { it.load<Barrel>(1L) })
        assertNotNull(store.querySession().use { it.load<Barrel>(2L) })
    }

    @Test
    fun the_attempts_run_out_when_the_function_never_answers_a_hi() {
        storeOptions {
            it.hiloSequenceDefaults { h -> h.maxLo(2).maxAdvanceToNextHiAttempts(3) }.registerDocumentType(Barrel::class.java)
        }
        store.lightweightSession().use { session ->
            assertEquals(1L, session.nextId<Barrel>())
            assertEquals(2L, session.nextId<Barrel>())
        }
        // hi 1 is prefetched before the function changes
        settle()

        // An older Marten's function answered -1 to a caller that lost a race; this one answers nothing else
        val losing = SqlText().append("create or replace function ").appendIdentifier(DbObjectName(schemaName, "mt_get_next_hi"))
            .append("(entity varchar) returns bigint as \$\$ begin return -1; end \$\$ language plpgsql").toString()
        TestDataSource().connection.use { conn ->
            conn.createStatement().use { it.execute(losing) } // sql-gate: text written by SqlText from the test's schema name and literals
        }

        val sequence = store.database.sequences.find("Barrel")!!
        store.lightweightSession().use { session ->
            assertEquals(3L, session.nextId<Barrel>(), "the block prefetched before the function changed")
            assertEquals(4L, session.nextId<Barrel>())
            // the prefetch of the block after it ran out of attempts, which fails nothing
            settle()
            assertEquals(1, sequence.prefetchFailureCount)
            assertTrue(sequence.lastPrefetchFailure is HiloSequenceAdvanceToNextHiAttemptsExceededException, "${sequence.lastPrefetchFailure}")

            val refused = assertThrows(HiloSequenceAdvanceToNextHiAttemptsExceededException::class.java) { session.nextId<Barrel>() }
            assertEquals("Advance to next hilo sequence retry limit exceeded. Unable to secure next hi sequence", refused.message)
        }
        assertEquals(1L, hiValue("Barrel"), "nothing moved")
    }

    @Test
    fun a_reservation_is_one_round_trip_and_the_rest_of_the_block_none() {
        // Counted on a store over ONE connection, which a prefetch on its own thread would fight the caller for: the
        // store is closed first, and a closed store reserves every block on the calling thread
        TestSchemas.drop(TestDataSource(), schemaName)
        val single = resources.add(SingleConnectionDataSource())
        val counted = resources.add(StoreOptions.builder(single).databaseSchemaName(schemaName)
            .hiloSequenceDefaults { h -> h.maxLo(3) }.registerDocumentType(Barrel::class.java).buildStore())
        counted.storage.applyAllConfiguredChangesToDatabase()
        counted.close()

        counted.lightweightSession().use { session ->
            // the store's first command pays its startup and storage checks
            assertEquals(1L, session.nextId<Barrel>())
            assertEquals(0, WireCounter.roundTripsOf { session.nextId<Barrel>(); session.nextId<Barrel>() }, "from the block held")
            assertEquals(1, WireCounter.roundTripsOf { assertEquals(4L, session.nextId<Barrel>()) }, "the block of three is used up")
            assertEquals(1L, hiValue("Barrel"), "reserved and committed, with nothing saved")
            assertEquals(0, WireCounter.roundTripsOf { session.nextId<Barrel>(); session.nextId<Barrel>() })
        }
        assertEquals(0, counted.database.sequences.find("Barrel")!!.prefetchesStarted, "a closed store prefetches nothing")
    }
}
