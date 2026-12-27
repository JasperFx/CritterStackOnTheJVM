package net.jasperfx.marten.query.shapes

import net.jasperfx.marten.query.DocumentQuery
import net.jasperfx.marten.query.ProjectedQuery
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The query DSL spike (#28): the translation table's Kotlin column is code. Each shape of [KotlinLinqShapes] is
 * what its state says: a built one writes a statement, one outside the slice is refused by the slice's compiler, and
 * a proposed one is refused at the call. The statements go to `build/spike-results/query-dsl-shapes-kotlin.md`,
 * which `docs/spikes/query-dsl/translation/generate.py` sets beside the ones the Java forms write.
 */
class LinqShapesTests : OneOffConfigurationsContext("documents_query_shapes") {
    private fun statement(written: Any?): String = when (written) {
        is DocumentQuery<*> -> written.toCommand().sql
        is ProjectedQuery<*> -> written.toCommand().sql
        else -> throw AssertionError("a built shape answers a query, and this is ${written?.javaClass?.name}")
    }

    /** The statement with the table's and the schema's names taken out: the Java twins of these documents are other classes. */
    private fun portable(sql: String): String =
        sql.replace(Regex(" from $schemaName\\.mt_doc_[a-z0-9_]+ as d"), " from <table> as d").replace("$schemaName.", "<schema>.")

    @Test
    fun `every shape of the translation table is what its state says`() {
        storeOptions { }
        val wrong = ArrayList<String>()
        session.use { session ->
            val sources = Sources(session)
            for (shape in KotlinLinqShapes.all) {
                val outcome = try {
                    "BUILT\t" + portable(statement(shape.write(sources)))
                } catch (e: UnsupportedOperationException) {
                    when {
                        e.message!!.startsWith("Proposed by the query DSL spike and not built") -> "PROPOSED\t" + e.message!!.substringAfter("): ")
                        e.message!!.startsWith("Outside the query spike's slice") -> "OUTSIDE_SLICE\t" + e.message!!.substringAfter("): ")
                        else -> throw e
                    }
                }
                Results.line("query-dsl-shapes-kotlin", shape.id + "\t" + outcome)
                if (!outcome.startsWith(shape.state.name + "\t")) wrong += "${shape.id} is declared ${shape.state} and is $outcome"
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `no shape is listed twice`() {
        val ids = KotlinLinqShapes.all.map { it.id }
        assertEquals(ids.distinct(), ids)
        assertTrue(ids.size > 90, "${ids.size} shapes")
    }

    @Test
    fun `a proposed call is refused with a message that names the call and nothing else`() {
        storeOptions { }
        session.use { session ->
            val refused = assertThrows(UnsupportedOperationException::class.java) { KotlinLinqShapes.all.first { it.id == "A02" }.write(Sources(session)) }
            assertEquals("Proposed by the query DSL spike and not built (docs/spikes/query-dsl/LINQ_TRANSLATION.md): count(filter)", refused.message)
        }
    }
}
