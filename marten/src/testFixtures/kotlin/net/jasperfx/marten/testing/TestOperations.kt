package net.jasperfx.marten.testing

import net.jasperfx.ConcurrencyException
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.SqlStates
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.ResultSet
import java.util.UUID

// Operations and handlers of the executor's tests, on the two tables of `PipelineStore`: statements that fail in
// known ways (a duplicate key, a check, a version that moved) and the reads that check a result. They were among the
// spikes' operations in marten's main code until #43; no production path used them.

/** A plain insert, so a duplicate id is a 23505 the operation translates itself. */
class InsertUser(val table: DbObjectName, val id: UUID, val json: String, val version: UUID, val userName: String?, val age: Int?) : StorageOperation {
    private val sql = SqlText().append("insert into ").appendIdentifier(table)
        .append(" (id, data, mt_version, user_name, age) values (?, ?::jsonb, ?, ?, ?)").toString()

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: text built by SqlText from a DbObjectName
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version); builder.bindString(userName)
        if (age == null) builder.bindNull(java.sql.Types.INTEGER) else builder.bindInt(age)
    }

    override fun transform(e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage ?: return null
        return if (e.sqlState == SqlStates.UNIQUE_VIOLATION && sem.table == table.name.value && sem.constraint == table.name.value + "_pkey")
            DocumentAlreadyExistsException("Document ${table.name.value}/$id already exists", e) else null
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.name.value
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true
}

/** Optimistic update: zero rows affected means the version moved. Uses the statement's OWN count (#5502). */
class OptimisticUpdate(val table: DbObjectName, val id: UUID, val json: String, val expected: UUID, val newVersion: UUID) : StorageOperation {
    private val sql = SqlText().append("update ").appendIdentifier(table)
        .append(" set data = ?::jsonb, mt_version = ?, mt_last_modified = now() where id = ? and mt_version = ?").toString()

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: text built by SqlText from a DbObjectName
        builder.bindString(json); builder.bindUuid(newVersion); builder.bindUuid(id); builder.bindUuid(expected)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount == 0L) failures.add(ConcurrencyException("${table.name.value}/$id was not at version $expected"))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.name.value
}

/** A document's `data`, as text. */
class LoadJson(val table: DbObjectName, val id: java.util.UUID) : QueryHandler<String> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").appendIdentifier(table).append(" where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
}

/** The number of rows in a table. */
class CountRows(val table: DbObjectName) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from ").appendIdentifier(table) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}
