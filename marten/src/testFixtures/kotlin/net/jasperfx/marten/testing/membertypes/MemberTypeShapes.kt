package net.jasperfx.marten.testing.membertypes

import net.jasperfx.marten.Casing
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.testing.NoDatabase
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * The serializer settings the member-type matrix is checked under (#31), by the name of the interop console's shape
 * (interop/dotnet/MartenInterop/Shapes.cs), and what Marten 10 wrote for the matrix under each: the console's
 * `serialize-matrix` answers, kept under `marten-10-json/` so that the shape of the JVM's JSON is checked where there
 * is no .NET SDK. The interop harness checks that the kept answers are what the console answers today.
 */
object MemberTypeShapes {
    const val DEFAULT: String = "json-default"
    const val STRING_ENUMS: String = "json-string-enums"
    const val CAMEL: String = "json-camel"
    const val SNAKE_STRING_ENUMS: String = "json-snake-string-enums"

    @JvmField val all: List<String> = listOf(DEFAULT, STRING_ENUMS, CAMEL, SNAKE_STRING_ENUMS)

    @JvmStatic fun enumStorage(shape: String): EnumStorage = when (shape) {
        DEFAULT, CAMEL -> EnumStorage.AS_INTEGER
        STRING_ENUMS, SNAKE_STRING_ENUMS -> EnumStorage.AS_STRING
        else -> error("no such shape: $shape")
    }

    @JvmStatic fun casing(shape: String): Casing = when (shape) {
        DEFAULT, STRING_ENUMS -> Casing.DEFAULT
        CAMEL -> Casing.CAMEL_CASE
        SNAKE_STRING_ENUMS -> Casing.SNAKE_CASE
        else -> error("no such shape: $shape")
    }

    /** The shape's settings on a store's builder. */
    @JvmStatic fun configure(shape: String, builder: StoreOptions.Builder): StoreOptions.Builder =
        builder.serialization { it.enumStorage(enumStorage(shape)).casing(casing(shape)) }

    /** The serializer of a store with the shape's settings. The store has no database and opens no connection. */
    @JvmStatic fun serializer(shape: String): StoreSerializer =
        DocumentStore.forOptions(configure(shape, StoreOptions.builder(NoDatabase)).build()).use { it.serializer }

    /** The kept `serialize-matrix` answer for [shape]: `event` and `document` hold the JSON text Marten wrote. */
    @JvmStatic fun kept(shape: String): JsonNode = resource("$shape.json")

    /** The kept `naming` answer: what System.Text.Json's camel-case and snake-case policies make of each name. */
    @JvmStatic fun keptNaming(): JsonNode = resource("naming.json")

    private fun resource(name: String): JsonNode {
        val stream = checkNotNull(MemberTypeShapes::class.java.getResourceAsStream("/marten-10-json/$name")) { "no kept answer $name" }
        return stream.use { JsonMapper.shared().readTree(it) }
    }
}
