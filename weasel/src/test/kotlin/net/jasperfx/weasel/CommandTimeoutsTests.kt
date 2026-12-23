package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.WireCounter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.postgresql.jdbc.PgStatement
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.sql.Statement

/**
 * The command timeout (#33): the driver's query timer, set in milliseconds on pgJDBC's own statement, and what it
 * costs on the wire next to a server `statement_timeout` sent with the composite.
 */
class CommandTimeoutsTests {
    @Test
    fun whole_seconds_round_up_and_are_never_zero() {
        assertEquals(1, CommandTimeouts.seconds(1))
        assertEquals(1, CommandTimeouts.seconds(1000))
        assertEquals(2, CommandTimeouts.seconds(1001))
        assertEquals(5, CommandTimeouts.seconds(5000))
        assertEquals(Int.MAX_VALUE, CommandTimeouts.seconds(Long.MAX_VALUE - 1000))
    }

    @Test
    fun a_pgjdbc_statement_takes_the_limit_in_milliseconds_and_zero_sets_nothing() {
        Db.connect().use { c ->
            c.prepareStatement("select 1").use { ps ->
                CommandTimeouts.apply(ps, 0)
                assertEquals(0L, (ps as PgStatement).queryTimeoutMs)
                CommandTimeouts.apply(ps, 250)
                assertEquals(250L, ps.queryTimeoutMs)
            }
        }
    }

    @Test
    fun a_pooled_statement_is_unwrapped_to_pgjdbcs() {
        Db.dataSource().use { ds ->
            ds.connection.use { c ->
                c.prepareStatement("select 1").use { ps ->
                    CommandTimeouts.apply(ps, 250)
                    assertEquals(250L, ps.unwrap(PgStatement::class.java).queryTimeoutMs)
                }
            }
        }
    }

    @Test
    fun a_statement_that_is_not_pgjdbcs_gets_whole_seconds_rounded_up() {
        var seconds = -1
        val statement = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Statement::class.java)) { _, method, args ->
            when (method.name) {
                "setQueryTimeout" -> { seconds = args[0] as Int; null }
                "isWrapperFor" -> false
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Statement
        CommandTimeouts.apply(statement, 250)
        assertEquals(1, seconds)
        CommandTimeouts.apply(statement, 2500)
        assertEquals(3, seconds)
    }

    @Test
    fun a_slow_statement_is_cancelled_with_57014_and_the_connection_survives() {
        Db.connect().use { c ->
            c.prepareStatement("select pg_sleep(5)").use { ps ->
                CommandTimeouts.apply(ps, 200)
                val started = System.nanoTime()
                val failure = assertThrows(SQLException::class.java) { ps.execute() }
                val ms = (System.nanoTime() - started) / 1_000_000
                assertEquals(SqlStates.QUERY_CANCELED, failure.sqlState)
                assertTrue(ms < 3_000, "cancelled after $ms ms")
            }
            c.createStatement().use { st -> st.executeQuery("select 41 + 1").use { rs -> rs.next(); assertEquals(42, rs.getInt(1)) } }
        }
    }

    /**
     * The measurement behind the choice of mechanism, on the wire. The driver's timer sends nothing. A server
     * `statement_timeout` scoped to the transaction has to travel with every composite as one more statement.
     */
    @Test
    fun the_drivers_timer_adds_nothing_to_the_wire_and_a_server_setting_adds_a_statement() {
        Db.connect().use { c ->
            c.autoCommit = false
            var timer = 0
            var server = 0
            c.prepareStatement("select 1").use { ps ->
                CommandTimeouts.apply(ps, 5_000)
                WireCounter().use { w ->
                    ps.execute()
                    assertEquals(1, w.syncs.get())
                    timer = w.executes.get()
                }
            }
            c.rollback()
            c.prepareStatement("select set_config('statement_timeout', ?, true);select 1").use { ps ->
                ps.setString(1, "5000")
                WireCounter().use { w ->
                    ps.execute()
                    assertEquals(1, w.syncs.get())
                    server = w.executes.get()
                }
            }
            c.rollback()
            assertEquals(timer + 1, server, "the server setting is one more Parse, Bind and Execute in every composite")
        }
    }
}
