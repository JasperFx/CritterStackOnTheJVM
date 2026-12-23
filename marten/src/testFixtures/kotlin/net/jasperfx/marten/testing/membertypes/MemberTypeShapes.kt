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
 * The pairs of serializer settings the member-type matrix is checked under (#31): a JVM store's settings and the
 * .NET store's settings that give the same names. A pair is named for its JVM side; [dotnetShape] is the interop
 * console's shape (interop/dotnet/MartenInterop/Shapes.cs) for its .NET side.
 *
 * | Pair | JVM store | .NET store |
 * |---|---|---|
 * | [DEFAULT] | the defaults: names as declared, enums as integers | `Casing.CamelCase` |
 * | [DEFAULT_STRING_ENUMS] | `AS_STRING` | `EnumStorage.AsString`, `Casing.CamelCase` |
 * | [CAMEL] | `CAMEL_CASE` | `Casing.CamelCase` |
 * | [SNAKE_STRING_ENUMS] | `AS_STRING`, `SNAKE_CASE` | `EnumStorage.AsString`, `Casing.SnakeCase` |
 *
 * No pair has a .NET store on its default casing (`TaskId`): no JVM setting stores those names, and the fixture's
 * members are not annotated one by one. The interop harness's smaller fixtures are (`@JsonProperty("TaskId")`), and
 * `DotnetWritesJvmReadsTests` and `JvmWritesDotnetReadsTests` run them against a default .NET store.
 *
 * What Marten 10 wrote for the matrix under each .NET shape is kept under `marten-10-json/` (the console's
 * `serialize-matrix` answers), so that the shape of the JVM's JSON is checked where there is no .NET SDK. The interop
 * harness checks that the kept answers are what the console answers today.
 */
object MemberTypeShapes {
    const val DEFAULT: String = "jvm-default"
    const val DEFAULT_STRING_ENUMS: String = "jvm-default-string-enums"
    const val CAMEL: String = "jvm-camel"
    const val SNAKE_STRING_ENUMS: String = "jvm-snake-string-enums"

    @JvmField val all: List<String> = listOf(DEFAULT, DEFAULT_STRING_ENUMS, CAMEL, SNAKE_STRING_ENUMS)

    /** The JVM store's enum storage in the pair. */
    @JvmStatic fun enumStorage(pair: String): EnumStorage = when (pair) {
        DEFAULT, CAMEL -> EnumStorage.AS_INTEGER
        DEFAULT_STRING_ENUMS, SNAKE_STRING_ENUMS -> EnumStorage.AS_STRING
        else -> error("no such pair: $pair")
    }

    /** The JVM store's casing in the pair. */
    @JvmStatic fun casing(pair: String): Casing = when (pair) {
        DEFAULT, DEFAULT_STRING_ENUMS -> Casing.DEFAULT
        CAMEL -> Casing.CAMEL_CASE
        SNAKE_STRING_ENUMS -> Casing.SNAKE_CASE
        else -> error("no such pair: $pair")
    }

    /** The console's shape for the pair's .NET store. */
    @JvmStatic fun dotnetShape(pair: String): String = when (pair) {
        DEFAULT, CAMEL -> "json-camel"
        DEFAULT_STRING_ENUMS -> "json-camel-string-enums"
        SNAKE_STRING_ENUMS -> "json-snake-string-enums"
        else -> error("no such pair: $pair")
    }

    /** The .NET store's settings in the pair, as Marten names them: `EnumStorage` and `Casing`. */
    @JvmStatic fun dotnetSettings(pair: String): Pair<String, String> = when (pair) {
        DEFAULT, CAMEL -> "AsInteger" to "CamelCase"
        DEFAULT_STRING_ENUMS -> "AsString" to "CamelCase"
        SNAKE_STRING_ENUMS -> "AsString" to "SnakeCase"
        else -> error("no such pair: $pair")
    }

    /** The pair's JVM settings on a store's builder. */
    @JvmStatic fun configure(pair: String, builder: StoreOptions.Builder): StoreOptions.Builder =
        builder.serialization { it.enumStorage(enumStorage(pair)).casing(casing(pair)) }

    /** The serializer of a JVM store with the pair's settings. The store has no database and opens no connection. */
    @JvmStatic fun serializer(pair: String): StoreSerializer =
        DocumentStore.forOptions(configure(pair, StoreOptions.builder(NoDatabase)).build()).use { it.serializer }

    /** The kept `serialize-matrix` answer of the pair's .NET store: `event` and `document` hold the JSON text Marten wrote. */
    @JvmStatic fun kept(pair: String): JsonNode = resource("${dotnetShape(pair)}.json")

    /** The kept `naming` answer: what System.Text.Json's camel-case and snake-case policies make of each name. */
    @JvmStatic fun keptNaming(): JsonNode = resource("naming.json")

    private fun resource(name: String): JsonNode {
        val stream = checkNotNull(MemberTypeShapes::class.java.getResourceAsStream("/marten-10-json/$name")) { "no kept answer $name" }
        return stream.use { JsonMapper.shared().readTree(it) }
    }
}
