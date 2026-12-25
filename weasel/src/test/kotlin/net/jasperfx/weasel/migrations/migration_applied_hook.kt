package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.sql.DataSource

/**
 * Not in Weasel: a database is told of each migration it applied, with the deltas it was computed from, by an apply
 * of every configured change and at a feature's first use alike, and of nothing else (#43; a store says what its
 * migration replaced). And the note a caller puts after a validation failure's message.
 */
class migration_applied_hook {
    private val schemaName = "m6_migration_applied"
    private val theDataSource = M6.dataSource()

    private class Recording(autoCreate: AutoCreate, dataSource: DataSource) :
        PostgresqlDatabase(MigrationLogger.DEFAULT, autoCreate, PostgresqlMigrator(), "migration_applied", dataSource, false) {
        val feature = NamedTableFeature("named", PostgresqlMigrator())
        val applied = ArrayList<SchemaMigration>()

        override fun buildFeatureSchemas(): List<FeatureSchema> = listOf(feature)
        override fun findFeature(featureType: Class<*>): FeatureSchema = feature
        override fun migrationApplied(migration: SchemaMigration) {
            applied += migration
        }
    }

    @BeforeEach
    fun setUp() = M6.resetSchema(schemaName)

    @AfterEach
    fun tearDown() {
        theDataSource.close()
        M6.dropSchema(schemaName)
    }

    @Test
    fun an_apply_tells_the_database_what_it_applied_and_an_apply_of_nothing_tells_it_nothing() {
        val db = Recording(AutoCreate.ALL, theDataSource)
        db.feature.addTable(schemaName, "people")

        assertEquals(SchemaPatchDifference.CREATE, db.applyAllConfiguredChangesToDatabase())
        assertEquals(1, db.applied.size)
        assertEquals(listOf(SchemaPatchDifference.CREATE), db.applied.single().deltas.map { it.difference })

        assertEquals(SchemaPatchDifference.NONE, db.applyAllConfiguredChangesToDatabase())
        assertEquals(1, db.applied.size, "nothing was applied the second time")
    }

    @Test
    fun the_first_use_of_a_feature_tells_the_database_what_it_applied() {
        val db = Recording(AutoCreate.ALL, theDataSource)
        db.feature.addTable(schemaName, "people")

        db.ensureStorageExists(NamedTableFeature::class.java)
        db.ensureStorageExists(NamedTableFeature::class.java)
        assertEquals(1, db.applied.size, "once: the second use finds the feature checked")
        assertTrue(M6.tableExists(schemaName, "people"))

        val again = Recording(AutoCreate.ALL, theDataSource)
        again.feature.addTable(schemaName, "people")
        again.ensureStorageExists(NamedTableFeature::class.java)
        assertEquals(0, again.applied.size, "a first use that finds nothing to change applies nothing")
    }

    @Test
    fun a_database_that_may_not_apply_is_told_nothing() {
        val created = Recording(AutoCreate.ALL, theDataSource)
        created.feature.addTable(schemaName, "people")
        created.applyAllConfiguredChangesToDatabase()

        val none = Recording(AutoCreate.NONE, theDataSource)
        none.feature.addTable(schemaName, "people").addColumn("age", "integer")
        none.ensureStorageExists(NamedTableFeature::class.java)
        assertEquals(0, none.applied.size)

        val createOnly = Recording(AutoCreate.CREATE_ONLY, theDataSource)
        createOnly.feature.addTable(schemaName, "people").addColumn("age", "integer")
        assertThrows<net.jasperfx.weasel.schema.SchemaMigrationException> { createOnly.ensureStorageExists(NamedTableFeature::class.java) }
        assertEquals(0, createOnly.applied.size, "a refused migration was not applied")
    }

    @Test
    fun a_note_follows_the_message_of_a_validation_failure() {
        val db = Recording(AutoCreate.NONE, theDataSource)
        db.feature.addTable(schemaName, "people")

        val failure = assertThrows<DatabaseValidationException> { db.assertDatabaseMatchesConfiguration() }
        val message = failure.message
        assertSame(failure, failure.withNote("what the caller knows"))
        assertEquals(message + System.lineSeparator() + System.lineSeparator() + "what the caller knows", failure.message)
        assertTrue(failure.toString().endsWith("what the caller knows"))
    }
}
