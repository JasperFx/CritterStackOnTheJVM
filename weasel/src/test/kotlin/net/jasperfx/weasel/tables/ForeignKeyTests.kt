package net.jasperfx.weasel.tables

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.CascadeAction
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Port of Weasel.Postgresql.Tests `Tables/ForeignKeyTests`. */
class ForeignKeyTests {
    private fun stateKey(configure: ForeignKey.() -> Unit = {}): ForeignKey = ForeignKey("fk_state").apply {
        linkedTable = DbObjectName("public", "states")
        columnNames = listOf("state_id")
        linkedNames = listOf("id")
        configure()
    }

    @Test
    fun write_fk_ddl() {
        val ddl = stateKey().toDDL(Table("people"))
        assertFalse(ddl.contains("ON DELETE"))
        assertFalse(ddl.contains("ON UPDATE"))
        assertTrue(ddl.contains("ALTER TABLE public.people"))
        assertTrue(ddl.contains("ADD CONSTRAINT fk_state FOREIGN KEY(state_id)"))
        assertTrue(ddl.contains("REFERENCES public.states(id)"))
    }

    @Test
    fun write_fk_ddl_with_rawDBObjectName() {
        val table = Table("people")
        table.addColumn("state_id", "integer").foreignKeyTo(DbObjectName("public", "states"), "id", "fk_state")

        val ddl = table.foreignKeys.single().toDDL(table)
        assertFalse(ddl.contains("ON DELETE"))
        assertFalse(ddl.contains("ON UPDATE"))
        assertTrue(ddl.contains("ALTER TABLE public.people"))
        assertTrue(ddl.contains("ADD CONSTRAINT fk_state FOREIGN KEY(state_id)"))
        assertTrue(ddl.contains("REFERENCES public.states(id)"))
    }

    /** `PostgresqlObjectName` and `DbObjectName` are one type in the port; this is the by-name overload. */
    @Test
    fun write_fk_ddl_with_PostgresqlObjectName() {
        val table = Table("people")
        table.addColumn("state_id", "integer").foreignKeyTo("public.states", "id", "fk_state")

        val ddl = table.foreignKeys.single().toDDL(table)
        assertTrue(ddl.contains("ADD CONSTRAINT fk_state FOREIGN KEY(state_id)"))
        assertTrue(ddl.contains("REFERENCES public.states(id)"))
    }

    @Test
    fun write_fk_ddl_with_on_delete() {
        val ddl = stateKey { onDelete = CascadeAction.RESTRICT }.toDDL(Table("people"))
        assertTrue(ddl.contains("ON DELETE RESTRICT"))
        assertFalse(ddl.contains("ON UPDATE"))
    }

    @Test
    fun write_fk_ddl_with_on_update() {
        val ddl = stateKey { onUpdate = CascadeAction.CASCADE }.toDDL(Table("people"))
        assertFalse(ddl.contains("ON DELETE"))
        assertTrue(ddl.contains("ON UPDATE CASCADE"))
    }

    @Test
    fun write_fk_ddl_with_multiple_columns() {
        val fk = stateKey {
            columnNames = listOf("state_id", "tenant_id")
            linkedNames = listOf("id", "tenant_id")
        }
        val ddl = fk.toDDL(Table("people"))
        assertTrue(ddl.contains("ALTER TABLE public.people"))
        assertTrue(ddl.contains("ADD CONSTRAINT fk_state FOREIGN KEY(state_id, tenant_id)"))
        assertTrue(ddl.contains("REFERENCES public.states(id, tenant_id)"))
    }

    /** Not in Weasel's class: Weasel's exact layout, each cascade clause straight after the parenthesis. */
    @Test
    fun cascade_layout_is_weasels() {
        val ddl = stateKey { onDelete = CascadeAction.CASCADE; onUpdate = CascadeAction.SET_NULL }.toDDL(Table("people"))
        assertEquals(
            "ALTER TABLE public.people\n" +
                "ADD CONSTRAINT fk_state FOREIGN KEY(state_id)\n" +
                "REFERENCES public.states(id)ON DELETE CASCADE\n" +
                "ON UPDATE SET NULL\n" +
                ";\n",
            ddl,
        )
    }

    @Test
    fun drop_statement() {
        val fk = ForeignKey("FK_Posts")
        assertEquals("ALTER TABLE public.people DROP CONSTRAINT IF EXISTS \"FK_Posts\";\n",
            SqlText().also { fk.writeDropStatement(Table("people"), it) }.toString())
    }

    @ParameterizedTest
    @CsvSource(
        "'FOREIGN KEY (state_id) REFERENCES states(id)', NO_ACTION, NO_ACTION",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE CASCADE', CASCADE, NO_ACTION",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON UPDATE CASCADE', NO_ACTION, CASCADE",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE CASCADE ON UPDATE CASCADE', CASCADE, CASCADE",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE CASCADE ON UPDATE RESTRICT', CASCADE, RESTRICT",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE CASCADE ON UPDATE SET NULL', CASCADE, SET_NULL",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE CASCADE ON UPDATE SET DEFAULT', CASCADE, SET_DEFAULT",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE RESTRICT', RESTRICT, NO_ACTION",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE SET DEFAULT', SET_DEFAULT, NO_ACTION",
        "'FOREIGN KEY (state_id) REFERENCES states(id) ON DELETE SET NULL', SET_NULL, NO_ACTION",
    )
    fun read_on_delete_and_on_update(definition: String, onDelete: CascadeAction, onUpdate: CascadeAction) {
        val fk = ForeignKey("fk_people_state_id")
        fk.parse(definition)
        assertEquals(onDelete, fk.onDelete)
        assertEquals(onUpdate, fk.onUpdate)
    }

    @Test
    fun parse_single_column_fk_definition() {
        val fk = ForeignKey("fk_people_state_id")
        fk.parse("FOREIGN KEY (state_id) REFERENCES states(id)")

        assertEquals("state_id", fk.columnNames.single())
        assertEquals("id", fk.linkedNames.single())
        assertEquals(DbObjectName("public", "states"), fk.linkedTable)
    }

    @Test
    fun parse_multiple_column_fk_definition() {
        val fk = ForeignKey("fk_people_state_id")
        fk.parse("FOREIGN KEY (state_id, tenant_id) REFERENCES states(id, tenant_id)")

        assertEquals(listOf("state_id", "tenant_id"), fk.columnNames)
        assertEquals(listOf("id", "tenant_id"), fk.linkedNames)
        assertEquals(DbObjectName("public", "states"), fk.linkedTable)
    }

    @Test
    fun parse_single_column_fk_definition_with_schema_set_explicitly() {
        val fk = ForeignKey("fk_people_state_id")
        fk.parse("FOREIGN KEY (state_id) REFERENCES states(id)", "test")

        assertEquals("state_id", fk.columnNames.single())
        assertEquals("id", fk.linkedNames.single())
        assertEquals(DbObjectName("test", "states"), fk.linkedTable)
    }

    /** Not in Weasel's class: `pg_get_constraintdef` quotes case-sensitive names; the model holds them bare. */
    @Test
    fun parse_strips_catalog_quoting() {
        val fk = ForeignKey("FK_Posts_Blogs_BlogId")
        fk.parse("FOREIGN KEY (\"BlogId\") REFERENCES \"Blogs\"(\"Id\") ON DELETE CASCADE")

        assertEquals(listOf("BlogId"), fk.columnNames)
        assertEquals(listOf("Id"), fk.linkedNames)
        assertEquals(DbObjectName("public", "Blogs"), fk.linkedTable)
        assertEquals(CascadeAction.CASCADE, fk.onDelete)
    }
}
