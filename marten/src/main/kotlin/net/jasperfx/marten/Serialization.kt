package net.jasperfx.marten

import tools.jackson.databind.JacksonModule

/**
 * How an enum is stored in JSON: Marten's `EnumStorage` (in .NET it lives in Weasel.Core).
 *
 * In both modes the store READS either form, so a store can change the setting and still read what it wrote before,
 * and a dictionary key that is an enum is always its name, as in Marten.
 */
enum class EnumStorage {
    /**
     * The constant's ordinal, as a JSON number: Marten's default. The JVM enum and its .NET twin must declare their
     * members in the same order (a .NET enum with explicit values needs `@JsonValue` on the JVM side).
     */
    AS_INTEGER,

    /**
     * The constant's name in Marten's spelling, as a JSON string: `IN_PROGRESS` is stored as `InProgress`, the name
     * of its .NET twin. A constant that is not written in upper case with underscores keeps its name, with its first
     * letter in upper case.
     */
    AS_STRING,
}

/**
 * How member names are written in JSON: Marten's `Casing` (in .NET it lives in Weasel.Core). Each value stores what
 * Marten stores under the value of the same name, for a JVM type and its .NET twin whose members differ only in the
 * case of their first letter (`taskId` and `TaskId`).
 *
 * A member named with `@JsonProperty("…")` keeps that name under every casing, as `[JsonPropertyName]` does in .NET.
 * Dictionary keys are never changed.
 */
enum class Casing {
    /**
     * Marten's default: the .NET member name as declared, which is the JVM member name with its first letter in upper
     * case. `taskId` is stored as `TaskId`.
     */
    DEFAULT,

    /** `taskId`, by System.Text.Json's camel-case rule (`URLValue` becomes `urlValue`). */
    CAMEL_CASE,

    /** `task_id`, by System.Text.Json's lower snake-case rule (`sha512Hash` becomes `sha512_hash`). */
    SNAKE_CASE,
}

/**
 * The JSON settings of one store: Marten's `UseSystemTextJsonForSerialization(enumStorage, casing)`. Immutable;
 * changed through [StoreOptions.Builder.serialization].
 *
 * JSON is not pluggable. The store builds its own mapper from these settings ([DocumentStore.serializer]) and uses no
 * mapper of the application's: not a Spring `JsonMapper` bean, and no module found on the classpath. There are two
 * settings, and a list of modules for types the application does not own. There is no callback on the mapper.
 */
class SerializationOptions private constructor(b: Builder) {
    /** Integer by default, as in Marten. */
    val enumStorage: EnumStorage = b.enumStorage

    /** [Casing.DEFAULT] by default, as in Marten. */
    val casing: Casing = b.casing

    /** The application's modules, in the order they were added. See [Builder.addModule]. */
    val modules: List<JacksonModule> = java.util.List.copyOf(b.modules)

    internal fun toBuilder(): Builder {
        val builder = Builder().enumStorage(enumStorage).casing(casing)
        modules.forEach { builder.addModule(it) }
        return builder
    }

    override fun toString(): String =
        "SerializationOptions(enumStorage=$enumStorage, casing=$casing, modules=${modules.map { it.moduleName }})"

    class Builder internal constructor() {
        internal var enumStorage: EnumStorage = EnumStorage.AS_INTEGER
        internal var casing: Casing = Casing.DEFAULT
        internal val modules: MutableList<JacksonModule> = ArrayList()

        fun enumStorage(value: EnumStorage): Builder { enumStorage = value; return this }

        fun casing(value: Casing): Builder { casing = value; return this }

        /**
         * A Jackson module for a type the application does not own (a money type, a geometry type), so that it can
         * say how that type is written and read.
         *
         * **A module must not change how members or enums are named**, and must not replace the store's forms for
         * numbers, dates, times and durations: those are what a .NET Marten store reads and what queries are written
         * against. Jackson gives a module no way to replace the naming strategy, but a module can still rename
         * through an annotation introspector, a mix-in or a serializer modifier. Nothing can check that for every
         * module, so the check is the application's own round trip against its stored data. A module is registered
         * after the store's own, so its serializer for a type the store also handles wins: do not add one.
         */
        fun addModule(module: JacksonModule): Builder { modules += module; return this }

        internal fun build(): SerializationOptions = SerializationOptions(this)
    }
}
