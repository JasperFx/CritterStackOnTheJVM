package net.jasperfx.interop

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode

/**
 * Numeric ids through HiLo with released .NET Marten on one schema (#38): the two stores draw blocks from the same
 * `mt_hilo` rows, so new documents stored by either with the id left unassigned never collide, each loads the other's
 * by id, the rows are named the same whichever runtime made them, and a floor reset by one is seen by the other at
 * its next block.
 *
 * A .NET run is one process and one store, which reserves a block of its own (and, in the background, the one after
 * it: Marten's prefetch), so the ids are checked by the block each falls in and never by their exact value after
 * .NET has drawn. Each test works in a schema of its own.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NumericIdInteropTests {
    private val shape = InteropShapes.NUMERIC_IDS
    private val json = DotnetHarness.json

    @BeforeAll
    fun needsTheConsole() {
        DotnetHarness.assumeAvailable()
    }

    /** .NET creates the schema, then the JVM store works in it. */
    private fun dotnetCreates(suffix: String, shape: String = this.shape): Pair<String, DocumentStore> {
        val schema = InteropShapes.schemaFor(shape, suffix)
        DotnetHarness.run("create-schema", shape, schema)
        return schema to JvmStoreSchema.storeFor(shape, schema, TestDataSource())
    }

    /** The JVM store creates the schema; .NET then works in it with `AutoCreate.None`. */
    private fun jvmCreates(suffix: String, shape: String = this.shape): Pair<String, DocumentStore> {
        val schema = InteropShapes.schemaFor(shape, suffix)
        Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schema) }
        val store = JvmStoreSchema.storeFor(shape, schema, TestDataSource())
        store.storage.applyAllConfiguredChangesToDatabase()
        return schema to store
    }

    /** One .NET run: one store for all the steps. */
    private fun dotnet(schema: String, vararg steps: Map<String, Any?>, shape: String = this.shape): List<JsonNode> =
        DotnetHarness.run("numeric-ids", shape, schema, json.writeValueAsString(mapOf("steps" to steps.toList())))["steps"].items()

    private fun stores(kind: String, vararg names: String): Map<String, Any?> = mapOf("op" to "store", "kind" to kind, "names" to names.toList())

    private fun loads(kind: String, ids: List<Long>): Map<String, Any?> = mapOf("op" to "load", "kind" to kind, "ids" to ids)

    private fun ids(step: JsonNode): List<Long> = step["ids"].items().map { it.asLong() }

    private fun names(step: JsonNode): List<String?> = step["names"].items().map { if (it.isNull) null else it.asString() }

    private fun storeCounters(store: DocumentStore, vararg names: String): List<Long> {
        val documents = names.map { InteropCounter(name = it) }
        store.lightweightSession().use { it.store(documents); it.saveChanges() }
        return documents.map { it.id.toLong() }
    }

    private fun storeTallies(store: DocumentStore, vararg names: String): List<Long> {
        val documents = names.map { InteropTally(name = it) }
        store.lightweightSession().use { it.store(documents); it.saveChanges() }
        return documents.map { it.id }
    }

    private fun storeBills(store: DocumentStore, vararg customers: String): List<Long> {
        val documents = customers.map { InteropBill(customer = it) }
        store.lightweightSession().use { it.store(documents); it.saveChanges() }
        return documents.map { it.id.value.toLong() }
    }

    /** The rows of `mt_hilo`: the name each sequence is stored under, and its `hi`. */
    private fun hilo(schema: String): Map<String, Long> = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select entity_name, hi_value from ").appendIdentifier(DbObjectName(schema, "mt_hilo")).toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
        }
    }

    /** The console's own first line about a failed command: the line after the harness's, with the schema name left as it is. */
    private fun firstErrorLine(failure: Throwable): String =
        (failure.message ?: "").lineSequence().drop(1).firstOrNull { it.contains("Exception") }.orEmpty().trim().take(200)

    /** The blocks [ids] fall in: an id is `hi * maxLo + lo` with `lo` from 1 to `maxLo`, on both runtimes. */
    private fun blocks(ids: List<Long>, maxLo: Int): Set<Long> = ids.map { (it - 1) / maxLo }.toSet()

    private fun assertNoSharedBlock(what: String, jvm: List<Long>, dotnet: List<Long>, maxLo: Int) {
        assertTrue((jvm + dotnet).all { it > 0 }, "$what: every id is above zero: $jvm $dotnet")
        assertEquals((jvm + dotnet).size, (jvm + dotnet).toSet().size, "$what: no id twice: JVM $jvm, .NET $dotnet")
        assertEquals(emptySet<Long>(), blocks(jvm, maxLo) intersect blocks(dotnet, maxLo), "$what: no block of $maxLo is drawn from by both: JVM $jvm, .NET $dotnet")
    }

    @Test
    fun `a dotnet store and a JVM store interleave new documents and never issue the same id`() {
        val (schema, store) = dotnetCreates("_interleave")

        // The JVM first, on new sequences: the first block of each is hi 0
        val jvmCounters = storeCounters(store, "jvm-c1", "jvm-c2", "jvm-c3").toMutableList()
        val jvmTallies = storeTallies(store, "jvm-t1", "jvm-t2", "jvm-t3").toMutableList()
        val jvmBills = storeBills(store, "jvm-b1", "jvm-b2").toMutableList()
        assertEquals(listOf(1L, 2L, 3L), jvmCounters)
        assertEquals(listOf(1L, 2L, 3L), jvmTallies)
        assertEquals(listOf(1L, 2L), jvmBills)

        // .NET: seven tallies cross the block of five, so one run draws from two blocks
        val first = dotnet(schema,
            stores("counter", "net-c1", "net-c2", "net-c3", "net-c4"),
            stores("tally", "net-t1", "net-t2", "net-t3", "net-t4", "net-t5", "net-t6", "net-t7"),
            stores("bill", "net-b1", "net-b2"))
        val dotnetCounters = ids(first[0]).toMutableList()
        val dotnetTallies = ids(first[1]).toMutableList()
        val dotnetBills = ids(first[2]).toMutableList()

        // The JVM again: two tallies are left in the block it holds, the other two come from the block it reserved
        // ahead, before .NET drew any
        jvmTallies += storeTallies(store, "jvm-t4", "jvm-t5", "jvm-t6", "jvm-t7")
        jvmCounters += storeCounters(store, "jvm-c4", "jvm-c5")
        jvmBills += storeBills(store, "jvm-b3")
        assertEquals(listOf(4L, 5L), jvmTallies.subList(3, 5), "the rest of the block the JVM store held")

        // and .NET again, in a new process: a new store, a new block
        val second = dotnet(schema, stores("tally", "net-t8", "net-t9", "net-t10"), stores("counter", "net-c5"), stores("bill", "net-b3"))
        dotnetTallies += ids(second[0])
        dotnetCounters += ids(second[1])
        dotnetBills += ids(second[2])

        assertNoSharedBlock("InteropCounter", jvmCounters, dotnetCounters, 1000)
        assertNoSharedBlock("InteropTally", jvmTallies, dotnetTallies, 5)
        assertNoSharedBlock("InteropBill", jvmBills, dotnetBills, 1000)
        assertEquals(setOf("InteropCounter", "interop_tallies", "InteropBill"), hilo(schema).keys, "one row per sequence, named the same by both")

        // Each side loads the other's by id
        store.querySession().use { query ->
            assertEquals(listOf("net-c1", "net-c2", "net-c3", "net-c4", "net-c5"), dotnetCounters.map { query.load(InteropCounter::class.java, it.toInt())!!.name })
            assertEquals((1..10).map { "net-t$it" }, dotnetTallies.map { query.load(InteropTally::class.java, it)!!.name })
            assertEquals(listOf("net-b1", "net-b2", "net-b3"), dotnetBills.map { query.load(InteropBill::class.java, InteropBillNumber(it.toInt()))!!.customer })
            assertEquals(10, query.loadMany(InteropTally::class.java, dotnetTallies).size)
        }
        val read = dotnet(schema, loads("counter", jvmCounters), loads("tally", jvmTallies), loads("bill", jvmBills))
        assertEquals(listOf("jvm-c1", "jvm-c2", "jvm-c3", "jvm-c4", "jvm-c5"), names(read[0]))
        assertEquals((1..7).map { "jvm-t$it" }, names(read[1]))
        assertEquals(listOf("jvm-b1", "jvm-b2", "jvm-b3"), names(read[2]))

        Results.line("interop-documents", "- numeric ids (#38): a JVM store and two .NET Marten ${DotnetHarness.martenVersion} stores interleaved new documents " +
            "with unassigned ids on one schema: int ids (JVM $jvmCounters, .NET $dotnetCounters), long ids in blocks of five " +
            "(JVM $jvmTallies, .NET $dotnetTallies) and strong-typed int ids (JVM $jvmBills, .NET $dotnetBills). No id twice, no block shared, " +
            "and each side loaded the other's by id. `mt_hilo`: ${hilo(schema)}.")
    }

    @Test
    fun `the sequence rows have the same names whichever runtime made them`() {
        val (dotnetSchema, _) = dotnetCreates("_names_dotnet")
        dotnet(dotnetSchema, stores("counter", "c"), stores("tally", "t"), stores("bill", "b"))

        val (jvmSchema, jvmStore) = jvmCreates("_names_jvm")
        assertEquals(listOf(1L), storeCounters(jvmStore, "c"), "the first block is hi 0")
        storeTallies(jvmStore, "t")
        storeBills(jvmStore, "b")

        val expected = setOf("InteropCounter", "interop_tallies", "InteropBill")
        assertEquals(expected, hilo(dotnetSchema).keys, "the rows .NET Marten made")
        assertEquals(expected, hilo(jvmSchema).keys, "the rows the JVM store made")

        // and .NET, with AutoCreate.None, draws from the rows the JVM store made in the schema the JVM store created
        val dotnetIds = ids(dotnet(jvmSchema, stores("counter", "net-c"))[0])
        assertTrue(dotnetIds.single() > 1000, "above the JVM store's first block of 1000: $dotnetIds")
        assertEquals(expected, hilo(jvmSchema).keys, "no second row for the same sequence")
        assertEquals("net-c", jvmStore.querySession().use { it.load(InteropCounter::class.java, dotnetIds.single().toInt())!!.name })

        Results.line("interop-documents", "- numeric ids (#38): `mt_hilo.entity_name` is $expected in a schema only .NET Marten " +
            "${DotnetHarness.martenVersion} wrote to and in one only the JVM store wrote to: the type's short name, or the sequence name of its settings.")
    }

    @Test
    fun `a floor reset by dotnet is seen by the JVM store at its next block`() {
        val (schema, store) = dotnetCreates("_floor_dotnet")
        val held = storeTallies(store, "before").single()
        assertEquals(1L, held)

        val floor = 100_000L
        dotnet(schema, mapOf("op" to "reset-floor", "kind" to "tally", "floor" to floor))

        // The JVM store still holds 2 to 5 of its block, and 6 to 10 in the block it reserved ahead when it took the
        // first: both were reserved before the reset. The ids after them come from a block reserved after it
        val after = storeTallies(store, *(1..11).map { "a$it" }.toTypedArray())
        assertEquals(listOf(2L, 3L, 4L, 5L), after.take(4), "the block the JVM store held is used up first")
        val reservedAhead = after.drop(4).takeWhile { it <= floor }
        assertTrue(reservedAhead.isEmpty() || reservedAhead == listOf(6L, 7L, 8L, 9L, 10L), "then the block it had reserved ahead, whole: $after")
        val above = after.drop(4 + reservedAhead.size)
        assertTrue(above.isNotEmpty() && above.all { it > floor }, "and the block after that is above the floor .NET set: $after")
        assertEquals(above, above.sorted().distinct())

        Results.line("interop-documents", "- numeric ids (#38): .NET Marten reset the floor of a sequence to $floor while a JVM store held a block of it; " +
            "the JVM store issued the rest of its block (${after.take(4)}), the block it had reserved ahead before the reset ($reservedAhead), and then $above, " +
            "from a block above the floor.")
    }

    @Test
    fun `a floor reset by the JVM store is seen by a dotnet store`() {
        val (schema, store) = dotnetCreates("_floor_jvm")
        val before = ids(dotnet(schema, stores("counter", "before"), stores("bill", "before"))[0])
        assertTrue(before.single() in 1..1000, "the first block: $before")

        store.advanced.resetHiloSequenceFloor(InteropCounter::class.java, 500_000)
        store.advanced.resetHiloSequenceFloor(InteropBill::class.java, 250_000)

        val after = dotnet(schema, stores("counter", "net-after"), stores("bill", "net-after"))
        val dotnetCounter = ids(after[0]).single()
        val dotnetBill = ids(after[1]).single()
        assertTrue(dotnetCounter > 500_000, "a new .NET store's first block is above the floor the JVM set: $dotnetCounter")
        assertTrue(dotnetBill > 250_000, "and a strong-typed id's: $dotnetBill")

        val jvmCounter = storeCounters(store, "jvm-after").single()
        assertTrue(jvmCounter > 500_000, "the JVM store holds a block above its own floor: $jvmCounter")
        assertNoSharedBlock("InteropCounter", listOf(jvmCounter), listOf(dotnetCounter), 1000)
        // Marten's SetFloor sets hi_value to ceil(floor / maxLo) and reserves once more
        assertTrue(hilo(schema).getValue("InteropCounter") >= 501, "mt_hilo: ${hilo(schema)}")

        Results.line("interop-documents", "- numeric ids (#38): the JVM store reset the floors to 500000 and 250000; a .NET Marten store started afterwards " +
            "issued $dotnetCounter and $dotnetBill, the JVM store $jvmCounter.")
    }

    @Test
    fun `the JVM store defines mt_hilo for the numeric ids Marten's schema leaves it out for`() {
        val shape = InteropShapes.NUMERIC_IDS_OUTSIDE_THE_SCHEMA
        val (schema, store) = dotnetCreates("", shape)

        // What .NET Marten created for a read-only int id and a strong-typed long id: no mt_hilo, no function
        val objects = JvmStoreSchema.objectsFor(shape, schema)
        Db.connect().use { conn ->
            val created = SchemaSnapshot.read(conn, schema).names
            assertFalse(created.contains("table mt_hilo"), "Marten's NoOpIdGeneration and ValueTypeIdGeneration are not numeric: $created")
            assertFalse(created.contains("function mt_get_next_hi"))
            assertEquals(emptyList<String>(), created.filter { it.substringAfter(' ') !in objects.map { o -> o.identifier.name.value }.toSet() },
                "objects .NET Marten created that the JVM store does not define")
            // The difference, named: the JVM store's objects against that schema lack exactly the two
            val diff = SchemaDiff.of(conn, objects)
            assertEquals(setOf("mt_hilo", "mt_get_next_hi"), diff.differences.map { it.substringBefore(':') }.toSet(), diff.toString())
        }

        // Measured, not asserted: what .NET Marten does with a strong-typed long id in the schema it created itself
        val dotnetAlone = runCatching { ids(dotnet(schema, stores("parcel", "net-alone"), shape = shape)[0]) }

        // The JVM store adds its two objects, and from then on both draw from one row
        store.storage.applyAllConfiguredChangesToDatabase()
        val jvmParcel = InteropParcel(destination = "jvm")
        store.lightweightSession().use { it.store(jvmParcel); it.saveChanges() }
        val dotnetParcels = ids(dotnet(schema, stores("parcel", "net-1", "net-2"), shape = shape)[0])
        assertNoSharedBlock("InteropParcel", listOf(jvmParcel.id.value), dotnetParcels, 1000)
        assertEquals(setOf("InteropParcel"), hilo(schema).keys)
        assertEquals("net-2", store.querySession().use { it.load(InteropParcel::class.java, InteropParcelNumber(dotnetParcels[1]))!!.destination })
        assertEquals(listOf<String?>("jvm"), names(dotnet(schema, loads("parcel", listOf(jvmParcel.id.value)), shape = shape)[0]))

        // and Marten's own check finds nothing to change in a schema the JVM store created for this shape
        val (jvmSchema, _) = jvmCreates("_jvm", shape)
        assertEquals("None", DotnetHarness.run("assert-schema", shape, jvmSchema)["difference"].asString())

        Results.line("interop-documents", "- numeric ids (#38), `$shape`: .NET Marten ${DotnetHarness.martenVersion} created no `mt_hilo` and no " +
            "`mt_get_next_hi` for a read-only int id and a strong-typed long id; the JVM store defines both, and that is the whole difference. " +
            "Storing a strong-typed long id with .NET Marten on `AutoCreate.None` in the schema it had created: " +
            (dotnetAlone.fold({ "worked, ids $it" }, { "failed (" + firstErrorLine(it) + ")" })) +
            ". After the JVM store applied its schema both stores drew from the one row (JVM ${jvmParcel.id.value}, .NET $dotnetParcels), " +
            "and Marten's migration against a schema the JVM store created is empty.")
    }
}
