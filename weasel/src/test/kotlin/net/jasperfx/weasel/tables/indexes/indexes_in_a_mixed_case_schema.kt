package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/indexes_in_a_mixed_case_schema.cs: indexes in a mixed-case schema (the introspection query compared quoted renderings; weasel#750's sibling). The Weasel tests read the index back through
 * introspection, check the migration converges and apply it twice. Here (issue #6) the index half goes through
 * [IndexSeam], the read-back and comparison the table delta calls; the primary-key tests go through the table delta. Schema `idx_MixedCaseSchema750` keeps the mixed case behind the `idx_` prefix.
 */
class indexes_in_a_mixed_case_schema {
    private val schema = "idx_MixedCaseSchema750"

    private fun buildTable(): Table {
        val table = Table(DbObjectName(schema, "docs"))
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("body", "text")
        table.indexes.add(IndexDefinition("idx_docs_body").againstColumns("body"))
        return table
    }

    /** Created by the table's DDL, found in `pg_indexes`, and read back from `pg_get_indexdef` through [IndexSeam]. */
    @Test
    fun the_index_is_read_back_from_the_database() {
        val table = buildTable()
        assertEquals("CREATE INDEX idx_docs_body ON \"idx_MixedCaseSchema750\".docs USING btree (body);", (table.indexes.single() as IndexDefinition).toDDL(table))

        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            Db.execOn(conn, table.toCreateSql())

            assertTrue(IndexDb.indexExists(conn, schema, "docs", "idx_docs_body"))
            assertTrue(IndexSeam.existingIndexes(buildTable(), conn).any { it.name.value == "idx_docs_body" })
        }
    }

    // ------------------------------------------------------------------ issue #6

    /**
     * The index half of the migration through [IndexSeam]: applied, the index reads back (from `pg_get_indexdef`,
     * schema qualified as PostgreSQL quotes it) as the declared one. In a rolled-back transaction.
     */
    @Test
    fun the_migration_converges() {
        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            IndexSeam.applyTable(buildTable(), conn)

            assertEquals(listOf("idx_docs_body"), IndexSeam.existingIndexes(buildTable(), conn).map { it.name.value })
            val changes = IndexSeam.changes(buildTable(), conn)
            assertFalse(changes.hasChanges, changes.toString())
        }
    }

    /** The second apply re-issued `create index` and failed with 42P07 when the index was not read back. */
    @Test
    fun applying_twice_does_not_throw() {
        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            IndexSeam.applyTable(buildTable(), conn)
            IndexSeam.applyTable(buildTable(), conn)
        }
    }

    /** The primary key's declared name comes back from the database (Weasel's `FetchExistingAsync`). */
    @Test
    fun a_named_primary_key_constraint_is_read_back() {
        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            val table = { buildTable().also { it.primaryKeyName = "docs_pk" } }

            PostgresqlMigrator().applyAll(conn, SchemaMigration.determine(conn, table()), AutoCreate.CREATE_OR_UPDATE)

            val existing = table().fetchExisting(conn)
            assertNotNull(existing)
            assertEquals("docs_pk", existing!!.primaryKeyName)
        }
    }

    /** The primary key's name is read back with the table: the table delta's, through the whole migration. */
    @Test
    fun a_named_primary_key_constraint_converges() {
        IndexDb.inRolledBackTransaction { conn ->
            IndexDb.recreateSchema(conn, schema)
            val table = { buildTable().also { it.primaryKeyName = "docs_pk" } }
            // Not transactional: the statements run in this test's transaction, which is rolled back
            val migrator = PostgresqlMigrator().also { it.isTransactional = false }

            migrator.applyAll(conn, SchemaMigration.determine(conn, table()), AutoCreate.CREATE_OR_UPDATE)
            assertEquals(SchemaPatchDifference.NONE, SchemaMigration.determine(conn, table()).difference)
            migrator.applyAll(conn, SchemaMigration.determine(conn, table()), AutoCreate.CREATE_OR_UPDATE)
        }
    }
}
