package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.tables.Deltas.assertMigrationIsComplete
import critterstack.weasel.tables.Deltas.applyChanges
import critterstack.weasel.tables.Deltas.determine
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of Weasel.Postgresql.Tests `Tables/a_primary_key_change_with_a_foreign_key_change` (weasel#883), in the schema
 * `t6_pkfkchange`. One migration changes a table's primary key and the foreign key on another table that references
 * it; each case runs with the tables in either order.
 */
class a_primary_key_change_with_a_foreign_key_change {
    companion object {
        const val SCHEMA = "t6_pkfkchange"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)

        val STREAMS = DbObjectName(SCHEMA, "streams")
        val EVENTS = DbObjectName(SCHEMA, "events")
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    /** Keyed (id, is_archived), or (tenant_id, id, is_archived) once conjoined, as Marten's mt_streams is. */
    private fun streams(conjoined: Boolean): Table {
        val table = Table(STREAMS)
        val tenantId = table.addColumn("tenant_id", "varchar").notNull()
        if (conjoined) tenantId.asPrimaryKey()
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("is_archived", "boolean").asPrimaryKey().defaultValueByExpression("false")
        return table
    }

    private fun events(foreignKey: ForeignKey?): Table {
        val table = Table(EVENTS)
        table.addColumn("seq_id", "bigint").asPrimaryKey()
        table.addColumn("stream_id", "uuid").notNull()
        table.addColumn("tenant_id", "varchar").notNull()
        table.addColumn("is_archived", "boolean").notNull().defaultValueByExpression("false")
        if (foreignKey != null) table.foreignKeys += foreignKey
        return table
    }

    private fun toStream(name: String) = ForeignKey(name).apply {
        linkedTable = STREAMS; columnNames = listOf("stream_id", "is_archived"); linkedNames = listOf("id", "is_archived")
    }

    private fun toConjoinedStream(name: String) = ForeignKey(name).apply {
        linkedTable = STREAMS; columnNames = listOf("tenant_id", "stream_id", "is_archived"); linkedNames = listOf("tenant_id", "id", "is_archived")
    }

    private fun inOrder(referencedFirst: Boolean, referenced: Table, referencing: Table): Array<Table> =
        if (referencedFirst) arrayOf(referenced, referencing) else arrayOf(referencing, referenced)

    private fun render(vararg tables: Table): String =
        SqlText().also { determine(*tables).writeAllUpdates(it, PostgresqlMigrator(), AutoCreate.CREATE_OR_UPDATE) }.toString()

    private fun seed() = applyChanges(streams(false), events(toStream("fkey_events_stream_id_is_archived")))

    /** Every foreign key on the table as PostgreSQL describes it; per-partition child constraints are left out. */
    private fun foreignKeysOn(table: DbObjectName): List<String> = Db.connect().use { c ->
        c.prepareStatement(
            "select conname || ' ' || pg_get_constraintdef(oid) from pg_constraint where contype = 'f' and conparentid = 0 " +
                "and conrelid = (select t.oid from pg_class t join pg_namespace n on n.oid = t.relnamespace where n.nspname = ? and t.relname = ?) order by conname",
        ).use { ps ->
            ps.setString(1, table.schema.value)
            ps.setString(2, table.name.value)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    /** How many times the rendered DDL adds [foreignKeyName]. */
    private fun timesAdded(ddl: String, foreignKeyName: String): Int =
        ddl.split("ADD CONSTRAINT ").count { it.startsWith(foreignKeyName) && it.substring(foreignKeyName.length).startsWith(" FOREIGN KEY") }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun the_foreign_key_is_replaced_by_one_with_another_name(referencedFirst: Boolean) {
        seed()

        val expected = inOrder(referencedFirst, streams(true), events(toConjoinedStream("fkey_events_stream_id_tenant_id_is_archived")))
        assertEquals(1, timesAdded(render(*expected), "fkey_events_stream_id_tenant_id_is_archived"))

        applyChanges(*expected)

        assertEquals(listOf(
            "fkey_events_stream_id_tenant_id_is_archived FOREIGN KEY (tenant_id, stream_id, is_archived) " +
                "REFERENCES t6_pkfkchange.streams(tenant_id, id, is_archived)",
        ), foreignKeysOn(EVENTS))
        assertMigrationIsComplete(*expected)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun the_foreign_key_keeps_its_name_and_changes_its_columns(referencedFirst: Boolean) {
        applyChanges(streams(false), events(toStream("fkey_events_stream")))

        val expected = inOrder(referencedFirst, streams(true), events(toConjoinedStream("fkey_events_stream")))
        assertEquals(1, timesAdded(render(*expected), "fkey_events_stream"))

        applyChanges(*expected)

        assertEquals(listOf(
            "fkey_events_stream FOREIGN KEY (tenant_id, stream_id, is_archived) REFERENCES t6_pkfkchange.streams(tenant_id, id, is_archived)",
        ), foreignKeysOn(EVENTS))
        assertMigrationIsComplete(*expected)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun the_foreign_key_is_removed(referencedFirst: Boolean) {
        seed()

        val expected = inOrder(referencedFirst, streams(true), events(null))
        applyChanges(*expected)

        assertTrue(foreignKeysOn(EVENTS).isEmpty())
        assertMigrationIsComplete(*expected)
    }

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_foreign_key_that_does_not_change_is_put_back(referencedFirst: Boolean) {
        // The key still covers the referenced columns through a unique index of their own
        val conjoined = streams(true)
        conjoined.indexes += IndexDefinition("ix_streams_id_is_archived").apply { isUnique = true; columns = listOf("id", "is_archived") }

        seed()

        val expected = inOrder(referencedFirst, conjoined, events(toStream("fkey_events_stream_id_is_archived")))
        applyChanges(*expected)

        assertEquals(listOf(
            "fkey_events_stream_id_is_archived FOREIGN KEY (stream_id, is_archived) REFERENCES t6_pkfkchange.streams(id, is_archived)",
        ), foreignKeysOn(EVENTS))
        assertMigrationIsComplete(*expected)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun the_new_foreign_key_uses_a_column_its_table_adds(referencedFirst: Boolean) {
        // Marten's tag tables (marten#6081): the events key gains is_archived, the tag table gains the column and
        // moves its key onto both
        val eventsV1 = Table(EVENTS).apply {
            addColumn("seq_id", "bigint").asPrimaryKey()
            addColumn("is_archived", "boolean").notNull().defaultValueByExpression("false")
        }
        val eventsV2 = Table(EVENTS).apply {
            addColumn("seq_id", "bigint").asPrimaryKey()
            addColumn("is_archived", "boolean").asPrimaryKey().defaultValueByExpression("false")
        }

        val tagsName = DbObjectName(SCHEMA, "tags")
        val tagsV1 = Table(tagsName).apply {
            addColumn("value", "varchar").asPrimaryKey()
            addColumn("seq_id", "bigint").asPrimaryKey()
            foreignKeys += ForeignKey("fkey_tags_seq_id").apply { linkedTable = EVENTS; columnNames = listOf("seq_id"); linkedNames = listOf("seq_id") }
        }
        val tagsV2 = Table(tagsName).apply {
            addColumn("value", "varchar").asPrimaryKey()
            addColumn("seq_id", "bigint").asPrimaryKey()
            addColumn("is_archived", "boolean").notNull().defaultValueByExpression("false")
            foreignKeys += ForeignKey("fkey_tags_seq_id_is_archived").apply {
                linkedTable = EVENTS; columnNames = listOf("seq_id", "is_archived"); linkedNames = listOf("seq_id", "is_archived")
            }
        }

        applyChanges(eventsV1, tagsV1)

        val expected = inOrder(referencedFirst, eventsV2, tagsV2)
        assertEquals(1, timesAdded(render(*expected), "fkey_tags_seq_id_is_archived"))

        applyChanges(*expected)

        assertEquals(listOf(
            "fkey_tags_seq_id_is_archived FOREIGN KEY (seq_id, is_archived) REFERENCES t6_pkfkchange.events(seq_id, is_archived)",
        ), foreignKeysOn(tagsName))
        assertMigrationIsComplete(*expected)
    }

    @Disabled("needs the index/partition introspection port: PartitionIntrospection.read/compare")
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_partitioning_rebuild_that_keeps_the_primary_key_puts_back_the_keys_that_reference_it(referencedFirst: Boolean) {
        // The rebuild drops the table with CASCADE, which takes the other table's key with it
        fun eventsTable(partitioned: Boolean): Table {
            val table = Table(EVENTS)
            table.addColumn("seq_id", "bigint").asPrimaryKey()
            val isArchived = table.addColumn("is_archived", "boolean").asPrimaryKey().defaultValueByExpression("false")
            if (partitioned) isArchived.partitionByListValues().addPartition("archived", true)
            return table
        }

        val tags = Table(DbObjectName(SCHEMA, "tags")).apply {
            addColumn("value", "varchar").asPrimaryKey()
            addColumn("seq_id", "bigint").asPrimaryKey()
            addColumn("is_archived", "boolean").notNull().defaultValueByExpression("false")
            foreignKeys += ForeignKey("fkey_tags_seq_id_is_archived").apply {
                linkedTable = EVENTS; columnNames = listOf("seq_id", "is_archived"); linkedNames = listOf("seq_id", "is_archived")
            }
        }

        applyChanges(eventsTable(false), tags)

        val expected = inOrder(referencedFirst, eventsTable(true), tags)
        applyChanges(*expected)

        assertEquals(listOf(
            "fkey_tags_seq_id_is_archived FOREIGN KEY (seq_id, is_archived) REFERENCES t6_pkfkchange.events(seq_id, is_archived)",
        ), foreignKeysOn(tags.identifier))
        assertMigrationIsComplete(*expected)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun the_rendered_script_runs(referencedFirst: Boolean) {
        seed()

        val expected = inOrder(referencedFirst, streams(true), events(toConjoinedStream("fkey_events_stream_id_tenant_id_is_archived")))
        Db.exec(render(*expected))

        assertEquals(1, foreignKeysOn(EVENTS).size)
        assertMigrationIsComplete(*expected)
    }
}
