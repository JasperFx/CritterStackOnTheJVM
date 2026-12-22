package net.jasperfx.weasel

import net.jasperfx.weasel.schema.SchemaUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `identifier_rules_conformance`, the PostgreSQL rows, against [Identifier] (quoting) and
 * [SchemaUtils] (recognising and stripping delimiters). `quote_ident` has no pass-through for a name the caller
 * delimited: that row is asserted the port's way (the model strips the delimiters on entry).
 */
class identifier_rules_conformance {
    private val hostileNames = listOf(
        "orders", "Table", "unit price", "order-date", "PK_dbo.__MigrationHistory", "<Name of Missing Index, sysname,>",
        "2ndPlace", "Grüße", "MiXeDcAsE", "price$", "col#1", "_internal",
    )

    /** `Delimit`: always quoted, whatever the name. */
    private fun delimit(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

    @Test
    fun delimiting_round_trips_every_hostile_name() {
        for (name in hostileNames) assertEquals(name, SchemaUtils.unquote(delimit(name)))
    }

    @Test
    fun a_delimited_name_is_recognized_as_delimited() {
        for (name in hostileNames) assertTrue(SchemaUtils.isDelimited(delimit(name)), name)
    }

    @Test
    fun an_embedded_close_delimiter_is_escaped_and_round_trips() {
        val quoted = Identifier.of("a]b\"c`d").sql
        assertTrue(SchemaUtils.isDelimited(quoted))
        assertEquals("a]b\"c`d", SchemaUtils.unquote(quoted))
    }

    @Test
    fun a_name_carrying_ddl_cannot_escape_its_delimiters() {
        for (injection in listOf("[ix] ON t(id); DROP TABLE victim; --]", "\"ix\" ON t(id); DROP TABLE victim; --\"", "`ix` ON t(id); DROP TABLE victim; --`")) {
            val quoted = Identifier.of(injection).sql
            assertTrue(SchemaUtils.isDelimited(quoted), injection)
            assertEquals(injection, SchemaUtils.unquote(quoted))
        }
    }

    /** Everything Weasel would write bare, `quote_ident` writes bare or quoted to the same object. */
    @Test
    fun quoting_never_changes_which_object_a_name_refers_to() {
        for (name in hostileNames) {
            val quoted = Identifier.of(name).sql
            val resolved = if (SchemaUtils.isDelimited(quoted)) SchemaUtils.unquote(quoted) else quoted
            assertEquals(name, resolved)
        }
    }

    /** Weasel: `Quote("\"x\"")` is `"x"`. `quote_ident` re-quotes; the model unquotes on entry instead. */
    @Test
    fun a_name_the_caller_already_delimited_is_left_alone() {
        for (name in hostileNames) {
            val alreadyDelimited = delimit(name)
            assertNotEquals(alreadyDelimited, Identifier.of(alreadyDelimited).sql)
            assertEquals(Identifier.of(name).sql, Identifier.of(SchemaUtils.unquote(alreadyDelimited)).sql)
        }
    }

    /** Weasel returns an empty name unchanged; an [Identifier] cannot be empty (PostgreSQL has no empty name). */
    @Test
    fun an_empty_name_is_returned_rather_than_throwing() {
        assertEquals("", SchemaUtils.unquote(""))
        assertFalse(SchemaUtils.isDelimited(""))
        assertThrows(IllegalArgumentException::class.java) { Identifier.of("") }
    }

    /** `price$` is a regular identifier to Weasel; `quote_ident` quotes `$`. */
    @Test
    fun a_name_that_needs_no_delimiting_is_left_bare() {
        assertEquals("orders", Identifier.of("orders").sql)
        assertEquals("_internal", Identifier.of("_internal").sql)
        assertEquals("\"price$\"", Identifier.of("price$").sql)
    }

    @Test
    fun a_reserved_word_is_delimited() {
        assertTrue("table" in Identifier.KEYWORDS_NEEDING_QUOTES)
        assertTrue(SchemaUtils.isDelimited(Identifier.of("Table").sql))
        assertEquals("\"table\"", Identifier.of("table").sql)
    }

    @Test
    fun a_single_quote_is_doubled_for_a_string_literal() {
        assertEquals("'O''Brien'", SqlLiterals.quoteLiteral("O'Brien"))
        assertEquals("'''; drop table victim; --'", SqlLiterals.quoteLiteral("'; drop table victim; --"))
        assertEquals("''", SqlLiterals.quoteLiteral(""))
        assertEquals("'plain'", SqlLiterals.quoteLiteral("plain"))
    }
}
