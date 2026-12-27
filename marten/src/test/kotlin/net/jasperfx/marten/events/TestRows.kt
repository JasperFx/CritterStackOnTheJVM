package net.jasperfx.marten.events

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import javax.sql.DataSource

/**
 * Marten's `appending_events_workflow_specs.FailingOperation`: a statement the server runs, whose answer the store
 * then refuses, [times] times and no more. A save it fails has read the answers of the statements before it, so
 * its events carry the sequences they drew. Here, and not in the tests, for the reason [TestRows] gives.
 */
internal class FailingOperation(private var times: Int = Int.MAX_VALUE) : StorageOperation {
    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select 1")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (times <= 0) return
        times--
        failures.add(ArithmeticException("Boom!"))
    }
}

/**
 * A statement the server refuses with 40P01, as it refuses the victim of a deadlock, the first [times] times it runs in
 * the test's schema, on whatever connection: the save is rolled back and attempted again. A sequence counts, because a
 * rollback does not undo it. [create] makes both objects.
 */
internal class DeadlockVictim(private val rows: TestRows, private val times: Int) : StorageOperation {
    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select ").appendIdentifier(rows.table("refuse")).append('(').appendParameter(rows.table("refusals").toString()).append("::regclass, ")
            .appendParameter(times).append(')')
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {}

    companion object {
        fun create(rows: TestRows) {
            rows.runDefinition(SqlText().append("create sequence ").appendIdentifier(rows.table("refusals")).toString())
            rows.runDefinition(SqlText().append("create function ").appendIdentifier(rows.table("refuse"))
                .append("(counter regclass, times integer) returns integer language plpgsql as \$\$ begin if nextval(counter) <= times then raise exception 'refused' using errcode = '40P01'; end if; return 1; end \$\$").toString())
        }
    }
}

/**
 * Rows of a test's schema read and changed with plain JDBC, for the tests of `session.events`.
 *
 * It is a file of its own because of the injection gate (#1), which reads every `append(...)` in a file that builds
 * SQL as an append to SQL: a test that calls `events.append(...)` builds no SQL itself and asks here. The column
 * lists, the assignments and the rest of a statement are SQL written in the test; a value is always bound.
 */
internal class TestRows(private val dataSource: () -> DataSource, private val schemaName: () -> String) {
    fun table(name: String): DbObjectName = DbObjectName(Identifier.of(schemaName()), Identifier.of(name))

    /** `select <columns> from <table> <rest>`, each row as the driver gives its columns. */
    fun select(columns: String, table: String, rest: String = "", vararg values: Any?): List<List<Any?>> {
        val sql = SqlText().append("select ").appendFragment(columns).append(" from ").appendIdentifier(table(table))
        if (rest.isNotEmpty()) sql.append(' ').appendFragment(rest)
        return dataSource().connection.use { connection ->
            connection.prepareStatement(sql.toString()).use { statement ->
                values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                statement.executeQuery().use { rs ->
                    val out = ArrayList<List<Any?>>()
                    while (rs.next()) out.add((1..rs.metaData.columnCount).map { rs.getObject(it) })
                    out
                }
            }
        }
    }

    /**
     * Runs [body] while a transaction on a connection of its own holds the row lock [lock] (`for key share`, written
     * in the test) on the rows of [table] that [rest] picks; the lock is given up when [body] ends.
     */
    fun <T> whileHolding(lock: String, table: String, rest: String, vararg values: Any?, body: () -> T): T {
        val sql = SqlText().append("select 1 from ").appendIdentifier(table(table)).append(' ').appendFragment(rest).append(' ').appendFragment(lock)
        return dataSource().connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement(sql.toString()).use { statement ->
                    values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                    statement.executeQuery().use { rs -> check(rs.next()) { "no row to lock" } }
                }
                body()
            } finally {
                connection.rollback()
            }
        }
    }

    /** `update <table> set <assignments> <rest>`; the number of rows it changed. */
    fun update(table: String, assignments: String, rest: String, vararg values: Any?): Int {
        val sql = SqlText().append("update ").appendIdentifier(table(table)).append(" set ").appendFragment(assignments)
        if (rest.isNotEmpty()) sql.append(' ').appendFragment(rest)
        return dataSource().connection.use { connection ->
            connection.prepareStatement(sql.toString()).use { statement ->
                values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    /** `delete from <table> <rest>`; the number of rows it removed. */
    fun delete(table: String, rest: String, vararg values: Any?): Int {
        val sql = SqlText().append("delete from ").appendIdentifier(table(table)).append(' ').appendFragment(rest)
        return dataSource().connection.use { connection ->
            connection.prepareStatement(sql.toString()).use { statement ->
                values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    /** `insert into <table> (<columns>) select <values> from <table> <rest>`: rows copied within one table; the number written. */
    fun insertSelect(table: String, columns: String, selected: String, rest: String, vararg values: Any?): Int {
        val sql = SqlText().append("insert into ").appendIdentifier(table(table)).append(" (").appendFragment(columns).append(") select ")
            .appendFragment(selected).append(" from ").appendIdentifier(table(table)).append(' ').appendFragment(rest)
        return dataSource().connection.use { connection ->
            connection.prepareStatement(sql.toString()).use { statement ->
                values.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    /** The database's own text of a function of the test's schema (`pg_get_functiondef`). */
    /** `select <schema>.<name>(<arguments>)`: [arguments] is SQL written in the test, placeholders and casts. */
    fun functionCall(name: String, arguments: String): String =
        SqlText().append("select ").appendIdentifier(table(name)).append('(').appendFragment(arguments).append(')').toString()

    fun functionDefinition(name: String): String = dataSource().connection.use { connection ->
        connection.prepareStatement(
            "select pg_get_functiondef(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace " +
                "where p.proname = ? and n.nspname = ?",
        ).use { statement ->
            statement.setString(1, name)
            statement.setString(2, schemaName())
            statement.executeQuery().use { rs -> check(rs.next()) { "the schema has no function of that name" }; rs.getString(1) }
        }
    }

    /** How many functions of the test's schema are called [name]: more than one is an overload left behind. */
    fun functionCount(name: String): Long = dataSource().connection.use { connection ->
        connection.prepareStatement("select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where p.proname = ? and n.nspname = ?").use { statement ->
            statement.setString(1, name)
            statement.setString(2, schemaName())
            statement.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    /** Runs a definition the test read back from the database with [functionDefinition] and edited: never a value. */
    fun runDefinition(definition: String) {
        dataSource().connection.use { connection -> connection.createStatement().use { it.execute(definition) } }
    }

    /** The names of the indexes [table] has in the database, the primary key's among them, in order. */
    fun indexNames(table: String): List<String> = dataSource().connection.use { connection ->
        connection.prepareStatement("select indexname from pg_indexes where schemaname = ? and tablename = ? order by indexname").use { statement ->
            statement.setString(1, schemaName())
            statement.setString(2, table)
            statement.executeQuery().use { rs ->
                val out = ArrayList<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }
    }

    /** `create index <name> on <table> (<column>)`: an index made outside the store. */
    fun createIndex(name: String, table: String, column: String) {
        val sql = SqlText().append("create index ").appendIdentifier(Identifier.of(name)).append(" on ").appendIdentifier(table(table))
            .append(" (").appendIdentifier(Identifier.of(column)).append(')')
        dataSource().connection.use { connection -> connection.createStatement().use { it.execute(sql.toString()) } }
    }

    /** `drop index <name>` and `drop sequence <name>`: an object of the store's taken away behind its back. */
    fun dropIndex(name: String) = drop("index", name)
    fun dropSequence(name: String) = drop("sequence", name)

    private fun drop(kind: String, name: String) {
        val sql = SqlText().append("drop ").appendFragment(kind).append(' ').appendIdentifier(table(name))
        dataSource().connection.use { connection -> connection.createStatement().use { it.execute(sql.toString()) } }
    }

    /** Where a sequence of the test's schema starts, or null when there is none of that name. */
    fun sequenceStart(name: String): Long? = dataSource().connection.use { connection ->
        connection.prepareStatement("select start_value from pg_sequences where schemaname = ? and sequencename = ?").use { statement ->
            statement.setString(1, schemaName())
            statement.setString(2, name)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }

    /** How many rows [table] has. */
    fun count(table: String): Long = select("count(*)", table)[0][0] as Long

    /** `mt_streams`' version, type and tenant for one stream, or null when it is not stored. */
    fun streamRow(id: Any): List<Any?>? = select("version, type, tenant_id", "mt_streams", "where id = ?", id).singleOrNull()

    /** `mt_streams.version` of one stream, or null when it is not stored. */
    fun streamVersion(id: Any): Long? = streamRow(id)?.get(0) as Long?

    /** The type PostgreSQL gives a column of a table of the test's schema, or null when there is none. */
    fun columnType(table: String, column: String): String? = dataSource().connection.use { connection ->
        connection.prepareStatement("select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?").use { statement ->
            statement.setString(1, schemaName())
            statement.setString(2, table)
            statement.setString(3, column)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }
}
