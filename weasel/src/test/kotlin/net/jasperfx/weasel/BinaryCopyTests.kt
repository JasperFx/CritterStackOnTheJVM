package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.SQLException
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.UUID

/**
 * [BinaryCopy] (#40): each value in the binary form of its column's type, read back through SQL; rows across the
 * buffer's boundary; and how a copy ends when the server or the caller stops it. Every test works in a temporary
 * table of its own connection, so nothing is left in the database.
 */
class BinaryCopyTests {
    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) } // sql-gate: SQL written in this test

    private fun Connection.one(sql: String): Any? = createStatement().use { st -> // sql-gate: SQL written in this test
        st.executeQuery(sql).use { rs -> if (rs.next()) rs.getObject(1) else null }
    }

    private fun inTransaction(work: (Connection) -> Unit) = Db.connect().use { c ->
        c.autoCommit = false
        try { work(c) } finally { c.rollback() }
    }

    @Test
    fun every_value_arrives_as_its_column_holds_it() = inTransaction { c ->
        c.run("create temporary table copy_values (u uuid, i integer, l bigint, b boolean, d date, t text, v varchar, j jsonb, n integer)")
        val id = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")

        val copy = BinaryCopy.begin(c, "COPY copy_values (u, i, l, b, d, t, v, j, n) FROM STDIN BINARY")
        copy.startRow(9)
        copy.writeUuid(id); copy.writeInt(-42); copy.writeLong(Long.MAX_VALUE); copy.writeBoolean(true); copy.writeDate(LocalDate.of(2026, 12, 24))
        copy.writeText("plain"); copy.writeText("varchar".toByteArray(StandardCharsets.UTF_8))
        copy.writeJsonb("""{"a": [1, 2.5, "x"], "b": null}""".toByteArray(StandardCharsets.UTF_8)); copy.writeNull()
        copy.startRow(9)
        copy.writeNull(); copy.writeInt(Int.MIN_VALUE); copy.writeLong(Long.MIN_VALUE); copy.writeBoolean(false); copy.writeDate(LocalDate.of(1, 1, 1))
        copy.writeText(""); copy.writeNull(); copy.writeJsonb("xx[]yy".toByteArray(StandardCharsets.UTF_8), 2, 2); copy.writeInt(7)
        assertEquals(2L, copy.complete())

        val all = "select concat_ws('|', u::text, i::text, l::text, b::text, d::text, t, v, j::text, n::text) from copy_values"
        assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e|-42|9223372036854775807|true|2026-12-24|plain|varchar|{\"a\": [1, 2.5, \"x\"], \"b\": null}",
            c.one("$all where i = -42")) // sql-gate: a constant of this test
        assertEquals("-2147483648|-9223372036854775808|false|0001-01-01||[]|7", c.one("$all where n = 7")) // sql-gate: a constant of this test
        assertEquals(true, c.one("select n is null from copy_values where i = -42"))
        assertEquals(true, c.one("select u is null and v is null and t = '' from copy_values where n = 7"))
    }

    @Test
    fun text_is_written_as_utf8_whatever_plane_its_characters_are_on() = inTransaction { c ->
        c.run("create temporary table copy_text (n integer, t text)")
        val values = listOf(
            "ascii only",
            "é ñ ü ß — two bytes each, and a dash of three",
            "ジュリエット 中文 한국어",
            "𝄞 🗝 𝔘𝔫𝔦𝔠𝔬𝔡𝔢: pairs of surrogates, four bytes each",
            "tab\there, line\nbreak, back\\slash, \"quotes\", 'apostrophes' and \u0001 a control character",
            "x".repeat(200_000) + "é",
            "",
        )

        val copy = BinaryCopy.begin(c, "COPY copy_text (n, t) FROM STDIN BINARY")
        for ((n, value) in values.withIndex()) { copy.startRow(2); copy.writeInt(n); copy.writeText(value) }
        copy.complete()

        c.createStatement().use { st ->
            st.executeQuery("select n, t, octet_length(t) from copy_text order by n").use { rs ->
                for (value in values) {
                    assertTrue(rs.next())
                    assertEquals(value, rs.getString(2))
                    assertEquals(value.toByteArray(StandardCharsets.UTF_8).size, rs.getInt(3))
                }
                assertFalse(rs.next())
            }
        }
    }

    @Test
    fun a_surrogate_with_no_partner_is_written_as_the_jdk_writes_it() = inTransaction { c ->
        c.run("create temporary table copy_lone (t text)")
        val lone = "a\uD834b" + "\uDD1E"

        val copy = BinaryCopy.begin(c, "COPY copy_lone (t) FROM STDIN BINARY")
        copy.startRow(1); copy.writeText(lone)
        copy.complete()

        assertEquals(String(lone.toByteArray(StandardCharsets.UTF_8), StandardCharsets.UTF_8), c.one("select t from copy_lone"))
    }

    @Test
    fun many_rows_cross_the_buffer_and_a_row_larger_than_it_goes_whole() = inTransaction { c ->
        c.run("create temporary table copy_many (n integer, j jsonb)")
        val small = """{"k": "0123456789012345678901234567890123456789"}""".toByteArray(StandardCharsets.UTF_8)
        val large = ("{\"k\": \"" + "y".repeat(1_000_000) + "\"}").toByteArray(StandardCharsets.UTF_8) // sql-gate: JSON, not SQL

        val copy = BinaryCopy.begin(c, "COPY copy_many (n, j) FROM STDIN BINARY")
        for (n in 0 until 20_000) {
            copy.startRow(2); copy.writeInt(n)
            if (n == 9_999) copy.writeJsonb(large) else copy.writeJsonb(small)
        }
        assertEquals(20_000L, copy.complete())

        assertEquals(20_000L, c.one("select count(*) from copy_many"))
        assertEquals(199_990_000L, c.one("select sum(n)::bigint from copy_many"))
        assertEquals(1_000_000, c.one("select length(j ->> 'k') from copy_many where n = 9999"))
    }

    @Test
    fun a_copy_of_no_rows_is_a_copy() = inTransaction { c ->
        c.run("create temporary table copy_none (n integer)")

        assertEquals(0L, BinaryCopy.begin(c, "COPY copy_none (n) FROM STDIN BINARY").complete())

        assertEquals(0L, c.one("select count(*) from copy_none"))
    }

    @Test
    fun a_value_in_another_types_form_is_refused_by_the_server() {
        // four bytes where a bigint has eight: the server runs out of message, "insufficient data left in message"
        inTransaction { c ->
            c.run("create temporary table copy_short (l bigint)")
            val copy = BinaryCopy.begin(c, "COPY copy_short (l) FROM STDIN BINARY")
            copy.startRow(1); copy.writeInt(1)

            assertEquals("08P01", assertThrows(SQLException::class.java) { copy.complete() }.sqlState)
        }
        // eight bytes where an integer has four: "incorrect binary data format"
        inTransaction { c ->
            c.run("create temporary table copy_long (i integer)")
            val copy = BinaryCopy.begin(c, "COPY copy_long (i) FROM STDIN BINARY")
            copy.startRow(1); copy.writeLong(1L)

            assertEquals("22P03", assertThrows(SQLException::class.java) { copy.complete() }.sqlState)
        }
    }

    @Test
    fun a_row_the_server_refuses_fails_the_copy_and_the_transaction_can_be_rolled_back() = Db.connect().use { c ->
        c.run("create temporary table copy_keyed (id uuid primary key, n integer)")
        c.autoCommit = false
        val id = UUID.randomUUID()
        val copy = BinaryCopy.begin(c, "COPY copy_keyed (id, n) FROM STDIN BINARY")
        copy.startRow(2); copy.writeUuid(id); copy.writeInt(1)
        copy.startRow(2); copy.writeUuid(id); copy.writeInt(2)

        val failure = assertThrows(SQLException::class.java) { copy.complete() }
        copy.cancel(failure) // nothing left to cancel: must not throw, and adds nothing

        assertEquals("23505", failure.sqlState)
        assertEquals(0, failure.suppressed.size)
        c.rollback()
        assertEquals(0L, c.one("select count(*) from copy_keyed"))
    }

    @Test
    fun a_cancelled_copy_fails_its_transaction_which_then_rolls_back_and_the_connection_goes_on() = Db.connect().use { c ->
        c.run("create temporary table copy_cancelled (n integer)")
        c.autoCommit = false
        c.run("insert into copy_cancelled values (-1)")
        val copy = BinaryCopy.begin(c, "COPY copy_cancelled (n) FROM STDIN BINARY")
        for (n in 0 until 50_000) { copy.startRow(1); copy.writeInt(n) } // far past the first flush
        val cause = IllegalStateException("the caller gave up")

        copy.cancel(cause)
        copy.cancel(cause)

        assertEquals(0, cause.suppressed.size)
        assertThrows(IllegalStateException::class.java) { copy.complete() }
        // the server ended the copy with an error, so the transaction is failed, as after any error
        assertEquals("25P02", assertThrows(SQLException::class.java) { c.one("select count(*) from copy_cancelled") }.sqlState)
        c.rollback()
        assertEquals(0L, c.one("select count(*) from copy_cancelled"))
        c.rollback()
    }

    @Test
    fun a_pooled_connection_is_unwrapped_to_pgjdbcs() {
        Db.dataSource().use { pool ->
            pool.connection.use { c ->
                c.autoCommit = false
                c.run("create temporary table copy_pooled (n integer) on commit drop")
                val copy = BinaryCopy.begin(c, "COPY copy_pooled (n) FROM STDIN BINARY")
                copy.startRow(1); copy.writeInt(5)
                assertEquals(1L, copy.complete())
                assertEquals(5, c.one("select n from copy_pooled"))
                c.rollback()
            }
        }
    }

    @Test
    fun a_connection_that_is_not_pgjdbcs_is_refused_by_name() {
        val foreign = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, _ ->
            if (method.name == "unwrap") throw SQLException("not a wrapper") else null
        } as Connection

        val failure = assertThrows(SQLException::class.java) { BinaryCopy.begin(foreign, "COPY t (n) FROM STDIN BINARY") }

        assertTrue(failure.message!!.contains("pgJDBC"))
        assertNull(failure.sqlState)
    }

    @Test
    fun a_date_outside_what_postgresql_holds_is_refused_before_it_is_sent() = Db.connect().use { c ->
        c.run("create temporary table copy_dates (d date)")
        c.autoCommit = false
        val copy = BinaryCopy.begin(c, "COPY copy_dates (d) FROM STDIN BINARY")
        copy.startRow(1)

        val failure = assertThrows(IllegalArgumentException::class.java) { copy.writeDate(LocalDate.MAX) }
        copy.cancel(failure)
        c.rollback()

        assertEquals(0, failure.suppressed.size)
        assertEquals(0L, c.one("select count(*) from copy_dates"))
        c.rollback()
    }

    // ---- #42: the column types of a duplicated field

    @Test
    fun numbers_times_and_intervals_arrive_as_their_columns_hold_them() = inTransaction { c ->
        c.run("create temporary table copy_more (s smallint, r real, d double precision, ts timestamp, tz timestamptz, t time, iv interval)")

        val copy = BinaryCopy.begin(c, "COPY copy_more (s, r, d, ts, tz, t, iv) FROM STDIN BINARY")
        copy.startRow(7)
        copy.writeShort(Short.MIN_VALUE); copy.writeFloat(1.5f); copy.writeDouble(-2.25)
        copy.writeTimestamp(LocalDateTime.of(2026, 12, 24, 10, 11, 12, 123_456_000)); copy.writeTimestampTz(Instant.parse("2026-12-24T10:11:12.654321Z"))
        copy.writeTime(LocalTime.of(23, 59, 58, 999_999_000)); copy.writeInterval(14, 3, 3_723_000_004L)
        copy.startRow(7)
        copy.writeShort(7); copy.writeFloat(Float.MAX_VALUE); copy.writeDouble(Double.MIN_VALUE)
        copy.writeTimestamp(LocalDateTime.of(1999, 12, 31, 23, 59, 59)); copy.writeTimestampTz(Instant.parse("1970-01-01T00:00:00Z"))
        copy.writeTime(LocalTime.MIDNIGHT); copy.writeInterval(0, -2, -1_000_000L)
        assertEquals(2L, copy.complete())

        val all = "select concat_ws('|', s::text, r::text, d::text, ts::text, (tz at time zone 'UTC')::text, t::text, iv::text) from copy_more"
        assertEquals("-32768|1.5|-2.25|2026-12-24 10:11:12.123456|2026-12-24 10:11:12.654321|23:59:58.999999|1 year 2 mons 3 days 01:02:03.000004",
            c.one("$all where s < 0")) // sql-gate: a constant of this test
        assertEquals("7|3.4028235e+38|5e-324|1999-12-31 23:59:59|1970-01-01 00:00:00|00:00:00|-2 days -00:00:01", c.one("$all where s = 7")) // sql-gate: a constant of this test
    }

    @Test
    fun a_numeric_arrives_with_its_digits_and_its_scale() = inTransaction { c ->
        c.run("create temporary table copy_numerics (at integer, n numeric)")
        val values = listOf("0", "0.00", "1", "-1", "12345.678", "0.0001", "0.00001234", "10000", "100000000", "9999.9999", "10000.0001", "-0.5",
            "123456789012345678901234567890.123456789", "-99999999999999999999.00000000000000000001", "1.10", "0.1000000")

        val copy = BinaryCopy.begin(c, "COPY copy_numerics (at, n) FROM STDIN BINARY")
        for ((i, value) in values.withIndex()) { copy.startRow(2); copy.writeInt(i); copy.writeNumeric(BigDecimal(value)) }
        // a negative scale is a whole number
        copy.startRow(2); copy.writeInt(values.size); copy.writeNumeric(BigDecimal("1E+3"))
        assertEquals(values.size + 1L, copy.complete())

        c.createStatement().use { st ->
            st.executeQuery("select at, n::text from copy_numerics order by at").use { rs ->
                for (value in values) { assertTrue(rs.next()); assertEquals(value, rs.getString(2), "the numeric $value") }
                assertTrue(rs.next()); assertEquals("1000", rs.getString(2))
            }
        }
    }

    @Test
    fun an_array_arrives_with_its_elements_its_nulls_and_its_emptiness() = inTransaction { c ->
        c.run("create temporary table copy_arrays (at integer, t text[], v varchar[], i integer[], l bigint[], u uuid[], b boolean[], ts timestamp[], n numeric[])")
        val id = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")

        val copy = BinaryCopy.begin(c, "COPY copy_arrays (at, t, v, i, l, u, b, ts, n) FROM STDIN BINARY")
        copy.startRow(9)
        copy.writeInt(1)
        var mark = copy.beginArray(BinaryCopy.OID_TEXT, 3, true); copy.writeText("a,b"); copy.writeNull(); copy.writeText("say \"hi\" {x}"); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_VARCHAR, 1, false); copy.writeText("only"); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_INTEGER, 3, false); copy.writeInt(1); copy.writeInt(-2); copy.writeInt(3); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_BIGINT, 2, false); copy.writeLong(Long.MAX_VALUE); copy.writeLong(0L); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_UUID, 1, false); copy.writeUuid(id); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_BOOLEAN, 2, false); copy.writeBoolean(true); copy.writeBoolean(false); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_TIMESTAMP, 1, false); copy.writeTimestamp(LocalDateTime.of(2026, 1, 2, 3, 4, 5)); copy.endArray(mark)
        mark = copy.beginArray(BinaryCopy.OID_NUMERIC, 2, false); copy.writeNumeric(BigDecimal("1.50")); copy.writeNumeric(BigDecimal("-20")); copy.endArray(mark)
        copy.startRow(9)
        copy.writeInt(2)
        mark = copy.beginArray(BinaryCopy.OID_TEXT, 0, false); copy.endArray(mark)
        copy.writeNull()
        mark = copy.beginArray(BinaryCopy.OID_INTEGER, 0, false); copy.endArray(mark)
        repeat(5) { copy.writeNull() }
        assertEquals(2L, copy.complete())

        val all = "select concat_ws('|', t::text, v::text, i::text, l::text, u::text, b::text, ts::text, n::text) from copy_arrays"
        assertEquals("{\"a,b\",NULL,\"say \\\"hi\\\" {x}\"}|{only}|{1,-2,3}|{9223372036854775807,0}|{0f8fad5b-d9cb-469f-a165-70867728950e}|{t,f}|" +
            "{\"2026-01-02 03:04:05\"}|{1.50,-20}", c.one("$all where at = 1")) // sql-gate: a constant of this test
        assertEquals("{}|{}", c.one("$all where at = 2")) // sql-gate: a constant of this test
        assertEquals(true, c.one("select v is null and cardinality(t) = 0 and array_length(i, 1) is null from copy_arrays where at = 2"))
    }

    @Test
    fun an_array_of_another_element_type_is_refused_by_the_server() {
        Db.connect().use { c ->
            c.run("create temporary table copy_strict_arrays (t text[])")
            c.autoCommit = false
            val copy = BinaryCopy.begin(c, "COPY copy_strict_arrays (t) FROM STDIN BINARY")
            copy.startRow(1)
            val mark = copy.beginArray(BinaryCopy.OID_VARCHAR, 1, false); copy.writeText("x"); copy.endArray(mark)

            val failure = assertThrows(SQLException::class.java) { copy.complete() }
            assertEquals("42804", failure.sqlState, "a varchar[] is not a text[] to a binary copy")
            c.rollback()
        }
    }

    /** #42: Npgsql sends .NET's earliest and latest date and time as infinity, so a column a .NET store also writes takes them from a copy too. */
    @Test
    fun an_infinite_date_and_an_infinite_timestamp_arrive_as_infinity() = inTransaction { c ->
        c.run("create temporary table copy_infinity (n integer, d date, ts timestamp, tz timestamptz, ds date[])")

        val copy = BinaryCopy.begin(c, "COPY copy_infinity (n, d, ts, tz, ds) FROM STDIN BINARY")
        copy.startRow(5)
        copy.writeInt(1); copy.writeDateInfinity(true); copy.writeTimestampInfinity(true); copy.writeTimestampInfinity(true)
        var mark = copy.beginArray(BinaryCopy.OID_DATE, 2, false); copy.writeDateInfinity(false); copy.writeDate(LocalDate.of(2026, 12, 24)); copy.endArray(mark)
        copy.startRow(5)
        copy.writeInt(2); copy.writeDateInfinity(false); copy.writeTimestampInfinity(false); copy.writeTimestampInfinity(false)
        mark = copy.beginArray(BinaryCopy.OID_DATE, 1, false); copy.writeDateInfinity(true); copy.endArray(mark)
        assertEquals(2L, copy.complete())

        val all = "select concat_ws('|', d::text, ts::text, tz::text, ds::text, isfinite(d)::text, isfinite(ts)::text, isfinite(tz)::text) from copy_infinity"
        assertEquals("infinity|infinity|infinity|{-infinity,2026-12-24}|false|false|false", c.one("$all where n = 1")) // sql-gate: a constant of this test
        assertEquals("-infinity|-infinity|-infinity|{infinity}|false|false|false", c.one("$all where n = 2")) // sql-gate: a constant of this test
    }

    @Test
    fun a_time_outside_what_postgresql_holds_is_refused_before_it_is_sent() = Db.connect().use { c ->
        c.run("create temporary table copy_times (ts timestamp)")
        c.autoCommit = false
        val copy = BinaryCopy.begin(c, "COPY copy_times (ts) FROM STDIN BINARY")
        copy.startRow(1)

        val failure = assertThrows(IllegalArgumentException::class.java) { copy.writeTimestamp(LocalDateTime.MAX) }
        copy.cancel(failure)
        c.rollback()
    }
}
