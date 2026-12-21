package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Weasel's partition_value_literal_escaping (weasel#416): partition bound values are tenant ids, and they were spliced
 * between quotes. Here a value is a [PartitionValue] written only through `appendEscapedLiteral` (`quote_literal`:
 * `'` doubled, and an `E'…'` string with doubled backslashes when there is a backslash).
 */
class partition_value_literal_escaping {
    @Test
    fun doubles_an_embedded_single_quote() {
        assertEquals("'O''Brien'", PartitionValue.of("O'Brien").toSql())
    }

    /** A raw value that happens to begin and end with a quote is still escaped: there is no "already a literal" guess. */
    @Test
    fun escapes_a_value_that_merely_looks_like_a_literal() {
        assertEquals(
            "'''); create table public.marten_marker(i int); --'''",
            PartitionValue.of("'); create table public.marten_marker(i int); --'").toSql(),
        )
    }

    @Test
    fun still_formats_ordinary_values_unchanged() {
        assertEquals("'tenant-a'", PartitionValue.of("tenant-a").toSql())
        assertEquals("20", PartitionValue.of(20).toSql())
        assertEquals("true", PartitionValue.of(true).toSql())
    }

    @Test
    fun injected_value_stays_inside_the_bound_literal() {
        val table = Table(DbObjectName("part_quotes", "people"))
        val partitioning = ListPartitioning(listOf("tenant_id"))
            .addPartition("evil", "x'); create table public.marten_marker(i int); --")

        val ddl = PartitionTesting.ddl { partitioning.partitions.single().writeCreateStatement(it, table) }

        assertTrue(ddl.contains("for values in ('x''); create table public.marten_marker(i int); --')"))
        assertFalse(ddl.contains("'); create table public.marten_marker(i int); --')\n"))
    }
}

/**
 * The end-to-end half of weasel#416, against PostgreSQL: hostile values and suffixes (`'`, `"`, `;`, `--`, `\`) as
 * list values, list and hash suffixes and range bounds produce DDL that creates exactly the one partition, holding
 * the raw value, and runs nothing else. [quoted_value_provisions_and_does_not_execute_injected_sql] goes through the
 * manager's DDL; [quoted_value_can_be_dropped] through `addPartitionToAllTables` and the bucket rebind of
 * `dropPartitionFromAllTablesForValue` (issue #6).
 */
class partition_values_with_quotes_round_trip {
    private val schema = "part_quotes"
    private val marker = "part_sqli_marker"
    private val payload = "x'); create table public.part_sqli_marker(i int); --"

    @BeforeEach fun reset() { dropMarker(); PartitionTesting.resetSchema(schema) }
    @AfterEach fun drop() { dropMarker(); PartitionTesting.dropSchema(schema) }

    private fun dropMarker() = Db.exec("drop table if exists public.part_sqli_marker")
    private fun markerExists() =
        Db.scalarLong("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = 'public' and c.relname = ?", marker) > 0

    /** The partition a row with [value] in [column] was routed to. */
    private fun routedPartition(table: DbObjectName, column: String, value: String): String = Db.connect().use { c ->
        val sql = SqlText().append("select c.relname from pg_class c where c.oid = (select tableoid from ").appendIdentifier(table)
            .append(" where ").appendIdentifier(Identifier.of(column)).append(" = ?)")
        c.prepareStatement(sql.toString()).use { ps -> ps.setString(1, value); ps.executeQuery().use { rs -> rs.next(); rs.getString(1) } }
    }

    private fun insert(table: DbObjectName, column: String, value: String) =
        Db.exec(SqlText().append("insert into ").appendIdentifier(table).append(" (id, ").appendIdentifier(Identifier.of(column)).append(") values (1, ?)").toString(), value)

    @Test
    fun quoted_value_provisions_and_does_not_execute_injected_sql() {
        val manager = ManagedListPartitions("Partitions", DbObjectName(schema, "partitions"))
        manager.publishValues(mapOf(payload to "evil", "O'Brien" to "obrien"))

        val teams = Table(DbObjectName(schema, "teams"))
        teams.addColumn("id", "integer").asPrimaryKey()
        teams.addColumn("color", "varchar").asPrimaryKey().notNull()
        teams.partitionByList("color").usePartitionManager(manager)

        PartitionTesting.create(teams)

        assertFalse(markerExists(), "the payload must stay inert inside the bound literal")
        assertEquals(
            mapOf(
                "teams_evil" to "FOR VALUES IN ('x''); create table public.part_sqli_marker(i int); --')",
                "teams_obrien" to "FOR VALUES IN ('O''Brien')",
            ),
            PartitionTesting.partitionsOf(teams.identifier),
        )

        // The raw value routes to its partition
        insert(teams.identifier, "color", payload)
        assertEquals("teams_evil", routedPartition(teams.identifier, "color", payload))

        // and a second apply of the same DDL is a no-op
        PartitionTesting.create(teams)
        assertFalse(markerExists(), "nor on a re-apply")
        assertEquals(2, PartitionTesting.partitionsOf(teams.identifier).size)
    }

    @Test
    fun quoted_value_can_be_dropped() {
        // Two values sharing one suffix, so removing one takes the DETACH/ATTACH rebind that re-writes the survivors
        val database = TeamsDatabase(schema)
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, mapOf(payload to "shared", "O'Brien" to "shared"))
        database.partitions.dropPartitionFromAllTablesForValue(database, payload)

        assertFalse(markerExists(), "the drop/rebind path must not execute injected SQL either")
        assertFalse(database.partitions.values.containsKey(payload))
        assertTrue(database.partitions.values.containsKey("O'Brien"), "the co-tenant must survive")
        assertEquals(mapOf("teams_shared" to "FOR VALUES IN ('O''Brien')"), PartitionTesting.partitionsOf(database.teams.identifier))
    }

    /** A managed teams table, its registry in [schema]. */
    private class TeamsDatabase(schema: String) : TestPartitionedDatabase({ emptyList() }) {
        val partitions = ManagedListPartitions("Partitions", DbObjectName(schema, "partitions"))
        val teams = Table(DbObjectName(schema, "teams")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("color", "varchar").asPrimaryKey().notNull()
            partitionByList("color").usePartitionManager(partitions)
        }

        override fun allObjects(): List<critterstack.weasel.schema.SchemaObject> = listOf(teams)
        override fun initialize() = partitions.initialize(this)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "x'); create table public.part_sqli_marker(i int); --",
        "x\"); create table public.part_sqli_marker(i int); --",
        "x\\'); create table public.part_sqli_marker(i int); --",
        "'); create table public.part_sqli_marker(i int); --'",
        "Tenant-A';\"--\\",
    ])
    fun hostile_list_value_and_suffix_create_exactly_one_partition(hostile: String) {
        val people = Table(DbObjectName(schema, "people"))
        people.addColumn("id", "integer").asPrimaryKey()
        people.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .disableDefaultPartition()
            .addPartition(hostile, hostile)

        PartitionTesting.create(people)

        assertFalse(markerExists())
        val partitions = PartitionTesting.partitionsOf(people.identifier)
        val expectedName = partitionTableName(people, ListPartition.sanitizeSuffix(hostile)).name.value
        assertEquals(setOf(expectedName), partitions.keys, "exactly one partition, under the sanitized suffix")

        insert(people.identifier, "tenant_id", hostile)
        assertEquals(expectedName, routedPartition(people.identifier, "tenant_id", hostile), "holding the RAW value")
    }

    @Test
    fun hostile_hash_suffix_and_range_bounds_stay_names_and_values() {
        // A hash suffix is only lower-cased, so the quote, semicolon and comment stay inside one quoted identifier
        val hostileSuffix = "h\"; create table public.part_sqli_marker(i int); --"
        val hashed = Table(DbObjectName(schema, "hashed"))
        hashed.addColumn("id", "integer").asPrimaryKey()
        hashed.partitionByHash(HashPartitioning(listOf("id"), listOf(hostileSuffix)))

        // A range suffix likewise, and text bounds go through the escape hatch
        val ranged = Table(DbObjectName(schema, "ranged"))
        ranged.addColumn("id", "integer").asPrimaryKey()
        ranged.addColumn("name", "varchar").asPrimaryKey()
            .partitionByRange()
            .addRange(hostileSuffix, "a'); --", "z\\'); create table public.part_sqli_marker(i int); --")

        PartitionTesting.create(hashed)
        PartitionTesting.create(ranged)

        assertFalse(markerExists())
        assertEquals(setOf("hashed_$hostileSuffix"), PartitionTesting.partitionsOf(hashed.identifier).keys)
        assertEquals(setOf("ranged_$hostileSuffix", "ranged_default"), PartitionTesting.partitionsOf(ranged.identifier).keys)

        insert(ranged.identifier, "name", "b")
        assertEquals("ranged_$hostileSuffix", routedPartition(ranged.identifier, "name", "b"))
    }
}
