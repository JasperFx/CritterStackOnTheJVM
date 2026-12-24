package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetAddress
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The low-level pieces of raw SQL (#41): [CallerSql], which counts and rewrites the placeholders of a statement an
 * application wrote the way pgJDBC will read it; [CompositeText] and [ScalarReader], which read a `row(…)` value from
 * the text the server writes for it; and [RowCursor]. The parsers are tested against the server's own output, in
 * temporary tables or none at all, so nothing is left in the database.
 */
class CallerSqlTests {
    private fun Connection.one(sql: String): String? = createStatement().use { st -> // sql-gate: SQL written in this test
        st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }
    }

    /** What the driver makes of [sql]: how many parameters it finds. */
    private fun driverCount(sql: CallerSql): Int = Db.connect().use { c ->
        c.prepareStatement(sql.text).use { it.parameterMetaData.parameterCount } // sql-gate: a statement of this test, to count its placeholders
    }

    // ---------------------------------------------------------------- placeholders

    @Test
    fun a_question_mark_is_a_parameter_and_two_are_a_literal_one() {
        val sql = CallerSql.positional("select 1 where ?::jsonb ?? 'a' and ? = 1")
        assertEquals(2, sql.parameterCount)
        assertEquals("select 1 where ?::jsonb ?? 'a' and ? = 1", sql.text)
        assertEquals(2, driverCount(sql))
    }

    @Test
    fun a_placeholder_inside_a_literal_an_identifier_a_dollar_quote_or_a_comment_is_not_a_parameter() {
        val text = "select 'a?b', \"c?d\", \$\$e?f\$\$, \$tag\$g?h\$tag\$, E'i\\'?j' /* k? /* l? */ m? */ from (select 1 as \"c?d\") x where 1 = ? -- n?\n and 2 = ?"
        val sql = CallerSql.positional(text)
        assertEquals(2, sql.parameterCount)
        assertEquals(text, sql.text)
        assertEquals(2, driverCount(sql))
    }

    @Test
    fun another_placeholder_character_becomes_the_drivers_and_a_question_mark_is_doubled() {
        val sql = CallerSql.positional("select 'a^b?c' where ^::jsonb ? 'a' and ^::jsonb ?| array['b'] -- ^ and ?", '^')
        assertEquals(2, sql.parameterCount)
        assertEquals("select 'a^b?c' where ?::jsonb ?? 'a' and ?::jsonb ??| array['b'] -- ^ and ?\n", sql.text)
        assertEquals(2, driverCount(sql))
    }

    /**
     * The four places where a placeholder is text and never a parameter (a string literal, a quoted identifier, a
     * dollar quote, a comment), under each way of marking a parameter: the count, and the text that is sent.
     */
    @Test
    fun text_inside_a_literal_a_quoted_identifier_a_dollar_quote_or_a_comment_is_never_touched() {
        val contexts = mapOf(
            "a string literal" to "'a^b?c:n'",
            "an escape string literal" to "E'a^b\\'?c:n'",
            "a quoted identifier" to "\"a^b?c:n\"",
            "a dollar quote" to "\$\$a^b?c:n\$\$",
            "a tagged dollar quote" to "\$q\$a^b?c:n\$q\$",
            "a block comment" to "/* a^b?c:n */",
            "a line comment" to "-- a^b?c:n\n",
        )
        for ((context, inert) in contexts) {
            val custom = CallerSql.positional("select " + inert + " , ^ as v where j ? 'k'", '^') // sql-gate: text of this test, scanned and never run
            assertEquals(1, custom.parameterCount, context)
            assertEquals("select " + inert + " , ? as v where j ?? 'k'", custom.text, context) // sql-gate: text of this test, scanned and never run

            val positional = CallerSql.positional("select " + inert + " , ? as v where j ?? 'k'") // sql-gate: text of this test, scanned and never run
            assertEquals(1, positional.parameterCount, context)
            assertEquals("select " + inert + " , ? as v where j ?? 'k'", positional.text, context) // sql-gate: text of this test, scanned and never run

            val named = CallerSql.named("select " + inert + " , :n as v where j ? 'k'", setOf("n", "c")) // sql-gate: text of this test, scanned and never run
            assertEquals(1, named.parameterCount, context)
            assertEquals("select " + inert + " , ? as v where j ?? 'k'", named.text, context) // sql-gate: text of this test, scanned and never run
        }
    }

    @Test
    fun a_dollar_sign_serves_as_a_placeholder_as_in_martens_tests() {
        val sql = CallerSql.positional("where data ->> 'LastName' = \$ and data ->> 'FirstName' = \$", '$')
        assertEquals(2, sql.parameterCount)
        assertEquals("where data ->> 'LastName' = ? and data ->> 'FirstName' = ?", sql.text)
    }

    @Test
    fun a_name_is_a_parameter_where_it_was_given_and_a_cast_is_not() {
        val sql = CallerSql.named("select :a::text, ':a', x.b::int, :c, :a, arr[1:n], :_d1 from t /* :a */ where j ? 'k'", setOf("a", "_d1", "unused"))
        assertEquals(3, sql.parameterCount)
        assertEquals("select ?::text, ':a', x.b::int, :c, ?, arr[1:n], ? from t /* :a */ where j ?? 'k'", sql.text)
        assertEquals(listOf("a", "a", "_d1"), (0 until 3).map(sql::nameAt))
    }

    @Test
    fun names_are_matched_exactly() {
        val sql = CallerSql.named("select :Name, :name", setOf("name"))
        assertEquals(1, sql.parameterCount)
        assertEquals("select :Name, ?", sql.text)
    }

    @Test
    fun the_number_of_values_is_checked_against_the_placeholders() {
        val sql = CallerSql.positional("select ?, ?")
        sql.requireValues(2)
        val refused = assertThrows(IllegalArgumentException::class.java) { sql.requireValues(1) }
        assertEquals("Wrong number of supplied parameters: the SQL has 2 placeholder(s) and 1 value(s) were given", refused.message)
        assertThrows(IllegalArgumentException::class.java) { CallerSql.positional("select 'x?'").requireValues(1) }
    }

    // ---------------------------------------------------------------- one statement, and nothing that swallows the next

    @Test
    fun a_semicolon_at_the_end_is_dropped_and_another_is_refused() {
        assertEquals("select 1", CallerSql.positional("select 1;").text)
        assertEquals("select 1", CallerSql.positional("select 1;  \n").text)
        assertEquals("select ';'", CallerSql.positional("select ';'").text)
        val refused = assertThrows(IllegalArgumentException::class.java) { CallerSql.positional("select 1; select 2") }
        assertTrue(refused.message!!.startsWith("You must specify one SQL statement at a time"), refused.message)
        assertThrows(IllegalArgumentException::class.java) { CallerSql.named("select 1; select :a", setOf("a")) }
    }

    @Test
    fun a_statement_that_ends_in_a_line_comment_gets_a_line_break() {
        assertEquals("select 1 -- the answer\n", CallerSql.positional("select 1 -- the answer").text)
        assertEquals("select 1 -- the answer\n", CallerSql.positional("select 1 -- the answer\n").text)
        Db.connect().use { c ->
            val builder = CommandBuilder()
            builder.appendTemplate(CallerSql.positional("select 1 -- the answer").text) // sql-gate: a statement of this test
            builder.startNewCommand()
            builder.append("select 2")
            c.prepareStatement(builder.compose(null)).use { ps -> // sql-gate: the composite of this test's two statements
                assertTrue(ps.execute())
                assertTrue(ps.moreResults, "the second statement was swallowed by the comment")
                ps.resultSet.use { rs -> rs.next(); assertEquals(2, rs.getInt(1)) }
            }
        }
    }

    @Test
    fun what_never_ends_is_refused() {
        for (sql in listOf("select 'abc", "select \"abc", "select 1 /* never", "select \$\$abc", "select \$t\$abc\$u\$")) {
            val refused = assertThrows(IllegalArgumentException::class.java, { CallerSql.positional(sql) }, sql)
            assertTrue(refused.message!!.contains("never ends"), refused.message)
        }
        for (sql in listOf("", "   ", ";")) assertEquals("The SQL is empty", assertThrows(IllegalArgumentException::class.java) { CallerSql.positional(sql) }.message)
    }

    // ---------------------------------------------------------------- a row(…) value's text

    @Test
    fun the_fields_of_a_composite_value_are_read_as_the_server_writes_them() {
        assertEquals(listOf("1", "a"), CompositeText.fields("(1,a)"))
        assertEquals(listOf(null, "", null), CompositeText.fields("(,\"\",)"))
        assertEquals(listOf<String?>(null), CompositeText.fields("()"))
        assertEquals(listOf("a \"b\" \\ c", "x,y", "(z)"), CompositeText.fields("(\"a \"\"b\"\" \\\\ c\",\"x,y\",\"(z)\")"))
        assertEquals(listOf("a\"b", "c\\d"), CompositeText.fields("(\"a\\\"b\",c\\\\d)"))
        for (bad in listOf("", "1,2", "(1,2", "(\"a)")) assertThrows(IllegalArgumentException::class.java, { CompositeText.fields(bad) }, bad)
    }

    @Test
    fun a_row_value_of_awkward_text_reads_back_as_the_values_it_was_built_from() = Db.connect().use { c ->
        val values = listOf("plain", "", "a,b", "(c)", "say \"hi\"", "back\\slash", " lead and trail ", "line\nbreak", "tab\there", "{\"k\": \"v, (w)\"}", "ünï©ödé 🎉")
        c.prepareStatement("select row(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, null::text)::text").use { ps ->
            values.forEachIndexed { i, v -> ps.setString(i + 1, v) }
            ps.executeQuery().use { rs ->
                rs.next()
                assertEquals(values + listOf<String?>(null), CompositeText.fields(rs.getString(1)))
            }
        }
    }

    @Test
    fun a_row_column_arrives_over_the_driver_as_that_text() = Db.connect().use { c ->
        c.createStatement().use { st ->
            st.executeQuery("select row(5), row('fo,o'), row(true), row(null::int), null::record").use { rs ->
                rs.next()
                assertEquals(listOf("5"), CompositeText.fields(rs.getString(1)))
                assertEquals(listOf("fo,o"), CompositeText.fields(rs.getString(2)))
                assertEquals(listOf("t"), CompositeText.fields(rs.getString(3)))
                assertEquals(listOf<String?>(null), CompositeText.fields(rs.getString(4)))
                assertNull(rs.getString(5))
            }
        }
    }

    // ---------------------------------------------------------------- scalars

    private fun <T : Any> reader(type: Class<T>): ScalarReader<T> = ScalarReader.of(type)!!

    /** [expression] read as a column, and as the one field of a `row(…)` value. */
    private fun <T : Any> both(c: Connection, type: Class<T>, expression: String): Pair<T?, T?> {
        val reader = reader(type)
        return c.createStatement().use { st ->
            st.executeQuery("select $expression, row($expression)").use { rs -> // sql-gate: an expression of this test
                rs.next()
                reader.read(rs, 1) to CompositeText.fields(rs.getString(2))[0]?.let(reader::parse)
            }
        }
    }

    @Test
    fun each_scalar_reads_the_same_from_a_column_and_from_a_row_value() = Db.connect().use { c ->
        fun <T : Any> same(type: Class<T>, expression: String, expected: T?) {
            val (column, field) = both(c, type, expression)
            assertEquals(expected, column, "$expression as a column")
            assertEquals(expected, field, "$expression in a row")
        }
        same(String::class.java, "'fo,o \"bar\"'::text", "fo,o \"bar\"")
        same(String::class.java, "''::text", "")
        same(Int::class.javaObjectType, "-42", -42)
        same(Int::class.javaPrimitiveType!!, "7", 7)
        same(Long::class.javaObjectType, "3000000000", 3_000_000_000L)
        same(Long::class.javaObjectType, "count(*) over()", 1L)
        same(Short::class.javaObjectType, "12::smallint", 12.toShort())
        same(Boolean::class.javaObjectType, "true", true)
        same(Boolean::class.javaObjectType, "false", false)
        same(Double::class.javaObjectType, "0.1::float8", 0.1)
        same(Double::class.javaObjectType, "'NaN'::float8", Double.NaN)
        same(Double::class.javaObjectType, "'-Infinity'::float8", Double.NEGATIVE_INFINITY)
        same(Float::class.javaObjectType, "1.5::float4", 1.5f)
        same(BigDecimal::class.java, "12345678901234567890.123456789::numeric", BigDecimal("12345678901234567890.123456789"))
        same(UUID::class.java, "'0f8fad5b-d9cb-469f-a165-70867728950e'::uuid", UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"))
        same(LocalDate::class.java, "date '2026-12-24'", LocalDate.of(2026, 12, 24))
        same(LocalDateTime::class.java, "timestamp '2026-12-24 17:46:38.123456'", LocalDateTime.of(2026, 12, 24, 17, 46, 38, 123_456_000))
        same(LocalDateTime::class.java, "timestamp '2026-12-24 17:46:00'", LocalDateTime.of(2026, 12, 24, 17, 46, 0))
        same(Instant::class.java, "timestamptz '2026-12-24 17:46:38.123456+00'", Instant.parse("2026-12-24T17:46:38.123456Z"))
        same(Instant::class.java, "timestamptz '2026-06-24 17:46:38+05:30'", Instant.parse("2026-06-24T12:16:38Z"))
        same(InetAddress::class.java, "inet '203.0.113.42'", InetAddress.getByName("203.0.113.42"))
        same(InetAddress::class.java, "inet '2001:db8::1'", InetAddress.getByName("2001:db8::1"))
        same(InetAddress::class.java, "inet '10.1.0.0/16'", InetAddress.getByName("10.1.0.0"))
        same(String::class.java, "null::text", null)
        same(Int::class.javaObjectType, "null::int", null)
        same(Long::class.javaObjectType, "null::bigint", null)
        same(Boolean::class.javaObjectType, "null::boolean", null)
        same(Double::class.javaObjectType, "null::float8", null)
        same(BigDecimal::class.java, "null::numeric", null)
        same(UUID::class.java, "null::uuid", null)
        same(Instant::class.java, "null::timestamptz", null)
        same(LocalDate::class.java, "null::date", null)
        same(InetAddress::class.java, "null::inet", null)
    }

    @Test
    fun an_instant_is_the_same_moment_whatever_time_zone_the_session_writes_it_in() = Db.connect().use { c ->
        for (zone in listOf("UTC", "America/Chicago", "Asia/Kolkata", "Australia/Lord_Howe")) {
            c.createStatement().use { it.execute("set time zone '$zone'") } // sql-gate: a zone name of this test's own list
            val (column, field) = both(c, OffsetDateTime::class.java, "timestamptz '2026-12-24 17:46:38.5+00'")
            val expected = OffsetDateTime.of(2026, 12, 24, 17, 46, 38, 500_000_000, ZoneOffset.UTC).toInstant()
            assertEquals(expected, column!!.toInstant(), zone)
            assertEquals(expected, field!!.toInstant(), zone)
        }
    }

    @Test
    fun bytes_read_the_same_from_a_column_and_from_a_row_value() = Db.connect().use { c ->
        val expected = "hello blob \u0000\u00ff".toByteArray(Charsets.ISO_8859_1)
        c.prepareStatement("select ?::bytea, row(?::bytea), ''::bytea, row(''::bytea)").use { ps ->
            ps.setBytes(1, expected); ps.setBytes(2, expected)
            ps.executeQuery().use { rs ->
                rs.next()
                val reader = reader(ByteArray::class.java)
                assertArrayEquals(expected, reader.read(rs, 1))
                assertArrayEquals(expected, reader.parse(CompositeText.fields(rs.getString(2))[0]!!))
                assertArrayEquals(ByteArray(0), reader.read(rs, 3))
                assertArrayEquals(ByteArray(0), reader.parse(CompositeText.fields(rs.getString(4))[0]!!))
            }
        }
    }

    @Test
    fun only_the_listed_types_are_scalars() {
        assertNull(ScalarReader.of(java.util.Date::class.java))
        assertNull(ScalarReader.of(Any::class.java))
        assertNull(ScalarReader.of(CallerSqlTests::class.java))
        assertThrows(IllegalArgumentException::class.java) { reader(InetAddress::class.java).parse("example.org") }
        assertThrows(IllegalArgumentException::class.java) { reader(Boolean::class.javaObjectType).parse("yes") }
    }

    // ---------------------------------------------------------------- the cursor

    @Test
    fun a_cursor_reads_its_rows_in_pages_and_closes_twice_without_complaint() = Db.connect().use { c ->
        c.autoCommit = false
        try {
            val builder = CommandBuilder()
            builder.append("select g from generate_series(1, ").appendParameter(1000).append(") as g order by g")
            val seen = ArrayList<String>()
            val observer = object : StoreObserver { override fun executing(sql: String) { seen.add(sql) } }
            val cursor = RowCursor.open(c, builder, 64, 0L, observer, null)
            var sum = 0L
            var rows = 0
            while (cursor.rows.next()) { sum += cursor.rows.getLong(1); rows++ }
            assertEquals(1000, rows)
            assertEquals(500_500L, sum)
            assertEquals(listOf("select g from generate_series(1, ?) as g order by g"), seen)
            cursor.close()
            cursor.close()
            assertTrue(cursor.rows.isClosed)
        } finally {
            c.rollback()
        }
    }
}
