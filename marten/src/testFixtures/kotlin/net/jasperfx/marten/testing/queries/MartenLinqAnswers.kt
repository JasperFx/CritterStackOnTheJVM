package net.jasperfx.marten.testing.queries

import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * What Marten 10.7.0 answered for each query of [QueryFixtures.queries] (#28): the statement its `ToCommand()` gives,
 * its parameters and its rows, as the interop console's `linq-calls` printed them over the documents of
 * [QueryFixtures.seed], kept under `marten-10-linq/queries.json` (the console's answer as it wrote it, a document
 * as its id alone). The interop harness checks that the kept answers are what the console answers today
 * (`QueryDslInteropTests`).
 */
class MartenLinqAnswer(val name: String, private val sqlTemplate: String, val parameters: List<String?>, val parameterTypes: List<String>, val rows: List<String>) {
    /** Marten's statement in [schema]: the kept text names the schema the console ran in. */
    fun sql(schema: String): String = sqlTemplate.replace("{schema}", schema)
}

object MartenLinqAnswers {
    const val RESOURCE = "/marten-10-linq/queries.json"

    /** The kept answers by query name, read anew each call. */
    @JvmStatic
    fun kept(): Map<String, MartenLinqAnswer> {
        val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
        val stream = checkNotNull(MartenLinqAnswers::class.java.getResourceAsStream(RESOURCE)) { "no kept answers $RESOURCE" }
        return stream.use { mapper.readTree(it) }.let { read(it, it.get("schema").asString()) }
    }

    /** The Marten version the kept answers were printed by. */
    @JvmStatic
    fun keptMartenVersion(): String {
        val stream = checkNotNull(MartenLinqAnswers::class.java.getResourceAsStream(RESOURCE)) { "no kept answers $RESOURCE" }
        return stream.use { JsonMapper.builder().build().readTree(it) }.get("martenVersion").asString()
    }

    /** The answers in a console's output, whose statements name [schema]. */
    @JvmStatic
    fun read(output: JsonNode, schema: String): Map<String, MartenLinqAnswer> {
        val answers = LinkedHashMap<String, MartenLinqAnswer>()
        val list = output.get("answers")
        for (i in 0 until list.size()) {
            val answer = list.get(i)
            val parameters = answer.get("parameters")
            val rows = answer.get("rows")
            answers[answer.get("name").asString()] = MartenLinqAnswer(
                answer.get("name").asString(),
                answer.get("sql").asString().replace("$schema.", "{schema}."),
                (0 until parameters.size()).map { p -> parameters.get(p).get("value").let { if (it == null || it.isNull) null else it.asString() } },
                (0 until parameters.size()).map { p -> parameters.get(p).get("dbType").asString() },
                (0 until rows.size()).map { r -> QueryComparison.canonical(rows.get(r)) },
            )
        }
        return answers
    }
}
