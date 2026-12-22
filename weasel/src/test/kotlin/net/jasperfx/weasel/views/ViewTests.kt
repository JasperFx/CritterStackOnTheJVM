package net.jasperfx.weasel.views

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.toCreateSql
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Views/ViewTests`. */
class ViewTests {
    @Test
    fun move_to_different_schema() {
        val view = View("myview", "SELECT 1 AS id")
        view.moveToSchema("other")
        assertEquals("other", view.identifier.schema.value)
    }

    @Test
    fun build_view_by_name_only_puts_it_in_public() {
        val view = View("myview", "SELECT 1 AS id")
        assertEquals("public", view.identifier.schema.value)
        assertEquals("myview", view.identifier.name.value)
    }

    @Test
    fun smoke_test_writing_view_code() {
        val view = View("people_view", "SELECT 1 AS id")
        val lines = view.toCreateSql(PostgresqlMigrator()).lines()
        assertTrue(lines.contains("DROP VIEW IF EXISTS public.people_view;"), lines.toString())
        assertTrue(lines.contains("CREATE VIEW public.people_view AS SELECT 1 AS id;"), lines.toString())
    }

    /** Not in Weasel's class: a materialized view, with and without an access method. */
    @Test
    fun materialized_view_ddl() {
        val view = MaterializedView(DbObjectName("Reports", "totals"), "SELECT 1 AS id")
        assertEquals(
            "DROP MATERIALIZED VIEW IF EXISTS \"Reports\".totals;\nCREATE MATERIALIZED VIEW \"Reports\".totals AS SELECT 1 AS id;\n",
            view.toBasicCreateViewSql(),
        )
        view.useAccessMethod("heap")
        assertTrue(view.toBasicCreateViewSql().contains("CREATE MATERIALIZED VIEW \"Reports\".totals USING heap AS SELECT 1 AS id;"))
    }

    /** Not in Weasel's class: a delimited name is held bare, and the moved schema is unquoted too. */
    @Test
    fun delimited_names_are_held_bare() {
        val view = View("\"My Schema\".\"People\"", "SELECT 1 AS id")
        assertEquals(DbObjectName("My Schema", "People"), view.identifier)
        view.moveToSchema("\"Other One\"")
        assertEquals("\"Other One\".\"People\"", view.identifier.sql)
    }
}
