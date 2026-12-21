package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.CreationStyle
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SqlFormatting
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/TableTests`. Weasel's `AddColumn<T>` maps a .NET type to a column type;
 * the port has no type mapping yet, so these name the types Weasel's mapping produces (`int` → `integer`, `string` →
 * `varchar`, `Guid` → `uuid`).
 */
class TableTests {
    @Test
    fun move_to_different_schema() {
        val table = Table("mytable")
        table.moveToSchema("other")
        assertEquals("other", table.identifier.schema.value)
    }

    @Test
    fun move_to_different_schema_updates_fk_linked_table_in_same_schema() {
        // marten#4192
        val child = Table("child")
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("parent_id", "integer")

        val fk = ForeignKey("fk_child_parent")
        fk.linkedTable = DbObjectName("public", "parent")
        fk.columnNames = listOf("parent_id")
        fk.linkedNames = listOf("id")
        child.foreignKeys.add(fk)

        assertEquals("public", child.foreignKeys[0].linkedTable!!.schema.value)

        child.moveToSchema("app")

        assertEquals("app", child.identifier.schema.value)
        assertEquals("app", child.foreignKeys[0].linkedTable!!.schema.value)
        assertEquals("parent", child.foreignKeys[0].linkedTable!!.name.value)
    }

    @Test
    fun move_to_different_schema_preserves_fk_to_different_schema() {
        val child = Table("child")
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("other_id", "integer")

        val fk = ForeignKey("fk_child_other")
        fk.linkedTable = DbObjectName("other_schema", "other_table")
        fk.columnNames = listOf("other_id")
        fk.linkedNames = listOf("id")
        child.foreignKeys.add(fk)

        child.moveToSchema("app")

        assertEquals("other_schema", child.foreignKeys[0].linkedTable!!.schema.value)
        assertEquals("other_table", child.foreignKeys[0].linkedTable!!.name.value)
    }

    @Test
    fun build_table_by_name_only_puts_it_in_public() {
        val table = Table("mytable")
        assertEquals("public", table.identifier.schema.value)
        assertEquals("mytable", table.identifier.name.value)
    }

    @Test
    fun add_column_by_name_and_type() {
        val table = Table("mytable")
        table.addColumn("col1", "varchar")
        val column = table.columns.single()

        assertEquals("col1", column.name)
        assertEquals("varchar", column.type)
        assertTrue(table.columns.contains(column))
    }

    @Test
    fun has_column() {
        val table = Table("mytable")
        table.addColumn("col1", "varchar")

        assertTrue(table.hasColumn("col1"))
        assertFalse(table.hasColumn("doesnotexist"))
    }

    @Test
    fun add_column_directly_sets_the_parent() {
        val table = Table("mytable")
        val column = TableColumn("col1", "varchar")

        table.addColumn(column)

        assertTrue(table.columns.contains(column))
        assertSame(table, column.parent)
    }

    @Test
    fun set_the_parent_on_add_column() {
        val table = Table("mytable")
        table.addColumn("col1", "varchar")
        assertSame(table, table.columns.single().parent)
    }

    @Test
    fun smoke_test_writing_table_code_with_columns() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        val writer = SqlText()
        table.writeCreateStatement(PostgresqlMigrator(tableCreation = CreationStyle.DROP_THEN_CREATE), writer)
        val lines = writer.toString().lines()

        assertTrue("DROP TABLE IF EXISTS public.people CASCADE;" in lines, writer.toString())
        assertTrue("CREATE TABLE public.people (" in lines, writer.toString())
    }

    @Test
    fun write_table_with_if_exists_semantics() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        val writer = SqlText()
        table.writeCreateStatement(PostgresqlMigrator(tableCreation = CreationStyle.CREATE_IF_NOT_EXISTS), writer)

        assertTrue("CREATE TABLE IF NOT EXISTS public.people (" in writer.toString().lines())
    }

    /** Not in Weasel's class: the whole pretty layout, byte for byte, since Marten's DDL is the contract. */
    @Test
    fun pretty_layout_is_weasels() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar(100)").notNull()
        table.addColumn("user", "text")

        val writer = SqlText()
        table.writeCreateStatement(PostgresqlMigrator(), writer)

        assertEquals(
            "CREATE TABLE IF NOT EXISTS public.people (\n" +
                "    id            integer         NOT NULL,\n" +
                "    first_name    varchar(100)    NOT NULL,\n" +
                "    \"user\"        text            NULL,\n" +
                "CONSTRAINT pkey_people_id PRIMARY KEY (id)\n" +
                ");\n",
            writer.toString(),
        )
    }

    /** Not in Weasel's class: the concise layout of `ToBasicCreateTableSql`. */
    @Test
    fun concise_layout_is_weasels() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar").defaultValueByString("x")

        assertEquals(
            "CREATE TABLE IF NOT EXISTS public.people (\n" +
                "id integer NOT NULL,\n" +
                "first_name varchar NULL DEFAULT 'x',\n" +
                "CONSTRAINT pkey_people_id PRIMARY KEY (id)\n" +
                ");\n",
            table.toBasicCreateTableSql(),
        )
        val writer = SqlText()
        table.writeCreateStatement(PostgresqlMigrator(SqlFormatting.CONCISE), writer)
        assertEquals(table.toBasicCreateTableSql(), writer.toString())
    }

    @Test
    fun add_foreign_key_to_table_with_fluent_interface() {
        val states = Table("states")
        states.addColumn("id", "integer").asPrimaryKey()

        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")
        table.addColumn("state_id", "integer").foreignKeyTo(states, "id")

        assertEquals("fkey_people_state_id", table.foreignKeys.single().name.value)
    }

    @Test
    fun add_foreign_key_to__external_table_by_name_with_fluent_interface() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("state_id", "integer").foreignKeyTo("states", "id")

        val fk = table.foreignKeys.single()
        assertEquals("fkey_people_state_id", fk.name.value)
        assertEquals(DbObjectName("public", "states"), fk.linkedTable)
    }

    /** The index's own options (`IndexMethod`) are the index port's; here only the name and column. */
    @Test
    fun add_index_to_table_with_fluent_interface() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("state_id", "integer").addIndex()

        val index = table.indexes.single() as IndexDefinition
        assertEquals("idx_people_state_id", index.name.value)
        assertEquals("state_id", index.columns.single())
    }

    @Test
    fun add_index_to_table_with_fluent_interface_with_customization() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        var configured: IndexDefinition? = null
        table.addColumn("state_id", "integer").addIndex { configured = it }

        val index = table.indexes.single() as IndexDefinition
        assertSame(index, configured)
        assertEquals("idx_people_state_id", index.name.value)
    }

    @Test
    fun default_primary_key_name() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        assertEquals("pkey_people_id", table.primaryKeyName)
    }

    @Test
    fun multi_column_primary_key() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar").asPrimaryKey()
        table.addColumn("last_name", "varchar")
        assertEquals("pkey_people_id_first_name", table.primaryKeyName)
    }

    @Test
    fun override_primary_key_name() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar").asPrimaryKey()

        table.primaryKeyName = "pk_people"
        assertEquals("pk_people", table.primaryKeyName)
    }

    /** Weasel reports the unclipped default; the port reports the name PostgreSQL will actually hold. */
    @Test
    fun a_long_default_primary_key_name_is_clipped_as_postgresql_clips_it() {
        val table = Table("a_table_with_a_rather_long_name_for_this_purpose")
        table.addColumn("first_identifying_column", "integer").asPrimaryKey()
        table.addColumn("second_identifying_column", "integer").asPrimaryKey()

        assertEquals(63, table.primaryKeyName.length)
        assertTrue(table.primaryKeyName.startsWith("pkey_a_table_with_a_rather_long_name_for_this_purpose_first_"))
    }

    @Test
    fun is_primary_key_mechanics() {
        val states = Table("states")
        states.addColumn("id", "integer").asPrimaryKey()
        states.addColumn("abbreviation", "varchar")

        assertTrue(states.columns.first().isPrimaryKey)
        assertFalse(states.columns.last().isPrimaryKey)
    }

    @Test
    fun add_serial_as_default_value() {
        val states = Table("states")
        states.addColumn("id", "integer").asPrimaryKey().serial()
        assertTrue(states.toBasicCreateTableSql().contains("id SERIAL"))
    }

    @Test
    fun add_bigserial_as_default_value() {
        val states = Table("states")
        states.addColumn("id", "integer").asPrimaryKey().bigSerial()
        assertTrue(states.toBasicCreateTableSql().contains("id BIGSERIAL"))
    }

    @Test
    fun add_smallserial_as_default_value() {
        val states = Table("states")
        states.addColumn("id", "integer").asPrimaryKey().smallSerial()
        assertTrue(states.toBasicCreateTableSql().contains("id SMALLSERIAL"))
    }

    /** Not in Weasel's class: a check constraint is written after the key, its name quoted. */
    @Test
    fun check_constraints_follow_the_primary_key() {
        val table = Table("orders")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("quantity", "integer")
        table.addCheckConstraint("ck_orders_qty", "quantity > 0")

        assertTrue(table.toBasicCreateTableSql().contains("CONSTRAINT pkey_orders_id PRIMARY KEY (id),\nCONSTRAINT ck_orders_qty CHECK (quantity > 0)\n);"))
    }

    /** Not in Weasel's class: a foreign key is written after the table as a guarded add (weasel#681). */
    @Test
    fun foreign_keys_are_written_as_guarded_adds_after_the_table() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("state_id", "integer").foreignKeyTo("states", "id")

        assertEquals(
            "CREATE TABLE IF NOT EXISTS public.people (\n" +
                "id integer NOT NULL,\n" +
                "state_id integer NULL,\n" +
                "CONSTRAINT pkey_people_id PRIMARY KEY (id)\n" +
                ");\n" +
                "\n" +
                "DO \$do\$\n" +
                "BEGIN\n" +
                "ALTER TABLE public.people\n" +
                "ADD CONSTRAINT fkey_people_state_id FOREIGN KEY(state_id)\n" +
                "REFERENCES public.states(id);\n" +
                "EXCEPTION\n" +
                "    WHEN duplicate_object THEN NULL;\n" +
                "END\n" +
                "\$do\$;\n",
            table.toBasicCreateTableSql(),
        )
    }

    @Test
    fun deferred_foreign_keys_are_left_out() {
        val table = Table("people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("state_id", "integer").foreignKeyTo("states", "id")

        val writer = SqlText()
        table.writeCreateStatement(PostgresqlMigrator(), writer, setOf("fkey_people_state_id"), true)
        assertFalse(writer.toString().contains("FOREIGN KEY"))
    }

    @Test
    fun drop_statement() {
        val table = Table("Other.people")
        assertEquals("DROP TABLE IF EXISTS \"Other\".people CASCADE;\n",
            SqlText().also { table.writeDropStatement(PostgresqlMigrator(), it) }.toString())
    }

    @Test
    fun all_names_carries_the_table_its_indexes_and_its_foreign_keys() {
        val table = Table("app.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("state_id", "integer").addIndex().foreignKeyTo("states", "id")

        assertEquals(
            listOf("people", "idx_people_state_id", "fkey_people_state_id"),
            table.allNames().map { it.name.value },
        )
        assertTrue(table.allNames().all { it.schema.value == "app" })
    }

    @Test
    fun post_process_widens_a_foreign_key_to_the_linked_primary_key() {
        val parent = Table("tenants.parent")
        parent.addColumn("id", "uuid").asPrimaryKey()
        parent.addColumn("tenant_id", "varchar").asPrimaryKey()

        val child = Table("tenants.child")
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("parent_id", "uuid").foreignKeyTo(parent, "id")
        child.addColumn("tenant_id", "varchar")

        child.postProcess(listOf(parent, child))
        child.postProcess(listOf(parent, child))

        val fk = child.foreignKeys.single()
        assertEquals(listOf("parent_id", "tenant_id"), fk.columnNames)
        assertEquals(listOf("id", "tenant_id"), fk.linkedNames)
    }

    @Test
    fun post_process_refuses_a_link_the_child_cannot_match() {
        val parent = Table("tenants.parent")
        parent.addColumn("id", "uuid").asPrimaryKey()
        parent.addColumn("tenant_id", "varchar").asPrimaryKey()

        val child = Table("tenants.child")
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("parent_id", "uuid").foreignKeyTo(parent, "id")

        assertThrows(InvalidForeignKeyException::class.java) { child.postProcess(listOf(parent, child)) }
    }

    @Test
    fun modify_column_of_an_unknown_column_is_refused() {
        val table = Table("people")
        assertThrows(IllegalArgumentException::class.java) { table.modifyColumn("nope") }
    }

    @Test
    fun ignore_index_refuses_a_defined_index() {
        val table = Table("people")
        table.addColumn("state_id", "integer").addIndex()
        assertThrows(IllegalArgumentException::class.java) { table.ignoreIndex("idx_people_state_id") }

        table.ignoreIndex("idx_people_other")
        assertTrue(table.hasIgnoredIndex("idx_people_other"))
        assertThrows(IllegalArgumentException::class.java) { table.addColumn("other", "integer").addIndex() }
    }

    // -- issue #6: the migration half of Weasel's class

    @Test
    fun schema_migration_uses_create_if_not_exists_for_create_deltas() {
        val table = Table("newschema.new_table")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("name", "varchar")

        val migration = critterstack.weasel.schema.SchemaMigration(
            critterstack.weasel.schema.SimpleSchemaObjectDelta(table, critterstack.weasel.schema.SchemaPatchDifference.CREATE))
        val ddl = critterstack.weasel.SqlText().also {
            migration.writeAllUpdates(it, critterstack.weasel.schema.PostgresqlMigrator(), critterstack.weasel.schema.AutoCreate.CREATE_OR_UPDATE)
        }.toString()

        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS"))
        assertFalse(ddl.contains("DROP TABLE IF EXISTS"))
    }

    @Test
    fun adding_new_schema_does_not_drop_existing_tables_in_other_schemas() {
        val existingTableInPublic = Table("public.existing_table").apply { addColumn("id", "integer").asPrimaryKey(); addColumn("name", "varchar") }
        val existingTableInOtherSchema = Table("otherschema.existing_table").apply { addColumn("id", "integer").asPrimaryKey(); addColumn("data", "varchar") }
        val newTableInNewSchema = Table("newschema.new_table").apply { addColumn("id", "integer").asPrimaryKey(); addColumn("value", "varchar") }

        val migration = critterstack.weasel.schema.SchemaMigration(listOf(
            critterstack.weasel.schema.SimpleSchemaObjectDelta(existingTableInPublic, critterstack.weasel.schema.SchemaPatchDifference.NONE),
            critterstack.weasel.schema.SimpleSchemaObjectDelta(existingTableInOtherSchema, critterstack.weasel.schema.SchemaPatchDifference.NONE),
            critterstack.weasel.schema.SimpleSchemaObjectDelta(newTableInNewSchema, critterstack.weasel.schema.SchemaPatchDifference.CREATE),
        ))
        val ddl = critterstack.weasel.SqlText().also {
            migration.writeAllUpdates(it, critterstack.weasel.schema.PostgresqlMigrator(), critterstack.weasel.schema.AutoCreate.CREATE_OR_UPDATE)
        }.toString()

        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS newschema.new_table"))
        assertFalse(ddl.contains("DROP TABLE IF EXISTS newschema.new_table"))
        assertFalse(ddl.contains("public.existing_table"))
        assertFalse(ddl.contains("otherschema.existing_table"))
    }
}
