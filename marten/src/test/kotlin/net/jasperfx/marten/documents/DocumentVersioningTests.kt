package net.jasperfx.marten.documents

import net.jasperfx.marten.ConcurrencyChecks
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.NonExistentDocumentException
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.UseOptimisticConcurrency
import net.jasperfx.marten.Version
import net.jasperfx.marten.load
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.AggregateFailureException
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

private val NO_VERSION = UUID(0L, 0L)

/** Optimistic concurrency, its Guid version in a settable member. */
internal class Bill(var id: UUID = UUID(0L, 0L), var total: Int = 0, @Version var version: UUID = NO_VERSION)

/** Optimistic concurrency on an immutable type: the version arrives through the constructor at a load. */
internal data class Quote(val id: UUID, val amount: Int, @Version val version: UUID = NO_VERSION)

/** Optimistic concurrency by annotation, with no member: only the session knows the version. */
@UseOptimisticConcurrency internal class Sketch(var id: UUID = UUID(0L, 0L), var text: String = "")

/** Numeric revisions in a `long` member: a `bigint` column. */
internal class Account(var id: UUID = UUID(0L, 0L), var balance: Int = 0, @Version var revision: Long = 0)

/** Numeric revisions in an `int` member: an `integer` column. */
internal class Meter(var id: UUID = UUID(0L, 0L), var reading: Int = 0, @Version var revision: Int = 0)

/** Numeric revisions on an immutable type. */
internal data class Reading(val id: UUID, val value: Int, @Version val revision: Long = 0)

/** Numeric revisions with no member: the mapping says so. */
internal class Tally(var id: UUID = UUID(0L, 0L), var count: Int = 0)

/** Optimistic concurrency under conjoined tenancy. */
internal class TenantBill(var id: UUID = UUID(0L, 0L), var total: Int = 0, @Version var version: UUID = NO_VERSION)

internal class WrongVersion(var id: UUID = UUID(0L, 0L), @Version var version: String = "")
internal class HiddenVersion(var id: UUID = UUID(0L, 0L)) {
    @Version @get:com.fasterxml.jackson.annotation.JsonIgnore val version: UUID = NO_VERSION
}

/**
 * Revisions and optimistic concurrency (#37), the JVM's own tests beside the compliance suites: the mapping, the
 * column, the version read back at a load and written back after a commit, the calls that name a version or a
 * revision, the overwrite of a session with its checks off, and what a refused write says.
 */
class DocumentVersioningTests : StoreContext<DocumentVersioningFixture>(DocumentVersioningFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    private fun mapping(type: Class<*>, configure: (StoreOptions.Builder) -> Unit = {}): DocumentMapping<*> {
        val options = StoreOptions.builder(NoDatabase).also(configure).build()
        return options.documentMappings.firstOrNull { it.documentType == type } ?: options.mappingForUnregistered(type.asSubclass(Any::class.java))
    }

    private fun column(table: String, column: String, id: UUID): String? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").appendIdentifier(Identifier.of(column)).append("::text from ")
            .appendIdentifier(DbObjectName(fixture.schemaName, table)).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun columnType(table: String, column: String): String? = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?").use { ps ->
            ps.setString(1, fixture.schemaName)
            ps.setString(2, table)
            ps.setString(3, column)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun saved(vararg documents: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(*documents); it.saveChanges() }
    }

    private fun uncheckedSession() =
        store.openSession(SessionOptions.builder().concurrencyChecks(ConcurrencyChecks.DISABLED).build())

    // ---------------------------------------------------------------- the mapping (no database)

    @Test
    fun a_uuid_version_member_makes_the_type_optimistically_concurrent() {
        val invoice = mapping(Bill::class.java)
        assertTrue(invoice.useOptimisticConcurrency)
        assertFalse(invoice.useNumericRevisions)
        assertEquals("version", invoice.versionMember)

        val draft = mapping(Sketch::class.java)
        assertTrue(draft.useOptimisticConcurrency, "@UseOptimisticConcurrency on the class")
        assertNull(draft.versionMember)
    }

    @Test
    fun an_int_or_long_version_member_gives_the_type_numeric_revisions() {
        val account = mapping(Account::class.java)
        assertTrue(account.useNumericRevisions)
        assertFalse(account.useOptimisticConcurrency)
        assertEquals("revision", account.versionMember)
        assertFalse(account.revisionIsInt)

        assertTrue(mapping(Meter::class.java).revisionIsInt)
    }

    @Test
    fun a_version_member_named_in_the_mapping_decides_like_an_annotated_one() {
        val byName = mapping(Tally::class.java) { it.document(Tally::class.java) { m -> m.versionMember("count") } }
        assertTrue(byName.useNumericRevisions)
        assertTrue(byName.revisionIsInt)
        assertEquals("count", byName.versionMember)

        assertThrows(InvalidDocumentException::class.java) {
            mapping(Tally::class.java) { it.document(Tally::class.java) { m -> m.versionMember("nothing") } }
        }
    }

    @Test
    fun a_policy_for_every_document_does_not_overrule_what_a_version_member_says() {
        val account = mapping(Account::class.java) { it.allDocumentsEnforceOptimisticConcurrency() }
        assertTrue(account.useNumericRevisions, "the member is a long: numeric revisions")
        assertFalse(account.useOptimisticConcurrency)

        val invoice = mapping(Bill::class.java) { it.forAllDocuments { m -> m.useNumericRevisions(true) } }
        assertTrue(invoice.useOptimisticConcurrency, "the member is a UUID: optimistic concurrency")
        assertFalse(invoice.useNumericRevisions)
    }

    @Test
    fun the_later_of_the_two_settings_wins_and_a_member_of_the_other_kind_is_refused() {
        // Marten: an explicit optimistic concurrency clears numeric revisions, and the other way round
        val optimistic = mapping(Tally::class.java) { it.document(Tally::class.java) { m -> m.useNumericRevisions(true).useOptimisticConcurrency(true) } }
        assertTrue(optimistic.useOptimisticConcurrency)
        assertFalse(optimistic.useNumericRevisions)

        val contradiction = assertThrows(InvalidDocumentException::class.java) {
            mapping(Bill::class.java) { it.document(Bill::class.java) { m -> m.useNumericRevisions(true) } }
        }
        assertTrue(contradiction.message!!.contains("Bill.version"), contradiction.message)

        assertThrows(InvalidDocumentException::class.java) {
            mapping(Account::class.java) { it.document(Account::class.java) { m -> m.useOptimisticConcurrency(true) } }
        }
    }

    @Test
    fun a_version_member_of_another_type_is_refused() {
        val refused = assertThrows(InvalidDocumentException::class.java) { mapping(WrongVersion::class.java) }

        assertTrue(refused.message!!.contains("WrongVersion.version"), refused.message)
        assertTrue(refused.message!!.contains("UUID"), refused.message)
    }

    // ---------------------------------------------------------------- the column

    @Test
    fun the_revision_column_is_an_integer_for_an_int_member_and_a_bigint_otherwise() {
        assertEquals("integer", columnType("mt_doc_meter", "mt_version"))
        assertEquals("bigint", columnType("mt_doc_account", "mt_version"))
        assertEquals("bigint", columnType("mt_doc_tally", "mt_version"))
        assertEquals("uuid", columnType("mt_doc_bill", "mt_version"))
    }

    // ---------------------------------------------------------------- reading the version back

    @Test
    fun a_load_reads_the_stored_version_into_the_member_whatever_the_json_holds() {
        val invoice = Bill(UUID.randomUUID(), 10)
        val quote = Quote(UUID.randomUUID(), 20, UUID.randomUUID())
        saved(invoice, quote)

        store.querySession().use { query ->
            val loadedInvoice = query.load<Bill>(invoice.id)!!
            assertEquals(column("mt_doc_bill", "mt_version", invoice.id), loadedInvoice.version.toString())

            // the JSON holds the version the quote was stored with, which is not the stored version
            val loadedQuote = query.load<Quote>(quote.id)!!
            assertEquals(column("mt_doc_quote", "mt_version", quote.id), loadedQuote.version.toString(), "through the constructor")
            assertNotEquals(quote.version, loadedQuote.version)
            assertEquals(20, loadedQuote.amount)
        }
    }

    @Test
    fun a_load_reads_the_stored_revision_into_a_long_an_int_and_a_read_only_member() {
        val account = Account(UUID.randomUUID(), 5)
        val meter = Meter(UUID.randomUUID(), 7)
        val reading = Reading(UUID.randomUUID(), 9)
        saved(account, meter, reading)
        saved(Account(account.id, 6), Meter(meter.id, 8), Reading(reading.id, 10))

        store.querySession().use { query ->
            assertEquals(2L, query.load<Account>(account.id)!!.revision)
            assertEquals(2, query.load<Meter>(meter.id)!!.revision)
            assertEquals(2L, query.load<Reading>(reading.id)!!.revision)
            val many = query.loadMany(Account::class.java, listOf(account.id))
            assertEquals(2L, many.single().revision)
        }
    }

    @Test
    fun loading_a_versioned_document_is_still_one_statement_in_one_round_trip() {
        val invoice = Bill(UUID.randomUUID(), 10)
        saved(invoice)

        store.querySession().use { query ->
            assertEquals(1, WireCounter.roundTripsOf { assertNotNull(query.load<Bill>(invoice.id)) })
        }
    }

    // ---------------------------------------------------------------- writing the version back

    @Test
    fun a_save_puts_the_new_version_onto_a_settable_member_and_leaves_a_read_only_one_alone() {
        val invoice = Bill(UUID.randomUUID(), 10)
        val quote = Quote(UUID.randomUUID(), 20)
        val account = Account(UUID.randomUUID(), 5)
        val reading = Reading(UUID.randomUUID(), 9)

        store.lightweightSession().use { session ->
            session.store(invoice, quote, account, reading)
            assertEquals(NO_VERSION, invoice.version, "nothing is written back before the save")
            session.saveChanges()

            assertEquals(column("mt_doc_bill", "mt_version", invoice.id), invoice.version.toString())
            assertEquals(1L, account.revision)
            assertEquals(NO_VERSION, quote.version, "a val is never changed, and the document is never copied")
            assertEquals(0L, reading.revision)
            assertEquals(column("mt_doc_quote", "mt_version", quote.id), session.versionFor(quote).toString(), "the session knows it")
        }
    }

    @Test
    fun an_insert_and_an_update_write_the_version_back_too() {
        val invoice = Bill(UUID.randomUUID(), 10)
        val account = Account(UUID.randomUUID(), 5)

        store.lightweightSession().use { session ->
            session.insert(invoice, account)
            session.saveChanges()
            val inserted = invoice.version
            assertNotEquals(NO_VERSION, inserted)
            assertEquals(1L, account.revision)

            invoice.total = 11
            account.balance = 6
            session.update(invoice, account)
            session.saveChanges()
            assertNotEquals(inserted, invoice.version)
            assertEquals(column("mt_doc_bill", "mt_version", invoice.id), invoice.version.toString())
            assertEquals(2L, account.revision)
        }
    }

    @Test
    fun a_save_that_fails_leaves_the_document_and_the_session_as_they_were() {
        val invoice = Bill(UUID.randomUUID(), 10)
        val account = Account(UUID.randomUUID(), 5)
        saved(invoice, account)
        val stored = invoice.version

        store.lightweightSession().use { session ->
            invoice.total = 11
            account.revision = 0
            session.store(invoice, account)
            // the third operation fails the whole save, after the first two statements went through
            session.insert(Bill(invoice.id, 99))

            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }

            assertEquals(stored, invoice.version, "the version that was rolled back never reached the document")
            assertEquals(0L, account.revision)
            assertEquals(stored, session.versionFor(invoice))
            assertEquals(stored.toString(), column("mt_doc_bill", "mt_version", invoice.id))
        }
    }

    @Test
    fun version_for_is_what_the_session_loaded_or_wrote_and_reads_nothing() {
        val draft = Sketch(UUID.randomUUID(), "first")
        saved(draft)

        store.lightweightSession().use { session ->
            assertEquals(0, WireCounter.roundTripsOf { assertNull(session.versionFor(draft), "this session has not seen it") })

            val loaded = session.load<Sketch>(draft.id)!!
            val loadedVersion = session.versionFor(loaded)
            assertEquals(column("mt_doc_sketch", "mt_version", draft.id), loadedVersion.toString())

            loaded.text = "second"
            session.store(loaded)
            session.saveChanges()
            assertNotEquals(loadedVersion, session.versionFor(loaded))
            assertEquals(column("mt_doc_sketch", "mt_version", draft.id), session.versionFor(loaded).toString())

            assertNull(session.versionFor(Tally(UUID.randomUUID())), "a type without a Guid version has none")
        }
    }

    // ---------------------------------------------------------------- optimistic concurrency

    @Test
    fun a_type_with_no_version_member_is_guarded_by_what_the_session_loaded() {
        val draft = Sketch(UUID.randomUUID(), "first")
        saved(draft)

        store.lightweightSession().use { mine ->
            val loaded = mine.load<Sketch>(draft.id)!!

            // someone else writes in between
            store.lightweightSession().use { theirs ->
                val other = theirs.load<Sketch>(draft.id)!!
                other.text = "theirs"
                theirs.store(other)
                theirs.saveChanges()
            }

            loaded.text = "mine"
            mine.store(loaded)
            assertThrows(ConcurrencyException::class.java) { mine.saveChanges() }
        }

        assertEquals("theirs", store.querySession().use { it.load<Sketch>(draft.id)!!.text })
    }

    @Test
    fun a_stored_document_the_session_never_loaded_and_that_carries_no_version_is_refused() {
        val draft = Sketch(UUID.randomUUID(), "first")
        saved(draft)

        store.lightweightSession().use { session ->
            session.store(Sketch(draft.id, "blind"))
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }
    }

    @Test
    fun update_expected_version_goes_through_only_over_that_version() {
        val draft = Sketch(UUID.randomUUID(), "first")
        saved(draft)
        val stored = UUID.fromString(column("mt_doc_sketch", "mt_version", draft.id))

        store.lightweightSession().use { session ->
            session.updateExpectedVersion(Sketch(draft.id, "second"), stored)
            session.saveChanges()
        }
        assertEquals("second", store.querySession().use { it.load<Sketch>(draft.id)!!.text })

        store.lightweightSession().use { session ->
            session.updateExpectedVersion(Sketch(draft.id, "third"), stored)
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }
        assertEquals("second", store.querySession().use { it.load<Sketch>(draft.id)!!.text })

        store.lightweightSession().use { session ->
            // a document that is not stored yet is inserted, whatever is expected
            val fresh = Sketch(UUID.randomUUID(), "new")
            session.updateExpectedVersion(fresh, UUID.randomUUID())
            session.saveChanges()
            assertNotNull(session.load<Sketch>(fresh.id))

            assertThrows(IllegalArgumentException::class.java) { session.updateExpectedVersion(Tally(UUID.randomUUID()), UUID.randomUUID()) }
        }
    }

    @Test
    fun an_update_is_guarded_and_a_missing_document_is_a_concurrency_failure_as_in_marten() {
        val invoice = Bill(UUID.randomUUID(), 10)
        saved(invoice)
        val stale = store.querySession().use { it.load<Bill>(invoice.id)!! }
        invoice.total = 11
        saved(invoice)

        store.lightweightSession().use { session ->
            stale.total = 12
            session.update(stale)
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }

        store.lightweightSession().use { session ->
            // the guarded update cannot tell a missing row from a changed one
            session.update(Bill(UUID.randomUUID(), 1))
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }

        store.lightweightSession().use { session ->
            session.update(Account(UUID.randomUUID(), 1))
            assertThrows(NonExistentDocumentException::class.java) { session.saveChanges() }
        }
    }

    @Test
    fun a_refused_write_names_the_type_and_the_id_and_never_a_version() {
        val invoice = Bill(UUID.randomUUID(), 10)
        saved(invoice)
        val storedVersion = invoice.version
        val expected = UUID.randomUUID()

        store.lightweightSession().use { session ->
            session.updateExpectedVersion(Bill(invoice.id, 11), expected)
            val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }

            assertEquals("Optimistic concurrency check failed for ${Bill::class.java.name} #${invoice.id}", refused.message)
            assertSame(Bill::class.java, refused.documentType)
            assertEquals(invoice.id, refused.id)
            assertFalse(refused.message!!.contains(expected.toString()))
            assertFalse(refused.message!!.contains(storedVersion.toString()))
        }

        val account = Account(UUID.randomUUID(), 5)
        saved(account)
        store.lightweightSession().use { session ->
            session.updateRevision(Account(account.id, 6), 1)
            val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }

            assertTrue(refused.message!!.startsWith("Optimistic concurrency check failed for ${Account::class.java.name} #${account.id}."), refused.message)
            assertSame(Account::class.java, refused.documentType)
            assertEquals(account.id, refused.id)
        }
    }

    @Test
    fun the_guard_is_per_tenant() {
        val id = UUID.randomUUID()
        saved(TenantBill(id, 1), tenant = "red")
        saved(TenantBill(id, 100), tenant = "blue")
        val redVersion = store.querySession("red").use { it.load<TenantBill>(id)!!.version }

        store.lightweightSession("blue").use { blue ->
            // red's version is not blue's
            blue.updateExpectedVersion(TenantBill(id, 101), redVersion)
            assertThrows(ConcurrencyException::class.java) { blue.saveChanges() }
        }

        store.lightweightSession("red").use { red ->
            val viaBlue = red.forTenant("blue")
            val theirs = viaBlue.load<TenantBill>(id)!!
            assertNull(red.versionFor(theirs), "a session keeps the versions of each tenant apart")
            assertNotNull(viaBlue.versionFor(theirs))

            theirs.total = 102
            viaBlue.store(theirs)
            red.saveChanges()
        }
        assertEquals(102, store.querySession("blue").use { it.load<TenantBill>(id)!!.total })
        assertEquals(1, store.querySession("red").use { it.load<TenantBill>(id)!!.total })
    }

    // ---------------------------------------------------------------- numeric revisions through the calls that name one

    @Test
    fun update_revision_writes_the_revision_it_names_and_only_over_a_lower_one() {
        val tally = Tally(UUID.randomUUID(), 1)

        store.lightweightSession().use { session ->
            session.updateRevision(tally, 5)
            session.saveChanges()
            assertEquals("5", column("mt_doc_tally", "mt_version", tally.id), "a new document lands at the revision named")

            session.updateRevision(tally, 5)
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
            session.ejectAllPendingChanges()

            session.updateRevision(tally, 9)
            session.saveChanges()
            assertEquals("9", column("mt_doc_tally", "mt_version", tally.id))

            session.updateRevision(tally, 0)
            session.saveChanges()
            assertEquals("10", column("mt_doc_tally", "mt_version", tally.id), "0 is the next one")

            assertThrows(IllegalArgumentException::class.java) { session.updateRevision(Sketch(UUID.randomUUID()), 2) }
            assertThrows(IllegalArgumentException::class.java) { session.updateRevision(tally, -1) }
        }
    }

    @Test
    fun update_revision_names_the_revision_whatever_the_documents_member_holds() {
        val account = Account(UUID.randomUUID(), 5, revision = 40)

        store.lightweightSession().use { session ->
            session.updateRevision(account, 3)
            session.saveChanges()

            assertEquals("3", column("mt_doc_account", "mt_version", account.id))
            assertEquals(3L, account.revision, "and the member holds what was stored")
        }
    }

    @Test
    fun try_update_revision_leaves_a_document_at_a_higher_revision_alone_without_failing_the_save() {
        val account = Account(UUID.randomUUID(), 5)
        saved(account)
        saved(Account(account.id, 6))
        val other = Tally(UUID.randomUUID(), 1)

        store.lightweightSession().use { session ->
            val behind = Account(account.id, 99)
            session.tryUpdateRevision(behind, 2)
            session.store(other)
            session.saveChanges()

            assertEquals(0L, behind.revision, "nothing was written, so nothing is written back")
        }

        store.querySession().use { query ->
            val stored = query.load<Account>(account.id)!!
            assertEquals(6, stored.balance)
            assertEquals(2L, stored.revision)
            assertNotNull(query.load<Tally>(other.id), "the rest of the save went through")
        }

        store.lightweightSession().use { session ->
            session.tryUpdateRevision(Account(account.id, 7), 3)
            session.saveChanges()
        }
        assertEquals(7, store.querySession().use { it.load<Account>(account.id)!!.balance })
    }

    // ---------------------------------------------------------------- a session with its checks off

    @Test
    fun a_session_with_its_checks_off_overwrites_whatever_version_is_stored() {
        val invoice = Bill(UUID.randomUUID(), 10)
        saved(invoice)
        val stale = store.querySession().use { it.load<Bill>(invoice.id)!! }
        invoice.total = 11
        saved(invoice)

        uncheckedSession().use { session ->
            stale.total = 12
            session.store(stale)
            session.saveChanges()
            assertEquals(column("mt_doc_bill", "mt_version", invoice.id), stale.version.toString(), "still stamped and written back")

            stale.total = 13
            session.update(stale)
            session.saveChanges()
        }

        assertEquals(13, store.querySession().use { it.load<Bill>(invoice.id)!!.total })
    }

    @Test
    fun update_keeps_its_guard_in_a_session_with_its_checks_off_as_martens_update_does() {
        val invoice = Bill(UUID.randomUUID(), 10)
        saved(invoice)
        val stale = store.querySession().use { it.load<Bill>(invoice.id)!! }
        invoice.total = 11
        saved(invoice)

        uncheckedSession().use { session ->
            stale.total = 12
            session.update(stale)
            val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
            assertEquals(Bill::class.java, refused.documentType)
        }
        assertEquals(11, store.querySession().use { it.load<Bill>(invoice.id)!!.total }, "only store overwrites")

        // a document this session never loaded, carrying no version: no stored row matches, as in Marten
        val draft = Sketch(UUID.randomUUID(), "first")
        saved(draft)
        uncheckedSession().use { session ->
            session.update(Sketch(draft.id, "blind"))
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }
        assertEquals("first", store.querySession().use { it.load<Sketch>(draft.id)!!.text })
    }

    @Test
    fun a_session_with_its_checks_off_writes_the_next_revision_whatever_the_document_carries() {
        val account = Account(UUID.randomUUID(), 5)
        saved(account)
        saved(Account(account.id, 6))
        saved(Account(account.id, 7))

        uncheckedSession().use { session ->
            val behind = Account(account.id, 8, revision = 1)
            session.store(behind)
            session.saveChanges()

            assertEquals(4L, behind.revision, "Marten's overwrite takes no revision from the document")
        }

        uncheckedSession().use { session ->
            // the call that names a revision keeps its check
            session.updateRevision(Account(account.id, 9), 2)
            assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        }
    }

    // ---------------------------------------------------------------- sessions that keep documents

    @Test
    fun an_identity_session_stores_the_same_instance_again_and_again() {
        val invoice = Bill(UUID.randomUUID(), 10)
        saved(invoice)

        store.identitySession().use { session ->
            val loaded = session.load<Bill>(invoice.id)!!
            repeat(3) {
                loaded.total++
                session.store(loaded)
                session.saveChanges()
            }
            assertSame(loaded, session.load<Bill>(invoice.id))
        }

        assertEquals(13, store.querySession().use { it.load<Bill>(invoice.id)!!.total })
    }

    @Test
    fun a_deleted_document_can_be_stored_again_in_the_same_session() {
        val draft = Sketch(UUID.randomUUID(), "first")
        saved(draft)

        store.lightweightSession().use { session ->
            val loaded = session.load<Sketch>(draft.id)!!
            session.delete(loaded)
            session.saveChanges()
            assertNull(session.versionFor(loaded), "a deleted document has no version to expect")

            session.store(Sketch(draft.id, "again"))
            session.saveChanges()
        }

        assertEquals("again", store.querySession().use { it.load<Sketch>(draft.id)!!.text })
    }

    @Test
    fun two_failures_in_one_save_are_both_reported() {
        val invoice = Bill(UUID.randomUUID(), 10)
        val account = Account(UUID.randomUUID(), 5)
        saved(invoice, account)

        store.lightweightSession().use { session ->
            session.updateExpectedVersion(Bill(invoice.id, 11), UUID.randomUUID())
            session.updateRevision(Account(account.id, 6), 1)

            val failed = assertThrows(AggregateFailureException::class.java) { session.saveChanges() }
            assertEquals(2, failed.failures.count { it is ConcurrencyException })
        }
    }

    @Test
    fun a_read_only_version_member_that_is_not_serialized_is_refused_when_the_type_is_first_used() {
        val refused = assertThrows(InvalidDocumentException::class.java) {
            store.lightweightSession().use { it.store(HiddenVersion(UUID.randomUUID())) }
        }

        assertTrue(refused.message!!.contains("HiddenVersion.version"), refused.message)
    }
}

class DocumentVersioningFixture : StoreFixture("documents_versioning") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(Bill::class.java)
            .registerDocumentType(Quote::class.java)
            .registerDocumentType(Sketch::class.java)
            .registerDocumentType(Account::class.java)
            .registerDocumentType(Meter::class.java)
            .registerDocumentType(Reading::class.java)
            .document(Tally::class.java) { it.useNumericRevisions(true) }
            .document(TenantBill::class.java) { it.multiTenanted() }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
