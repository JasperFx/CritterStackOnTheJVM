package critterstack.storage

import critterstack.storage.testing.Db
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID

/** Step 1: Weasel `BatchBuilderTests` and baseline statements 1-4, with `?` for `$N`. */
class CommandBuilderTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() {
            Db.ensureSchema()
            Db.exec("create schema if not exists batching; drop table if exists batching.thing; create table batching.thing (id int primary key, tag varchar, age int)")
        }
    }

    @Test
    fun can_use_the_batcher() {
        // Weasel's positional half. The named-parameter half (AddParameters) is user-SQL only and out of scope.
        val b = CommandBuilder()
        b.append("delete from batching.thing")
        b.startNewCommand()
        b.append("insert into batching.thing (id, tag, age) values (").appendParameter(4).append(", ").appendParameter("blue").append(", ").appendParameter(10).append(")")
        b.startNewCommand()
        b.append("insert into batching.thing (id, tag, age) values (").appendParameter(5).append(", ").appendParameter("green").append(", ").appendParameter(11).append(")")
        val sql = b.compose(null)
        Db.connect().use { c ->
            c.prepareStatement(sql).use { ps -> b.bind(ps); ps.execute() }
            c.createStatement().executeQuery("select id, tag, age from batching.thing order by id").use { rs ->
                rs.next(); assertEquals(4, rs.getInt(1)); assertEquals("blue", rs.getString(2)); assertEquals(10, rs.getInt(3))
                rs.next(); assertEquals(5, rs.getInt(1)); assertEquals("green", rs.getString(2)); assertEquals(11, rs.getInt(3))
            }
        }
    }

    @Test
    fun parameterless_sql_is_not_discarded_by_the_next_command() {
        // weasel#526
        val b = CommandBuilder()
        b.appendTemplate("delete from batching.thing where tag = 'blue'")
        b.startNewCommand()
        b.appendTemplate("insert into batching.thing (id) values (?)"); b.bindInt(1)
        assertEquals(2, b.statementCount)
        assertEquals("delete from batching.thing where tag = 'blue';insert into batching.thing (id) values (?)", b.sqlText())
    }

    @Test
    fun start_new_command_twice_does_not_make_an_empty_statement() {
        val b = CommandBuilder()
        b.append("select 1"); b.startNewCommand(); b.startNewCommand(); b.append("select 2")
        assertEquals("select 1;select 2", b.sqlText())
        assertEquals(2, b.statementCount)
    }

    @Test
    fun statement_1_parameter_count_restarts_per_statement_and_pgjdbc_renumbers_on_the_wire() {
        val b = CommandBuilder()
        b.append("select ").appendParameter(1L).append(" + ").appendParameter(2L)
        assertEquals(2, b.parameterCount)
        b.startNewCommand()
        b.append("select ").appendParameter(3L)
        assertEquals(1, b.parameterCount)     // Weasel's per-command ParameterCount
        assertEquals(3, b.totalParameterCount) // what pgJDBC checks against 65,535
        // The wire form: each sub-statement is $1.. again. Observed through the TRACE log.
        critterstack.storage.testing.WireCounter().use { w ->
            Db.connect().use { c -> c.prepareStatement(b.compose(null)).use { ps -> b.bind(ps); ps.execute() } }
            val parses = w.lines.filter { it.startsWith("FE=> Parse") }
            assertTrue(parses.any { it.contains("query=\"select \$1 + \$2\"") }, parses.toString())
            assertTrue(parses.any { it.contains("query=\"select \$1\"") }, parses.toString())
        }
    }

    @Test
    fun statement_3_binding_is_typed_and_unboxed() {
        val b = CommandBuilder()
        val id = UUID.randomUUID()
        b.append("select ").appendParameter(42L).append("::bigint, ").appendParameter(7).append("::int, ").appendParameter(true)
            .append(", ").appendParameter(id).append(", ").appendJsonb("""{"a":1}""").append("::text")
        Db.connect().use { c ->
            c.prepareStatement(b.compose(null)).use { ps ->
                b.bind(ps)
                ps.executeQuery().use { rs ->
                    rs.next()
                    assertEquals(42L, rs.getLong(1)); assertEquals(7, rs.getInt(2)); assertEquals(true, rs.getBoolean(3))
                    assertEquals(id, rs.getObject(4)); assertEquals("""{"a": 1}""", rs.getString(5))
                }
            }
        }
    }

    @Test
    fun statement_4_pooled_arrays_bind_exactly_count_elements_and_unassigned_slots_are_null() {
        // #5569: a rental arrives holding another unit of work's strings. Only `count` elements are sent, and the
        // visible window is zeroed on rent, so an unassigned slot reaches the server as NULL.
        val rentals = ArrayRentals()
        val dirty = rentals.rentStrings(10)
        for (i in 0 until 10) dirty[i] = "stale-$i"
        rentals.releaseDirty(dirty)

        val tags = rentals.rentStrings(3)
        assertSame(dirty, tags) // the same backing array, re-rented
        assertEquals(16, tags.capacity)
        tags[0] = "a"; tags[2] = "c" // slot 1 deliberately unassigned

        val longs = rentals.rentLongs(2); longs[0] = 10; longs[1] = 20
        val uuids = rentals.rentUuids(2); val u = UUID.randomUUID(); uuids[0] = u
        val empty = rentals.rentStrings(0)

        val b = CommandBuilder()
        b.append("select ").appendParameter(tags).append("::text[], ").appendParameter(longs).append("::bigint[], ")
            .appendParameter(uuids).append("::uuid[], ").appendParameter(empty).append("::text[], ").appendJsonbArray(rentals.rentStrings(1).also { it[0] = """{"x":true}""" }).append("::text")
        Db.connect().use { c ->
            c.prepareStatement(b.compose(null)).use { ps ->
                b.bind(ps)
                ps.executeQuery().use { rs ->
                    rs.next()
                    @Suppress("UNCHECKED_CAST")
                    assertArrayEquals(arrayOf("a", null, "c"), rs.getArray(1).array as Array<Any?>)
                    @Suppress("UNCHECKED_CAST")
                    assertArrayEquals(arrayOf(10L, 20L), rs.getArray(2).array as Array<Any?>)
                    @Suppress("UNCHECKED_CAST")
                    assertArrayEquals(arrayOf(u, null), rs.getArray(3).array as Array<Any?>)
                    assertEquals(0, (rs.getArray(4).array as Array<*>).size)
                    assertEquals("""{"{\"x\": true}"}""", rs.getString(5))
                }
            }
        }
        rentals.releaseAll()
        assertEquals(0, rentals.outstanding)
        assertEquals(0, tags.count) // a released rental reports Count = 0, which is why rentals outlive attempts (#5262)
    }

    @Test
    fun literal_question_mark_operator_is_escaped() {
        val b = CommandBuilder()
        b.append("select ").appendJsonb("""{"k":1}""").append(" ").appendQuestionMarkOperator().append(" ").appendParameter("k")
        Db.connect().use { c -> c.prepareStatement(b.compose(null)).use { ps -> b.bind(ps); ps.executeQuery().use { rs -> rs.next(); assertTrue(rs.getBoolean(1)) } } }
    }

    @Test
    fun composite_cache_returns_the_same_instance_per_shape_and_allocates_nothing_on_a_hit() {
        val cache = CompositeCache(capacity = 4)
        val b = CommandBuilder()
        fun build(n: Int) { b.reset(); repeat(n) { b.startNewCommand(); b.append("select ").appendParameter(it.toLong()) } }
        build(2); val s1 = b.compose(cache)
        build(2); val s2 = b.compose(cache)
        assertSame(s1, s2)
        build(3); val s3 = b.compose(cache)
        assertTrue(s3 !== s1)
        assertEquals(2, cache.shapes); assertEquals(1, cache.hits); assertEquals(2, cache.misses)
        repeat(10) { build(10 + it); b.compose(cache) }
        assertEquals(4, cache.shapes); assertTrue(cache.overflows > 0)
    }

    @Test
    fun rewind_to_mark_takes_back_an_operation() {
        val b = CommandBuilder()
        b.append("select ").appendParameter(1L)
        b.mark()
        b.startNewCommand(); b.append("select ").appendParameter(2L).append(", ").appendParameter("x")
        b.rewindToMark()
        assertEquals("select ?", b.sqlText()); assertEquals(1, b.totalParameterCount); assertEquals(1, b.statementCount)
        b.startNewCommand(); b.append("select 3")
        assertEquals("select ?;select 3", b.sqlText())
        assertNull(null)
    }

    @Test
    fun transaction_control_scan_is_word_bounded() {
        assertTrue(TransactionControl.scan("insert into a values (1);COMMIT"))
        assertTrue(TransactionControl.scan("select 1; end"))
        assertTrue(TransactionControl.scan("prepare transaction 'x'"))
        assertTrue(!TransactionControl.scan("select committed_at, endpoint, prepared, rollbacks from t"))
        assertTrue(!TransactionControl.scan("insert into mt_doc_target (id, data, mt_version) values (?, ?::jsonb, ?)"))
        assertTrue(TransactionControl.scan("select case when x then 1 else 2 end")) // a false positive, which only disables the beyond-Marten replay
    }
}
