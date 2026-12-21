package critterstack.weasel.schema

/**
 * Reads the declared length out of a character or binary column type, so a comparison can tell `varchar(255)` from
 * `varchar(1000)`: Weasel.Core's `CharacterColumnLength` (wolverine#4246). Only the types whose single parenthesised
 * argument is a character or byte count take part; a numeric precision or a fractional-seconds precision never does.
 *
 * Weasel's PostgreSQL column comparison does not use it (PostgreSQL's TableColumn compares types without their size);
 * it is ported for the shared rule and the providers that will.
 */
object CharacterColumnLength {
    /** Sentinel for the unbounded forms (`varchar(max)`): equal only to another unbounded one, greater than any length. */
    const val UNBOUNDED: Int = Int.MAX_VALUE

    private val LENGTH_BEARING = setOf("CHAR", "VARCHAR", "NCHAR", "NVARCHAR", "CHARACTER", "VARCHAR2", "NVARCHAR2", "BINARY", "VARBINARY", "RAW")

    /** Whether a length declared on [rawType] names a character or byte count. */
    @JvmStatic
    fun isLengthBearing(rawType: String?): Boolean = rawType != null && rawType.trim().uppercase() in LENGTH_BEARING

    /** The declared length of [type], or null when it carries none or its size is not a character length. */
    @JvmStatic
    fun tryParse(type: String?): Int? {
        if (type == null) return null
        val open = type.indexOf('(')
        if (open < 0) return null
        val close = type.indexOf(')', open)
        if (close < 0) return null
        if (!isLengthBearing(type.substring(0, open))) return null

        var inner = type.substring(open + 1, close).trim()
        // Oracle spells the semantics out: VARCHAR2(100 CHAR) is 100 either way
        val space = inner.indexOf(' ')
        if (space > 0) inner = inner.substring(0, space)
        if (inner.equals("max", ignoreCase = true)) return UNBOUNDED
        return inner.toIntOrNull()
    }

    /** True when both types state a character length and the lengths disagree; false whenever either states none. */
    @JvmStatic
    fun differ(expected: String?, actual: String?): Boolean {
        val expectedLength = tryParse(expected) ?: return false
        val actualLength = tryParse(actual) ?: return false
        return expectedLength != actualLength
    }
}
