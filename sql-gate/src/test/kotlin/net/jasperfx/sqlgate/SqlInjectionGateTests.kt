package net.jasperfx.sqlgate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The gate's rules, pinned. Each case is a line Marten shipped a hole through, or one that must stay legal. */
class SqlInjectionGateTests {
    private fun rules(source: String, path: String = "X.kt") = SqlInjectionGate.scan(path, source).map { it.rule }

    private val d = "$"

    @Test
    fun a_value_inlined_as_a_single_quoted_literal_is_caught() {
        assertEquals(listOf("QUOTED_TEMPLATE"), rules("val sql = \"select * from t where id = '${d}id'\""))
        assertEquals(listOf("QUOTED_TEMPLATE"), rules("val sql = \"select to_tsvector('${d}{config}', data)\""))
    }

    @Test
    fun a_value_inlined_as_a_double_quoted_identifier_is_caught() {
        // the tenant-id sequence name class: grepping for '{ alone misses it
        assertEquals(listOf("QUOTED_TEMPLATE"), rules("val sql = \"create sequence \\\"mt_seq_${d}tenant\\\"\""))
        assertEquals(listOf("QUOTED_TEMPLATE"), rules("val sql = \"\"\"create sequence \"mt_seq_${d}{tenant}\" \"\"\""))
    }

    @Test
    fun a_bare_template_in_sql_is_caught() {
        assertEquals(listOf("SQL_TEMPLATE"), rules("val sql = \"insert into ${d}table (id) values (?)\""))
        assertEquals(listOf("SQL_TEMPLATE"), rules("val sql = \"select count(*) from ${d}{name}\""))
    }

    @Test
    fun java_concatenation_into_sql_is_caught_in_both_quoting_styles() {
        assertEquals(listOf("QUOTED_TEMPLATE"), rules("String sql = \"select * from t where id = '\" + id + \"'\";", "X.java"))
        assertEquals(listOf("QUOTED_TEMPLATE"), rules("String sql = \"drop table \\\"\" + name + \"\\\"\";", "X.java"))
        assertEquals(listOf("SQL_CONCAT"), rules("String sql = \"select * from \" + table;", "X.java"))
    }

    @Test
    fun a_variable_handed_to_append_is_caught_where_sql_is_built() {
        val source = "fun f(b: CommandBuilder, table: String) { b.append(\"select * from \").append(table) }"
        assertEquals(listOf("VARIABLE_APPEND"), rules(source))
        assertEquals(listOf("VARIABLE_APPEND"), rules("fun f(b: CommandBuilder, sql: String) { b.appendTemplate(sql) }"))
    }

    @Test
    fun the_safe_shapes_pass() {
        assertEquals(emptyList<String>(), rules("fun f(b: CommandBuilder, t: Identifier) { b.append(\"select * from \").appendIdentifier(t).append(\" where id = \").appendParameter(id) }"))
        assertEquals(emptyList<String>(), rules("val sql = \"select * from mt_doc_target where id = ?\""))
        assertEquals(emptyList<String>(), rules("val sql = \"select * from \" + \"mt_doc_target\"", "X.java"))
        assertEquals(emptyList<String>(), rules("throw IllegalStateException(\"${d}table/${d}id was not at version ${d}expected\")"))
        assertEquals(emptyList<String>(), rules("val msg = \"Could not build \" + name + \" from \" + inner;", "X.java"))
        assertEquals(emptyList<String>(), rules("// select * from t where id = '${d}id'\nval x = 1"))
    }

    @Test
    fun a_reasoned_trailing_comment_suppresses_one_line() {
        assertEquals(emptyList<String>(), rules("fun f(b: CommandBuilder, sql: String) { b.appendTemplate(sql) } // sql-gate: text built with SqlText"))
        assertEquals(listOf("VARIABLE_APPEND"), rules("fun f(b: CommandBuilder, sql: String) { b.appendTemplate(sql) } // sql-gate:"))
    }

    @Test
    fun a_template_literal_handed_to_append_is_caught() {
        assertEquals(listOf("TEMPLATE_APPEND"), rules("fun f(b: CommandBuilder) { b.append(\"\\\"mt_seq_${d}tenant\\\"\") }"))
    }

    @Test
    fun a_plain_string_builder_is_not_a_sql_builder() {
        assertEquals(emptyList<String>(), rules("fun f(b: CommandBuilder, x: String) { val sb = StringBuilder(); sb.append(x) }"))
    }

    @Test
    fun prose_and_json_are_not_sql() {
        assertEquals(emptyList<String>(), rules("val msg = \"use UUID, String, or a class with of/from or a constructor\" + x", "X.java"))
        assertEquals(emptyList<String>(), rules("Db.exec(\"select 1\"); line(\"Spring's isolation reaches ${d}iso, and it's fine\")"))
        assertEquals(emptyList<String>(), rules("Db.exec(\"select 1\"); uow.add(UpsertDocument(t, id, \"\"\"{\"p\":\"${d}payload\"}\"\"\", v))"))
        assertEquals(emptyList<String>(), rules("require(ok) { \"The identifier '${d}{v}' would truncate it to 63\" }"))
    }

    @Test
    fun quoted_values_in_messages_outside_sql_code_are_not_sql() {
        assertEquals(emptyList<String>(), rules("throw IllegalArgumentException(\"Unknown aggregate type name '${d}name'.\")"))
    }
}
