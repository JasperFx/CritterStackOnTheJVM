package critterstack.weasel.views

import critterstack.weasel.applyChanges
import critterstack.weasel.create
import critterstack.weasel.drop
import critterstack.weasel.dropSchema
import critterstack.weasel.resetSchema
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.findDelta
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `Views/creating_views_in_database`, in the schema `o6_views`. */
class creating_views_in_database {
    companion object {
        const val SCHEMA = "o6_views"

        @JvmStatic @AfterAll fun drop() = Db.connect().use { it.dropSchema(SCHEMA) }
    }

    @BeforeEach fun reset() = Db.connect().use { it.resetSchema(SCHEMA) }

    @Test
    fun create_view_in_the_database() = Db.connect().use { c ->
        val view = View("o6_views.people_view", "SELECT 1 AS id")
        view.create(c)
        assertTrue(view.existsInDatabase(c))
        c.createStatement().use { it.execute("SELECT * FROM o6_views.people_view") }
        Unit
    }

    @Test
    fun create_then_drop() = Db.connect().use { c ->
        val view = View("o6_views.people_view", "SELECT 1 AS id")
        view.create(c)
        view.drop(c)
        assertFalse(view.existsInDatabase(c))
    }

    @Test
    fun after_creating_view_no_pending_changes() = Db.connect().use { c ->
        val view = View("o6_views.people_view", "SELECT 1 AS id")
        view.create(c)
        assertEquals(SchemaPatchDifference.NONE, view.findDelta(c).difference)
    }

    /** Not in Weasel's class: a missing view is CREATE (Weasel: UPDATE), so CREATE_ONLY may create it. */
    @Test
    fun a_missing_view_is_created_under_create_only() = Db.connect().use { c ->
        val view = View("o6_views.people_view", "SELECT 1 AS id")
        val migration = SchemaMigration.determine(c, view)
        assertEquals(SchemaPatchDifference.CREATE, migration.difference)
        PostgresqlMigrator().applyAll(c, migration, AutoCreate.CREATE_ONLY)
        assertTrue(view.existsInDatabase(c))
    }

    /** Not in Weasel's class: a changed body is UPDATE, and applying it replaces the view. */
    @Test
    fun a_changed_view_is_replaced() = Db.connect().use { c ->
        View("o6_views.people_view", "SELECT 1 AS id").create(c)
        val changed = View("o6_views.people_view", "SELECT 2 AS id, 3 AS other")
        assertEquals(SchemaPatchDifference.UPDATE, changed.findDelta(c).difference)
        changed.applyChanges(c)
        assertEquals(SchemaPatchDifference.NONE, changed.findDelta(c).difference)
        assertEquals(2L, Db.scalarLong("select id from o6_views.people_view"))
    }

    /** Not in Weasel's class: a materialized view is read back by relkind `m`, a plain view's name does not match it. */
    @Test
    fun a_materialized_view_round_trips() = Db.connect().use { c ->
        val view = MaterializedView("o6_views.totals", "SELECT 1 AS id")
        assertEquals(SchemaPatchDifference.CREATE, view.findDelta(c).difference)
        view.applyChanges(c)
        assertTrue(view.existsInDatabase(c))
        assertEquals(SchemaPatchDifference.NONE, view.findDelta(c).difference)
        assertFalse(View("o6_views.totals", "SELECT 1 AS id").existsInDatabase(c))
    }
}
