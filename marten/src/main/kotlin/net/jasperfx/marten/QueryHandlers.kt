package net.jasperfx.marten

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.QueryHandler
import java.sql.ResultSet

/** Simple handlers for tests and benchmarks, on schema-qualified names (#33). */
class LoadJson(val table: DbObjectName, val id: java.util.UUID) : QueryHandler<String> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").appendIdentifier(table).append(" where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
}

class StreamVersion(private val streams: DbObjectName, val id: java.util.UUID) : QueryHandler<Long> {
    /** On the streams of the store with [options]. */
    constructor(options: StoreOptions, id: java.util.UUID) : this(streamsTable(options), id)
    override fun configureCommand(builder: CommandBuilder) { builder.append("select version from ").appendIdentifier(streams).append(" where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

class CountRows(val table: DbObjectName) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from ").appendIdentifier(table) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}
