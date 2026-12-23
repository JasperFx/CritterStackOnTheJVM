package net.jasperfx.marten.json

import net.jasperfx.marten.Casing
import tools.jackson.databind.EnumNamingStrategy
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.PropertyNamingStrategy
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.AnnotatedClass

/**
 * Member and enum names as Marten stores them (#31). The rules are System.Text.Json's, applied to the JVM name, so a
 * JVM type and its .NET twin get the same JSON names. Each function is pure: no state, no locale.
 */
internal object MartenNaming {
    fun strategyFor(casing: Casing): PropertyNamingStrategy = MemberNames(casing)

    /**
     * The JSON name of the member a JVM type declares as [name]. Every casing works from the .NET twin's name, the
     * one [Casing.DEFAULT] stores, so that all three agree with Marten for one twin: `aBTest` is `ABTest` in .NET,
     * which the two policies turn into `abTest` and `ab_test`.
     */
    fun memberName(casing: Casing, name: String): String = when (casing) {
        Casing.DEFAULT -> pascal(name)
        Casing.CAMEL_CASE -> camel(pascal(name))
        Casing.SNAKE_CASE -> snake(pascal(name))
    }

    /** [Casing.DEFAULT]: the .NET member name as declared, which is the JVM name with its first letter in upper case. */
    fun pascal(name: String): String {
        if (name.isEmpty()) return name
        val first = name[0]
        val upper = first.uppercaseChar()
        return if (upper == first) name else upper + name.substring(1)
    }

    /**
     * `JsonNamingPolicy.CamelCase`: the leading run of upper-case letters goes to lower case, except the last letter
     * of the run when a lower-case letter follows it (`URLValue` → `urlValue`, `ID` → `id`). A name that starts in
     * lower case is unchanged.
     */
    fun camel(name: String): String {
        if (name.isEmpty() || !name[0].isUpperCase()) return name
        val chars = name.toCharArray()
        for (i in chars.indices) {
            if (i == 1 && !chars[i].isUpperCase()) break
            val hasNext = i + 1 < chars.size
            if (i > 0 && hasNext && !chars[i + 1].isUpperCase()) {
                if (chars[i + 1] == ' ') chars[i] = chars[i].lowercaseChar()
                break
            }
            chars[i] = chars[i].lowercaseChar()
        }
        return String(chars)
    }

    /**
     * `JsonNamingPolicy.SnakeCaseLower`: an underscore before an upper-case letter that follows a lower-case letter or
     * a digit, and before the last letter of an upper-case run when a lower-case letter follows it
     * (`XMLReader` → `xml_reader`, `sha512Hash` → `sha512_hash`).
     */
    fun snake(name: String): String {
        val out = StringBuilder(name.length + 4)
        var state = NOT_STARTED
        for (i in name.indices) {
            val c = name[i]
            when {
                c.isUpperCase() -> {
                    when (state) {
                        LOWER_OR_DIGIT, SPACE -> out.append('_')
                        UPPER -> if (i + 1 < name.length && name[i + 1].isLowerCase()) out.append('_')
                    }
                    out.append(c.lowercaseChar())
                    state = UPPER
                }
                c.isLowerCase() || c.isDigit() -> {
                    if (state == SPACE) out.append('_')
                    out.append(c)
                    state = LOWER_OR_DIGIT
                }
                c == ' ' -> if (state != NOT_STARTED) state = SPACE
                else -> {
                    out.append(c)
                    state = NOT_STARTED
                }
            }
        }
        return out.toString()
    }

    /**
     * An enum constant's name as its .NET twin declares it. `IN_PROGRESS` → `InProgress`; a constant that is not in
     * upper case with underscores (`Red`, `inProgress`) keeps its letters, first one in upper case.
     */
    fun enumName(name: String): String {
        var conventional = false
        for (c in name) {
            if (c.isLowerCase()) return pascal(name)
            if (c.isUpperCase()) conventional = true
        }
        if (!conventional) return name
        val out = StringBuilder(name.length)
        var startOfWord = true
        for (c in name) {
            if (c == '_') { startOfWord = true; continue }
            out.append(if (startOfWord) c else c.lowercaseChar())
            startOfWord = false
        }
        return if (out.isEmpty()) name else out.toString()
    }

    private const val NOT_STARTED = 0
    private const val UPPER = 1
    private const val LOWER_OR_DIGIT = 2
    private const val SPACE = 3
}

// A name given with @JsonProperty is explicit and Jackson does not pass it to a naming strategy (the store pins
// MapperFeature.ALLOW_EXPLICIT_PROPERTY_RENAMING off), which is what [JsonPropertyName] does in System.Text.Json.
internal class MemberNames(private val casing: Casing) : PropertyNamingStrategies.NamingBase() {
    override fun translate(propertyName: String?): String? = propertyName?.let { MartenNaming.memberName(casing, it) }
}

/** Enum constants by their .NET names, for values stored as strings and for dictionary keys. */
internal class DotNetEnumNames : EnumNamingStrategy {
    override fun convertEnumToExternalName(config: MapperConfig<*>?, cls: AnnotatedClass?, enumName: String?): String? =
        enumName?.let(MartenNaming::enumName)
}
