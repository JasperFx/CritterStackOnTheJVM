package net.jasperfx.weasel

import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.schema.toDropSql
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `ExtensionTests`. Weasel's test drops and creates `pgcrypto`; an extension is
 * database-wide and the drop cascades, so this one uses `tablefunc`, which nothing else in the repository installs.
 */
class ExtensionTests {
    @Test
    fun can_create_extension() {
        Db.connect().use { c ->
            val extension = Extension("tablefunc")
            extension.drop(c)

            assertEquals(SchemaPatchDifference.CREATE, SchemaMigration.determine(c, extension).difference)

            extension.create(c)
            assertEquals(SchemaPatchDifference.NONE, SchemaMigration.determine(c, extension).difference)

            extension.drop(c)
        }
    }

    /** Not in Weasel's class: the name is trimmed and lower-cased, and written as an identifier. */
    @Test
    fun the_name_is_normalized_and_quoted() {
        val extension = Extension("  TableFunc ")
        assertEquals("tablefunc", extension.extensionName)
        assertEquals("public.tablefunc", extension.identifier.qualifiedName)
        assertEquals("CREATE EXTENSION IF NOT EXISTS tablefunc;\n", extension.toCreateSql())
        assertEquals("DROP EXTENSION IF EXISTS tablefunc CASCADE;\n", extension.toDropSql())
        assertEquals("CREATE EXTENSION IF NOT EXISTS \"uuid-ossp\";\n", Extension("uuid-ossp").toCreateSql())
    }
}
