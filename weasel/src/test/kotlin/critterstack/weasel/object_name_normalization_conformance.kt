package critterstack.weasel

import critterstack.weasel.schema.SchemaUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Core.Tests `object_name_normalization_conformance`, the PostgreSQL row (weasel#499, weasel#501). */
class object_name_normalization_conformance {
    private val namesACallerWouldDelimit = listOf("MixedCase", "order date", "Table", "order-date", "2ndPlace")

    @Test
    fun a_name_that_arrives_delimited_is_held_as_the_catalog_reports_it() {
        for (name in namesACallerWouldDelimit) {
            val delimited = Identifier.of(name).sql
            if (!SchemaUtils.isDelimited(delimited)) continue

            val parsed = SchemaUtils.objectName(delimited, delimited)
            assertFalse(SchemaUtils.isDelimited(parsed.schema.value), name)
            assertFalse(SchemaUtils.isDelimited(parsed.name.value), name)
            assertEquals(name, parsed.schema.value)
            assertEquals(name, parsed.name.value)
        }
    }

    @Test
    fun normalizing_does_not_change_which_object_the_ddl_names() {
        for (name in namesACallerWouldDelimit) {
            val delimited = Identifier.of(name).sql
            if (!SchemaUtils.isDelimited(delimited)) continue
            assertEquals(delimited, SchemaUtils.objectName(delimited, delimited).schema.sql)
        }
    }

    @Test
    fun a_bare_name_is_untouched() {
        for (name in listOf("orders", "_internal", "things")) {
            val parsed = SchemaUtils.objectName(name, name)
            assertEquals(name, parsed.schema.value)
            assertEquals(name, parsed.name.value)
        }
    }

    @Test
    fun a_dot_inside_a_delimited_identifier_is_not_a_separator() {
        val parsed = SchemaUtils.parseObjectName("\"my.schema\".\"my.table\"")
        assertEquals("my.schema", parsed.schema.value)
        assertEquals("my.table", parsed.name.value)
    }

    @Test
    fun an_ordinary_qualified_name_still_splits_on_the_dot() {
        val parsed = SchemaUtils.parseObjectName("things.orders")
        assertEquals("things", parsed.schema.value)
        assertEquals("orders", parsed.name.value)
    }

    @Test
    fun a_bare_name_takes_the_default_schema() {
        val parsed = SchemaUtils.parseObjectName("orders")
        assertEquals("orders", parsed.name.value)
        assertEquals("public", parsed.schema.value)
    }

    @Test
    fun a_name_carrying_ddl_is_not_treated_as_delimited() {
        for (injection in listOf("[ix] ON t(id); DROP TABLE victim; --]", "\"ix\" ON t(id); DROP TABLE victim; --\"", "`ix` ON t(id); DROP TABLE victim; --`")) {
            assertEquals(injection, SchemaUtils.objectName(injection, injection).name.value)
        }
    }

    /** Not in Weasel's class: three parts is not a schema-qualified name. */
    @Test
    fun three_parts_are_refused() {
        assertThrows(IllegalArgumentException::class.java) { SchemaUtils.parseObjectName("db.schema.table") }
    }
}
