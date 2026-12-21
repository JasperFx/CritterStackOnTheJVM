package critterstack.weasel.migrations

import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The migrator's default schema in these tests: the stamp table lives there, out of `public`. */
internal const val FINGERPRINT_SCHEMA = "m6_fingerprint_stamps"

internal fun stampTable(): DbObjectName = DbObjectName(FINGERPRINT_SCHEMA, "weasel_schema_fingerprints")

internal fun fingerprintingDatabase(identifier: String, dataSource: HikariDataSource): TestDatabaseWithTables {
    val database = TestDatabaseWithTables(AutoCreate.CREATE_OR_UPDATE, identifier, dataSource)
    database.migrator.defaultSchemaName = FINGERPRINT_SCHEMA
    return database
}

/**
 * Weasel.Postgresql.Tests `Migrations/schema_fingerprint_tests`: opt-in fingerprinting. The stamp table is kept out of
 * `public` by giving the migrator a default schema of this area's own.
 */
class schema_fingerprint_tests {
    private val schemaName = "m6_fingerprint"
    private lateinit var theDataSource: HikariDataSource
    private lateinit var theDatabase: TestDatabaseWithTables

    @BeforeEach
    fun setUp() {
        M6.resetSchema(schemaName)
        M6.resetSchema(FINGERPRINT_SCHEMA)
        theDataSource = M6.dataSource()
        theDatabase = fingerprintingDatabase("Fingerprint", theDataSource)
    }

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
        M6.dropSchema(FINGERPRINT_SCHEMA)
    }

    private fun readStamp(): String? = Db.connect().use { conn ->
        runCatching {
            conn.createStatement().use { st ->
                st.executeQuery(SqlText().append("select fingerprint from ").appendIdentifier(stampTable()).append(" order by applied_at desc limit 1").toString()).use { rs ->
                    if (rs.next()) rs.getString(1) else null
                }
            }
        }.getOrNull()
    }

    private fun dropTable(name: String) = Db.connect().use {
        M6.exec(it, SqlText().append("drop table ").appendIdentifier(DbObjectName(schemaName, name)).toString())
    }

    @Test
    fun full_apply_stamps_and_a_matching_stamp_skips_the_apply_entirely() {
        theDatabase.migrator.useSchemaFingerprinting = true
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase()

        assertNotNull(readStamp())
        assertTrue(M6.tableExists(schemaName, "one"))

        // Drift outside the migrator: while the stamp matches, the next apply is a single SELECT
        dropTable("one")
        assertEquals(SchemaPatchDifference.NONE, theDatabase.applyAllConfiguredChangesToDatabase())
        assertFalse(M6.tableExists(schemaName, "one"))

        // The verification route still sees the drift
        assertThrows<DatabaseValidationException> { theDatabase.assertDatabaseMatchesConfiguration() }
    }

    @Test
    fun a_configuration_change_invalidates_the_stamp_and_reapplies() {
        theDatabase.migrator.useSchemaFingerprinting = true
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase()
        val firstStamp = readStamp()
        assertNotNull(firstStamp)

        theDatabase.feature("One").addTable(schemaName, "two")
        theDatabase.applyAllConfiguredChangesToDatabase()

        assertTrue(M6.tableExists(schemaName, "two"))
        val secondStamp = readStamp()
        assertNotNull(secondStamp)
        assertNotEquals(firstStamp, secondStamp)
    }

    @Test
    fun disabled_by_default_behavior_is_unchanged_and_nothing_is_stamped() {
        assertFalse(theDatabase.migrator.useSchemaFingerprinting)
        theDatabase.feature("One").addTable(schemaName, "one")
        theDatabase.applyAllConfiguredChangesToDatabase()
        assertNull(readStamp())

        dropTable("one")
        theDatabase.applyAllConfiguredChangesToDatabase()
        assertTrue(M6.tableExists(schemaName, "one"))
    }
}

/** Weasel.Postgresql.Tests `Migrations/schema_fingerprint_colocated_tests` (weasel#431 / #439). */
class schema_fingerprint_colocated_tests {
    private val schemaName = "m6_fingerprint_colocated"
    private val otherSchema = "m6_fingerprint_colocated_other"
    private lateinit var theDataSource: HikariDataSource
    private lateinit var theFirst: TestDatabaseWithTables
    private lateinit var theSecond: TestDatabaseWithTables

    @BeforeEach
    fun setUp() {
        M6.resetSchema(schemaName)
        M6.resetSchema(otherSchema)
        M6.resetSchema(FINGERPRINT_SCHEMA)
        theDataSource = M6.dataSource()
        theFirst = fingerprintingDatabase("First", theDataSource)
        theSecond = fingerprintingDatabase("Second", theDataSource)
        theFirst.migrator.useSchemaFingerprinting = true
        theSecond.migrator.useSchemaFingerprinting = true
        theFirst.feature("One").addTable(schemaName, "one")
        theSecond.feature("Two").addTable(otherSchema, "two")
    }

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        for (s in listOf(schemaName, otherSchema, FINGERPRINT_SCHEMA)) M6.dropSchema(s)
    }

    private fun stampCount(): Long = M6.rowCount(stampTable())

    private fun drop(schema: String, table: String) = Db.connect().use {
        M6.exec(it, SqlText().append("drop table ").appendIdentifier(DbObjectName(schema, table)).toString())
    }

    @Test
    fun co_located_databases_each_keep_their_own_stamp() {
        theFirst.applyAllConfiguredChangesToDatabase()
        theSecond.applyAllConfiguredChangesToDatabase()
        assertTrue(M6.tableExists(schemaName, "one"))
        assertTrue(M6.tableExists(otherSchema, "two"))
        assertEquals(2, stampCount())
    }

    @Test
    fun the_second_apply_short_circuits_for_both_databases() {
        theFirst.applyAllConfiguredChangesToDatabase()
        theSecond.applyAllConfiguredChangesToDatabase()
        drop(schemaName, "one")
        drop(otherSchema, "two")

        assertEquals(SchemaPatchDifference.NONE, theFirst.applyAllConfiguredChangesToDatabase())
        assertEquals(SchemaPatchDifference.NONE, theSecond.applyAllConfiguredChangesToDatabase())
        assertFalse(M6.tableExists(schemaName, "one"))
        assertFalse(M6.tableExists(otherSchema, "two"))
    }

    @Test
    fun interleaved_applies_do_not_invalidate_each_other() {
        theFirst.applyAllConfiguredChangesToDatabase()
        theSecond.applyAllConfiguredChangesToDatabase()
        repeat(3) {
            theFirst.applyAllConfiguredChangesToDatabase()
            theSecond.applyAllConfiguredChangesToDatabase()
        }
        assertEquals(2, stampCount())
    }

    @Test
    fun the_legacy_single_row_table_is_cleaned_up_on_the_first_stamp() {
        val legacy = DbObjectName(FINGERPRINT_SCHEMA, "weasel_schema_fingerprint")
        Db.connect().use {
            M6.exec(it, SqlText().append("create table ").appendIdentifier(legacy)
                .append(" (id int not null primary key, fingerprint varchar(128) not null, applied_at varchar(64) not null)").toString())
        }
        theFirst.applyAllConfiguredChangesToDatabase()
        assertFalse(M6.tableExists(FINGERPRINT_SCHEMA, "weasel_schema_fingerprint"))
        assertTrue(M6.tableExists(FINGERPRINT_SCHEMA, "weasel_schema_fingerprints"))
    }

    @Test
    fun stamps_are_capped_so_the_table_cannot_grow_without_bound() {
        for (i in 0 until 30) {
            theFirst.feature("One").addTable(schemaName, "table_$i")
            theFirst.applyAllConfiguredChangesToDatabase()
        }
        assertTrue(stampCount() <= 25)

        drop(schemaName, "table_29")
        assertEquals(SchemaPatchDifference.NONE, theFirst.applyAllConfiguredChangesToDatabase())
        assertFalse(M6.tableExists(schemaName, "table_29"))
    }

    @Test
    fun a_configuration_change_still_re_enables_the_apply() {
        theFirst.applyAllConfiguredChangesToDatabase()
        theSecond.applyAllConfiguredChangesToDatabase()
        theFirst.feature("One").addTable(schemaName, "one_more")

        assertEquals(SchemaPatchDifference.CREATE, theFirst.applyAllConfiguredChangesToDatabase())
        assertTrue(M6.tableExists(schemaName, "one_more"))

        drop(otherSchema, "two")
        assertEquals(SchemaPatchDifference.NONE, theSecond.applyAllConfiguredChangesToDatabase())
        assertFalse(M6.tableExists(otherSchema, "two"))
    }
}
