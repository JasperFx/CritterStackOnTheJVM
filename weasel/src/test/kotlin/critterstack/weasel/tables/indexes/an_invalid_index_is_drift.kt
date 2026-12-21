package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/an_invalid_index_is_drift.cs (weasel#503): an index PostgreSQL marked invalid read back as a good
 * one, so it was never repaired. Through [IndexSeam], which reads `indisvalid` as the table delta must
 * ([IndexDefinition.isValidInDatabase]). Schema `ip6_invalid_index`.
 */
class an_invalid_index_is_drift {
    private val schema = "ip6_invalid_index"

    @BeforeEach fun reset() = IndexDb.runScript(IndexDb.dropSchemaSql(schema))
    @AfterEach fun drop() = IndexDb.runScript(IndexDb.dropSchemaSql(schema))

    private fun buildTable() = Table(DbObjectName(schema, "docs")).apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("body", "varchar")
        indexes.add(IndexDefinition("idx_docs_body").againstColumns("body"))
    }

    /** The only deterministic way to the state: a concurrent build cannot be made to fail on demand. */
    private fun invalidateTheIndex() =
        Db.exec("update pg_index set indisvalid = false where indexrelid = 'ip6_invalid_index.idx_docs_body'::regclass")

    private fun indexIsValid(): Boolean =
        Db.scalarLong("select count(*) from pg_index where indexrelid = 'ip6_invalid_index.idx_docs_body'::regclass and indisvalid") == 1L

    private fun apply() = IndexSeam.applyTable(buildTable())

    @Test
    fun an_invalid_index_is_reported_as_drift() {
        apply()
        invalidateTheIndex()

        // Pre-fix: no change. The index was unusable and the schema said it was correct
        val changes = IndexSeam.changes(buildTable())
        assertEquals(listOf("idx_docs_body"), changes.different.map { it.first.name.value })
    }

    /** Repaired through Different, which drops before it creates: a bare create would fail with 42P07. */
    @Test
    fun applying_the_drift_rebuilds_the_index() {
        apply()
        invalidateTheIndex()

        assertFalse(indexIsValid(), "the fixture did not reach the state under test")

        apply()

        assertTrue(indexIsValid(), "the index was not rebuilt")
        assertFalse(IndexSeam.changes(buildTable()).hasChanges)
    }

    @Test
    fun a_valid_index_is_still_no_drift() {
        apply()

        assertFalse(IndexSeam.changes(buildTable()).hasChanges)
    }
}
