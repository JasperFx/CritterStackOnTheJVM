package critterstack.weasel.tables

import critterstack.weasel.schema.CascadeAction
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SqlFormatting
import critterstack.weasel.SqlText
import critterstack.weasel.tables.Deltas.assertNoDeltasAfterPatching
import critterstack.weasel.tables.Deltas.createInDatabase
import critterstack.weasel.tables.Deltas.findDelta
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * Port of Weasel.Postgresql.Tests `Tables/detecting_table_deltas` (issue #6), in the schema `t6_deltas` (Weasel's
 * `deltas`). `AddColumn<T>` is written with the type Weasel's mapping gives (`integer`, `varchar`, `uuid[]`, …).
 * The index rows read an index back from the catalog through `IndexDefinition.parse`, the index port's seam.
 */
class detecting_table_deltas {
    companion object {
        const val SCHEMA = "t6_deltas"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)

        /** Weasel's `IndexDeltasDetectionContext.theTable`. */
        fun people(): Table = Table("$SCHEMA.people").apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("first_name", "varchar")
            addColumn("last_name", "varchar")
            addColumn("user_name", "varchar")
            addColumn("created_datetime", "timestamp without time zone")
            addColumn("created_datetime_offset", "timestamp with time zone")
            addColumn("data", "jsonb")
            addColumn("array_uuid", "uuid[]")
            addColumn("array_short", "smallint[]")
            addColumn("array_int", "integer[]")
            addColumn("array_long", "bigint[]")
            addColumn("array_float", "real[]")
            addColumn("array_double", "double precision[]")
            addColumn("array_string", "varchar[]")
        }

        @JvmStatic
        fun postgresReservedKeywords(): List<String> = listOf(
            "ALL", "ANALYSE", "ANALYZE", "AND", "ANY", "ARRAY", "AS", "ASC", "ASYMMETRIC", "BOTH",
            "CASE", "CAST", "CHECK", "COLLATE", "COLUMN", "CONSTRAINT", "CREATE", "CURRENT_CATALOG",
            "CURRENT_DATE", "CURRENT_ROLE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER",
            "DEFAULT", "DEFERRABLE", "DESC", "DISTINCT", "DO", "ELSE", "END", "EXCEPT", "FALSE",
            "FETCH", "FOR", "FOREIGN", "FROM", "GRANT", "GROUP", "HAVING", "IN", "INITIALLY",
            "INTERSECT", "INTO", "LATERAL", "LEADING", "LIMIT", "LOCALTIME", "LOCALTIMESTAMP",
            "NOT", "NULL", "OFFSET", "ON", "ONLY", "OR", "ORDER", "PLACING", "PRIMARY",
            "REFERENCES", "RETURNING", "SELECT", "SESSION_USER", "SOME", "SYMMETRIC", "SYSTEM_USER",
            "TABLE", "THEN", "TO", "TRAILING", "TRUE", "UNION", "UNIQUE", "USER", "USING",
            "VARIADIC", "WHEN", "WHERE", "WINDOW", "WITH",
        )

        private fun index(description: String, configure: (Table) -> Unit): Arguments = Arguments.of(description, configure)

        @JvmStatic
        fun indexTestData(): List<Arguments> = listOf(
            index("Simple btree") { it.modifyColumn("user_name").addIndex() },
            index("Simple btree with non-zero fill factor") { t -> t.modifyColumn("user_name").addIndex { it.fillFactor = 50 } },
            index("Simple btree with expression") { t -> t.modifyColumn("user_name").addIndex { it.mask = "(lower(?))" } },
            index("Simple btree with expression and predicate") { t ->
                t.modifyColumn("user_name").addIndex { it.mask = "(lower(?))"; it.columns = listOf("user_name"); it.predicate = "id > 5" }
            },
            index("Simple btree with expression and predicate on the column") { t ->
                t.modifyColumn("user_name").addIndex { it.mask = "(lower(?))"; it.columns = listOf("user_name"); it.predicate = "user_name is not null" }
            },
            index("Simple btree + desc") { t -> t.modifyColumn("user_name").addIndex { it.sortOrder = SortOrder.DESC } },
            index("btree + unique") { t -> t.modifyColumn("user_name").addIndex { it.isUnique = true } },
            index("Simple brin") { t -> t.modifyColumn("user_name").addIndex { it.method = IndexMethod.BRIN } },
            index("Simple gin") { t -> t.modifyColumn("data").addIndex { it.method = IndexMethod.GIN } },
            index("Simple gist") { t -> t.addColumn("data2", "tsvector").addIndex { it.method = IndexMethod.GIST } },
            index("Simple hash") { t -> t.modifyColumn("user_name").addIndex { it.method = IndexMethod.HASH } },
            index("Simple jsonb property") { t -> t.modifyColumn("data").addIndex { it.columns = listOf("(data ->> 'Name')") } },
            index("Simple jsonb property + unique") { t -> t.modifyColumn("data").addIndex { it.columns = listOf("(data ->> 'Name')"); it.isUnique = true } },
            index("Jsonb property with function") { t -> t.modifyColumn("data").addIndex { it.columns = listOf("lower(data ->> 'Name')") } },
            index("Jsonb property with function + unique") { t -> t.modifyColumn("data").addIndex { it.columns = listOf("lower(data ->> 'Name')"); it.isUnique = true } },
            index("Jsonb property with function as expression") { t ->
                t.modifyColumn("data").addIndex { it.mask = "lower(?)"; it.columns = listOf("(data ->> 'Name')"); it.isUnique = true }
            },
            index("Jsonb property with cast") { t -> t.modifyColumn("data").addIndex { it.columns = listOf("CAST(data ->> 'SomeGuid' as uuid)") } },
            index("Jsonb property with cast + unique") { t ->
                t.modifyColumn("data").addIndex { it.columns = listOf("CAST(data ->> 'SomeGuid' as uuid)"); it.isUnique = true }
            },
            index("Jsonb property with multiple casts + unique") { t ->
                t.modifyColumn("data").addIndex {
                    it.columns = listOf("CAST(data ->> 'SomeGuid' as uuid)", "CAST(data ->> 'OtherGuid' as uuid)"); it.isUnique = true
                }
            },
            index("Jsonb property with full text search on multiple columns") { t ->
                t.modifyColumn("data").addIndex {
                    it.columns = listOf("to_tsvector('english',((data ->> 'FirstName') || ' ' || (data ->> 'LastName')))"); it.method = IndexMethod.GIN
                }
            },
        )

        @JvmStatic
        fun concurrentIndexTestData(): List<Arguments> = listOf(
            index("btree + concurrent") { t -> t.modifyColumn("user_name").addIndex { it.isConcurrent = true } },
            index("btree + concurrent + unique") { t -> t.modifyColumn("user_name").addIndex { it.isUnique = true; it.isConcurrent = true } },
        )

        /** Weasel feeds `IndexConfigs()` to this theory too (not its nulls-not-distinct list); so does the port. */
        @JvmStatic
        fun uniqueIndexWithNullsNotDistinctTestData(): List<Arguments> = indexTestData()
    }

    private var theTable = people()

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    @Test
    fun detect_all_new_table() {
        assertNull(Deltas.fetchExisting(theTable))
        assertEquals(SchemaPatchDifference.CREATE, findDelta(theTable).difference)
    }

    @Test
    fun no_delta() {
        createInDatabase(theTable)
        assertFalse(findDelta(theTable).hasChanges())
        assertNoDeltasAfterPatching(theTable)
    }

    @Test
    fun missing_column() {
        createInDatabase(theTable)

        theTable.addColumn("birth_day", "timestamp with time zone")
        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertEquals("birth_day", delta.columns.missing.single().name)
        assertTrue(delta.columns.extras.isEmpty())
        assertTrue(delta.columns.different.isEmpty())
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(theTable)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun using_reserved_keywords_for_columns() {
        createInDatabase(theTable)

        theTable.addColumn("trim", "varchar").addIndex()
        theTable.addColumn("lower", "varchar")
        theTable.addColumn("upper", "varchar")

        assertNoDeltasAfterPatching(theTable)
    }

    @ParameterizedTest
    @MethodSource("postgresReservedKeywords")
    fun verify_all_postgres_reserved_keywords_work_as_column_names(keyword: String) {
        val table = Table("$SCHEMA.keyword_${keyword.lowercase()}")
        table.addColumn("id", "integer").asPrimaryKey()
        createInDatabase(table)

        table.addColumn(keyword.lowercase(), "varchar")
        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun extra_column() {
        theTable.addColumn("birth_day", "timestamp without time zone")
        createInDatabase(theTable)

        theTable.removeColumn("birth_day")

        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertEquals("birth_day", delta.columns.extras.single().name)
        assertTrue(delta.columns.missing.isEmpty())
        assertTrue(delta.columns.different.isEmpty())
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(theTable)
    }

    @Test
    fun when_a_table_drops_column_that_was_part_of_the_primary_key() {
        theTable.addColumn("tenant_id", "varchar").asPrimaryKey()
        createInDatabase(theTable)

        theTable.removeColumn("tenant_id")

        assertTrue(findDelta(theTable).hasChanges())
        assertNoDeltasAfterPatching(theTable)
    }

    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_new_index_with_distinct_nulls() = detectNewIndex(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_new_index_without_distinct_nulls() = detectNewIndex(false)
    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun detect_new_index_with_concurrent_creation() = detectNewIndex(false, true)

    private fun detectNewIndex(withDistinctNulls: Boolean, isConcurrent: Boolean = false) {
        createInDatabase(theTable)

        theTable.modifyColumn("user_name").addIndex { it.isUnique = true; it.nullsNotDistinct = withDistinctNulls; it.isConcurrent = isConcurrent }

        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertEquals("idx_people_user_name", delta.indexes.missing.single().name.value)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(theTable)
    }

    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_matched_index_with_distinct_nulls() = detectMatchedIndex(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_matched_index_without_distinct_nulls() = detectMatchedIndex(false)
    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun detect_matched_index_with_concurrent_creation() = detectMatchedIndex(false, true)

    private fun detectMatchedIndex(withDistinctNulls: Boolean, isConcurrent: Boolean = false) {
        theTable.modifyColumn("user_name").addIndex { it.isUnique = true; it.nullsNotDistinct = withDistinctNulls; it.isConcurrent = isConcurrent }
        createInDatabase(theTable)

        val delta = findDelta(theTable)
        assertFalse(delta.hasChanges())
        assertEquals("idx_people_user_name", delta.indexes.matched.single().name.value)
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
    }

    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_different_index_with_distinct_nulls() = detectDifferentIndex(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_different_index_without_distinct_nulls() = detectDifferentIndex(false)
    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun detect_different_index_with_concurrent_creation() = detectDifferentIndex(false, true)

    private fun detectDifferentIndex(withDistinctNulls: Boolean, isConcurrent: Boolean = false) {
        theTable.modifyColumn("user_name").addIndex { it.isUnique = true; it.nullsNotDistinct = withDistinctNulls; it.isConcurrent = isConcurrent }
        createInDatabase(theTable)

        val index = theTable.indexes.single() as IndexDefinition
        index.method = IndexMethod.HASH
        index.isUnique = false

        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertEquals("idx_people_user_name", delta.indexes.different.single().expected.name.value)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(theTable)
    }

    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_extra_index_with_distinct_nulls() = detectExtraIndex(true)
    @Test @Disabled("needs the index/partition introspection port: IndexDefinition.parse") fun detect_extra_index_without_distinct_nulls() = detectExtraIndex(false)
    @Test @Disabled("needs the index/partition introspection port, and the migrator to build a concurrent index outside its transaction") fun detect_extra_index_with_concurrent_creation() = detectExtraIndex(false, true)

    private fun detectExtraIndex(withDistinctNulls: Boolean, isConcurrent: Boolean = false) {
        theTable.modifyColumn("user_name").addIndex { it.isUnique = true; it.nullsNotDistinct = withDistinctNulls; it.isConcurrent = isConcurrent }
        createInDatabase(theTable)

        theTable.indexes.clear()

        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertEquals("idx_people_user_name", delta.indexes.extras.single().name.value)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(theTable)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun ignore_new_index_that_is_ignored() {
        val existing = people()
        existing.modifyColumn("user_name").addIndex { it.name = critterstack.weasel.Identifier.of("ignore_me") }
        createInDatabase(existing)

        theTable.ignoreIndex("ignore_me")

        val delta = findDelta(theTable)
        assertFalse(delta.hasChanges())
        assertEquals(SchemaPatchDifference.NONE, delta.difference)

        assertNoDeltasAfterPatching(theTable)
    }

    /** PostgreSQL 13 and below only, as in Weasel; skipped on the 15 and latest servers this project runs. */
    @ParameterizedTest
    @MethodSource("concurrentIndexTestData")
    fun matching_index_ddl_concurrent(description: String, configure: (Table) -> Unit) {
        assumeTrue(Deltas.serverVersion() < 140000, "PostgreSQL 13 and below only")
        matchingIndexDdl(configure)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @ParameterizedTest
    @MethodSource("uniqueIndexWithNullsNotDistinctTestData")
    fun matching_index_ddl_unique_with_null_not_distinct(description: String, configure: (Table) -> Unit) = matchingIndexDdl(configure)

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @ParameterizedTest
    @MethodSource("indexTestData")
    fun matching_index_ddl_not_concurrent(description: String, configure: (Table) -> Unit) = matchingIndexDdl(configure)

    private fun matchingIndexDdl(configure: (Table) -> Unit) {
        configure(theTable)
        createInDatabase(theTable)

        val existing = Deltas.fetchExisting(theTable)!!

        // The index DDL has to match what the database thinks it is
        val actual = existing.indexes.single() as IndexDefinition
        val expected = theTable.indexes.single() as IndexDefinition
        assertTrue(expected.matches(actual, theTable), "${expected.toDDL(theTable)} should match ${actual.toDDL(theTable)}")

        assertEquals(1, findDelta(theTable).indexes.matched.size)
    }

    private fun statesAndPeople(): Pair<Table, Table> {
        val states = Table("$SCHEMA.states")
        states.addColumn("id", "integer").asPrimaryKey()
        val people = Table("$SCHEMA.people")
        people.addColumn("id", "integer").asPrimaryKey()
        people.addColumn("first_name", "varchar")
        people.addColumn("last_name", "varchar")
        return states to people
    }

    @Test
    fun detect_all_new_foreign_key() {
        val (states, table) = statesAndPeople()
        createInDatabase(states)
        createInDatabase(table)

        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")

        val delta = findDelta(table)
        assertTrue(delta.hasChanges())
        assertSame(table.foreignKeys.single(), delta.foreignKeys.missing.single())
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun detect_extra_foreign_key() {
        val (states, table) = statesAndPeople()
        createInDatabase(states)
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")
        createInDatabase(table)

        table.foreignKeys.clear()

        val delta = findDelta(table)
        assertTrue(delta.hasChanges())
        assertEquals("fkey_people_state_id", delta.foreignKeys.extras.single().name.value)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun match_foreign_key() {
        val (states, table) = statesAndPeople()
        createInDatabase(states)
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")
        createInDatabase(table)

        val delta = findDelta(table)
        assertFalse(delta.hasChanges())
        assertEquals("fkey_people_state_id", delta.foreignKeys.matched.single().name.value)
        assertEquals(SchemaPatchDifference.NONE, delta.difference)

        assertNoDeltasAfterPatching(table)
    }

    /** Marten subclasses ForeignKey; the subclass still matches the plain key read from the catalog. */
    private class ForeignKeyTest(name: String) : ForeignKey(name)

    @Test
    fun match_foreign_key_with_inherited_foreign_key_class() {
        val table = Table("$SCHEMA.foreign_key_test")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")
        table.addColumn("parent_id", "integer")
        table.foreignKeys += ForeignKeyTest("foreign_key_test_parent_id_fkey").apply {
            linkedTable = table.identifier
            columnNames = listOf("parent_id")
            linkedNames = listOf("id")
        }
        createInDatabase(table)

        val delta = findDelta(table)
        assertFalse(delta.hasChanges())
        assertEquals("foreign_key_test_parent_id_fkey", delta.foreignKeys.matched.single().name.value)
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun different_foreign_key() {
        val (states, table) = statesAndPeople()
        createInDatabase(states)
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")
        createInDatabase(table)

        table.foreignKeys.single().onDelete = CascadeAction.CASCADE

        val delta = findDelta(table)
        assertTrue(delta.hasChanges())
        assertEquals("fkey_people_state_id", delta.foreignKeys.different.single().actual.name.value)
        assertEquals(SchemaPatchDifference.UPDATE, delta.difference)

        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun detect_primary_key_change() {
        createInDatabase(theTable)

        theTable.addColumn("tenant_id", "varchar").asPrimaryKey().defaultValueByString("foo")
        val delta = findDelta(theTable)
        assertEquals(SchemaPatchDifference.UPDATE, delta.primaryKeyDifference)
        assertTrue(delta.hasChanges())

        assertNoDeltasAfterPatching(theTable)
    }

    @Test
    fun detect_new_primary_key_change() {
        createInDatabase(theTable)

        val table = Table("$SCHEMA.states")
        table.addColumn("abbreviation", "varchar")
        createInDatabase(table)

        table.modifyColumn("abbreviation").asPrimaryKey()

        // The table had no primary key, so one is created (weasel#707)
        val delta = findDelta(table)
        assertEquals(SchemaPatchDifference.CREATE, delta.primaryKeyDifference)
        assertTrue(delta.hasChanges())

        assertNoDeltasAfterPatching(theTable)
        assertNoDeltasAfterPatching(table)
    }

    /** weasel#707: removing a table's primary key used to write `add CONSTRAINT … PRIMARY KEY ()`. */
    @Test
    fun removing_the_primary_key() {
        val table = Table("$SCHEMA.states")
        table.addColumn("abbreviation", "varchar").asPrimaryKey()
        createInDatabase(table)

        val without = Table("$SCHEMA.states")
        without.addColumn("abbreviation", "varchar").notNull()

        assertEquals(SchemaPatchDifference.UPDATE, findDelta(without).primaryKeyDifference)
        assertNoDeltasAfterPatching(without)
    }

    @Test
    fun detect_new_primary_key_constraint_name_change() {
        createInDatabase(theTable)

        theTable.primaryKeyName = "pk_newchange"

        val delta = findDelta(theTable)
        assertEquals(SchemaPatchDifference.UPDATE, delta.primaryKeyDifference)
        assertTrue(delta.hasChanges())

        assertNoDeltasAfterPatching(theTable)
    }

    /**
     * Adapted. Weasel lets PostgreSQL clip an over-long key name and compares the clipped names. The port refuses a
     * name the caller chose that is longer than 63 bytes (#5, `Identifier.of`), so the DDL is never written and the
     * delta can never see a phantom rename. A name of exactly 63 bytes round-trips with no delta.
     */
    @Test
    fun detect_primary_key_constraint_name_change_with_key_beyond_namedatalen_limit() {
        theTable.primaryKeyName = "pk_this_primary_key_exceeds_the_postgres_default_namedatalen_limit_of_sixtythree_chars"
        assertThrows(IllegalArgumentException::class.java) { createInDatabase(theTable) }

        theTable.primaryKeyName = "pk_this_primary_key_is_exactly_the_postgres_namedatalen_limit_x"
        assertEquals(63, theTable.primaryKeyName.length)
        createInDatabase(theTable)
        assertFalse(findDelta(theTable).hasChanges())
    }

    @Test
    fun detect_new_primary_key_constraint_name_change_when_also_used_as_foreign_key() {
        val dudes = Table("$SCHEMA.dudes")
        dudes.addColumn("id", "integer").asPrimaryKey()
        dudes.addColumn("first_name", "varchar")
        createInDatabase(dudes)

        val cars = Table("$SCHEMA.cars")
        cars.addColumn("id", "integer").asPrimaryKey()
        cars.addColumn("dude_id", "integer").foreignKeyTo(dudes, "id")
        createInDatabase(cars)

        dudes.primaryKeyName = "pk_newchange"

        val delta = findDelta(dudes)
        assertEquals(SchemaPatchDifference.UPDATE, delta.primaryKeyDifference)
        assertTrue(delta.hasChanges())

        assertNoDeltasAfterPatching(dudes)
    }

    @Test
    fun equivalency_with_the_postgres_synonym_issue() {
        val table2 = Table("$SCHEMA.people")
        table2.addColumn("id", "integer").asPrimaryKey()
        table2.addColumn("first_name", "character varying")
        table2.addColumn("last_name", "character varying")
        table2.addColumn("user_name", "character varying")
        table2.addColumn("created_datetime", "timestamp without time zone")
        table2.addColumn("created_datetime_offset", "timestamp with time zone")
        table2.addColumn("data", "jsonb")
        table2.addColumn("array_uuid", "uuid[]")
        table2.addColumn("array_short", "smallint[]")
        table2.addColumn("array_int", "integer[]")
        table2.addColumn("array_long", "bigint[]")
        table2.addColumn("array_float", "real[]")
        table2.addColumn("array_double", "double precision[]")
        table2.addColumn("array_string", "varchar[]")

        createInDatabase(theTable)

        assertEquals(SchemaPatchDifference.NONE, findDelta(table2).difference)
    }

    @Test
    fun no_delta_with_guid_array_column() {
        val table = Table("$SCHEMA.guid_array_test")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("guids", "uuid[]")
        createInDatabase(table)

        assertFalse(findDelta(table).hasChanges())
        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun no_delta_with_int_array_column() {
        val table = Table("$SCHEMA.int_array_test")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("numbers", "integer[]")
        createInDatabase(table)

        assertFalse(findDelta(table).hasChanges())
        assertNoDeltasAfterPatching(table)
    }

    @Test
    fun no_delta_with_multiple_array_columns_using_generic_addcolumn() {
        val table = Table("$SCHEMA.multi_array_test")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("guids", "uuid[]")
        table.addColumn("numbers", "integer[]")
        table.addColumn("big_numbers", "bigint[]")
        table.addColumn("small_numbers", "smallint[]")
        table.addColumn("floats", "real[]")
        table.addColumn("doubles", "double precision[]")
        table.addColumn("strings", "varchar[]")
        table.addColumn("flags", "boolean[]")
        table.addColumn("amounts", "decimal[]")
        createInDatabase(table)

        assertFalse(findDelta(table).hasChanges())
        assertNoDeltasAfterPatching(table)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun no_change_with_jsonb_path_ops() {
        val table2 = Table("$SCHEMA.people")
        table2.addColumn("id", "integer").asPrimaryKey()
        table2.addColumn("first_name", "character varying")
        table2.addColumn("last_name", "character varying")
        table2.addColumn("user_name", "character varying")
        table2.addColumn("created_datetime", "timestamp without time zone")
        table2.addColumn("created_datetime_offset", "timestamp with time zone")
        table2.addColumn("data", "jsonb").addIndex { it.toGinWithJsonbPathOps() }
        createInDatabase(table2)

        assertEquals(SchemaPatchDifference.NONE, findDelta(table2).difference)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun patching_and_detecting_deltas_with_computed_indexes() {
        val table = Table("$SCHEMA.blobs")
        table.addColumn("key", "varchar").asPrimaryKey()
        table.addColumn("data", "jsonb")
        createInDatabase(table)

        table.indexes += IndexDefinition("idx_blobs_data_name").apply { columns = listOf("(data ->> 'Name')") }

        assertNoDeltasAfterPatching(table)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun patching_and_detecting_deltas_with_upper_case_chars_in_index_name() {
        val table = Table("$SCHEMA.blobs")
        table.addColumn("key", "varchar").asPrimaryKey()
        table.addColumn("data", "jsonb")
        createInDatabase(table)

        table.indexes += IndexDefinition("IdxBlobsDataName").apply { columns = listOf("(data ->> 'Name')") }

        assertNoDeltasAfterPatching(table)
    }

    private fun conciseDdl(table: Table): String =
        SqlText().also { table.writeCreateStatement(PostgresqlMigrator(SqlFormatting.CONCISE), it) }.toString()

    @Test
    fun table_with_reserved_keyword_column_should_generate_properly_quoted_ddl() {
        val table = Table("$SCHEMA.test_table")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("select", "integer")
        table.addColumn("from", "integer")
        table.addColumn("where", "integer")

        val ddl = conciseDdl(table)
        assertTrue(ddl.contains("\"select\" integer"))
        assertTrue(ddl.contains("\"from\" integer"))
        assertTrue(ddl.contains("\"where\" integer"))
    }

    @Test
    fun table_with_reserved_keyword_table_name_should_generate_properly_quoted_ddl() {
        val table = Table("$SCHEMA.\"order\"")
        table.addColumn("id", "integer").asPrimaryKey()

        val ddl = conciseDdl(table)
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS t6_deltas.\"order\""))
        assertTrue(ddl.contains("\"order\""))
    }

    /**
     * Adapted: Weasel leaves the column-name keywords `time` and `integer` bare. The port quotes like
     * `quote_ident`, which quotes every keyword it lists (`time`, `integer`, `varchar` are column-name keywords); a
     * quoted lower-case name is the same column. See docs/weasel/port-notes-tables.md, "Quoting".
     */
    @Test
    fun table_with_category_c_keyword_column_should_not_quote_for_general_usage() {
        val table = Table("$SCHEMA.test_table")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("time", "integer")
        table.addColumn("integer", "integer")
        table.addColumn("varchar", "varchar")

        val ddl = conciseDdl(table)
        assertTrue(ddl.contains("\"time\" integer"))
        assertTrue(ddl.contains("\"integer\" integer"))
        assertTrue(ddl.contains("\"varchar\" varchar"))
    }

    @Test
    fun table_with_category_t_keyword_column_should_be_quoted() {
        val table = Table("$SCHEMA.test_table")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("authorization", "integer")
        table.addColumn("join", "integer")
        table.addColumn("like", "integer")

        val ddl = conciseDdl(table)
        assertTrue(ddl.contains("\"authorization\" integer"))
        assertTrue(ddl.contains("\"join\" integer"))
        assertTrue(ddl.contains("\"like\" integer"))
    }

    @Test
    fun adding_column_with_reserved_keyword_should_detect_delta() {
        createInDatabase(theTable)

        theTable.addColumn("select", "integer")
        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertTrue(delta.columns.missing.any { it.name == "select" })

        assertNoDeltasAfterPatching(theTable)
    }

    @Test
    fun adding_column_with_category_t_keyword_should_detect_delta() {
        createInDatabase(theTable)

        theTable.addColumn("authorization", "integer")
        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertTrue(delta.columns.missing.any { it.name == "authorization" })

        assertNoDeltasAfterPatching(theTable)
    }

    @Test
    fun adding_column_with_category_c_keyword_should_not_detect_delta() {
        createInDatabase(theTable)

        theTable.addColumn("time", "integer")
        val delta = findDelta(theTable)
        assertTrue(delta.hasChanges())
        assertTrue(delta.columns.missing.any { it.name == "time" })

        assertNoDeltasAfterPatching(theTable)
    }
}
