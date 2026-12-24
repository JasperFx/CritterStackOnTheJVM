package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.DocumentIdTypeMismatchException
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.HiloSequence
import net.jasperfx.marten.HiloSettings
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.Version
import net.jasperfx.marten.checkExists
import net.jasperfx.marten.delete
import net.jasperfx.marten.hardDelete
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.nextId
import net.jasperfx.marten.nextIntId
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

internal class Hamper(var id: Int = 0, var label: String = "")
internal class Barrel(var id: Long = 0L, var label: String = "")

internal data class SackNo(val value: Int)
internal class Sack(var id: SackNo = SackNo(0), var label: String = "")
internal data class DrumNo(val value: Long)
internal class Drum(var id: DrumNo? = null, var label: String = "")

@JvmInline internal value class KegNo(val value: Int)
internal class Keg(var id: KegNo = KegNo(0), var label: String = "")
@JvmInline internal value class CaskNo(val value: Long)
internal class Cask(var id: CaskNo = CaskNo(0L), var label: String = "")

/** Immutable documents: the store cannot write their id, so it is drawn with `nextIntId` / `nextId` first. */
internal data class Docket(val id: Int = 0, val label: String = "")
internal data class Waybill(val id: Long = 0L, val label: String = "")

/** A block of three ids, under a name of its own: Marten's `[HiloSequence(MaxLo = 3, SequenceName = "tins")]`. */
@HiloSequence(maxLo = 3, sequenceName = "tins")
internal class Tin(var id: Int = 0, var label: String = "")

/** Multi-tenanted in the fixture, with a block of five set in the mapping. */
internal class Jar(var id: Long = 0L, var label: String = "")

internal class Flask(var id: Long = 0L, var label: String = "", @Version var version: UUID = UUID(0L, 0L))
internal class Vial(var id: Int = 0, var label: String = "", @Version var revision: Int = 0)

@HiloSequence(maxLo = 10)
internal class HiloOnUuid(var id: UUID = UUID(0L, 0L))

/** A hierarchy with a numeric id: one table, one sequence. */
internal open class Lighter(var id: Int = 0, var name: String = "")
internal class Tug(id: Int = 0, name: String = "", var bollardPull: Int = 0) : Lighter(id, name)

/**
 * `int` and `long` ids through HiLo (#38), Marten's `HiloIdGeneration` and `SequenceFactory`: the mapping and the
 * settings with no database, then on one store what `store`, `insert` and `nextId` assign, every
 * call that names an id, and the sequence itself (the block, its row in `mt_hilo`, the floor).
 *
 * Every test starts on an empty store, and emptying one starts its sequences again, so the ids here are exact.
 */
class DocumentNumericIdTests : StoreContext<DocumentNumericIdFixture>(DocumentNumericIdFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    private fun options(configure: (StoreOptions.Builder) -> Unit): StoreOptions = StoreOptions.builder(NoDatabase).also(configure).build()

    private fun mapping(type: Class<*>, configure: (StoreOptions.Builder) -> Unit = { it.registerDocumentType(type) }): DocumentMapping<*> =
        options(configure).documentMappings.first { it.documentType == type }

    private fun idColumn(type: Class<*>): String = DocumentTables.columnsOf(mapping(type)).columns.first().let { it.name + " " + it.type }

    private fun objectNames(store: DocumentStore): List<String> = store.storage.allObjects().map { it.identifier.name.value }

    /** `hi_value` of the sequence stored under [entity], read on a connection of its own, or null with no row. */
    private fun hiValue(entity: String): Long? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select hi_value from ").appendIdentifier(DbObjectName(fixture.schemaName, "mt_hilo"))
            .append(" where entity_name = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from the fixture's schema name and literals
            ps.setString(1, entity)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }

    /** Wait for the prefetch in flight on each of [of]'s sequences, so that `hi_value` and the next block are known. */
    private fun settle(of: DocumentStore = store) = of.database.sequences.awaitPrefetches()

    private fun saved(vararg documents: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(*documents); it.saveChanges() }
    }

    // ---------------------------------------------------------------- the mapping and the settings (no database)

    @Test
    fun an_int_id_is_an_integer_column_and_a_long_id_a_bigint_one() {
        assertEquals("id integer", idColumn(Hamper::class.java))
        assertEquals("id bigint", idColumn(Barrel::class.java))
        assertEquals("id integer", idColumn(Sack::class.java))
        assertEquals("id bigint", idColumn(Drum::class.java))
        assertEquals("id integer", idColumn(Keg::class.java))
        assertEquals("id bigint", idColumn(Cask::class.java))
        assertEquals("id integer", idColumn(Docket::class.java))

        assertTrue(mapping(Hamper::class.java).hasNumericId)
        assertTrue(mapping(Drum::class.java).hasNumericId)
        assertFalse(mapping(Part::class.java).hasNumericId)
        assertTrue(mapping(Sack::class.java).identity.isStrongTyped)
        assertFalse(mapping(Keg::class.java).identity.isStrongTyped, "a value class is erased: the member is the int itself")
    }

    @Test
    fun the_settings_are_martens_by_default_and_a_types_own_replace_the_stores_as_a_whole() {
        val defaults = options { }.hiloSequenceDefaults
        assertEquals(1000, defaults.maxLo)
        assertEquals(30, defaults.maxAdvanceToNextHiAttempts)
        assertNull(defaults.sequenceName)
        assertEquals(HiloSettings.builder().build(), defaults)

        val configured = options {
            it.hiloSequenceDefaults { h -> h.maxLo(50) }
                .hiloSequenceDefaults { h -> h.maxAdvanceToNextHiAttempts(7) }
                .registerDocumentType(Hamper::class.java)
                .registerDocumentType(Tin::class.java)
        }
        assertEquals(50, configured.hiloSequenceDefaults.maxLo, "a second call goes on from the first")
        assertEquals(7, configured.hiloSequenceDefaults.maxAdvanceToNextHiAttempts)
        assertNull(configured.documentMappings.first { it.documentType == Hamper::class.java }.hiloSettings, "the store's are used")

        val tin = configured.documentMappings.first { it.documentType == Tin::class.java }.hiloSettings!!
        assertEquals(3, tin.maxLo)
        assertEquals("tins", tin.sequenceName)
        assertEquals(30, tin.maxAdvanceToNextHiAttempts, "Marten's default, not the store's 7: the type's settings replace the store's")
    }

    @Test
    fun the_mapping_wins_over_the_annotation_and_a_policy_is_under_both() {
        val named = mapping(Tin::class.java) { it.document(Tin::class.java) { m -> m.hiloSettings { h -> h.maxLo(9) } } }.hiloSettings!!
        assertEquals(9, named.maxLo)
        assertNull(named.sequenceName, "the mapping's settings replace the annotation's whole: what its lambda leaves alone is Marten's default")

        val both = mapping(Tin::class.java) {
            it.document(Tin::class.java) { m -> m.hiloSettings { h -> h.sequenceName("cans") }.hiloSettings { h -> h.maxLo(9) } }
        }.hiloSettings!!
        assertEquals("cans", both.sequenceName, "a second call on the same mapping goes on from the first")
        assertEquals(9, both.maxLo)

        val replaced = mapping(Tin::class.java) {
            it.document(Tin::class.java) { m -> m.hiloSettings(HiloSettings.builder().maxLo(20).build()) }
        }.hiloSettings!!
        assertEquals(20, replaced.maxLo)
        assertNull(replaced.sequenceName, "settings handed over whole replace the annotation's")

        val byPolicy = options {
            it.forAllDocuments { m -> m.hiloSettings { h -> h.maxLo(40) } }
                .registerDocumentType(Hamper::class.java)
                .registerDocumentType(Tin::class.java)
                .registerDocumentType(Part::class.java)
        }.documentMappings.associateBy { it.documentType }
        assertEquals(40, byPolicy.getValue(Hamper::class.java).hiloSettings!!.maxLo)
        assertEquals(3, byPolicy.getValue(Tin::class.java).hiloSettings!!.maxLo, "the annotation wins over the policy")
        assertNull(byPolicy.getValue(Part::class.java).hiloSettings, "a policy's settings mean nothing to a type with no numeric id")
    }

    @Test
    fun hilo_settings_on_a_type_with_no_numeric_id_are_refused() {
        val annotated = assertThrows(InvalidDocumentException::class.java) { mapping(HiloOnUuid::class.java) }
        assertTrue(annotated.message!!.contains(HiloOnUuid::class.java.name), annotated.message)

        assertThrows(InvalidDocumentException::class.java) {
            mapping(Part::class.java) { it.document(Part::class.java) { m -> m.hiloSettings { h -> h.maxLo(5) } } }
        }
    }

    @Test
    fun the_settings_refuse_what_cannot_work() {
        assertThrows(IllegalArgumentException::class.java) { HiloSettings.builder().maxLo(0) }
        assertThrows(IllegalArgumentException::class.java) { HiloSettings.builder().maxAdvanceToNextHiAttempts(0) }
        assertNull(HiloSettings.builder().sequenceName("  ").build().sequenceName, "a blank name is no name")
        assertEquals("orders", HiloSettings.builder().sequenceName("orders").build().toBuilder().build().sequenceName)
    }

    @Test
    fun mt_hilo_and_mt_get_next_hi_are_the_stores_only_while_a_type_has_a_numeric_id() {
        val without = StoreOptions.builder(NoDatabase).databaseSchemaName("sequences").registerDocumentType(Part::class.java).buildStore()
        assertFalse(objectNames(without).contains("mt_hilo"))
        assertFalse(objectNames(without).contains("mt_get_next_hi"))

        val with = StoreOptions.builder(NoDatabase).databaseSchemaName("sequences").registerDocumentType(Barrel::class.java).buildStore()
        assertTrue(objectNames(with).contains("mt_get_next_hi"))
        val table = with.storage.allObjects().filterIsInstance<Table>().first { it.identifier.name.value == "mt_hilo" }
        assertEquals("sequences", table.identifier.schema.value, "in the store's schema")
        assertEquals(listOf("entity_name varchar", "hi_value bigint"), table.columns.map { it.name + " " + it.type })
        assertEquals(listOf("entity_name"), table.primaryKeyColumns)
        assertEquals("0", table.columns.first { it.name == "hi_value" }.defaultExpression)

        val script = with.storage.toDatabaseScript()
        assertTrue(script.contains("FUNCTION sequences.mt_get_next_hi(entity varchar) RETURNS bigint"), "Marten 10.7's source, in the store's schema")
        assertFalse(script.contains('\uFEFF'), "the byte order mark of Marten's file is not part of the SQL")

        // The JVM's own: a read-only numeric id still has its sequence, which nextId draws from
        val readOnly = StoreOptions.builder(NoDatabase).registerDocumentType(Waybill::class.java).buildStore()
        assertTrue(objectNames(readOnly).contains("mt_hilo"))
    }

    // ---------------------------------------------------------------- assignment

    @Test
    fun an_int_and_a_long_id_at_zero_are_assigned_at_the_call_and_count_up_from_one() {
        val crates = (1..3).map { Hamper(label = "c$it") }
        val barrels = (1..2).map { Barrel(label = "b$it") }

        store.lightweightSession().use { session ->
            session.store(crates[0])
            assertEquals(1, crates[0].id, "assigned by store(), before saveChanges()")
            session.insert(crates[1])
            assertEquals(2, crates[1].id, "insert assigns as store does")
            session.store(crates[2], barrels[0], barrels[1])
            session.saveChanges()
        }

        assertEquals(listOf(1, 2, 3), crates.map { it.id })
        assertEquals(listOf(1L, 2L), barrels.map { it.id }, "each type has a sequence of its own")
        store.querySession().use { query ->
            assertEquals("c2", query.load<Hamper>(2)!!.label)
            assertEquals(2, query.load<Hamper>(2)!!.id)
            assertEquals("b2", query.load<Barrel>(2L)!!.label)
        }
    }

    @Test
    fun an_id_the_caller_set_is_kept_and_a_plain_id_below_zero_is_replaced_as_marten_replaces_it() {
        val kept = Hamper(77, "kept")
        val negative = Hamper(-5, "negative")
        val negativeLong = Barrel(-5L, "negative")
        saved(kept, negative, negativeLong)

        assertEquals(77, kept.id)
        assertEquals(1, negative.id, "Marten keeps a plain int id only when it is above zero")
        assertEquals(1L, negativeLong.id)
        assertEquals("kept", store.querySession().use { it.load<Hamper>(77)!!.label })
    }

    @Test
    fun a_wrapped_numeric_id_is_assigned_when_it_wraps_zero_or_is_null_and_otherwise_kept() {
        val zero = Sack(label = "zero")
        val unset = Drum(label = "null")
        val set = Sack(SackNo(4242), "set")
        val negative = Sack(SackNo(-5), "negative")
        saved(zero, unset, set, negative)

        assertEquals(SackNo(1), zero.id)
        assertEquals(DrumNo(1L), unset.id)
        assertEquals(SackNo(4242), set.id)
        assertEquals(SackNo(-5), negative.id, "Marten assigns a wrapped id only when it equals its default")

        store.querySession().use { query ->
            assertEquals("zero", query.load<Sack>(SackNo(1))!!.label)
            assertEquals(SackNo(-5), query.load<Sack>(SackNo(-5))!!.id)
            assertEquals(DrumNo(1L), query.load<Drum>(DrumNo(1L))!!.id)
        }
    }

    @Test
    fun a_value_class_over_an_int_or_a_long_is_assigned_and_taken_as_itself_or_as_what_it_wraps() {
        val keg = Keg(label = "keg")
        val cask = Cask(label = "cask")
        saved(keg, cask)

        assertEquals(KegNo(1), keg.id)
        assertEquals(CaskNo(1L), cask.id)
        store.querySession().use { query ->
            assertEquals("keg", query.load<Keg>(KegNo(1))!!.label)
            assertEquals(KegNo(1), query.load<Keg>(1)!!.id)
            assertEquals("cask", query.load<Cask>(CaskNo(1L))!!.label)
            assertEquals("cask", query.load<Cask>(1L)!!.label)
            assertTrue(query.checkExists<Cask>(CaskNo(1L)))
        }
    }

    @Test
    fun a_read_only_numeric_id_that_is_not_set_fails_the_call_and_names_next_id() {
        store.lightweightSession().use { session ->
            val int = assertThrows(DocumentIdRequiredException::class.java) { session.store(Docket(label = "val")) }
            assertTrue(int.message!!.contains(Docket::class.java.name + ".id is not set"), int.message)
            assertTrue(int.message!!.contains("read-only"), int.message)
            assertTrue(int.message!!.contains("session.nextIntId(Docket.class)"), int.message)
            assertTrue(int.message!!.contains("session.nextIntId<Docket>()"), int.message)
            assertTrue(int.message!!.contains("never copies"), int.message)

            val long = assertThrows(DocumentIdRequiredException::class.java) { session.insert(Waybill(label = "val")) }
            assertTrue(long.message!!.contains("session.nextId(Waybill.class)"), long.message)

            assertFalse(session.pendingChanges.hasOutstandingWork(), "nothing was queued")
        }
        assertNull(hiValue("Waybill"), "and nothing was drawn")
    }

    @Test
    fun next_id_draws_an_immutable_documents_id_from_the_types_own_sequence() {
        store.lightweightSession().use { session ->
            val waybill = Waybill(session.nextId<Waybill>(), "first")
            val docket = Docket(session.nextIntId<Docket>(), "first")
            assertEquals(1L, waybill.id)
            assertEquals(1, docket.id)
            session.store(waybill, docket)
            session.store(Waybill(session.nextId(Waybill::class.java), "second"))
            session.saveChanges()

            // the same sequence as the one store() draws from, for a type whose id is settable
            assertEquals(1L, session.nextId<Barrel>())
            val barrel = Barrel(label = "after nextId")
            session.store(barrel)
            assertEquals(2L, barrel.id)
            assertEquals(1L, session.nextId<Hamper>(), "an int id is a long to nextId")
        }

        store.querySession().use { query ->
            assertEquals(Waybill(2L, "second"), query.load<Waybill>(2L))
            assertEquals(Docket(1, "first"), query.load<Docket>(1))
        }
    }

    @Test
    fun next_int_id_is_refused_for_a_long_id_and_both_for_a_type_with_no_numeric_id() {
        store.lightweightSession().use { session ->
            val long = assertThrows(IllegalArgumentException::class.java) { session.nextIntId<Barrel>() }
            assertTrue(long.message!!.contains("nextId"), long.message)
            assertThrows(IllegalArgumentException::class.java) { session.nextId<Part>() }
            assertThrows(IllegalArgumentException::class.java) { session.nextIntId<Part>() }
        }
        assertNull(hiValue("Barrel"), "a refused call draws nothing")
    }

    @Test
    fun ids_drawn_by_a_session_that_never_saves_are_a_gap() {
        store.lightweightSession().use { session ->
            session.store(Hamper(label = "never saved"))
        }
        val next = Hamper(label = "saved")
        saved(next)

        assertEquals(2, next.id)
        store.querySession().use { query ->
            assertNull(query.load<Hamper>(1))
            assertNotNull(query.load<Hamper>(2))
        }
    }

    // ---------------------------------------------------------------- the calls that name an id

    @Test
    fun load_load_many_check_exists_delete_and_hard_delete_take_a_numeric_id() {
        saved(*(1..4).map { Hamper(label = "c$it") }.toTypedArray())
        saved(*(1..4).map { Barrel(label = "b$it") }.toTypedArray())

        store.lightweightSession().use { session ->
            assertEquals(listOf("c1", "c3"), session.loadMany<Hamper>(listOf(1, 3, 99)).map { it.label }.sorted())
            assertEquals(listOf("b2", "b4"), session.loadMany<Barrel>(listOf(2L, 4, 99L)).map { it.label }.sorted(), "an int among them is that long")
            assertTrue(session.checkExists<Hamper>(4))
            assertFalse(session.checkExists<Hamper>(99))
            assertTrue(session.checkExists<Barrel>(4L))

            val batch = session.createBatchQuery()
            val crate = batch.load<Hamper>(2)
            val barrels = batch.loadMany<Barrel>(listOf(1L, 2L))
            batch.execute()
            assertEquals("c2", crate.get()!!.label)
            assertEquals(2, barrels.get().size)

            session.delete<Hamper>(1)
            session.hardDelete<Barrel>(1L)
            session.delete(session.load<Hamper>(2)!!)
            session.saveChanges()
        }

        store.querySession().use { query ->
            assertNull(query.load<Hamper>(1))
            assertNull(query.load<Hamper>(2))
            assertNotNull(query.load<Hamper>(3))
            assertNull(query.load<Barrel>(1L))
        }
    }

    @Test
    fun a_long_id_takes_an_int_and_an_int_id_never_a_long() {
        saved(Barrel(label = "wide"), Hamper(label = "narrow"), Drum(label = "wrapped"))

        store.querySession().use { query ->
            assertEquals("wide", query.load<Barrel>(1)!!.label)
            assertTrue(query.checkExists<Barrel>(1))

            val narrowed = assertThrows(DocumentIdTypeMismatchException::class.java) { query.load<Hamper>(1L) }
            assertTrue(narrowed.message!!.contains(Hamper::class.java.name), narrowed.message)
            assertThrows(DocumentIdTypeMismatchException::class.java) { query.load<Hamper>("1") }
            assertThrows(DocumentIdTypeMismatchException::class.java) { query.load<Barrel>(UUID.randomUUID()) }
            // a wrapped id is given as its own type only, as in Marten
            assertThrows(DocumentIdTypeMismatchException::class.java) { query.load<Drum>(1L) }
            assertThrows(DocumentIdTypeMismatchException::class.java) { query.load<Sack>(1) }
        }
    }

    @Test
    fun an_identity_session_keeps_one_instance_whether_a_long_id_comes_as_an_int_or_a_long() {
        store.identitySession().use { session ->
            val barrel = Barrel(label = "tracked")
            session.store(barrel)
            session.saveChanges()

            assertSame(barrel, session.load<Barrel>(1L))
            assertSame(barrel, session.load<Barrel>(1))
            assertSame(barrel, session.loadMany<Barrel>(listOf(1)).single())
        }
    }

    @Test
    fun a_numeric_id_goes_with_a_guid_version_and_with_numeric_revisions() {
        val flask = Flask(label = "first")
        val vial = Vial(label = "first")
        saved(flask, vial)
        assertEquals(1L, flask.id)
        assertEquals(1, vial.revision)

        val stale = store.querySession().use { it.load<Flask>(1L)!! }
        flask.label = "second"
        saved(flask, Vial(vial.id, "second"))
        assertEquals(2, store.querySession().use { it.load<Vial>(1)!!.revision })

        store.lightweightSession().use { session ->
            stale.label = "stale"
            session.store(stale)
            val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
            assertEquals(Flask::class.java, refused.documentType)
        }
        assertEquals("second", store.querySession().use { it.load<Flask>(1L)!!.label })
    }

    @Test
    fun conjoined_tenants_draw_from_the_one_sequence_of_their_type() {
        val red = Jar(label = "red")
        val blue = Jar(label = "blue")
        saved(red, tenant = "red")
        saved(blue, tenant = "blue")
        assertEquals(1L, red.id)
        assertEquals(2L, blue.id, "the sequence is the type's, not the tenant's")

        saved(Jar(50L, "red fifty"), tenant = "red")
        saved(Jar(50L, "blue fifty"), tenant = "blue")

        store.querySession("red").use { query ->
            assertEquals("red", query.load<Jar>(1L)!!.label)
            assertNull(query.load<Jar>(2L), "the other tenant's row")
            assertEquals("red fifty", query.load<Jar>(50L)!!.label)
        }
        assertEquals("blue fifty", store.querySession("blue").use { it.load<Jar>(50L)!!.label })
        settle()
        assertEquals(1L, hiValue("Jar"), "one row for both tenants: hi 0 is the block held, hi 1 the one prefetched")
    }

    @Test
    fun a_hierarchy_draws_from_its_roots_sequence() {
        val vessel = Lighter(name = "barge")
        val tug = Tug(name = "tug", bollardPull = 60)
        saved(vessel, tug)

        assertEquals(1, vessel.id)
        assertEquals(2, tug.id)
        settle()
        assertEquals(1L, hiValue("Lighter"))
        assertNull(hiValue("Tug"), "the sub-class has no sequence of its own")
        store.lightweightSession().use { session ->
            assertEquals(60, session.load<Tug>(2)!!.bollardPull)
            assertTrue(session.load<Lighter>(2) is Tug)
            assertEquals(3L, session.nextId<Tug>(), "nextId for a sub-class is the root's sequence too")
        }
    }

    // ---------------------------------------------------------------- the sequence

    @Test
    fun the_sequences_row_is_named_for_the_class_or_by_the_settings() {
        saved(Hamper(label = "c"), Tin(label = "t"), Sack(label = "s"))

        settle()
        assertEquals(1L, hiValue("Hamper"), "the class's simple name, .NET's Type.Name")
        assertEquals(1L, hiValue("Sack"), "the document's name, not its id type's")
        assertEquals(1L, hiValue("tins"), "the name in the settings")
        assertNull(hiValue("Tin"))
        assertNull(hiValue(Hamper::class.java.name))
    }

    @Test
    fun a_used_up_block_is_replaced_by_the_one_prefetched_while_it_was_in_use() {
        // the sequence lives as long as the fixture's store, so its counts are compared with where they started
        val tins = store.database.sequences.find("tins")!!
        val fetched = tins.synchronousFetchCount
        val swapped = tins.prefetchedBlockCount

        store.lightweightSession().use { session ->
            val first = (1..3).map { Tin(label = "t$it") }
            session.store(first)
            assertEquals(listOf(1, 2, 3), first.map { it.id })
            assertEquals(fetched + 1, tins.synchronousFetchCount, "the first block is reserved by the thread that asked")
            settle()
            assertEquals(1L, hiValue("tins"), "the next block is reserved ahead, and committed before anything is saved")

            val fourth = Tin(label = "t4")
            // counted for this thread: the prefetch of the block after it runs on a thread of its own
            val trips = WireCounter.forThisThread().use { wire -> session.store(fourth); wire.roundTrips() }
            assertEquals(0, trips, "the boundary costs the caller no round trip")
            assertEquals(4, fourth.id, "the block of three is used up, and nothing is skipped")
            assertEquals(swapped + 1, tins.prefetchedBlockCount, "the prefetched block is swapped in")
            assertEquals(fetched + 1, tins.synchronousFetchCount, "with no reservation by this thread")
            settle()
            assertEquals(2L, hiValue("tins"), "and the block after it is on its way")

            session.store(Tin(label = "t5"), Tin(label = "t6"))
            val seventh = Tin(label = "t7")
            session.store(seventh)
            assertEquals(7, seventh.id)
            assertEquals(swapped + 2, tins.prefetchedBlockCount)

            session.saveChanges()
        }
        assertEquals(7, store.querySession().use { it.loadMany<Tin>((1..7).toList()).size })
        assertEquals(0, tins.prefetchFailureCount, "${tins.lastPrefetchFailure}")
    }

    @Test
    fun resetting_the_floor_puts_the_next_id_on_the_page_after_it() {
        store.advanced.resetHiloSequenceFloor(Hamper::class.java, 2500)
        val crate = Hamper(label = "above the floor")
        saved(crate)
        // Marten's SetFloor: hi_value is set to ceil(2500 / 1000) = 3, the next reservation answers 4, and the block
        // after it is prefetched
        assertEquals(4001, crate.id)
        settle()
        assertEquals(5L, hiValue("Hamper"))

        // on a page boundary: ceil(6 / 3) = 2, the next reservation answers 3, whose first id is 3 * 3 + 1
        store.advanced.resetHiloSequenceFloor(Tin::class.java, 6)
        val tin = Tin(label = "above the floor")
        saved(tin)
        assertEquals(10, tin.id)

        // a floor under what the sequence already reached moves it back: the caller's to get right, as in Marten
        store.advanced.resetHiloSequenceFloor(Hamper::class.java, 0)
        val back = Hamper(label = "back at the start")
        saved(back)
        assertEquals(1001, back.id, "hi_value was set to 0 and the reservation after it answered 1")

        assertThrows(IllegalArgumentException::class.java) { store.advanced.resetHiloSequenceFloor(Hamper::class.java, -1) }
        assertThrows(IllegalArgumentException::class.java) { store.advanced.resetHiloSequenceFloor(Part::class.java, 10) }
    }

    @Test
    fun two_stores_over_one_schema_never_issue_the_same_id() {
        val other = resources.add(
            StoreOptions.builder(TestDataSource()).databaseSchemaName(fixture.schemaName).registerDocumentType(Tin::class.java).buildStore())

        val mine = (1..3).map { Tin(label = "mine") }
        val theirs = (1..3).map { Tin(label = "theirs") }
        val mineAgain = Tin(label = "mine again")
        saved(*mine.toTypedArray())
        // this store now holds hi 0 and has prefetched hi 1
        settle()
        other.lightweightSession().use { it.store(theirs); it.saveChanges() }
        saved(mineAgain)

        assertEquals(listOf(1, 2, 3), mine.map { it.id })
        assertEquals(listOf(7, 8, 9), theirs.map { it.id }, "the other store's block comes after the one this store prefetched")
        assertEquals(4, mineAgain.id, "from the prefetched block")
        assertEquals("theirs", store.querySession().use { it.load<Tin>(8)!!.label })
        assertEquals("mine again", other.querySession().use { it.load<Tin>(4)!!.label })
    }

    @Test
    fun threads_on_two_stores_draw_distinct_ids() {
        val stores = (1..2).map {
            resources.add(StoreOptions.builder(TestDataSource()).databaseSchemaName(fixture.schemaName).registerDocumentType(Tin::class.java).buildStore())
        }
        val drawn = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val threads = (0 until 8).map { n ->
            Thread.ofVirtual().unstarted {
                stores[n % 2].lightweightSession().use { session -> repeat(40) { drawn.add(session.nextId<Tin>()) } }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(320, drawn.size)
        assertEquals(320, drawn.toSet().size, "no id twice")
        assertTrue(drawn.all { it > 0 })
    }

    @Test
    fun emptying_the_store_starts_its_sequences_again() {
        saved(Hamper(label = "one"), Hamper(label = "two"))
        settle()
        assertEquals(1L, hiValue("Hamper"))

        store.advanced.clean.deleteAllDocuments()
        assertNull(hiValue("Hamper"), "mt_hilo is truncated with the documents, as in Marten")

        val again = Hamper(label = "one again")
        saved(again)
        assertEquals(1, again.id, "and this store forgot the block it held and the one it had prefetched")
    }

    @Test
    fun deleting_one_types_documents_leaves_its_sequence_where_it_is() {
        saved(Hamper(label = "one"))
        store.advanced.clean.deleteDocumentsByType(Hamper::class.java)

        val next = Hamper(label = "two")
        saved(next)
        assertEquals(2, next.id, "mt_hilo is not the type's table: Marten leaves it too")
        settle()
        assertEquals(1L, hiValue("Hamper"))
    }

    @Test
    fun an_int_id_whose_sequence_has_outgrown_an_int_is_refused() {
        store.advanced.resetHiloSequenceFloor(Hamper::class.java, Int.MAX_VALUE.toLong())

        store.lightweightSession().use { session ->
            val refused = assertThrows(IllegalStateException::class.java) { session.store(Hamper(label = "too far")) }
            assertTrue(refused.message!!.contains("int"), refused.message)
            assertThrows(IllegalStateException::class.java) { session.nextIntId<Hamper>() }
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }
}

/**
 * The store of [DocumentNumericIdTests]. On the run's ordinary data source, not on one connection: a store with a
 * numeric id reserves blocks ahead on a thread of its own, which needs a connection while the test's thread has one.
 */
class DocumentNumericIdFixture : StoreFixture("documents_numeric_ids") {
    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(Hamper::class.java)
            .registerDocumentType(Barrel::class.java)
            .registerDocumentType(Sack::class.java)
            .registerDocumentType(Drum::class.java)
            .registerDocumentType(Keg::class.java)
            .registerDocumentType(Cask::class.java)
            .registerDocumentType(Docket::class.java)
            .registerDocumentType(Waybill::class.java)
            .registerDocumentType(Tin::class.java)
            .registerDocumentType(Flask::class.java)
            .registerDocumentType(Vial::class.java)
            .registerDocumentType(Part::class.java)
            .document(Jar::class.java) { it.multiTenanted().hiloSettings { h -> h.maxLo(5) } }
            .document(Lighter::class.java) { it.addSubClass(Tug::class.java) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
