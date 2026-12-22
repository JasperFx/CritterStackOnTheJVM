package net.jasperfx.weasel.tables.indexes

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException

/**
 * Weasel's Tables/partitioning/resuming_a_half_built_partitioned_index.cs: a three-step concurrent build that failed
 * or stopped partway leaves an invalid parent and unattached children; the next run reports it as drift (the parent
 * is invalid, weasel#503) and finishes it instead of failing with 42P07. Weasel applies through the migrator; here
 * through the DDL and [IndexSeam]. Schema `ip6_resume_partition_index`.
 */
class resuming_a_half_built_partitioned_index {
    private val schema = "ip6_resume_partition_index"
    private val indexName = "idx_resumed_docs_body"

    @BeforeEach
    fun createSchema() = Db.connect().use { IndexDb.recreateSchema(it, schema) }

    @AfterEach
    fun dropSchema() { Db.exec(IndexDb.dropSchemaSql(schema)) }

    private fun buildTable(withIndex: Boolean): Table {
        val table = Table(DbObjectName(schema, "resumed_docs"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
            .partitionByListValues()
            .addPartition("one", "one")
            .addPartition("two", "two")
        table.addColumn("body", "varchar")
        // Unique, so duplicates in one partition fail that partition's build; tenant_id is appended (a partition column)
        if (withIndex) table.indexes.add(IndexDefinition(indexName).againstColumns("body").also { it.isConcurrent = true; it.isUnique = true })
        return table
    }

    private fun apply(withIndex: Boolean) = IndexSeam.applyTable(buildTable(withIndex))

    /** (valid, the index it is attached to), or null when there is no such index. */
    private fun indexState(name: String): Pair<Boolean, String?>? = Db.connect().use { c ->
        c.prepareStatement(
            "select i.indisvalid, parent.relname from pg_index i join pg_class c on c.oid = i.indexrelid " +
                "join pg_namespace n on n.oid = c.relnamespace left join pg_inherits h on h.inhrelid = c.oid " +
                "left join pg_class parent on parent.oid = h.inhparent where n.nspname = ? and c.relname = ?",
        ).use { ps ->
            ps.setString(1, schema)
            ps.setString(2, name)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getBoolean(1) to rs.getString(2) else null }
        }
    }

    private fun shouldBeFullyBuilt() {
        assertEquals(true to null, indexState(indexName), "the parent index is not valid")
        for (suffix in listOf("one", "two", "default")) {
            assertEquals(true to indexName, indexState("${indexName}_$suffix"), "the $suffix partition's index is not a valid, attached child")
        }
        assertFalse(IndexSeam.changes(buildTable(withIndex = true)).hasChanges)
    }

    @Test
    fun a_build_that_failed_on_one_partition_is_finished_by_the_next_run() {
        apply(withIndex = false)
        Db.exec(
            "insert into ip6_resume_partition_index.resumed_docs (id, tenant_id, body) values " +
                "(gen_random_uuid(), 'one', 'a'), (gen_random_uuid(), 'two', 'dup'), (gen_random_uuid(), 'two', 'dup')",
        )

        val failure = assertThrows<SQLException> { apply(withIndex = true) }
        assertEquals("23505", failure.sqlState)

        // The partition before the failure built and attached, the failed one left invalid and unattached
        assertEquals(false to null, indexState(indexName))
        assertEquals(true to indexName, indexState("${indexName}_one"))
        assertEquals(false to null, indexState("${indexName}_two"))

        // which the delta reports, through the invalid parent (weasel#503)
        assertEquals(listOf(indexName), IndexSeam.changes(buildTable(withIndex = true)).different.map { it.first.name.value })

        Db.exec("delete from ip6_resume_partition_index.resumed_docs_two where ctid = (select min(ctid) from ip6_resume_partition_index.resumed_docs_two)")

        // Pre-fix: 42P07, relation idx_resumed_docs_body_two already exists, on this run and every one after it
        apply(withIndex = true)

        shouldBeFullyBuilt()
    }

    @Test
    fun a_build_that_stopped_before_an_attach_is_finished_by_the_next_run() {
        apply(withIndex = false)

        // The first two steps for "one", and the build without the attach for "two"
        Db.exec(
            "create unique index idx_resumed_docs_body on only ip6_resume_partition_index.resumed_docs (body, tenant_id); " +
                "create unique index idx_resumed_docs_body_one on ip6_resume_partition_index.resumed_docs_one (body, tenant_id); " +
                "alter index ip6_resume_partition_index.idx_resumed_docs_body attach partition ip6_resume_partition_index.idx_resumed_docs_body_one; " +
                "create unique index idx_resumed_docs_body_two on ip6_resume_partition_index.resumed_docs_two (body, tenant_id)",
        )

        assertEquals(true to null, indexState("${indexName}_two"), "the fixture did not reach the state under test")

        apply(withIndex = true)

        shouldBeFullyBuilt()
    }
}
