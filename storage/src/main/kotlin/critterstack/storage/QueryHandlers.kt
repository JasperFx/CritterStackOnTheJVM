package critterstack.storage

import critterstack.weasel.*
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource

/** Simple handlers for tests and benchmarks. */
class LoadJson(val table: Identifier, val id: java.util.UUID) : QueryHandler<String> {
    constructor(table: String, id: java.util.UUID) : this(Identifier.of(table), id)
    override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").appendIdentifier(table).append(" where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
}

class StreamVersion(val id: java.util.UUID) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select version from mt_streams where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

class CountRows(val table: Identifier) : QueryHandler<Long> {
    constructor(table: String) : this(Identifier.of(table))
    override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from ").appendIdentifier(table) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

