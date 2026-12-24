package net.jasperfx.interop

import net.jasperfx.marten.BulkInsertMode
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaObjects
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.postgresql.util.PSQLException
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Duplicated fields both ways (#42): a document written by either runtime leaves the same values in its duplicated
 * columns through each write path (store, insert, update, bulk insert in the modes that need no version, a patch),
 * in a schema .NET Marten created and in one the JVM store created, under each pair of the serializer's enum storage
 * and the duplicated fields' own. A unique index over duplicated fields refuses the same writes from either runtime.
 *
 * The columns and their indexes are compared by `SchemaParityTests`, on the four `duplicated…` shapes.
 *
 * Where Marten's own fill of a column disagrees with what Marten's writes put into it, the JVM's fill gives what
 * the writes give: the last test adds the columns to a table with rows through the JVM's migration and compares the
 * filled rows with rows .NET Marten stores, inserts and updates. What Marten does with the shapes it cannot write is
 * recorded with the results, for the README.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DuplicatedFieldInteropTests {
    private val json = DotnetHarness.json
    private val stores = HashMap<String, DocumentStore>()
    private val owner: UUID = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")

    fun shapesAndCreators(): List<Arguments> = InteropShapes.duplicated.flatMap { shape -> listOf("dotnet", "jvm").map { Arguments.of(shape, it) } }

    fun shapes(): List<String> = InteropShapes.duplicated

    @BeforeAll
    fun bothRuntimesCreateEachSchema() {
        DotnetHarness.assumeAvailable()
        for (shape in InteropShapes.duplicated) {
            DotnetHarness.run("create-schema", shape, schemaOf(shape, "dotnet"))
            Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schemaOf(shape, "jvm")) }
            JvmStoreSchema.storeFor(shape, schemaOf(shape, "jvm")).storage.applyAllConfiguredChangesToDatabase()
            for (creator in listOf("dotnet", "jvm")) stores["$shape/$creator"] = JvmStoreSchema.storeFor(shape, schemaOf(shape, creator), TestDataSource())
        }
        // the shape only .NET has: a DateTime with no zone duplicated into a timestamp with time zone column
        DotnetHarness.run("create-schema", InteropShapes.DUPLICATED_LOCAL_TIME_WITH_ZONE, schemaOf(InteropShapes.DUPLICATED_LOCAL_TIME_WITH_ZONE, "dotnet"))
    }

    private fun schemaOf(shape: String, suffix: String): String = InteropShapes.schemaFor(shape, "_$suffix")

    /** The shapes whose duplicated `DateTime` columns are `timestamp with time zone`. */
    private fun withZone(shape: String): Boolean = shape == InteropShapes.DUPLICATED_OTHER_SETTINGS

    /** The shapes whose duplicated enum columns hold the name. */
    private fun enumsAsNames(shape: String): Boolean = shape == InteropShapes.DUPLICATED_STRING_ENUMS || shape == InteropShapes.DUPLICATED_OTHER_SETTINGS

    private fun shade(shape: String, value: InteropShade): String = if (enumsAsNames(shape)) value.name else value.ordinal.toString()

    /** A document with a value in every duplicated member. A `DateTime` goes into the member of the kind the shape's column takes. */
    private fun full(shape: String, id: UUID = UUID.randomUUID()) = InteropDuplicated(
        id = id, name = "full", active = true, small = 300, number = 42, big = 9_000_000_000L, ratio = 1.5f, score = 2.25, amount = BigDecimal("12.50"),
        ownerId = owner, shade = InteropShade.Green, maybeShade = InteropShade.Blue,
        createdOn = if (withZone(shape)) null else LocalDateTime.parse("2026-03-04T05:06:07"),
        happenedAt = if (withZone(shape)) Instant.parse("2026-03-04T05:06:07Z") else null,
        seenAt = OffsetDateTime.parse("2026-03-04T03:06:07Z"), day = LocalDate.parse("2026-03-04"), opensAt = LocalTime.parse("05:06:07"),
        elapsed = Duration.parse("PT2H3M4.5S"), tags = arrayOf("a", "b c", "say \"hi\"", "{x,y}"), ranks = intArrayOf(3, 2, 1), owners = arrayOf(owner),
        labels = listOf("x", "y z"), main = InteropPart("main part", 7), seat = InteropSeat(12), maybeNumber = 5)

    /** A document with nothing set: every nullable member null, every other at its default. */
    private fun sparse(id: UUID = UUID.randomUUID()) = InteropDuplicated(id = id)

    /**
     * A document for the dates and times Npgsql does not send as they are (.NET's two extremes, and digits below a
     * microsecond): what it holds, and what a write by either runtime leaves in the columns, as PostgreSQL prints
     * it. [moment] is in every member that holds a date and a time; its column is `created_on` (no zone) or
     * `happened_at` (UTC) by the shape, and `seen_at`.
     */
    private class Timed(val name: String, val moment: LocalDateTime, val day: LocalDate, val opensAt: LocalTime, val elapsed: Duration,
                        val momentColumn: String, val dayColumn: String, val opensAtColumn: String, val elapsedColumn: String) {
        val infinite: Boolean get() = momentColumn.endsWith("infinity")
    }

    private val timed = listOf(
        Timed("the earliest .NET date and time (DateOnly.MinValue, DateTime.MinValue, DateTimeOffset.MinValue)",
            LocalDateTime.parse("0001-01-01T00:00:00"), LocalDate.parse("0001-01-01"), LocalTime.MIDNIGHT, Duration.ZERO,
            "-infinity", "-infinity", "00:00:00", "00:00:00"),
        Timed("the latest .NET date and time (the three MaxValues, and TimeOnly.MaxValue)",
            LocalDateTime.parse("9999-12-31T23:59:59.9999999"), LocalDate.parse("9999-12-31"), LocalTime.parse("23:59:59.9999999"), Duration.parse("PT2H3M4.1234567S"),
            "infinity", "infinity", "23:59:59.999999", "02:03:04.123456"),
        Timed("a time after 2000 with a seventh digit, and a negative TimeSpan with one",
            LocalDateTime.parse("2026-03-04T05:06:07.1234567"), LocalDate.parse("2026-03-04"), LocalTime.parse("05:06:07.1234567"), Duration.parse("-PT1H0.0000015S"),
            "2026-03-04 05:06:07.123456", "2026-03-04", "05:06:07.123456", "-01:00:00.000001"),
        Timed("a time before 2000 with a seventh digit",
            LocalDateTime.parse("1999-12-31T23:59:59.1234567"), LocalDate.parse("1999-12-31"), LocalTime.parse("00:00:00.0000009"), Duration.parse("PT0.0000019S"),
            "1999-12-31 23:59:59.123457", "1999-12-31", "00:00:00", "00:00:00.000001"),
        Timed("a time before 2000 with a seventh digit under five",
            LocalDateTime.parse("1985-07-08T09:10:11.1234561"), LocalDate.parse("1985-07-08"), LocalTime.parse("09:10:11.1234561"), Duration.parse("PT0.0000011S"),
            "1985-07-08 09:10:11.123457", "1985-07-08", "09:10:11.123456", "00:00:00.000001"))

    /**
     * Fractions of a second as .NET's ticks hold them: none, six digits, a seventh digit of 1 to 9, before and after
     * 2000-01-01 (PostgreSQL's epoch), the last tick before it and the first after. The last tick of a day is there
     * twice so that one of the two is a negative duration of a tick under a day.
     */
    private val fractions: List<LocalDateTime> = (listOf("2026-03-04T05:06:07", "1985-07-08T09:10:11").flatMap { second ->
        (listOf("", ".123456", ".9999999") + (1..9).map { ".123456$it" }).map { second + it }
    } + listOf("1985-07-08T23:59:59.9999999", "1999-12-31T23:59:59.9999999", "2000-01-01T00:00:00", "2000-01-01T00:00:00.0000001")).map(LocalDateTime::parse)

    /** A document with [at] in each member that holds a time, its time of day, and that time of day as a duration, negative for every other one. */
    private fun fractionDocument(shape: String, i: Int, at: LocalDateTime) = sparse().also { d ->
        if (withZone(shape)) d.happenedAt = at.toInstant(ZoneOffset.UTC) else d.createdOn = at
        d.seenAt = at.atOffset(ZoneOffset.UTC)
        d.day = at.toLocalDate()
        d.opensAt = at.toLocalTime()
        d.elapsed = Duration.ofNanos(at.toLocalTime().toNanoOfDay()).let { if (i % 2 == 0) it else it.negated() }
    }

    private fun timedDocument(shape: String, it: Timed, id: UUID = UUID.randomUUID()) = sparse(id).also { d ->
        if (withZone(shape)) d.happenedAt = it.moment.toInstant(ZoneOffset.UTC) else d.createdOn = it.moment
        d.seenAt = it.moment.atOffset(ZoneOffset.UTC)
        d.day = it.day
        d.opensAt = it.opensAt
        d.elapsed = it.elapsed
    }

    /** Asserts what a [Timed] document left in the row [id]: the columns with no zone as text, the two with one as the instants they are. */
    private fun assertTimed(shape: String, schema: String, it: Timed, id: UUID, what: String) {
        val row = duplicatedRow(schema, id)
        assertEquals(it.dayColumn, row["day"], "day, $what")
        assertEquals(it.opensAtColumn, row["opens_at"], "opens_at, $what")
        assertEquals(it.elapsedColumn, row["elapsed"], "elapsed, $what")
        if (!withZone(shape)) assertEquals(it.momentColumn, row["created_on"], "created_on, $what")
        val instant = if (it.infinite) it.momentColumn else it.momentColumn + "+00"
        for (column in if (withZone(shape)) listOf("happened_at", "seen_at") else listOf("seen_at")) {
            assertEquals("t", scalar("select \"$column\" = ?::timestamptz from $schema.mt_doc_interopduplicated where id = ?", instant, id), "$column, $what") // sql-gate: this test's schema and column
        }
    }

    private val columns = listOf("name", "active", "small", "number", "big", "ratio", "score", "amount", "owner_id", "shade", "maybe_shade", "created_on",
        "happened_at", "seen_at", "day", "opens_at", "elapsed", "tags", "ranks", "owners", "labels", "main_name", "main_weight", "seat", "maybe_number")

    /** The duplicated columns of a shape: the one with `timestamp with time zone` columns has no field on `createdOn`, a time with no zone. */
    private fun columnsOf(shape: String): List<String> = if (withZone(shape)) columns - "created_on" else columns

    private fun shapeOf(schema: String): String =
        InteropShapes.duplicated.sortedByDescending { it.length }.first { schema.startsWith(InteropShapes.schemaFor(it) + "_") }

    /** What [full] leaves in each column, as text; the two `DateTime` columns are compared as instants apart from this. */
    private fun expectedFull(shape: String): Map<String, String?> = linkedMapOf(
        "name" to "full", "active" to "true", "small" to "300", "number" to "42", "big" to "9000000000", "ratio" to "1.5", "score" to "2.25",
        "amount" to "12.50", "owner_id" to owner.toString(), "shade" to shade(shape, InteropShade.Green), "maybe_shade" to shade(shape, InteropShade.Blue),
        "day" to "2026-03-04", "opens_at" to "05:06:07", "elapsed" to "02:03:04.5", "tags" to "{a,\"b c\",\"say \\\"hi\\\"\",\"{x,y}\"}", "ranks" to "{3,2,1}",
        "owners" to "{$owner}", "labels" to "{x,\"y z\"}", "main_name" to "main part", "main_weight" to "7", "seat" to "12", "maybe_number" to "5")

    /** A day nobody set is .NET's `DateOnly.MinValue`, which Npgsql sends as `-infinity`. */
    private fun expectedSparse(shape: String): Map<String, String?> = linkedMapOf(
        "name" to null, "active" to "false", "small" to "0", "number" to "0", "big" to "0", "ratio" to "0", "score" to "0", "amount" to "0",
        "owner_id" to "00000000-0000-0000-0000-000000000000", "shade" to shade(shape, InteropShade.Red), "maybe_shade" to null, "created_on" to null,
        "happened_at" to null, "seen_at" to null, "day" to "-infinity", "opens_at" to "00:00:00", "elapsed" to "00:00:00", "tags" to null, "ranks" to null,
        "owners" to null, "labels" to null, "main_name" to null, "main_weight" to null, "seat" to "0", "maybe_number" to null).filterKeys { it in columnsOf(shape) }

    /** The duplicated columns of one row as text, by column, read in one session so that two rows compare. */
    private fun row(schema: String, table: String, names: List<String>, id: UUID, tenant: String? = null): Map<String, String?> = Db.connect().use { conn ->
        val select = names.joinToString(", ") { "\"$it\"::text" }
        val sql = "select $select from $schema.$table where id = ?" + (if (tenant == null) "" else " and tenant_id = ?") // sql-gate: the names of this test's own schema, table and columns
        conn.prepareStatement(sql).use { ps ->
            ps.setObject(1, id)
            if (tenant != null) ps.setString(2, tenant)
            ps.executeQuery().use { rs ->
                assertTrue(rs.next(), "the row $id of $schema.$table")
                names.withIndex().associateTo(LinkedHashMap()) { (i, name) -> name to rs.getString(i + 1) }
            }
        }
    }

    private fun scalar(sql: String, vararg values: Any?): String? = Db.connect().use { conn ->
        conn.prepareStatement(sql).use { ps -> // sql-gate: SQL written in this test
            for ((i, value) in values.withIndex()) ps.setObject(i + 1, value)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun duplicatedRow(schema: String, id: UUID) = row(schema, "mt_doc_interopduplicated", columnsOf(shapeOf(schema)), id)

    private fun call(op: String, kind: String, documents: List<Any> = emptyList(), store: DocumentStore, mode: String? = null, tenant: String? = null,
                     id: UUID? = null, patch: String? = null): Map<String, Any?> {
        val call = linkedMapOf<String, Any?>("op" to op, "kind" to kind, "documents" to documents.map { store.serializer.toJson(it) })
        if (mode != null) call["mode"] = mode
        if (tenant != null) call["tenant"] = tenant
        if (id != null) call["id"] = id.toString()
        if (patch != null) call["patch"] = patch
        return call
    }

    private fun dotnet(shape: String, schema: String, calls: List<Map<String, Any?>>): List<JsonNode> =
        DotnetHarness.run("duplicated-calls", shape, schema, json.writeValueAsString(mapOf("calls" to calls)))["calls"].items()

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeUnless { it.isNull }?.asString()

    private fun assertAccepted(answers: List<JsonNode>) {
        for (answer in answers) assertNull(answer.textOrNull("error")) { answer.toString() }
    }

    private fun inSession(store: DocumentStore, tenant: String? = null, work: (DocumentSession) -> Unit) =
        (if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)).use { session ->
            work(session)
            session.saveChanges()
        }

    @ParameterizedTest(name = "{0}, in the schema {1} created")
    @MethodSource("shapesAndCreators")
    fun `each write path leaves the same values in the duplicated columns from either runtime`(shape: String, creator: String) {
        val store = stores.getValue("$shape/$creator")
        val schema = schemaOf(shape, creator)
        // per write path: the id .NET writes and the id the JVM writes, of a full document, a sparse one and each of the timed ones
        class Pair(val path: String, val timed: Timed?, val full: Boolean) {
            val dotnet: UUID = UUID.randomUUID()
            val jvm: UUID = UUID.randomUUID()
            val what: String get() = timed?.name ?: if (full) "a full document" else "a sparse document"
        }
        fun pairs(path: String) = listOf(Pair(path, null, true), Pair(path, null, false)) + timed.map { Pair(path, it, false) }
        // Marten 10.7.0's bulk insert cannot write a string[] (the last test measures it), so the rows it copies have no tags
        fun document(pair: Pair, id: UUID, opposite: Boolean = false, tags: Boolean = true) = when {
            pair.timed != null && !opposite -> timedDocument(shape, pair.timed, id)
            pair.full != opposite -> full(shape, id).also { if (!tags) it.tags = null }
            else -> sparse(id)
        }

        val stored = pairs("store")
        val inserted = pairs("insert")
        val updated = pairs("update")
        val copied = pairs("bulk insert, inserts only")
        val ignored = pairs("bulk insert, ignore duplicates")
        val overwritten = pairs("bulk insert, overwrite existing")
        val bulk = copied + ignored + overwritten
        val all = stored + inserted + updated + bulk

        assertAccepted(dotnet(shape, schema, listOf(
            call("store", "duplicated", stored.map { document(it, it.dotnet) }, store),
            call("insert", "duplicated", inserted.map { document(it, it.dotnet) }, store),
            // an update, and an overwrite, of a row that held the opposite document
            call("store", "duplicated", (updated + overwritten).map { document(it, it.dotnet, opposite = true) }, store),
            call("update", "duplicated", updated.map { document(it, it.dotnet) }, store),
            call("bulk", "duplicated", copied.map { document(it, it.dotnet, tags = false) }, store, mode = "InsertsOnly"),
            call("bulk", "duplicated", ignored.map { document(it, it.dotnet, tags = false) }, store, mode = "IgnoreDuplicates"),
            call("bulk", "duplicated", overwritten.map { document(it, it.dotnet, tags = false) }, store, mode = "OverwriteExisting"),
        )))

        inSession(store) { s -> stored.forEach { s.store(document(it, it.jvm)) } }
        inSession(store) { s -> inserted.forEach { s.insert(document(it, it.jvm)) } }
        inSession(store) { s -> (updated + overwritten).forEach { s.store(document(it, it.jvm, opposite = true)) } }
        inSession(store) { s -> updated.forEach { s.update(document(it, it.jvm)) } }
        store.bulkInsert(copied.map { document(it, it.jvm) }, BulkInsertMode.INSERTS_ONLY)
        store.bulkInsert(ignored.map { document(it, it.jvm) }, BulkInsertMode.IGNORE_DUPLICATES)
        store.bulkInsert(overwritten.map { document(it, it.jvm) }, BulkInsertMode.OVERWRITE_EXISTING)

        for (pair in all) {
            val what = "${pair.path} of ${pair.what}, $shape, in the schema $creator created"
            val fromDotnet = duplicatedRow(schema, pair.dotnet)
            val fromTheJvm = duplicatedRow(schema, pair.jvm)
            if (pair in bulk && pair.full) {
                assertNull(fromDotnet["tags"], what)
                assertEquals(fromDotnet - "tags", fromTheJvm - "tags", what)
            } else {
                assertEquals(fromDotnet, fromTheJvm, what)
            }
            if (pair.timed != null) {
                assertTimed(shape, schema, pair.timed, pair.dotnet, "$what, by .NET")
                assertTimed(shape, schema, pair.timed, pair.jvm, "$what, by the JVM")
                continue
            }
            val expected = if (pair.full) expectedFull(shape) else expectedSparse(shape)
            assertEquals(expected, fromTheJvm.filterKeys { it in expected.keys }, what)
            if (pair.full) {
                // the columns that hold a moment, as the instants they are
                val moment = if (withZone(shape)) "happened_at = '2026-03-04T05:06:07Z'::timestamptz" else "created_on = '2026-03-04 05:06:07'::timestamp and happened_at is null"
                assertEquals("2", scalar("select count(*) from $schema.mt_doc_interopduplicated where id in (?, ?) and $moment " + // sql-gate: this test's schema and SQL
                    "and seen_at = '2026-03-04T03:06:07Z'::timestamptz", pair.dotnet, pair.jvm), what)
            }
        }
        val count = columnsOf(shape).size
        Results.line("interop-duplicated-fields", "- `$shape`, in the schema $creator created (Marten ${DotnetHarness.martenVersion}): ${all.size} pairs of documents, one " +
            "written by .NET Marten and one by the JVM through store, insert, update and bulk insert in three modes, hold the same values in all $count duplicated columns " +
            "(`tags`, a `varchar[]`, apart in the rows a bulk insert copies: Marten's cannot write one). Among them, on each path: " +
            timed.joinToString("; ") { "${it.name} leaves `${it.momentColumn}` in the columns for a date and a time, `${it.dayColumn}` for the day, `${it.opensAtColumn}` for " +
                "the time of day and `${it.elapsedColumn}` for the duration" } + ".")
    }

    /**
     * The lead's condition on the node (question 3e39b67110b4): the JVM's store leaves what Marten's `Store` leaves
     * for every fraction of a second, in a `timestamp`, a `timestamp with time zone`, a `time` and an `interval`
     * column. Npgsql cuts the ticks; pgJDBC alone would round them.
     */
    @ParameterizedTest(name = "{0}, in the schema {1} created")
    @MethodSource("shapesAndCreators")
    fun `a fraction of a second is cut alike by either runtime's store`(shape: String, creator: String) {
        val store = stores.getValue("$shape/$creator")
        val schema = schemaOf(shape, creator)
        val fromDotnet = fractions.mapIndexed { i, at -> fractionDocument(shape, i, at) }
        val fromTheJvm = fractions.mapIndexed { i, at -> fractionDocument(shape, i, at) }
        assertAccepted(dotnet(shape, schema, listOf(call("store", "duplicated", fromDotnet, store))))
        inSession(store) { s -> s.store(*fromTheJvm.toTypedArray()) }

        var cut = 0
        for ((i, at) in fractions.withIndex()) {
            val dotnetRow = duplicatedRow(schema, fromDotnet[i].id)
            assertEquals(dotnetRow, duplicatedRow(schema, fromTheJvm[i].id), "$at, $shape, in the schema $creator created")
            // and it is the ticks since 2000-01-01 divided by ten toward zero, written out from .NET's arithmetic
            val epoch = LocalDateTime.of(2000, 1, 1, 0, 0)
            val expected = epoch.plus(Math.floorDiv(Duration.between(epoch, at).toNanos(), 100L) / 10, ChronoUnit.MICROS)
            if (expected != at) cut++
            val column = if (withZone(shape)) "happened_at" else "created_on"
            assertEquals("t", scalar("select \"$column\" = ?::${if (withZone(shape)) "timestamptz" else "timestamp"} and seen_at = ?::timestamptz " + // sql-gate: this test's schema and column
                "from $schema.mt_doc_interopduplicated where id = ?", expected.toString() + (if (withZone(shape)) "Z" else ""), expected.toString() + "Z", fromDotnet[i].id), // sql-gate: this test's schema
                "$at by .NET is $expected, $shape")
        }
        Results.line("interop-duplicated-fields", "- `$shape`, in the schema $creator created (Marten ${DotnetHarness.martenVersion}): ${fractions.size} documents whose times have " +
            "no fraction, six digits and a seventh digit of 1 to 9, before and after 2000-01-01, with the last tick before it and the first after, hold the same values " +
            "in the `timestamp`, `timestamp with time zone`, `time` and `interval` columns after Marten's `Store` and after the JVM's. For $cut of them the column is not " +
            "the document's time: Npgsql divides the ticks since 2000-01-01 by ten, toward zero.")
    }

    /**
     * Marten's own fill of a column against Marten's own write of it, for the dates and times Npgsql does not send as
     * they are: measured for the README. A document .NET stored, and what Marten's expression for the column reads
     * out of that stored document.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `marten's fill of a date or a time against marten's write of it`(shape: String) {
        val schema = schemaOf(shape, "dotnet")
        val store = stores.getValue("$shape/dotnet")
        val fills = buildList {
            if (withZone(shape)) add(Triple("happened_at", "HappenedAt", "mt_immutable_timestamp")) else add(Triple("created_on", "CreatedOn", "mt_immutable_timestamp"))
            add(Triple("seen_at", "SeenAt", "mt_immutable_timestamptz"))
            add(Triple("day", "Day", "mt_immutable_date"))
            add(Triple("opens_at", "OpensAt", "mt_immutable_time"))
        }
        for (it in timed) {
            val document = timedDocument(shape, it)
            assertAccepted(dotnet(shape, schema, listOf(call("store", "duplicated", listOf(document), store))))
            val parts = ArrayList<String>()
            for ((column, member, function) in fills) {
                val written = scalar("select \"$column\"::text from $schema.mt_doc_interopduplicated where id = ?", document.id) // sql-gate: this test's schema and column
                val filled = scalar("select $schema.$function(data ->> '$member')::text from $schema.mt_doc_interopduplicated where id = ?", document.id) // sql-gate: this test's schema and names
                parts += "`$column` holds `$written` and `$function(data ->> '$member')` gives `$filled`" // sql-gate: a line of the results file, not SQL
            }
            val written = scalar("select elapsed::text from $schema.mt_doc_interopduplicated where id = ?", document.id) // sql-gate: this test's schema
            val filled = scalar("select CAST(data ->> 'Elapsed' as interval)::text from $schema.mt_doc_interopduplicated where id = ?", document.id) // sql-gate: this test's schema
            parts += "`elapsed` holds `$written` and `CAST(data ->> 'Elapsed' as interval)` gives `$filled`"
            Results.line("interop-duplicated-fields", "- `$shape`: ${it.name}, stored by Marten ${DotnetHarness.martenVersion}: ${parts.joinToString("; ")}.")
        }
    }

    @ParameterizedTest(name = "{0}, in the schema {1} created")
    @MethodSource("shapesAndCreators")
    fun `a patch refreshes the same duplicated columns from either runtime`(shape: String, creator: String) {
        val store = stores.getValue("$shape/$creator")
        val schema = schemaOf(shape, creator)
        val fromDotnet = full(shape)
        val fromTheJvm = full(shape)
        inSession(store) { s -> s.store(fromDotnet, fromTheJvm) }

        assertAccepted(dotnet(shape, schema, listOf(call("patch", "duplicated", store = store, id = fromDotnet.id, patch = "several"))))
        inSession(store) { s ->
            s.patch(InteropDuplicated::class.java, fromTheJvm.id).set("name", "patched").increment("number", 5).set("main", InteropPart("swapped", 9)).append("tags", "more")
                .delete("maybeNumber")
        }

        val dotnetRow = duplicatedRow(schema, fromDotnet.id)
        val jvmRow = duplicatedRow(schema, fromTheJvm.id)
        assertEquals(dotnetRow, jvmRow)
        val expected = expectedFull(shape) + mapOf("name" to "patched", "number" to "47", "main_name" to "swapped", "main_weight" to "9",
            "tags" to "{a,\"b c\",\"say \\\"hi\\\"\",\"{x,y}\",more}", "maybe_number" to null)
        assertEquals(expected, jvmRow.filterKeys { it in expected.keys })

        // a moment in UTC, patched in: both leave the same instant (the sessions' time zone is UTC)
        assertAccepted(dotnet(shape, schema, listOf(call("patch", "duplicated", store = store, id = fromDotnet.id, patch = "happened-at"))))
        inSession(store) { s -> s.patch(InteropDuplicated::class.java, fromTheJvm.id).set("happenedAt", Instant.parse("2027-01-02T03:04:05Z")) }
        assertEquals(duplicatedRow(schema, fromDotnet.id)["happened_at"], duplicatedRow(schema, fromTheJvm.id)["happened_at"])
        assertNotNull(duplicatedRow(schema, fromTheJvm.id)["happened_at"])

        // an enum, patched in: the JVM leaves what a write of the patched document would
        val answer = dotnet(shape, schema, listOf(call("patch", "duplicated", store = store, id = fromDotnet.id, patch = "shade"))).single()
        inSession(store) { s -> s.patch(InteropDuplicated::class.java, fromTheJvm.id).set("shade", InteropShade.Blue) }
        assertEquals(shade(shape, InteropShade.Blue), duplicatedRow(schema, fromTheJvm.id)["shade"])
        val left = duplicatedRow(schema, fromDotnet.id)["shade"]
        val sameStorage = shape == InteropShapes.DUPLICATED || shape == InteropShapes.DUPLICATED_STRING_ENUMS
        if (sameStorage) {
            assertNull(answer.textOrNull("error")) { answer.toString() }
            assertEquals(shade(shape, InteropShade.Blue), left)
        }
        Results.line("interop-duplicated-fields", "- `$shape`, in the schema $creator created: a patch that sets an enum member to Blue. Marten ${DotnetHarness.martenVersion} " +
            (answer.textOrNull("error")?.let { "fails with `$it` (${answer.textOrNull("sqlState") ?: "no SQLSTATE"}: ${answer.textOrNull("message")?.lineSequence()?.first()})" }
                ?: "leaves `$left` in the column") + "; the JVM leaves `${shade(shape, InteropShade.Blue)}`, which is what a store of that document writes.")
    }

    @ParameterizedTest(name = "{0}, in the schema {1} created")
    @MethodSource("shapesAndCreators")
    fun `a hierarchy and a conjoined table are filled alike and a unique index over duplicated fields refuses the same writes`(shape: String, creator: String) {
        val store = stores.getValue("$shape/$creator")
        val schema = schemaOf(shape, creator)
        val run = UUID.randomUUID().toString()

        // a hierarchy: a member of the root, and two of a sub-class that a row of the root has no value for
        fun dog() = InteropDuplicatedDog().also { it.id = UUID.randomUUID(); it.name = "Rex"; it.coat = InteropShade.Blue; it.breed = "collie"; it.collar = InteropPart("leather", 2) }
        fun animal() = InteropDuplicatedAnimal().also { it.id = UUID.randomUUID(); it.name = "Generic"; it.coat = InteropShade.Green }
        val dogs = listOf(dog(), dog())
        val animals = listOf(animal(), animal())
        assertAccepted(dotnet(shape, schema, listOf(call("store", "dog", listOf(dogs[0]), store), call("store", "animal", listOf(animals[0]), store))))
        inSession(store) { s -> s.store(dogs[1], animals[1]) }
        val animalColumns = listOf("name", "coat", "breed", "collar_name")
        assertEquals(row(schema, "mt_doc_interopduplicatedanimal", animalColumns, dogs[0].id), row(schema, "mt_doc_interopduplicatedanimal", animalColumns, dogs[1].id))
        assertEquals(mapOf("name" to "Rex", "coat" to shade(shape, InteropShade.Blue), "breed" to "collie", "collar_name" to "leather"),
            row(schema, "mt_doc_interopduplicatedanimal", animalColumns, dogs[1].id))
        assertEquals(row(schema, "mt_doc_interopduplicatedanimal", animalColumns, animals[0].id), row(schema, "mt_doc_interopduplicatedanimal", animalColumns, animals[1].id))
        assertEquals(mapOf("name" to "Generic", "coat" to shade(shape, InteropShade.Green), "breed" to null, "collar_name" to null),
            row(schema, "mt_doc_interopduplicatedanimal", animalColumns, animals[1].id))

        // conjoined tenancy: the same id under two tenants, each with its own values, and a number that is unique within a tenant
        val number = (run.hashCode() and 0xfffff) + 1
        val shared = UUID.randomUUID()
        assertAccepted(dotnet(shape, schema, listOf(call("store", "tenant", listOf(InteropDuplicatedTenant(shared, "north-$run", number)), store, tenant = "north"))))
        inSession(store, "south") { s -> s.store(InteropDuplicatedTenant(shared, "south-$run", number)) }
        assertEquals(mapOf("code" to "north-$run", "number" to number.toString()), row(schema, "mt_doc_interopduplicatedtenant", listOf("code", "number"), shared, "north"))
        assertEquals(mapOf("code" to "south-$run", "number" to number.toString()), row(schema, "mt_doc_interopduplicatedtenant", listOf("code", "number"), shared, "south"))
        val constraint = "interop_duplicated_number_per_tenant"
        val refusedByDotnet = dotnet(shape, schema, listOf(call("store", "tenant", listOf(InteropDuplicatedTenant(UUID.randomUUID(), "again", number)), store, tenant = "south"))).single()
        assertEquals("JasperFx.DocumentAlreadyExistsException", refusedByDotnet.textOrNull("error")) { refusedByDotnet.toString() }
        assertEquals(constraint, refusedByDotnet.textOrNull("constraint"))
        assertRefusedByTheJvm(store, constraint, "north") { it.store(InteropDuplicatedTenant(UUID.randomUUID(), "again", number)) }

        // a unique index over one duplicated field and one over two, declared by annotations
        fun annotated(serial: String, origin: String, destination: String) =
            InteropDuplicatedAnnotated(UUID.randomUUID(), "name", "code", 3, "$serial-$run", "$origin-$run", "$destination-$run")
        val first = annotated("S1", "Lyon", "Turin")
        val second = annotated("S2", "Oslo", "Bergen")
        assertAccepted(dotnet(shape, schema, listOf(call("store", "annotated", listOf(first), store))))
        inSession(store) { s -> s.store(second) }
        val shared3 = listOf("name", "code", "rank")
        assertEquals(row(schema, "mt_doc_interopduplicatedannotated", shared3, first.id), row(schema, "mt_doc_interopduplicatedannotated", shared3, second.id))
        assertEquals(mapOf("serial" to "S2-$run", "origin" to "Oslo-$run", "destination" to "Bergen-$run"),
            row(schema, "mt_doc_interopduplicatedannotated", listOf("serial", "origin", "destination"), second.id))

        assertRefusedByTheJvm(store, "mt_doc_interopduplicatedannotated_idx_serial") { it.store(annotated("S1", "A", "B")) }
        assertRefusedByTheJvm(store, "interop_duplicated_annotated_route") { it.insert(annotated("S3", "Lyon", "Turin")) }
        val answers = dotnet(shape, schema, listOf(
            call("store", "annotated", listOf(annotated("S2", "C", "D")), store),
            call("insert", "annotated", listOf(annotated("S4", "Oslo", "Bergen")), store),
            call("store", "annotated", listOf(annotated("S5", "Oslo", "Turin")), store)))
        assertEquals(listOf("JasperFx.DocumentAlreadyExistsException", "JasperFx.DocumentAlreadyExistsException", null), answers.map { it.textOrNull("error") }) { answers.toString() }
        assertEquals(listOf("mt_doc_interopduplicatedannotated_idx_serial", "interop_duplicated_annotated_route", null), answers.map { it.textOrNull("constraint") })
    }

    private fun assertRefusedByTheJvm(store: DocumentStore, constraint: String, tenant: String? = null, write: (DocumentSession) -> Unit) {
        (if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)).use { session ->
            write(session)
            val refused = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
            val cause = refused.cause as PSQLException
            assertEquals("23505", cause.sqlState)
            assertEquals(constraint, cause.serverErrorMessage!!.constraint)
        }
    }

    /**
     * What Marten does with the members it duplicates into a column its writes do not fit, measured: a list in the
     * `jsonb` column Marten picks for it, a char, and a `DateTime` of the kind the column's type does not take. The
     * JVM writes each, and the value is the one Marten's own fill of the column reads out of the stored document.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `the JVM writes the members dotnet Marten duplicates and cannot write`(shape: String) {
        val creator = "dotnet"
        val store = stores.getValue("$shape/$creator")
        val schema = schemaOf(shape, creator)
        fun said(answer: JsonNode): String = answer.textOrNull("error")?.let { error ->
            "fails with `$error`: " + (answer.textOrNull("innerMessage") ?: answer.textOrNull("message"))!!.lineSequence().first()
        } ?: "writes it"

        // a list, in the jsonb column Marten gives it
        val dotnetList = InteropDuplicatedList(UUID.randomUUID(), listOf(1, 2, 3))
        val jvmList = InteropDuplicatedList(UUID.randomUUID(), listOf(1, 2, 3))
        val list = dotnet(shape, schema, listOf(call("store", "list", listOf(dotnetList), store))).single()
        inSession(store) { s -> s.store(jvmList, InteropDuplicatedList(UUID.randomUUID(), null)) }
        assertEquals("[1, 2, 3]", row(schema, "mt_doc_interopduplicatedlist", listOf("numbers"), jvmList.id)["numbers"])
        assertEquals("t", scalar("select numbers = CAST(data ->> 'Numbers' as jsonb) from $schema.mt_doc_interopduplicatedlist where id = ?", jvmList.id), // sql-gate: this test's schema
            "the JVM's value is what Marten's fill of the column reads from the document")
        if (list.textOrNull("error") == null) {
            assertEquals(row(schema, "mt_doc_interopduplicatedlist", listOf("numbers"), dotnetList.id), row(schema, "mt_doc_interopduplicatedlist", listOf("numbers"), jvmList.id))
        }
        Results.line("interop-duplicated-fields", "- `$shape`: a `List<int>` duplicated with the column type Marten picks, `jsonb`. A store of a document with [1, 2, 3] by Marten " +
            "${DotnetHarness.martenVersion} ${said(list)}. The JVM writes `[1, 2, 3]`, the member's JSON, which is what Marten's fill (`CAST(data ->> 'Numbers' as jsonb)`) gives.")

        // a char
        val dotnetLetter = InteropDuplicatedLetter(UUID.randomUUID(), 'x')
        val jvmLetter = InteropDuplicatedLetter(UUID.randomUUID(), 'x')
        val letter = dotnet(shape, schema, listOf(call("store", "letter", listOf(dotnetLetter), store))).single()
        inSession(store) { s -> s.store(jvmLetter) }
        assertEquals("x", row(schema, "mt_doc_interopduplicatedletter", listOf("letter"), jvmLetter.id)["letter"])
        if (letter.textOrNull("error") == null) {
            assertEquals("x", row(schema, "mt_doc_interopduplicatedletter", listOf("letter"), dotnetLetter.id)["letter"])
        }
        Results.line("interop-duplicated-fields", "- `$shape`: a `char` duplicated into the `text` column Marten gives it. A store by Marten ${DotnetHarness.martenVersion} " +
            "${said(letter)}. The JVM writes `x`.")

        // a DateTime of the kind the column does not take: UTC into `timestamp`, no offset into `timestamp with time zone`
        if (withZone(shape)) {
            // the JVM refuses the field when the store is built; .NET has it in a shape of its own
            val other = InteropShapes.DUPLICATED_LOCAL_TIME_WITH_ZONE
            val local = sparse().also { it.createdOn = LocalDateTime.parse("2026-03-04T05:06:07") }
            val moment = dotnet(other, schemaOf(other, "dotnet"), listOf(call("store", "duplicated", listOf(local), store))).single()
            val refused = assertThrows(InvalidDocumentException::class.java) { JvmStoreSchema.storeFor(other, schemaOf(other, "jvm"), TestDataSource()) }
            assertTrue(refused.message!!.contains("'createdOn'") && refused.message!!.contains("timestamp with time zone"), refused.message)
            Results.line("interop-duplicated-fields", "- `$other`: a `DateTime` with no offset (Kind = Unspecified) duplicated into `timestamp with time zone`. A store by " +
                "Marten ${DotnetHarness.martenVersion} ${said(moment)}. The JVM refuses the duplicated field when the store is built: a `LocalDateTime` has no instant.")
        } else {
            val dotnetMoment = sparse().also { it.happenedAt = Instant.parse("2026-03-04T05:06:07Z") }
            val jvmMoment = sparse().also { it.happenedAt = Instant.parse("2026-03-04T05:06:07Z") }
            val moment = dotnet(shape, schema, listOf(call("store", "duplicated", listOf(dotnetMoment), store))).single()
            inSession(store) { s -> s.store(jvmMoment) }
            assertEquals("2026-03-04 05:06:07", duplicatedRow(schema, jvmMoment.id)["happened_at"], "the UTC wall clock")
            assertEquals("t", scalar("select happened_at = $schema.mt_immutable_timestamp(data ->> 'HappenedAt') from $schema.mt_doc_interopduplicated where id = ?", jvmMoment.id), // sql-gate: this test's schema
                "which is what Marten's fill of the column reads from the document")
            Results.line("interop-duplicated-fields", "- `$shape`: a `DateTime` in UTC (Kind = Utc) duplicated into `timestamp without time zone`. A store by Marten " +
                "${DotnetHarness.martenVersion} ${said(moment)}. The JVM writes it as the UTC wall clock, which is what Marten's fill gives.")
        }

        // a DateTimeOffset whose offset is not zero
        val dotnetOffset = sparse().also { it.seenAt = OffsetDateTime.parse("2026-03-04T05:06:07+02:00") }
        val jvmOffset = sparse().also { it.seenAt = OffsetDateTime.parse("2026-03-04T05:06:07+02:00") }
        val offset = dotnet(shape, schema, listOf(call("store", "duplicated", listOf(dotnetOffset), store))).single()
        inSession(store) { s -> s.store(jvmOffset) }
        assertEquals("t", scalar("select seen_at = '2026-03-04T03:06:07Z'::timestamptz from $schema.mt_doc_interopduplicated where id = ?", jvmOffset.id), // sql-gate: this test's schema
            "the instant")
        assertEquals("t", scalar("select seen_at = $schema.mt_immutable_timestamptz(data ->> 'SeenAt') from $schema.mt_doc_interopduplicated where id = ?", jvmOffset.id), // sql-gate: this test's schema
            "which is what Marten's fill of the column reads from the document")
        Results.line("interop-duplicated-fields", "- `$shape`: a `DateTimeOffset` at +02:00 duplicated into `timestamp with time zone`. A store by Marten " +
            "${DotnetHarness.martenVersion} ${said(offset)}. The JVM writes the instant, which is what Marten's fill gives.")

        // a string[] in the varchar[] column Marten gives it, through a bulk insert: Marten's store writes it, and the JVM's bulk insert writes what that leaves
        val tags = arrayOf("a", "b c")
        val storedByDotnet = sparse().also { it.tags = tags }
        assertAccepted(dotnet(shape, schema, listOf(call("store", "duplicated", listOf(storedByDotnet), store))))
        val modes = listOf("InsertsOnly" to BulkInsertMode.INSERTS_ONLY, "IgnoreDuplicates" to BulkInsertMode.IGNORE_DUPLICATES, "OverwriteExisting" to BulkInsertMode.OVERWRITE_EXISTING)
        val copies = dotnet(shape, schema, modes.map { (name, _) -> call("bulk", "duplicated", listOf(sparse().also { it.tags = tags }), store, mode = name) })
        for ((_, mode) in modes) {
            val copied = sparse().also { it.tags = tags }
            store.bulkInsert(listOf(copied), mode)
            assertEquals(duplicatedRow(schema, storedByDotnet.id), duplicatedRow(schema, copied.id), "the JVM's bulk insert ($mode) against Marten's store")
            assertEquals("{a,\"b c\"}", duplicatedRow(schema, copied.id)["tags"])
        }
        Results.line("interop-duplicated-fields", "- `$shape`: a `string[]` duplicated into the `varchar[]` column Marten gives it. A store by Marten ${DotnetHarness.martenVersion} " +
            "writes it. A bulk insert of the same document: " + modes.zip(copies).joinToString("; ") { (mode, answer) ->
                "`${mode.first}` " + (answer.textOrNull("error")?.let { "fails with `$it` (${answer.textOrNull("sqlState") ?: "no SQLSTATE"}): " +
                    (answer.textOrNull("innerMessage") ?: answer.textOrNull("message"))!!.lineSequence().first() } ?: "writes it")
            } + ". The JVM's bulk insert writes the array in each mode, with the column's element type.")
    }

    /**
     * The JVM's fill of a column added to a table with rows against what .NET Marten's writes put into that column:
     * the JVM store's migration adds every duplicated column to a table that holds documents, and the rows it filled
     * equal rows Marten stores, inserts and updates with the same documents. Under the two shapes whose duplicated
     * enum storage is not the serializer's, and the one with `timestamp with time zone`, this is where the JVM's fill
     * is not Marten's (`docs/marten/INDEXES.md`).
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `the JVM's fill of a new column gives what dotnet Marten's store, insert and update write`(shape: String) {
        val schema = schemaOf(shape, "backfill")
        Db.connect().use { conn -> SchemaObjects.dropSchema(conn, schema) }
        // the table with no duplicated field, and a full and a sparse document in it
        val before = DocumentStore.forOptions(StoreOptions.builder(TestDataSource()).databaseSchemaName(schema)
            .also { JvmStoreSchema.serializationFor(shape, it) }
            .registerDocumentType(InteropDuplicated::class.java).build())
        val filledFull = full(shape)
        val filledSparse = sparse()
        val filledTimed = timed.map { timedDocument(shape, it) }
        val filledFractions = fractions.mapIndexed { i, at -> fractionDocument(shape, i, at) }
        inSession(before) { s -> s.store(filledFull, filledSparse, *filledTimed.toTypedArray(), *filledFractions.toTypedArray()) }

        // the shape's store, its owner_id nullable (a NOT NULL column cannot be added to a table with rows, here or in Marten), adds the columns and fills them
        val after = DocumentStore.forOptions(JvmStoreSchema.optionsFor(shape, schema, TestDataSource(), duplicatedOwnerNotNull = false))
        after.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE)

        val stored = full(shape)
        val inserted = full(shape)
        val updated = full(shape)
        val storedSparse = sparse()
        val storedTimed = timed.map { timedDocument(shape, it) }
        val storedFractions = fractions.mapIndexed { i, at -> fractionDocument(shape, i, at) }
        assertAccepted(dotnet(shape, schema, listOf(
            call("store", "duplicated", listOf(stored, storedSparse, sparse(updated.id)) + storedTimed + storedFractions, after),
            call("insert", "duplicated", listOf(inserted), after),
            call("update", "duplicated", listOf(updated), after))))

        val filled = duplicatedRow(schema, filledFull.id)
        for ((path, id) in listOf("store" to stored.id, "insert" to inserted.id, "update" to updated.id)) {
            assertEquals(duplicatedRow(schema, id), filled, "the JVM's fill against Marten's $path, $shape")
        }
        // a sparse document: the fill of an array column reads a missing array as an empty one, where a write stores null
        val arrays = setOf("tags", "ranks", "owners", "labels")
        val filledRow = duplicatedRow(schema, filledSparse.id)
        val storedRow = duplicatedRow(schema, storedSparse.id)
        assertEquals(storedRow.filterKeys { it !in arrays }, filledRow.filterKeys { it !in arrays })
        assertEquals(arrays.associateWith { "{}" }, filledRow.filterKeys { it in arrays })
        assertEquals(arrays.associateWith { null }, storedRow.filterKeys { it in arrays })

        // .NET's two extremes and the digits below a microsecond: the fill gives what Marten's store sends, where Marten's own expression reads the text as it is
        for ((i, it) in timed.withIndex()) {
            val what = "the JVM's fill against Marten's store, ${it.name}, $shape"
            assertEquals(duplicatedRow(schema, storedTimed[i].id).filterKeys { c -> c !in arrays }, duplicatedRow(schema, filledTimed[i].id).filterKeys { c -> c !in arrays }, what)
            assertTimed(shape, schema, it, filledTimed[i].id, what)
        }
        for ((i, at) in fractions.withIndex()) {
            assertEquals(duplicatedRow(schema, storedFractions[i].id).filterKeys { c -> c !in arrays }, duplicatedRow(schema, filledFractions[i].id).filterKeys { c -> c !in arrays },
                "the JVM's fill against Marten's store, $at, $shape")
        }

        Results.line("interop-duplicated-fields", "- `$shape`: the JVM's migration added the ${columnsOf(shape).size} duplicated columns to a table with rows; the row it filled for a full " +
            "document equals the rows Marten ${DotnetHarness.martenVersion} stores, inserts and updates for the same document, column by column (`shade` is " +
            "`${filled["shade"]}`, the moment `${filled[if (withZone(shape)) "happened_at" else "created_on"]}`), and so do the rows it filled for a sparse document " +
            "(its day `${filledRow["day"]}`), for ${timed.size} documents at .NET's two extremes and with digits below a microsecond, and for ${fractions.size} " +
            "documents with every fraction of a second around a microsecond and around 2000-01-01.")
    }
}
