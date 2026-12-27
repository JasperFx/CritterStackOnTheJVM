package net.jasperfx.marten.testing.queries

import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.query.QueryCommand
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * How a statement of the JVM's is set beside the one Marten's `ToCommand()` gives for the same query (#28). Two
 * things differ by the driver and are brought together, and nothing else: Npgsql names its parameters (`:p0`) where
 * pgJDBC writes `?` (and `??` for a question mark that is an operator), and Marten ends the statement with a `;`.
 */
object QueryComparison {
    private val trees: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build() // shared-state: a mapper with fixed settings, read only

    /** [sql] as Npgsql would carry it: `:p0`, `:p1`, … for the placeholders, `?` for `??`, and the closing `;`. */
    @JvmStatic
    fun asMartenWritesIt(sql: String): String {
        val out = StringBuilder(sql.length + 16)
        var parameter = 0
        var i = 0
        var quoted = false
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == '\'' -> { quoted = !quoted; out.append(c) }
                quoted || c != '?' -> out.append(c)
                i + 1 < sql.length && sql[i + 1] == '?' -> { out.append('?'); i++ }
                else -> out.append(":p").append(parameter++)
            }
            i++
        }
        return out.append(';').toString()
    }

    /** A parameter as the console prints Marten's: invariant text, an array in brackets, a time as an instant. */
    @JvmStatic
    fun show(value: Any?): String? = when (value) {
        null -> null
        is Boolean -> if (value) "True" else "False"
        is List<*> -> value.joinToString(",", "[", "]") { show(it) ?: "" }
        is BigDecimal -> value.toPlainString()
        is Double -> if (value == Math.rint(value) && !value.isInfinite()) value.toLong().toString() else value.toString()
        is OffsetDateTime -> value.withOffsetSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'+00:00'"))
        else -> value.toString()
    }

    /** [json] with its keys in order and its numbers in one form, so that two documents that are equal read the same. */
    @JvmStatic
    fun canonical(json: String): String = canonical(trees.readTree(json))

    @JvmStatic
    fun canonical(node: JsonNode?): String {
        val out = StringBuilder()
        write(node, out)
        return out.toString()
    }

    private fun write(node: JsonNode?, out: StringBuilder) {
        when {
            node == null || node.isNull || node.isMissingNode -> out.append("null")
            node.isObject -> {
                out.append('{')
                var first = true
                for (name in node.propertyNames().sorted()) {
                    if (!first) out.append(',')
                    first = false
                    out.append('"').append(name).append("\":")
                    write(node.get(name), out)
                }
                out.append('}')
            }
            node.isArray -> {
                out.append('[')
                for (i in 0 until node.size()) {
                    if (i > 0) out.append(',')
                    write(node.get(i), out)
                }
                out.append(']')
            }
            node.isNumber -> out.append(node.decimalValue().stripTrailingZeros().toPlainString())
            else -> out.append(node.toString())
        }
    }

    /** A document's canonical JSON as its id alone, the form the kept answers have; any other row as it is. */
    @JvmStatic
    fun idOnly(row: String): String {
        val node = trees.readTree(row)
        return if (node.isObject && node.has("id")) "{\"id\":" + node.get("id").toString() + "}" else row
    }

    /** The rows of the JVM as canonical JSON, each written by the store's serializer. */
    @JvmStatic
    fun rows(serializer: StoreSerializer, rows: List<Any?>): List<String> = rows.map { canonical(serializer.toJson(it)) }

    /**
     * Where the answer of the JVM for the query [name] differs from Marten's, in [schema]: the statement (the whole
     * of it, as [asMartenWritesIt] gives it), the parameters, the rows. Empty when they are the same. With [idsOnly]
     * a document is compared by its id, the form the kept answers have.
     */
    @JvmStatic
    fun differences(name: String, theirs: MartenLinqAnswer, schema: String, ours: QueryAnswer, serializer: StoreSerializer, idsOnly: Boolean): List<String> {
        val found = ArrayList<String>()
        val martenSql = theirs.sql(schema)
        val jvmSql = asMartenWritesIt(ours.command.sql)
        if (martenSql != jvmSql) found += "$name: SQL\n   marten: $martenSql\n   jvm:    $jvmSql"

        val mine = parameters(ours.command)
        if (mine.size != theirs.parameters.size) {
            found += "$name: ${theirs.parameters.size} parameters in Marten's statement and ${mine.size} in the JVM's"
        } else {
            for (i in mine.indices) {
                val martens = theirs.parameters[i]
                val same = if (theirs.parameterTypes[i] == "jsonb") martens?.let { canonical(it) } == mine[i]?.let { canonical(it) } else martens == mine[i]
                if (!same) found += "$name: parameter $i is ${theirs.parameterTypes[i]} '$martens' in Marten's statement and '${mine[i]}' in the JVM's"
            }
        }

        var jvmRows = rows(serializer, ours.rows)
        var martenRows = theirs.rows
        if (idsOnly) {
            jvmRows = jvmRows.map { idOnly(it) }
            martenRows = martenRows.map { idOnly(it) }
        }
        if (!QueryFixtures.ordered(name)) {
            jvmRows = jvmRows.sorted()
            martenRows = martenRows.sorted()
        }
        if (martenRows != jvmRows) found += "$name: rows\n   marten: $martenRows\n   jvm:    $jvmRows"
        return found
    }

    /** The statement and parameters of [command] in the console's form. */
    @JvmStatic
    fun parameters(command: QueryCommand): List<String?> = command.parameters.map { show(it) }
}
