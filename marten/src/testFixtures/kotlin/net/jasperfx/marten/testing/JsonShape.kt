package net.jasperfx.marten.testing

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.json.JsonMapper

/**
 * Compares two JSON texts token for token, whatever the order of an object's members (#31). A number is compared as
 * the text that was written (`3` is not `3.0`, `1E-05` is not `0.00001`), a string as its value (`\u0105` is `ą`).
 * This is the comparison for a serializer's raw output; PostgreSQL's `jsonb` normalizes less than this for numbers
 * (it keeps `3.0`) and more for their notation (it expands an exponent).
 */
object JsonShape {
    /** [json] with every object's members sorted by name and no insignificant white space. */
    @JvmStatic fun canonical(json: String): String = StringBuilder(json.length).also { write(parse(json), it) }.toString()

    /**
     * Where [actual] differs from [expected], one line per place: `$.Members.Price: expected 12.50 but was 12.5`.
     * Empty when the two are the same JSON.
     */
    @JvmStatic fun differences(expected: String, actual: String): List<String> =
        ArrayList<String>().also { compare("$", parse(expected), parse(actual), it) }

    private fun parse(json: String): Any? {
        val parser = JsonMapper.shared().createParser(json)
        parser.use {
            it.nextToken()
            val value = read(it)
            check(it.nextToken() == null) { "more than one JSON value" }
            return value
        }
    }

    private fun compare(path: String, expected: Any?, actual: Any?, out: MutableList<String>) {
        if (expected is Map<*, *> && actual is Map<*, *>) {
            for (name in (expected.keys + actual.keys).map { it as String }.toSortedSet()) {
                val e = expected[name] as Holder?
                val a = actual[name] as Holder?
                when {
                    e == null -> out += "$path.$name: not expected, but was ${render(a!!.value)}"
                    a == null -> out += "$path.$name: expected ${render(e.value)} but is missing"
                    else -> compare("$path.$name", e.value, a.value, out)
                }
            }
        } else if (expected is List<*> && actual is List<*>) {
            if (expected.size != actual.size) out += "$path: expected ${expected.size} items but was ${actual.size}: ${render(actual)}"
            else expected.indices.forEach { compare("$path[$it]", expected[it], actual[it], out) }
        } else {
            val e = render(expected)
            val a = render(actual)
            if (e != a) out += "$path: expected $e but was $a"
        }
    }

    private fun render(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private class Number(val text: String)

    private fun read(p: JsonParser): Any? = when (p.currentToken()) {
        JsonToken.START_OBJECT -> {
            val members = sortedMapOf<String, Any?>()
            while (p.nextToken() != JsonToken.END_OBJECT) {
                val name = p.currentName()
                p.nextToken()
                check(members.put(name, Holder(read(p))) == null) { "the member $name is written twice" }
            }
            members
        }
        JsonToken.START_ARRAY -> {
            val items = ArrayList<Any?>()
            while (p.nextToken() != JsonToken.END_ARRAY) items += read(p)
            items
        }
        JsonToken.VALUE_STRING -> p.string
        JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT -> Number(p.string)
        JsonToken.VALUE_TRUE -> true
        JsonToken.VALUE_FALSE -> false
        JsonToken.VALUE_NULL -> null
        else -> error("unexpected token ${p.currentToken()}")
    }

    // A member's value, wrapped so that a null value is told from "no such member"
    private class Holder(val value: Any?)

    private fun write(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((name, held) in value) {
                    if (!first) out.append(',')
                    first = false
                    quote(name as String, out)
                    out.append(':')
                    write((held as Holder).value, out)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, item -> if (i > 0) out.append(','); write(item, out) }
                out.append(']')
            }
            is Number -> out.append(value.text)
            is String -> quote(value, out)
            is Boolean -> out.append(value)
            else -> error("unexpected value $value")
        }
    }

    private fun quote(text: String, out: StringBuilder) {
        out.append('"')
        for (c in text) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
        }
        out.append('"')
    }
}
