package net.jasperfx.weasel

import net.jasperfx.weasel.schema.SchemaUtils
import net.jasperfx.weasel.schema.toTempCopyTable
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Core.Tests `DbObjectNameTests`; Weasel's `Parse(provider, …)` is [SchemaUtils.parseObjectName]. */
class DbObjectNameTests {
    @Test
    fun default_schema_name_is_public() {
        assertEquals("public", DbObjectName("public", "foo").schema.value)
    }

    @Test
    fun qualified_name() {
        assertEquals("public.foo", DbObjectName("public", "foo").qualifiedName)
    }

    @Test
    fun to_string_is_qualified_name() {
        assertEquals("public.foo", DbObjectName("public", "foo").toString())
    }

    @Test
    fun to_temp_copy_table_appends__temp() {
        assertEquals("public.foo_temp", DbObjectName("public", "foo").toTempCopyTable().qualifiedName)
    }

    @Test
    fun parse_qualified_name_with_schema() {
        val name = SchemaUtils.parseObjectName("other.foo")
        assertEquals("other", name.schema.value)
        assertEquals("foo", name.name.value)
    }

    @Test
    fun parse_qualified_name_without_schema() {
        val name = SchemaUtils.parseObjectName("foo", "stub")
        assertEquals("stub", name.schema.value)
        assertEquals("foo", name.name.value)
    }
}
