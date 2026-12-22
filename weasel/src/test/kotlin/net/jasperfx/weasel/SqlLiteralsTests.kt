package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Issue #1: the one literal escape hatch, [CommandBuilder.appendEscapedLiteral] / [SqlLiterals.quoteLiteral], equals
 * PostgreSQL's `quote_literal` and reads back as exactly the original value whatever `standard_conforming_strings` is.
 */
class SqlLiteralsTests {
    private val corpus: List<String> = IdentifierTests.CORPUS + listOf(
        "", "it's", "''", "\\'", "\\\\", "E'x'", "x\\", "\\x41", "%", "$$", "$1", "ünï©ødé", "tab\there", "back\\slash'quote",
        "a".repeat(5000),
    )

    @Test
    fun equals_quote_literal() {
        Db.connect().use { c ->
            val server = c.prepareStatement("select quote_literal(v) from unnest(?::text[]) with ordinality as t(v, n) order by n").use { ps ->
                ps.setArray(1, c.createArrayOf("text", corpus.toTypedArray()))
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
            corpus.forEachIndexed { i, raw -> assertEquals(server[i], SqlLiterals.quoteLiteral(raw), "case $i: ${raw.take(40).debug()}") }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["on", "off"])
    fun every_literal_reads_back_as_the_original_value(standardConformingStrings: String) {
        Db.connect().use { c ->
            // PostgreSQL 19 removed non-standard string literals: `set standard_conforming_strings = off` is refused
            // ("non-standard string literals are not supported"). The off case then has nothing left to protect
            // against and is skipped; on 15 to 18 it still runs.
            val accepted = runCatching {
                c.createStatement().use { it.execute(if (standardConformingStrings == "on") "set standard_conforming_strings = on" else "set standard_conforming_strings = off") }
            }
            assumeTrue(accepted.isSuccess || standardConformingStrings == "on") {
                "this server refuses standard_conforming_strings = off: ${accepted.exceptionOrNull()?.message}"
            }
            accepted.getOrThrow()
            for ((i, raw) in corpus.withIndex()) {
                val sql = SqlText().append("select ").appendEscapedLiteral(raw).append("::text").toString()
                val back = c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
                assertEquals(raw, back, "case $i: ${raw.take(40).debug()}")
            }
        }
    }

    @Test
    fun the_command_builder_writes_the_same_literal() {
        val b = CommandBuilder()
        b.append("select ").appendEscapedLiteral("x'; drop table t; --").append(", ").appendIdentifier(Identifier.of("a\"b"))
        assertEquals("select 'x''; drop table t; --', \"a\"\"b\"", b.sqlText())
    }

    @Test
    fun nul_is_refused() {
        assertThrows(IllegalArgumentException::class.java) { SqlLiterals.quoteLiteral("a\u0000") }
    }
}
