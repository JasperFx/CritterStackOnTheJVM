package critterstack.weasel

import critterstack.weasel.schema.toCreateSql
import org.junit.jupiter.api.Assertions.assertEquals
import critterstack.weasel.testing.Db
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.findDelta
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.TestSchemas
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of Weasel.Postgresql.Tests `SequenceTester`, in the schema `tbl_sequences` (Weasel's `sequences`). The
 * delta tests (`determine_that_it_is_missing`, `determine_that_it_is_already_there`) are issue #6; existence is read
 * from `information_schema` instead.
 */
class SequenceTester {
    companion object {
        const val SCHEMA = "tbl_sequences"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    private val theSequence = Sequence(DbObjectName(SCHEMA, "mysequence"))

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    @ParameterizedTest
    @ValueSource(strings = ["seq1", "seq1UpErCaSe"])
    fun can_create_sequence_without_blowing_up(sequenceName: String) {
        TestSchemas.create(Sequence(DbObjectName(SCHEMA, sequenceName)))
        assertTrue(TestSchemas.sequenceExists(SCHEMA, sequenceName))
    }

    @ParameterizedTest
    @ValueSource(strings = ["seq1", "seq1UpErCaSe"])
    fun can_create_with_startup_sequence_without_blowing_up(sequenceName: String) {
        TestSchemas.create(Sequence(DbObjectName(SCHEMA, sequenceName), 5))
        assertEquals("5", TestSchemas.scalarText(
            "select start_value::text from information_schema.sequences where sequence_schema = ? and sequence_name = ?", SCHEMA, sequenceName))
    }

    @Test
    fun create_and_drop() {
        TestSchemas.create(theSequence)
        assertTrue(TestSchemas.sequenceExists(SCHEMA, "mysequence"))

        TestSchemas.dropObject(theSequence)
        assertFalse(TestSchemas.sequenceExists(SCHEMA, "mysequence"))
    }

    @Test
    fun determine_that_it_is_missing() {
        val delta = Db.connect().use { theSequence.findDelta(it) }
        assertEquals(SchemaPatchDifference.CREATE, delta.difference)
    }

    /** Both rows run, as they do after weasel#720; the mixed-case name is the one worth having. */
    @ParameterizedTest
    @ValueSource(strings = ["seq1", "seq1UpErCaSe"])
    fun determine_that_it_is_already_there(sequenceName: String) {
        can_create_sequence_without_blowing_up(sequenceName)
        val delta = Db.connect().use { Sequence(DbObjectName(SCHEMA, sequenceName)).findDelta(it) }
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
    }

    /** Not in Weasel's class: the migration that delta drives creates it, and then there is nothing to do. */
    @Test
    fun applying_the_creation_delta_creates_the_sequence() {
        Db.connect().use { c ->
            val migration = SchemaMigration.determine(c, theSequence)
            assertEquals(SchemaPatchDifference.CREATE, migration.difference)
            PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_OR_UPDATE)
            assertEquals(SchemaPatchDifference.NONE, SchemaMigration.determine(c, theSequence).difference)
        }
    }

    /** Not in Weasel's class: the DDL, increment and owner included. */
    @Test
    fun create_statement_with_increment_and_owner() {
        val sequence = Sequence(DbObjectName(SCHEMA, "hilo"), 10)
        sequence.incrementBy = 10
        sequence.owner = DbObjectName(SCHEMA, "Owner")
        sequence.ownerColumn = "id"

        assertEquals(
            "CREATE SEQUENCE tbl_sequences.hilo START 10 INCREMENT BY 10;\n" +
                "ALTER SEQUENCE tbl_sequences.hilo OWNED BY tbl_sequences.\"Owner\".id;\n",
            sequence.toCreateSql(),
        )

        val owner = Table(DbObjectName(SCHEMA, "Owner"))
        owner.addColumn("id", "bigint").asPrimaryKey()
        TestSchemas.create(owner)
        TestSchemas.create(sequence)

        // dropping the owning table drops the sequence with it
        TestSchemas.dropObject(owner)
        assertFalse(TestSchemas.sequenceExists(SCHEMA, "hilo"))
    }

    @Test
    fun a_delimited_name_is_held_bare() {
        val sequence = Sequence("\"Tenant Seqs\".\"Counter\"")
        assertEquals("Tenant Seqs", sequence.identifier.schema.value)
        assertEquals("Counter", sequence.identifier.name.value)
        assertEquals("CREATE SEQUENCE \"Tenant Seqs\".\"Counter\";\n", sequence.toCreateSql())
    }
}
