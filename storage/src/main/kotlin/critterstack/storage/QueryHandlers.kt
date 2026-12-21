package critterstack.storage

import critterstack.weasel.*
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource

/** Simple handlers for tests and benchmarks. */
class LoadJson(val table: String, val id: java.util.UUID) : QueryHandler<String> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").append(table).append(" where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
}

class StreamVersion(val id: java.util.UUID) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select version from mt_streams where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

class CountRows(val table: String) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from ").append(table) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

/** A handler that writes TWO statements (Include-style) and reads both. */
class TwoStatementHandler(val first: String, val second: String) : QueryHandler<Pair<Long, Long>> {
    private var a = 0L
    override val statementCount get() = 2
    override fun configureCommand(builder: CommandBuilder) { builder.append(first); builder.startNewCommand(); builder.append(second) }
    override fun handle(rs: ResultSet, index: Int): Pair<Long, Long>? {
        rs.next()
        return if (index == 0) { a = rs.getLong(1); null } else a to rs.getLong(1)
    }
}
