package net.jasperfx.marten.json

import net.jasperfx.marten.Casing
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.PropertyNamingStrategy

/**
 * Member names under the store's casing (#31). [Casing.DEFAULT] is the name as the JVM type declares it; the two
 * policies are System.Text.Json's own, the ones Marten's casings of the same names use, applied to that declared
 * name. Each function is pure: no state, no locale.
 *
 * An enum constant has no rule here: it is stored by the name it is declared with.
 */
internal object MartenNaming {
    fun strategyFor(casing: Casing): PropertyNamingStrategy = MemberNames(casing)

    /** The JSON name of the member a JVM type declares as [name]. */
    fun memberName(casing: Casing, name: String): String = when (casing) {
        Casing.DEFAULT -> name
        Casing.CAMEL_CASE -> camel(name)
        Casing.SNAKE_CASE -> snake(name)
    }

    /**
     * `JsonNamingPolicy.CamelCase`: the leading run of upper-case letters goes to lower case, except the last letter
     * of the run when a lower-case letter follows it (`URLValue` → `urlValue`, `ID` → `id`). A name that starts in
     * lower case is unchanged, which is every idiomatic JVM member name.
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
