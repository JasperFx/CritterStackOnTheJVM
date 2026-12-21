package critterstack.weasel.functions

/**
 * Weasel's `Canonicalization`: the text normalisation a function's delta compares bodies with. The function the
 * caller declares and the one `pg_get_functiondef` hands back are both run through [canonicizeSql], and compared
 * case-insensitively. The replacements are Weasel's, in Weasel's order, so the two ports report drift for the same
 * bodies. Pure text: nothing here writes SQL.
 */
object Canonicalization {
    private val multiSpace = Regex("\\s+")

    /** Every run of whitespace replaced by [replacement]: Weasel's `ReplaceMultiSpace`. */
    @JvmStatic
    fun replaceMultiSpace(text: String, replacement: String): String = multiSpace.replace(text, replacement)

    /** Weasel's `CanonicizeSql`. */
    @JvmStatic
    fun canonicizeSql(sql: String): String {
        var replaced = replaceMultiSpace(
            sql.trim()
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace('\t', ' ')
                .replace("!=", "<>"),
            " ",
        )
            .replace(" ;", ";")
            .replace("SECURITY INVOKER", "")
            .replace("  ", " ")
            .replace("LANGUAGE plpgsql AS \$function\$", "")
            .replace("\$\$ LANGUAGE plpgsql", "\$function\$")
            .replace("AS \$\$ DECLARE", "DECLARE")
            .replace("character varying", "varchar")
            .replace("Boolean", "boolean")
            .replace("bool,", "boolean,")
            .replace("int[]", "integer[]")
            .replace("numeric", "decimal").trimEnd(';').trimEnd()

        if (replaced.contains("PLV8", ignoreCase = true)) {
            replaced = replaced.replace("LANGUAGE plv8 IMMUTABLE STRICT AS \$function\$", "AS \$\$")
            val functionMarker = "\$function\$"
            if (replaced.endsWith(functionMarker)) {
                replaced = replaced.substring(0, replaced.lastIndexOf(functionMarker)) + "\$\$ LANGUAGE plv8 IMMUTABLE STRICT"
            }
        }

        return replaced.replace("  ", " ").trimEnd().trimEnd(';')
    }
}
