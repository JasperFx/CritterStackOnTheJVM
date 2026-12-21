package critterstack.weasel.types

import critterstack.weasel.applyChanges
import critterstack.weasel.dropSchema
import critterstack.weasel.resetSchema
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaMigrationException
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.findDelta
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.schema.toDropSql
import critterstack.weasel.tables.TestSchemas
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException

/** Port of Weasel.Postgresql.Tests `Types/UserDefinedTypeTests` (weasel#453), in the schema `o6_udts`. */
class UserDefinedTypeTests {
    companion object {
        const val SCHEMA = "o6_udts"

        @JvmStatic @AfterAll fun drop() = Db.connect().use { it.dropSchema(SCHEMA) }
    }

    @BeforeEach fun reset() = Db.connect().use { it.resetSchema(SCHEMA) }

    @Test
    fun an_enum_round_trips_and_reports_no_delta() {
        Db.connect().use { c ->
            val type = UserDefinedType.enumType("o6_udts.order_status", "pending", "shipped", "cancelled")
            type.applyChanges(c)
            assertTrue(type.existsInDatabase(c))
            assertEquals(SchemaPatchDifference.NONE, type.findDelta(c).difference)
        }
    }

    @Test
    fun an_enum_does_not_report_permanent_drift() {
        Db.connect().use { c ->
            val type = UserDefinedType.enumType("o6_udts.order_status", "pending", "shipped")
            type.applyChanges(c)
            assertEquals(SchemaPatchDifference.NONE, type.findDelta(c).difference)
            assertEquals(SchemaPatchDifference.NONE, type.findDelta(c).difference)
        }
    }

    @Test
    fun an_enum_is_usable_as_a_column_type() {
        Db.connect().use { c ->
            UserDefinedType.enumType("o6_udts.order_status", "pending", "shipped").applyChanges(c)
            Db.exec("create table o6_udts.orders (id int primary key, status o6_udts.order_status)")
            Db.exec("insert into o6_udts.orders values (1, 'shipped')")
            assertEquals("shipped", TestSchemas.scalarText("select status::text from o6_udts.orders"))
        }
    }

    @Test
    fun changing_an_enum_reports_invalid_rather_than_dropping_it() {
        Db.connect().use { c ->
            UserDefinedType.enumType("o6_udts.order_status", "pending", "shipped").applyChanges(c)
            val changed = UserDefinedType.enumType("o6_udts.order_status", "pending", "shipped", "cancelled")
            assertEquals(SchemaPatchDifference.INVALID, changed.findDelta(c).difference)

            // and CREATE_OR_UPDATE refuses to apply it, naming why
            val e = assertThrows(SchemaMigrationException::class.java) {
                PostgresqlMigrator().applyAll(c, SchemaMigration.determine(c, changed), AutoCreate.CREATE_OR_UPDATE)
            }
            assertTrue(e.message!!.contains("changing a type in place is not supported"), e.message)
        }
    }

    @Test
    fun a_domain_round_trips_and_reports_no_delta() {
        Db.connect().use { c ->
            val type = UserDefinedType.domain("o6_udts.positive_qty", "integer", "VALUE > 0")
            type.applyChanges(c)
            assertTrue(type.existsInDatabase(c))
            assertEquals(SchemaPatchDifference.NONE, type.findDelta(c).difference)
        }
    }

    @Test
    fun a_domain_enforces_its_constraint() {
        Db.connect().use { c ->
            UserDefinedType.domain("o6_udts.positive_qty", "integer", "VALUE > 0").applyChanges(c)
            Db.exec("create table o6_udts.items (id int primary key, qty o6_udts.positive_qty)")
            assertThrows(SQLException::class.java) { Db.exec("insert into o6_udts.items values (1, -5)") }
        }
    }

    @Test
    fun a_composite_round_trips_and_reports_no_delta() {
        Db.connect().use { c ->
            val type = UserDefinedType.composite("o6_udts.address", "street" to "varchar(100)", "postcode" to "varchar(10)")
            type.applyChanges(c)
            assertTrue(type.existsInDatabase(c))
            assertEquals(SchemaPatchDifference.NONE, type.findDelta(c).difference)
        }
    }

    @Test
    fun dropping_the_schema_takes_its_types_with_it() {
        Db.connect().use { c ->
            val type = UserDefinedType.enumType("o6_udts.order_status", "pending")
            type.applyChanges(c)
            c.resetSchema(SCHEMA)
            assertFalse(type.existsInDatabase(c))
        }
    }

    /**
     * Not in Weasel's class: enum labels are values, written as escaped literals. A hostile label stays one label and
     * round-trips without drift; a hostile field name stays one name.
     */
    @Test
    fun labels_are_escaped_literals_and_field_names_are_quoted() {
        val hostile = "x'); drop schema o6_udts cascade; --"
        val type = UserDefinedType.enumType("o6_udts.labels", "it's", "back\\slash", hostile)
        assertEquals(
            "CREATE TYPE o6_udts.labels AS ENUM ('it''s', E'back\\\\slash', 'x''); drop schema o6_udts cascade; --');\n",
            type.toCreateSql(),
        )
        Db.connect().use { c ->
            type.applyChanges(c)
            assertEquals(SchemaPatchDifference.NONE, type.findDelta(c).difference)
            assertEquals(3L, Db.scalarLong("select count(*) from pg_enum e join pg_type t on t.oid = e.enumtypid where t.typname = ?", "labels"))

            val composite = UserDefinedType.composite("o6_udts.Odd", mapOf("Street Name" to "text", "order" to "integer"))
            assertEquals("CREATE TYPE o6_udts.\"Odd\" AS (\"Street Name\" text, \"order\" integer);\n", composite.toCreateSql())
            composite.applyChanges(c)
            assertEquals(SchemaPatchDifference.NONE, composite.findDelta(c).difference)
        }
    }

    /** Not in Weasel's class: a domain's drop is DROP DOMAIN, and no drop cascades. */
    @Test
    fun drop_statements() {
        val sql = UserDefinedType.domain("o6_udts.qty", "integer").toDropSql()
        assertEquals("DROP DOMAIN IF EXISTS o6_udts.qty;\n", sql)
        assertEquals("DROP TYPE IF EXISTS o6_udts.s;\n", UserDefinedType.enumType("o6_udts.s", "a").toDropSql())
    }
}
