package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import kotlin.random.Random

/**
 * Issue #1: [Identifier] quotes like PostgreSQL's `quote_ident`, and every quoted name round-trips through a real
 * statement to the catalog as exactly the raw value. Runs on PostgreSQL latest and 15 (CI's matrix).
 */
class IdentifierTests {
    companion object {
        const val SCHEMA = "sqli_fuzz"

        @JvmStatic @BeforeAll fun schema() { Db.exec("drop schema if exists $SCHEMA cascade; create schema $SCHEMA") } // sql-gate: constant schema name

        @JvmStatic @AfterAll fun drop() { Db.exec("drop schema if exists $SCHEMA cascade") } // sql-gate: constant schema name

        /** The characters injection lives on, plus case, digits, whitespace and non-ASCII (BMP and astral). */
        private val ALPHABET = listOf(
            "'", "\"", "\\", ";", "--", "/*", "*/", "\n", "\r", "\t", " ", "$", "%", "?", "(", ")", ",", ".",
            "a", "z", "_", "A", "Z", "0", "9", "é", "ß", "漢", "😀", "\u0001", "\u007f",
        )

        /** Deterministic fuzz corpus: hand-picked attacks first, then random strings that fit in 63 bytes. */
        val CORPUS: List<String> = buildList {
            addAll(listOf(
                "s1\";CREATE/**/TABLE/**/sqli_mk(i/**/int);--", "x'; drop table t; --", "a\"b", "\"", "\"\"", "'", "\\",
                "tenant-a", "6f1a3c2e-5b1d-4f0a-9c3e-8d7b6a5f4e3c", "Tenant.One", "*DEFAULT*", "MixedCase", "1abc",
                "select", "user", "json_table", "abc", "_x", "with space", "line\nbreak", "😀", "naïve",
            ))
            val random = Random(20261221)
            while (size < 400) {
                val sb = StringBuilder()
                repeat(random.nextInt(1, 14)) { sb.append(ALPHABET[random.nextInt(ALPHABET.size)]) }
                val s = sb.toString()
                if (s.toByteArray(Charsets.UTF_8).size <= Identifier.MAX_BYTES) add(s)
            }
        }

        fun serverQuoteIdent(c: Connection, values: List<String>): List<String> =
            c.prepareStatement("select quote_ident(v) from unnest(?::text[]) with ordinality as t(v, n) order by n").use { ps ->
                ps.setArray(1, c.createArrayOf("text", values.toTypedArray()))
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }

        /** Ours equals the server's, except a PostgreSQL 18 keyword an older server leaves unquoted: same object. */
        fun assertMatchesQuoteIdent(raw: String, server: String) {
            val ours = Identifier.of(raw).sql
            if (ours != server) {
                assertTrue(raw in Identifier.KEYWORDS_NEEDING_QUOTES && server == raw && ours == "\"$raw\"",
                    "quote_ident($raw) is $server on this server, Identifier gave $ours")
            }
        }
    }

    @Test
    fun quotes_every_server_keyword_like_quote_ident() {
        Db.connect().use { c ->
            val words = c.createStatement().use { s -> s.executeQuery("select word from pg_get_keywords()").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
            assertTrue(words.size > 400)
            serverQuoteIdent(c, words).forEachIndexed { i, server -> assertMatchesQuoteIdent(words[i], server) }
        }
    }

    @Test
    fun quotes_the_fuzz_corpus_like_quote_ident() {
        Db.connect().use { c ->
            serverQuoteIdent(c, CORPUS).forEachIndexed { i, server -> assertMatchesQuoteIdent(CORPUS[i], server) }
        }
    }

    @Test
    fun every_fuzzed_name_round_trips_through_create_table_to_the_catalog() {
        Db.connect().use { c ->
            for ((i, raw) in CORPUS.withIndex()) {
                val table = DbObjectName(Identifier.of(SCHEMA), Identifier.of(raw))
                val column = Identifier.of(raw)
                val ddl = SqlText().append("create table ").appendIdentifier(table).append(" (").appendIdentifier(column).append(" int)").toString()
                c.createStatement().use { it.execute(ddl) }

                val names = c.prepareStatement(
                    "select c.relname, a.attname from pg_class c join pg_namespace n on n.oid = c.relnamespace " +
                        "join pg_attribute a on a.attrelid = c.oid and a.attnum = 1 where n.nspname = ? and c.relname = ?",
                ).use { ps ->
                    ps.setString(1, SCHEMA); ps.setString(2, raw)
                    ps.executeQuery().use { rs -> assertTrue(rs.next(), "case $i: no table named ${raw.debug()}"); rs.getString(1) to rs.getString(2) }
                }
                assertEquals(raw to raw, names, "case $i")
                c.createStatement().use { it.execute(SqlText().append("drop table ").appendIdentifier(table).toString()) }
            }
            // and nothing the corpus carried ever executed
            assertEquals(0L, Db.scalarLong("select count(*) from pg_class where relname = 'sqli_mk'"))
        }
    }

    @Test
    fun the_safe_shape_is_left_unquoted_as_marten_writes_it() {
        assertEquals("mt_doc_target", Identifier.of("mt_doc_target").sql)
        assertEquals("public.mt_events", DbObjectName("public", "mt_events").sql)
        assertEquals("\"MixedCase\"", Identifier.of("MixedCase").sql)
        assertEquals("\"select\"", Identifier.of("select").sql)
        assertEquals("\"a\"\"b\"", Identifier.of("a\"b").sql)
        assertEquals("public.mt_events", DbObjectName("public", "mt_events").qualifiedName)
    }

    @Test
    fun names_up_to_63_bytes_are_accepted_and_longer_ones_refused() {
        assertEquals(63, Identifier.of("a".repeat(63)).value.length)
        assertThrows(IllegalArgumentException::class.java) { Identifier.of("a".repeat(64)) }
        assertEquals("\"${"漢".repeat(21)}\"", Identifier.of("漢".repeat(21)).sql) // 63 bytes
        val ex = assertThrows(IllegalArgumentException::class.java) { Identifier.of("漢".repeat(22)) } // 66 bytes
        assertTrue(ex.message!!.contains("truncate"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "a\u0000b", "\u0000"])
    fun empty_and_nul_are_refused(value: String) {
        assertThrows(IllegalArgumentException::class.java) { Identifier.of(value) }
    }

    @Test
    fun identifiers_are_equal_by_value() {
        assertEquals(Identifier.of("abc"), Identifier.of("abc"))
        assertNotEquals(Identifier.of("abc"), Identifier.of("ABC"))
        assertEquals(DbObjectName("s", "t"), DbObjectName(Identifier.of("s"), Identifier.of("t")))
    }
}

internal fun String.debug(): String = buildString { for (c in this@debug) if (c.code < 32 || c == '\u007f') append("\\u%04x".format(c.code)) else append(c) }
