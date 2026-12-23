package net.jasperfx.marten.json

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonValue
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.SerializationOptions
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamWriteFeature
import tools.jackson.core.TokenStreamFactory
import tools.jackson.core.Version
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.json.JsonReadFeature
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.core.util.JsonGeneratorDecorator
import tools.jackson.core.util.JsonGeneratorDelegate
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.Locale
import java.util.TimeZone

/**
 * The store's one Jackson configuration (#31, docs/marten/JSON.md). Every feature the stored form depends on is set
 * here, on or off, whatever its default is in the Jackson version on the classpath: an application's dependency
 * management (Spring Boot's) picks that version, and a changed default must not change what the store writes.
 *
 * No module is discovered from the classpath (`findAndAddModules` is never called): the modules are Jackson's Kotlin
 * module, the store's own, and the ones the application named in its `StoreOptions`.
 */
internal object StoreMapper {
    /** The name of the store's own module, as Jackson reports it. */
    const val MODULE_NAME: String = "net.jasperfx.marten.json"

    fun build(options: SerializationOptions): JsonMapper {
        val factory = JsonFactory.builder()
            // What the store reads is what a store wrote, not a request from outside, and the store must read whatever
            // it can write: no limit on the length of a string, a number or a name (Jackson's defaults would refuse
            // a 20 MB string, a BigInteger of 1,001 digits and a 50,001-character dictionary key)
            .streamReadConstraints(
                StreamReadConstraints.builder()
                    .maxStringLength(Int.MAX_VALUE)
                    .maxNumberLength(Int.MAX_VALUE)
                    .maxNameLength(Int.MAX_VALUE)
                    .build(),
            )
            .addDecorator(DotNetNumberDecorator())
            .build()

        val builder = JsonMapper.builder(factory)
            // --- names -------------------------------------------------------------------------------------------
            .propertyNamingStrategy(MartenNaming.strategyFor(options.casing))
            // enum names: the store's module names them (EnumNames below), not a mapper-wide strategy, which would
            // also take over an enum that declares its own values with @JsonValue
            // @JsonProperty("name") wins over the casing, as [JsonPropertyName] does
            .disable(MapperFeature.ALLOW_EXPLICIT_PROPERTY_RENAMING)
            // System.Text.Json matches member names exactly; so does a query against the stored JSON
            .disable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
            // an enum stored by name is read in any letter case, as JsonStringEnumConverter reads it
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            // members in declaration order; jsonb reorders them anyway
            .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            // --- what is written -----------------------------------------------------------------------------------
            // nulls are written, as System.Text.Json's DefaultIgnoreCondition.Never
            .changeDefaultPropertyInclusion { JsonInclude.Value.construct(JsonInclude.Include.ALWAYS, JsonInclude.Include.ALWAYS) }
            // an event with no members is {}
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .disable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.WRITE_CHAR_ARRAYS_AS_JSON_ARRAYS)
            .disable(SerializationFeature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED)
            .disable(SerializationFeature.WRAP_ROOT_VALUE)
            // a decimal keeps its scale and never takes an exponent: 12.50, 0.000
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .disable(JsonWriteFeature.WRITE_NUMBERS_AS_STRINGS)
            .disable(JsonWriteFeature.ESCAPE_NON_ASCII)
            // --- enums ---------------------------------------------------------------------------------------------
            .configure(EnumFeature.WRITE_ENUMS_USING_INDEX, options.enumStorage == EnumStorage.AS_INTEGER)
            // a dictionary key is the enum's name in both modes, as in Marten
            .disable(EnumFeature.WRITE_ENUM_KEYS_USING_INDEX)
            .disable(EnumFeature.READ_ENUM_KEYS_USING_INDEX)
            // the name, never toString()
            .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
            .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)
            .disable(EnumFeature.WRITE_ENUMS_TO_LOWERCASE)
            // either stored form is read in either mode
            .disable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
            .disable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
            // --- dates and times: text, never numbers; the store's module has the exact forms -----------------------
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .disable(DateTimeFeature.WRITE_DATE_KEYS_AS_TIMESTAMPS)
            .disable(DateTimeFeature.WRITE_DATES_WITH_ZONE_ID)
            .disable(DateTimeFeature.WRITE_DATES_WITH_CONTEXT_TIME_ZONE)
            .disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
            .disable(DateTimeFeature.TRUNCATE_TO_MSECS_ON_WRITE)
            .disable(DateTimeFeature.TRUNCATE_TO_MSECS_ON_READ)
            .defaultTimeZone(TimeZone.getTimeZone("UTC"))
            .defaultLocale(Locale.ROOT)
            // --- what is read --------------------------------------------------------------------------------------
            // a member the class does not have is skipped: an older or newer writer, or the other runtime
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES)
            // a member the JSON does not have takes its default
            .disable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            // Jackson reads a missing primitive as a null one, so this is off: a record that gained an `int` still
            // reads the events stored before it had one, as zero. The cost: a stored null for a primitive is zero
            // too, where System.Text.Json refuses it
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            // an untyped number is a Long or a Double, as Marten's object converter gives a long or a double
            .enable(DeserializationFeature.USE_LONG_FOR_INTS)
            .disable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .disable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
            .disable(DeserializationFeature.UNWRAP_SINGLE_VALUE_ARRAYS)
            .disable(DeserializationFeature.UNWRAP_ROOT_VALUE)
            .disable(DeserializationFeature.ACCEPT_EMPTY_STRING_AS_NULL_OBJECT)
            .disable(DeserializationFeature.ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT)
            // strict JSON in, as System.Text.Json: no comments, no trailing commas, no NaN
            .disable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .disable(JsonReadFeature.ALLOW_YAML_COMMENTS)
            .disable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .disable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
            .disable(JsonReadFeature.ALLOW_UNQUOTED_PROPERTY_NAMES)
            .disable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .disable(JsonReadFeature.ALLOW_MISSING_VALUES)
            // --- modules: named, never discovered --------------------------------------------------------------------
            .addModule(
                KotlinModule.Builder()
                    // a Kotlin `object` (an event with no members) is read back as the one instance
                    .enable(KotlinFeature.SingletonSupport)
                    // a null stays a null: it is not swapped for a parameter's default or an empty collection
                    .disable(KotlinFeature.NullIsSameAsDefault)
                    .disable(KotlinFeature.NullToEmptyCollection)
                    .disable(KotlinFeature.NullToEmptyMap)
                    .build(),
            )
            .addModule(storeModule())

        // The application's modules last, for types it does not own
        options.modules.forEach { builder.addModule(it) }
        return builder.build()
    }

    private fun storeModule(): SimpleModule = StoreModule()
        .addSerializer(Instant::class.java, text(Instant::class.java, DotNetTime::instant))
        .addSerializer(OffsetDateTime::class.java, text(OffsetDateTime::class.java, DotNetTime::offsetDateTime))
        .addSerializer(ZonedDateTime::class.java, text(ZonedDateTime::class.java) { DotNetTime.offsetDateTime(it.toOffsetDateTime()) })
        .addSerializer(LocalDateTime::class.java, text(LocalDateTime::class.java, DotNetTime::localDateTime))
        .addSerializer(LocalTime::class.java, text(LocalTime::class.java, DotNetTime::localTime))
        .addSerializer(Duration::class.java, text(Duration::class.java, DotNetTime::duration))
        .addDeserializer(Instant::class.java, parsed(Instant::class.java) { DotNetTime.parseOffsetDateTime(it).toInstant() })
        .addDeserializer(OffsetDateTime::class.java, parsed(OffsetDateTime::class.java, DotNetTime::parseOffsetDateTime))
        .addDeserializer(ZonedDateTime::class.java, parsed(ZonedDateTime::class.java) { DotNetTime.parseOffsetDateTime(it).toZonedDateTime() })
        .addDeserializer(LocalDateTime::class.java, parsed(LocalDateTime::class.java, DotNetTime::parseLocalDateTime))
        .addDeserializer(Duration::class.java, parsed(Duration::class.java, DotNetTime::parseDuration))

    private fun <T : Any> text(type: Class<T>, write: (T) -> String): StdSerializer<T> = TextSerializer(type, write)

    private fun <T : Any> parsed(type: Class<T>, read: (String) -> T): StdDeserializer<T> = TextDeserializer(type, read)
}

private class StoreModule : SimpleModule(StoreMapper.MODULE_NAME) {
    override fun setupModule(context: JacksonModule.SetupContext) {
        super.setupModule(context)
        // appended, so an annotation on the application's own enum (@EnumNaming) is asked first
        context.appendAnnotationIntrospector(EnumNames())
    }
}

/**
 * Names every enum's constants as their .NET twins ([DotNetEnumNames]), for values stored as strings and for
 * dictionary keys. An enum that declares its own values with `@JsonValue` is left alone: a naming strategy would win
 * over those values on read. A constant named with `@JsonProperty` keeps that name; Jackson sees to that.
 */
internal class EnumNames : NopAnnotationIntrospector() {
    override fun version(): Version = Version.unknownVersion()

    override fun findEnumNamingStrategy(config: MapperConfig<*>?, ac: AnnotatedClass): Any? {
        for (method in ac.memberMethods()) if (method.hasAnnotation(JsonValue::class.java)) return null
        for (field in ac.fields()) if (field.hasAnnotation(JsonValue::class.java)) return null
        return DotNetEnumNames::class.java
    }
}

/** A value written as one JSON string in the store's form. */
internal class TextSerializer<T : Any>(type: Class<T>, private val write: (T) -> String) : StdSerializer<T>(type) {
    override fun serialize(value: T, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeString(write(value))
    }
}

/** A value read from one JSON string. Anything else, and a string that does not parse, is the mapper's usual error. */
internal class TextDeserializer<T : Any>(private val type: Class<T>, private val read: (String) -> T) : StdDeserializer<T>(type) {
    @Suppress("UNCHECKED_CAST")
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): T? {
        if (!p.hasToken(JsonToken.VALUE_STRING)) return ctxt.handleUnexpectedToken(type, p) as T?
        val text = p.string
        return try {
            read(text)
        } catch (e: DateTimeException) {
            ctxt.handleWeirdStringValue(type, text, "%s", e.message ?: "not a ${type.simpleName}") as T?
        }
    }
}

/**
 * Every `double` and `float` the mapper writes goes through [DotNetNumbers], wherever it comes from: a member, an
 * array, an untyped value, a tree node. One place, at the generator, so no serializer can write `3.0`.
 */
internal class DotNetNumberDecorator : JsonGeneratorDecorator {
    override fun decorate(factory: TokenStreamFactory, generator: JsonGenerator): JsonGenerator = DotNetNumberGenerator(generator)
}

// delegateCopyMethods = false: copied events and written POJOs come back through this generator, not past it
internal class DotNetNumberGenerator(generator: JsonGenerator) : JsonGeneratorDelegate(generator, false) {
    override fun writeNumber(v: Double): JsonGenerator {
        delegate.writeNumber(DotNetNumbers.format(v))
        return this
    }

    override fun writeNumber(v: Float): JsonGenerator {
        delegate.writeNumber(DotNetNumbers.format(v))
        return this
    }

    override fun writeArray(array: DoubleArray, offset: Int, length: Int): JsonGenerator {
        delegate.writeStartArray(array, length)
        for (i in offset until offset + length) delegate.writeNumber(DotNetNumbers.format(array[i]))
        delegate.writeEndArray()
        return this
    }
}
