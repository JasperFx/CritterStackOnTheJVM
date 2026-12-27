package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.RawStatement
import net.jasperfx.weasel.testing.SentBytes
import net.jasperfx.weasel.testing.closedPortals
import net.jasperfx.weasel.testing.messageTypes
import net.jasperfx.weasel.testing.withoutCloses
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.postgresql.ds.PGSimpleDataSource
import org.postgresql.jdbc.PgConnection
import org.postgresql.util.PGobject
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import javax.sql.DataSource

/**
 * The round trip that keeps its answers (#54): the same work as [BatchExecutor.executePage] does through a
 * `PreparedStatement`, compared with it byte for byte, and the answers of the statements ahead of a refused one.
 */
class AnswerKeeperTests {
    /** Takes every page, and keeps the answers of every [Asked]. */
    private class KeepsAll : AnswerKeeper() {
        override fun wants(page: OperationPage) = true
        override fun keeps(operation: StorageOperation) = operation is Asked
    }

    // the driver hands a bytea over as text or, in binary, as an array whose text is its identity
    private companion object {
        fun text(rs: ResultSet): String? = (rs.getObject(1) as? ByteArray)?.contentToString() ?: rs.getString(1)
    }

    /** One statement and what the server answered it. */
    private open class Asked(private val sql: String, private vararg val values: Any?) : StorageOperation {
        val answers = ArrayList<String>()
        override val returnsRows get() = true
        override fun configureCommand(builder: CommandBuilder) {
            builder.appendTemplate(sql) // sql-gate: SQL text written in a test; its values bind as parameters
            for (v in values) when (v) {
                is Null -> builder.bindNull(v.type)
                is Long -> builder.bindLong(v)
                is Int -> builder.bindInt(v)
                is Boolean -> builder.bindBoolean(v)
                is String -> builder.bindString(v)
                is UUID -> builder.bindUuid(v)
                else -> builder.bindObject(v!!)
            }
        }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            val rs = result.resultSet
            if (rs == null) answers.add("updated ${result.updateCount}, at ${result.statementIndex}/${result.localIndex}")
            else while (rs.next()) answers.add("${text(rs)}, at ${result.statementIndex}/${result.localIndex}")
        }
    }

    private data class Null(val type: Int)

    private fun page(vararg operations: StorageOperation): UnitOfWork = UnitOfWork(PagingOptions(maxOperations = 5000)).also { u -> operations.forEach(u::add); u.build() }

    /** For `executePage` alone, which takes no connection of its own. */
    private fun executor(keeper: AnswerKeeper?) = BatchExecutor(PGSimpleDataSource()).also { it.answerKeeper = keeper }

    /** What a piece of work gave, and every byte it sent. */
    private class Ran(val answers: List<Any?>, val sent: ByteArray)

    /** A connection that records what it sends, for one of the two ways of sending a page. */
    private inner class Side(private val keeper: AnswerKeeper?, extra: Map<String, String>) : AutoCloseable {
        private val sent = SentBytes("${keeper != null}-${UUID.randomUUID()}")
        private val connection = Db.connect(extra = extra + sent.properties()).also { it.autoCommit = false }
        private val executor = executor(keeper)
        val handled: Int get() = keeper?.handled ?: 0

        /** Seven times, past the driver's threshold for a named statement. */
        fun run(work: (Connection, BatchExecutor) -> Any?): Ran {
            sent.reset()
            val answers = (1..7).map { round ->
                val answer = try { work(connection, executor) } catch (e: Exception) { describe(e) }
                if (round % 2 == 0) connection.commit() else connection.rollback()
                answer
            }
            return Ran(answers, withoutCloses(sent.take()))
        }

        override fun close() { connection.close(); sent.close() }
    }

    /** Runs the same work both ways, on two connections with the same settings and the same history. */
    private inner class Both(private val extra: Map<String, String> = emptyMap()) : AutoCloseable {
        private val ordinary = Side(null, extra)
        private val kept = Side(KeepsAll(), extra)

        /** The bytes, the answers and the failures are the same, and the handler was used, or not. */
        fun compare(name: String, handled: Boolean = true, work: (Connection, BatchExecutor) -> Any?) {
            val before = kept.handled
            val expected = ordinary.run(work)
            val actual = kept.run(work)
            assertEquals(expected.answers, actual.answers, "$extra: $name")
            assertEquals(messageTypes(expected.sent), messageTypes(actual.sent), "$extra: $name: the same messages")
            assertArrayEquals(expected.sent, actual.sent, "$extra: $name: the same bytes")
            assertEquals(handled, kept.handled > before, "$extra: $name: went through the handler")
        }

        override fun close() { ordinary.close(); kept.close() }
    }

    private fun describe(e: Throwable): String = generateSequence(e) { it.cause }.joinToString(" <- ") {
        "${it.javaClass.simpleName}: ${it.message}, ${(it as? SQLException)?.sqlState}, ${(it as? CommandException)?.statementIndex}, ${(it as? SQLException)?.nextException}"
    }

    /** Every setting side by side, on connections of its own. */
    private fun underEverySetting(check: (Both) -> List<() -> Unit>) = Executors.newFixedThreadPool(6).use { threads ->
        val running = settings.map { extra -> threads.submit(Runnable { Both(extra).use { assertAll(check(it)) } }) }
        assertAll(running.map { r -> { try { r.get(); Unit } catch (e: ExecutionException) { throw e.cause!! } } })
    }

    private fun ask(vararg questions: () -> Asked): (Connection, BatchExecutor) -> Any? = { c, executor ->
        val asked = questions.map { it() }
        val work = page(*asked.toTypedArray())
        executor.executePage(c, work.page(0), work.failures)
        assertEquals(0, work.failures.size)
        asked.map { it.answers }
    }

    private val settings = listOf(
        emptyMap(),
        mapOf("stringtype" to "unspecified"),
        mapOf("binaryTransfer" to "false"),
        mapOf("binaryTransferDisable" to "INT2,INT4,INT8,FLOAT4,FLOAT8,NUMERIC,UUID,INT8_ARRAY,TEXT_ARRAY,VARCHAR_ARRAY,UUID_ARRAY"),
        mapOf("binaryTransferEnable" to "NUMERIC,UUID_ARRAY"),
        mapOf("preferQueryMode" to "extendedForPrepared"),
        mapOf("preferQueryMode" to "extendedCacheEverything"),
        mapOf("prepareThreshold" to "1"),
        mapOf("prepareThreshold" to "0"),
        mapOf("defaultRowFetchSize" to "2"),
        mapOf("defaultRowFetchSize" to "2", "adaptiveFetch" to "true", "maxResultBuffer" to "1M"),
        mapOf("queryTimeout" to "20"),
    )

    private fun longs(vararg v: Long) = PooledLongArray(8).also { a -> a.count = v.size; v.forEachIndexed { i, l -> a[i] = l } }
    private fun strings(vararg v: String?) = PooledStringArray(8).also { a -> a.count = v.size; v.forEachIndexed { i, s -> a[i] = s } }
    private fun uuids(vararg v: UUID) = PooledUuidArray(8).also { a -> a.count = v.size; v.forEachIndexed { i, u -> a[i] = u } }

    private val id = UUID.fromString("0198a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b")

    /** Every kind of value the store, its integrations and an application's own SQL bind. */
    private val values: List<Any> = listOf(
        42L, 42, true, false, "text with 'quotes', ünïcode and 😀", "", id,
        longs(1, 2, 3), longs(), strings("a", null, "ü"), uuids(id), longArrayOf(4, 5), longArrayOf(), intArrayOf(6, 7),
        arrayOf("x", null, "y z"), arrayOf<String?>(), arrayOf(1L, null), arrayOf(1, 2), arrayOf<Short>(1), arrayOf(1.5), arrayOf(2.5f), arrayOf(true, null),
        7.toShort(), 8.toByte(), 1.25f, 0.1f, 2.5, Double.NaN, BigDecimal("12345.6789"), BigDecimal("1E+5"), BigInteger("123456789012345678901234567890"),
        'c', byteArrayOf(0, 1, -1), LocalDate.of(2026, 12, 27), LocalDate.of(1, 1, 1), LocalTime.of(1, 2, 3, 456789000), OffsetTime.of(1, 2, 3, 0, ZoneOffset.ofHours(2)),
        LocalDateTime.of(2026, 12, 27, 1, 2, 3, 456789123), OffsetDateTime.of(2026, 12, 27, 1, 2, 3, 4000, ZoneOffset.ofHours(-5)),
        OffsetDateTime.MIN, OffsetDateTime.MAX, Timestamp.from(Instant.parse("2026-12-27T01:02:03.456789Z")),
        PGobject().apply { type = "jsonb"; value = "{\"a\": 1}" }, PGobject().apply { type = "int4range"; value = "[1,5)" }, PGobject().apply { type = "jsonb" },
    ) + listOf(
        Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.VARCHAR, Types.CHAR, Types.NUMERIC, Types.DOUBLE, Types.REAL, Types.BOOLEAN, Types.DATE, Types.TIME,
        Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE, Types.VARBINARY, Types.OTHER, Types.NULL, Types.ARRAY, Types.SQLXML,
    ).map(::Null)

    private fun nameOf(v: Any) = if (v is Null) v.toString() else "${v.javaClass.simpleName} $v"

    @Test
    fun every_kind_of_value_is_sent_as_the_statement_sends_it() {
        underEverySetting { both -> values.map { value -> { both.compare(nameOf(value), work = ask({ Asked("select ?", value) }, { Asked("select 1") })) } } }
    }

    @Test
    fun values_and_settings_the_handler_does_not_rebuild_take_the_ordinary_path_and_are_sent_all_the_same() {
        val question = ask({ Asked("select ?", 1L) }, { Asked("select 1") })
        Both().use { both ->
            fun ordinary(name: String, value: Any) = both.compare(name, handled = false, work = ask({ Asked("select ?", value) }, { Asked("select 1") }))
            ordinary("a two-dimensional array", arrayOf(arrayOf(1L), arrayOf(2L)))
            ordinary("a java.sql.Date", java.sql.Date.valueOf("2026-12-27"))
            ordinary("a map", mapOf("a" to "b"))
            ordinary("an object no driver knows", StringBuilder("x"))
            ordinary("a type name the server does not have", PGobject().apply { type = "nosuchtype"; value = "1" })
            // refused by the driver as the value is bound: nothing was sent
            both.compare("a value too many", handled = false, work = ask({ Asked("select 1") }, { Asked("select 1", 5L) }))
        }
        Both(mapOf("prepareThreshold" to "-1")).use { it.compare("forced binary transfer", handled = false, work = question) }
        Both(mapOf("preferQueryMode" to "simple")).use { both ->
            both.compare("simple query mode", work = question)
            both.compare("an array in simple query mode", handled = false, work = ask({ Asked("select ?", longArrayOf(1)) }, { Asked("select 1") }))
        }
    }

    private val shapes: List<Pair<String, (Connection, BatchExecutor) -> Any?>> = listOf(
        "one statement" to ask({ Asked("select 1") }),
        "counts and rows" to ask(
            { Asked("create temp table if not exists kept (id bigint primary key, name text) on commit drop") },
            { Asked("insert into kept select generate_series(1, ?::int)", 5) },
            { Asked("select id from kept order by id") },
            { Asked("update kept set name = ? where id > ?", "x", 2L) },
            { Asked("delete from kept where id = ? returning name", 5L) },
            { Asked("delete from kept") },
        ),
        "700 statements" to ask(*Array(700) { i -> { if (i % 3 == 0) Asked("select ?", i) else Asked("select set_config('a.b', ?, true)", "$i") } }),
        "700 statements with a large value each" to ask(*Array(700) { i -> { Asked("select length(?)", "x".repeat(200) + i) } }),
        "a result of many rows" to ask({ Asked("select generate_series(1, 5000)") }, { Asked("select 2") }),
        "a warning" to ask({ Asked("select 1") }, { Asked("do $$ begin raise warning 'careful'; end $$") }, { Asked("select 2") }),
        "refused at the end" to ask({ Asked("select ?", 1L) }, { Asked("select 1 / ?::int", 0) }),
        "refused in the middle" to ask({ Asked("select 1") }, { Asked("select 1 / 0") }, { Asked("select 2") }),
        "a table that is not there" to ask({ Asked("select 1") }, { Asked("select * from nosuchtable") }),
        "a key that is taken" to ask(
            { Asked("create temp table if not exists kept (id bigint primary key) on commit drop") },
            { Asked("insert into kept values (1)") },
            { Asked("insert into kept values (1)") },
        ),
        "a value short" to ask({ Asked("select ?") }, { Asked("select 1") }),
        "more results than statements" to ask({ Asked("select 1") }, { Asked("select 2; select 3") }),
        "fewer results than statements" to ask({ Asked("select 1") }, { Asked("/* nothing */") }),
        "in a transaction that was already refused" to { c, executor ->
            try { c.createStatement().use { it.execute("select 1 / 0") } } catch (_: SQLException) {}
            ask({ Asked("select 1") }, { Asked("select 2") })(c, executor)
        },
        "in autocommit" to { c, executor ->
            c.rollback()
            c.autoCommit = true
            try { ask({ Asked("select 1") }, { Asked("select 1 / ?::int", 0) })(c, executor) } finally { c.autoCommit = false }
        },
        "read only" to { c, executor ->
            c.rollback()
            c.isReadOnly = true
            try { ask({ Asked("select 1") }, { Asked("create temp table t (id int)") }, { Asked("create table kept_ro (id int)") })(c, executor) } finally { c.rollback(); c.isReadOnly = false }
        },
    )

    @Test
    fun every_shape_of_page_sends_the_same_bytes_and_gives_the_same_answers_and_failures() {
        underEverySetting { both -> shapes.map { (name, work) -> { both.compare(name, work = work) } } }
    }

    /**
     * With a fetch size every statement has a portal of its own. The driver closes one when its statement is done, and
     * leaves the portal of a refused statement to the garbage collector, whichever way the page was sent.
     */
    @Test
    fun as_many_portals_are_closed_as_the_statement_closes() {
        fun closed(keeper: AnswerKeeper?, work: (Connection, BatchExecutor) -> Any?): Int {
            val sent = SentBytes("portals-${UUID.randomUUID()}")
            return Db.connect(extra = mapOf("defaultRowFetchSize" to "2") + sent.properties()).use { c ->
                c.autoCommit = false
                sent.reset() // the message that opens a connection has no type
                val executor = executor(keeper)
                repeat(3) { try { work(c, executor) } catch (_: Exception) { }; c.rollback() }
                var closed = 0
                val until = System.nanoTime() + 10_000_000_000
                do { // until the collector finds no more
                    repeat(3) { System.gc(); Thread.sleep(20) }
                    c.createStatement().use { it.fetchSize = 0; it.execute("select 1") } // with no portal of its own
                    val more = closedPortals(sent.take())
                    closed += more
                } while (more > 0 && System.nanoTime() < until)
                closed
            }.also { sent.close() }
        }
        var most = 0
        for ((name, work) in shapes) {
            val ordinary = closed(null, work)
            assertEquals(ordinary, closed(KeepsAll(), work), name)
            most = maxOf(most, ordinary)
        }
        assertTrue(most >= 2100, "700 statements three times, so portals were counted: $most")
    }

    @Test
    fun a_refused_page_gives_the_operations_ahead_of_the_refusal_their_answers_and_no_other() {
        Db.connect().use { c ->
            c.autoCommit = false
            val executor = executor(KeepsAll())
            val first = Asked("select 11")
            val notKept = RawStatement("select 12", true)
            val second = Asked("select 13")
            val refused = Asked("select 1 / 0")
            val behind = Asked("select 14")
            val work = page(first, notKept, second, refused, behind)
            val e = assertThrows(CommandException::class.java) { executor.executePage(c, work.page(0), work.failures) }
            assertEquals("22012", (e.cause as SQLException).sqlState)
            assertEquals(listOf("11, at 0/0"), first.answers)
            assertEquals(listOf("13, at 2/0"), second.answers)
            assertEquals(-1, notKept.rowsSeen, "not one of those the keeper keeps")
            assertEquals(emptyList<String>(), refused.answers)
            assertEquals(emptyList<String>(), behind.answers)
            assertEquals(0, work.failures.size)
            c.rollback()

            // through the statement, the driver drops them
            executor.answerKeeper = null
            val dropped = Asked("select 11")
            val again = page(dropped, Asked("select 1 / 0"))
            assertThrows(CommandException::class.java) { executor.executePage(c, again.page(0), again.failures) }
            assertEquals(emptyList<String>(), dropped.answers)
        }
    }

    @Test
    fun an_answer_that_cannot_be_read_does_not_hide_the_refusal() {
        Db.connect().use { c ->
            c.autoCommit = false
            val unreadable = object : Asked("select 'x'") {
                override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) { result.resultSet!!.next(); result.resultSet!!.getLong(1) }
            }
            val behind = Asked("select 2")
            val work = page(unreadable, behind, Asked("select 1 / 0"))
            val e = assertThrows(CommandException::class.java) { executor(KeepsAll()).executePage(c, work.page(0), work.failures) }
            assertEquals("22012", (e.cause as SQLException).sqlState)
            assertEquals(listOf("2, at 1/0"), behind.answers)
        }
    }

    // ---- limits ----

    @Test
    fun the_command_timeout_cancels_the_page_and_keeps_what_was_answered() {
        Db.connect().use { c ->
            c.autoCommit = false
            val first = Asked("select 11")
            val work = page(first, Asked("select pg_sleep(20)"))
            val started = System.nanoTime()
            val e = assertThrows(CommandException::class.java) { executor(KeepsAll()).executePage(c, work.page(0), work.failures, 300) }
            assertTrue(System.nanoTime() - started < 10_000_000_000)
            assertEquals("57014", (e.cause as SQLException).sqlState)
            assertEquals(listOf("11, at 0/0"), first.answers)
            c.rollback()
            c.createStatement().use { it.execute("select 1") }
        }
    }

    @Test
    fun a_connection_with_a_limit_of_its_own_keeps_it_unless_the_caller_has_one() {
        Db.connect(extra = mapOf("queryTimeout" to "1")).use { c ->
            c.autoCommit = false
            val executor = executor(KeepsAll())
            val slow = page(Asked("select 11"), Asked("select pg_sleep(20)"))
            val e = assertThrows(CommandException::class.java) { executor.executePage(c, slow.page(0), slow.failures) }
            assertEquals("57014", (e.cause as SQLException).sqlState)
            c.rollback()
            val patient = page(Asked("select 11"), Asked("select pg_sleep(1.3)"))
            executor.executePage(c, patient.page(0), patient.failures, 15_000)
        }
    }

    /** A cancel already sent when the statement ends must not hit the connection's next statement. */
    @Test
    fun a_late_cancel_hits_no_later_statement() {
        val executor = executor(KeepsAll())
        val cancelled = AtomicInteger()
        val threads = List(8) { lane ->
            Thread.ofVirtual().unstarted {
                Db.connect().use { c ->
                    c.autoCommit = false
                    repeat(40) { round ->
                        val work = page(Asked("select 1"), Asked("select pg_sleep(?)", 0.024 + (lane + round) % 8 * 0.001)) // ends around the limit
                        try {
                            executor.executePage(c, work.page(0), work.failures, 30)
                        } catch (e: CommandException) {
                            assertEquals("57014", (e.cause as SQLException).sqlState)
                            cancelled.incrementAndGet()
                        }
                        c.rollback()
                        c.createStatement().use { it.execute("select pg_sleep(0.002)") }
                    }
                }
            }
        }
        val failed = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        threads.forEach { t -> t.setUncaughtExceptionHandler { _, e -> failed.add(e) }; t.start() }
        threads.forEach(Thread::join)
        assertEquals(emptyList<Throwable>(), failed.toList())
        assertTrue(cancelled.get() in 1..319, "some ended before their limit and some did not: ${cancelled.get()}")
    }

    // ---- a statement whose plan is out of date ----

    /** `cached plan must not change result type`. HikariCP evicts a connection it sees that on, and does not see this. */
    @Test
    fun a_named_statement_the_server_refuses_as_out_of_date_is_parsed_again_the_next_time() {
        fun states(keeper: AnswerKeeper?): List<String?> {
            Db.exec("drop table if exists answer_keeper_plan")
            Db.exec("create table answer_keeper_plan (id int)")
            Db.dataSource(maxPool = 1, extra = mapOf("prepareThreshold" to "1")).use { pool ->
                val executor = BatchExecutor(pool, RetryPolicy.Once).also { it.answerKeeper = keeper }
                fun ask(): String? = try {
                    executor.execute(UnitOfWork().add(Asked("select 1")).add(Asked("select * from answer_keeper_plan")))
                    null
                } catch (e: CommandException) {
                    (e.cause as SQLException).sqlState
                }
                val before = listOf(ask(), ask())
                Db.exec("alter table answer_keeper_plan alter column id type text")
                return before + ask() + ask()
            }
        }
        try {
            assertEquals(listOf(null, null, "0A000", null), states(null))
            assertEquals(listOf(null, null, "0A000", null), states(KeepsAll()))
        } finally {
            Db.exec("drop table if exists answer_keeper_plan")
        }
    }

    // ---- connections and drivers it cannot use ----

    private fun wrapped(target: Connection, unwraps: () -> Boolean, asked: AtomicInteger = AtomicInteger()): Connection =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "isWrapperFor" -> { asked.incrementAndGet(); unwraps() }
                "unwrap" -> if (unwraps()) target else throw SQLException("not a wrapper")
                else -> try { method.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
            }
        } as Connection

    private fun refusedBehindAnAnswer(connection: Connection, executor: BatchExecutor): List<String> {
        val first = Asked("select 11")
        val work = page(first, Asked("select 1 / 0"))
        assertThrows(CommandException::class.java) { executor.executePage(connection, work.page(0), work.failures) }
        connection.rollback()
        return first.answers
    }

    @Test
    fun a_connection_that_does_not_unwrap_takes_the_ordinary_path_and_is_asked_once() {
        Db.connect().use { c ->
            c.autoCommit = false
            val keeper = KeepsAll()
            val executor = executor(keeper)
            val asked = AtomicInteger()
            repeat(3) { assertEquals(emptyList<String>(), refusedBehindAnAnswer(wrapped(c, { false }, asked), executor)) }
            assertEquals(1, asked.get(), "the store remembers the class")
            assertEquals(0, keeper.handled)
            assertNull(keeper.unlinkedBy)
            assertEquals(listOf("11, at 0/0"), refusedBehindAnAnswer(c, executor), "a connection of the driver's own still works")
        }
    }

    @Test
    fun a_connection_that_unwraps_goes_through_the_handler() {
        Db.connect().use { c ->
            c.autoCommit = false
            val executor = executor(KeepsAll())
            repeat(2) { assertEquals(listOf("11, at 0/0"), refusedBehindAnAnswer(wrapped(c, { true }), executor)) }
        }
    }

    @Test
    fun a_connection_that_is_closed_fails_as_it_does_today() {
        fun failure(keeper: AnswerKeeper?, close: (Connection) -> Unit, of: () -> Connection): String {
            val c = of()
            close(c)
            val work = page(Asked("select 1"), Asked("select 2"))
            return describe(assertThrows(SQLException::class.java) { executor(keeper).executePage(c, work.page(0), work.failures) })
        }
        assertEquals(failure(null, Connection::close) { Db.connect() }, failure(KeepsAll(), Connection::close) { Db.connect() })
        Db.dataSource(maxPool = 1).use { pool ->
            assertEquals(failure(null, Connection::close) { pool.connection }, failure(KeepsAll(), Connection::close) { pool.connection })
        }
    }

    @Test
    fun a_driver_that_does_not_link_before_the_page_is_sent_costs_the_store_the_handler_and_nothing_else() {
        Db.connect().use { c ->
            c.autoCommit = false
            val keeper = KeepsAll()
            val executor = executor(keeper)
            var tries = 0
            val missing = NoSuchMethodError("org.postgresql.core.QueryExecutor.execute")
            keeper.probe = { sent -> if (!sent) { tries++; throw missing } }
            val asked = Asked("select 11")
            val work = page(asked, Asked("select 2"))
            executor.executePage(c, work.page(0), work.failures)
            assertEquals(listOf("11, at 0/0"), asked.answers, "answered once, on the ordinary path")
            assertSame(missing, keeper.unlinkedBy)
            assertEquals(emptyList<String>(), refusedBehindAnAnswer(c, executor))
            assertEquals(1, tries, "and never tried again")
            assertEquals(0, keeper.handled)
        }
    }

    @Test
    fun a_driver_that_does_not_link_after_the_page_was_sent_fails_the_unit_of_work_and_does_not_run_it_twice() {
        Db.exec("drop table if exists answer_keeper_unlinked")
        Db.exec("create table answer_keeper_unlinked (id int)")
        try {
            Db.dataSource(maxPool = 1).use { pool ->
                val keeper = KeepsAll()
                val executor = BatchExecutor(pool).also { it.answerKeeper = keeper }
                val missing = AbstractMethodError("org.postgresql.core.ResultHandler")
                var sent = 0
                keeper.probe = { after -> if (after) { sent++; throw missing } }
                fun save() = executor.execute(UnitOfWork().add(Asked("insert into answer_keeper_unlinked values (1)")).add(Asked("select 1")))
                assertSame(missing, assertThrows(AbstractMethodError::class.java) { save() })
                assertEquals(1, sent)
                assertEquals(1, executor.lastAttempts, "an Error is never re-run")
                assertEquals(0, Db.scalarLong("select count(*) from answer_keeper_unlinked"), "and it is rolled back")
                assertSame(missing, keeper.unlinkedBy)
                save()
                assertEquals(1, sent, "the next save takes the ordinary path")
                assertEquals(1, Db.scalarLong("select count(*) from answer_keeper_unlinked"))
            }
        } finally {
            Db.exec("drop table if exists answer_keeper_unlinked")
        }
    }

    @Test
    fun the_driver_on_the_class_path_has_what_the_handler_calls_and_a_missing_method_is_found_out() {
        DriverShape.check()
        assertThrows(NoSuchMethodError::class.java) { DriverShape.method(PgConnection::class.java, "nosuchmethod", Void.TYPE) }
        assertThrows(NoSuchMethodError::class.java) { DriverShape.method(PgConnection::class.java, "cancelQuery", Int::class.javaPrimitiveType!!) }
        assertThrows(NoSuchMethodError::class.java) { DriverShape.method(PgConnection::class.java, "cancelQuery", Void.TYPE, String::class.java) }
        // a method the contract gained, and one it lost
        assertThrows(AbstractMethodError::class.java) { DriverShape.handles(Grown::class.java, HandlesLess::class.java) }
        assertThrows(NoSuchMethodError::class.java) { DriverShape.handles(Runnable::class.java, HandlesMore::class.java) }
    }

    private interface Grown { fun handleOld(); fun handleNew() }
    private abstract class HandlesLess : Grown { override fun handleOld() {} }
    private class HandlesMore : Runnable { override fun run() {}; fun handleGone(status: String) = Unit.also { check(status.isNotEmpty()) } }

    // ---- pools ----

    @Test
    fun a_pooled_connection_given_back_with_work_open_is_still_rolled_back() {
        Db.exec("drop table if exists answer_keeper_pooled")
        Db.exec("create table answer_keeper_pooled (id int)")
        try {
            Db.dataSource(maxPool = 1).use { pool ->
                val keeper = KeepsAll()
                val executor = executor(keeper)
                pool.connection.use { c ->
                    c.autoCommit = false
                    val work = page(Asked("insert into answer_keeper_pooled values (1)"), Asked("select 1"))
                    executor.executePage(c, work.page(0), work.failures)
                } // no commit and no rollback: HikariCP's to undo, which it does for a connection it saw used
                assertEquals(1, keeper.handled)
                pool.connection.use { c -> assertTrue(c.autoCommit) }
                assertEquals(0, Db.scalarLong("select count(*) from answer_keeper_pooled"))
            }
        } finally {
            Db.exec("drop table if exists answer_keeper_pooled")
        }
    }

    @Test
    fun a_pooled_connection_is_kept_after_a_refusal_and_replaced_when_it_died() {
        Db.dataSource(maxPool = 1).use { pool ->
            val executor = BatchExecutor(pool, RetryPolicy.Once).also { it.answerKeeper = KeepsAll() }
            fun pid() = pool.connection.use { it.unwrap(PgConnection::class.java).backendPID }
            val first = pid()
            assertThrows(CommandException::class.java) { executor.execute(UnitOfWork().add(Asked("select 1")).add(Asked("select 1 / 0"))) }
            assertEquals(first, pid())
            assertThrows(CommandException::class.java) { executor.execute(UnitOfWork().add(Asked("select 1")).add(Asked("select pg_terminate_backend(pg_backend_pid())"))) }
            assertFalse(first == pid())
        }
    }

    // ---- attempts that were replaced ----

    @Test
    fun an_attempt_that_got_no_connection_sent_nothing_and_is_not_told() {
        Db.dataSource(maxPool = 1).use { pool ->
            var refusals = 2
            val refusing = object : DataSource by pool {
                override fun getConnection(): Connection = if (refusals-- > 0) throw SQLTransientConnectionException("the pool is empty") else pool.connection
            }
            val executor = BatchExecutor(refusing, RetryPolicy(baseDelayMs = 0))
            val told = ArrayList<Throwable>()
            executor.execute(UnitOfWork().add(Asked("select 1")).also { it.onAttemptReplaced = Consumer(told::add) })
            assertEquals(3, executor.lastAttempts)
            assertEquals(emptyList<Throwable>(), told)
        }
    }

    @Test
    fun a_replaced_attempt_is_told_before_the_next_one_is_sent() {
        Db.exec("drop sequence if exists answer_keeper_refusals")
        Db.exec("create sequence answer_keeper_refusals")
        Db.exec("create or replace function answer_keeper_refuse(times int) returns int language plpgsql as \$\$ begin if nextval('answer_keeper_refusals') <= times then raise exception 'victim' using errcode = '40P01'; end if; return 1; end \$\$")
        try {
            Db.dataSource(maxPool = 1).use { pool ->
                val first = Asked("select 11")
                val seen = ArrayList<Pair<String?, Int>>()
                val work = UnitOfWork().add(first).add(Asked("select answer_keeper_refuse(2)"))
                work.onAttemptReplaced = Consumer { e -> seen.add((e.cause as SQLException).sqlState to first.answers.size) }
                val executor = BatchExecutor(pool, RetryPolicy(baseDelayMs = 0)).also { it.answerKeeper = KeepsAll() }
                executor.execute(work)
                assertEquals(3, executor.lastAttempts)
                assertEquals(listOf("40P01" to 1, "40P01" to 2), seen, "with what the attempt was answered already given")
                assertEquals(3, first.answers.size)
            }
        } finally {
            Db.exec("drop function answer_keeper_refuse(int)")
            Db.exec("drop sequence answer_keeper_refusals")
        }
    }
}
