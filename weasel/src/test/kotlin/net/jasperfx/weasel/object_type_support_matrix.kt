package net.jasperfx.weasel

import net.jasperfx.weasel.schema.SchemaObject
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.lang.reflect.Modifier
import java.util.jar.JarFile

/**
 * Port of Weasel.Core.Tests `object_type_support_matrix` (weasel#454), the PostgreSQL rows: every object type the
 * matrix (`docs/weasel/port-notes-6-objects-lowlevel.md`) claims exists as a [SchemaObject], and every concrete
 * [SchemaObject] in the weasel module is in the matrix or named as infrastructure. The SQL Server, Oracle, MySQL,
 * SQLite and Firebird rows have no JVM counterpart. When you add an object type: add it to [SUPPORTED_ROWS] and to
 * the matrix in the notes.
 */
class object_type_support_matrix {
    companion object {
        /** Every supported object type: (provider, object type, the class's name). */
        private val SUPPORTED_ROWS = listOf(
            Triple("Postgresql", "Table", "net.jasperfx.weasel.tables.Table"),
            Triple("Postgresql", "Sequence", "net.jasperfx.weasel.Sequence"),
            Triple("Postgresql", "View", "net.jasperfx.weasel.views.View"),
            Triple("Postgresql", "MaterializedView", "net.jasperfx.weasel.views.MaterializedView"),
            Triple("Postgresql", "Function", "net.jasperfx.weasel.functions.Function"),
            Triple("Postgresql", "Extension", "net.jasperfx.weasel.Extension"),
            Triple("Postgresql", "Trigger", "net.jasperfx.weasel.triggers.Trigger"),
            Triple("Postgresql", "StoredProcedure", "net.jasperfx.weasel.procedures.StoredProcedure"),
            Triple("Postgresql", "UserDefinedType", "net.jasperfx.weasel.types.UserDefinedType"),
        )

        /** Implementations that are not user-facing object types, exempt by name. */
        private val INFRASTRUCTURE = setOf(
            "net.jasperfx.weasel.functions.UpsertFunction",
            "net.jasperfx.weasel.schema.SchemaExistenceCheck",
        )

        @JvmStatic fun supported() = SUPPORTED_ROWS.map { Arguments.of(it.first, it.second, it.third) }
    }

    @ParameterizedTest
    @MethodSource("supported")
    fun a_supported_object_type_really_is_a_schema_object(provider: String, objectType: String, typeName: String) {
        val type = runCatching { Class.forName(typeName) }.getOrNull()
        assertNotNull(type, "The matrix claims $provider supports $objectType, but $typeName does not exist")
        assertTrue(SchemaObject::class.java.isAssignableFrom(type!!), "$typeName exists but is not a SchemaObject, so $provider cannot migrate a $objectType")
    }

    @ParameterizedTest
    @ValueSource(strings = ["Postgresql"])
    fun no_object_type_is_missing_from_the_matrix(provider: String) {
        val documented = SUPPORTED_ROWS.filter { it.first == provider }.map { it.third }.toSet()
        val found = classNamesOfTheWeaselModule().asSequence()
            .mapNotNull { runCatching { Class.forName(it, false, SchemaObject::class.java.classLoader) }.getOrNull() }
            .filter { SchemaObject::class.java.isAssignableFrom(it) }
            .filter { !it.isInterface && !Modifier.isAbstract(it.modifiers) && Modifier.isPublic(it.modifiers) }
            .filter { !it.isAnonymousClass && !it.isLocalClass && !it.isSynthetic }
            .map { it.name }
            .toList()
        // the scan itself works: it sees every documented type
        assertTrue(found.containsAll(documented), "the class scan missed " + (documented - found.toSet()))

        val actual = found.filter { it !in documented && it !in INFRASTRUCTURE }

        assertTrue(actual.isEmpty(), "$provider has schema object types the matrix does not mention: " + actual.joinToString(", "))
    }

    /** Every class in the weasel module's main output: a classes directory, or the jar Gradle puts on the test path. */
    private fun classNamesOfTheWeaselModule(): List<String> {
        val root = File(SchemaObject::class.java.protectionDomain.codeSource.location.toURI())
        val paths = if (root.isDirectory) {
            root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        } else {
            JarFile(root).use { jar -> jar.entries().asSequence().map { it.name }.toList() }
        }
        return paths.filter { it.endsWith(".class") }.map { it.removeSuffix(".class").replace('/', '.') }
    }
}
