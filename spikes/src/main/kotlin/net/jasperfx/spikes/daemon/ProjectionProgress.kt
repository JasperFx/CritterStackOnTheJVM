package net.jasperfx.spikes.daemon

import net.jasperfx.events.daemon.ProgressionProgressOutOfOrderException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.projections.ShardName
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.ResultSet

/** A shard's row of `mt_event_progression`. */
class ProjectionProgress(private val store: DocumentStore, private val shard: ShardName) {
    private val table: DbObjectName =
        EventTables.name(Identifier.of(store.options.events.databaseSchemaName), "mt_event_progression")

    /** The last sequence this shard committed, 0 for none. One round trip. */
    fun read(): Long {
        val query = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        query.commandTimeoutMillis = store.options.commandTimeout.toMillis()
        var sequence = 0L
        query.enlist(object : QueryHandler<Long> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.append("select last_seq_id from ").appendIdentifier(table).append(" where name = ").appendParameter(shard.identity())
            }

            override fun handle(rs: ResultSet, index: Int): Long {
                if (rs.next()) sequence = rs.getLong(1)
                return sequence
            }
        })
        query.execute()
        return sequence
    }

    /**
     * The move from [floor] to [ceiling]: Marten's `InsertProjectionProgress` from 0 and `UpdateProjectionProgress`
     * after that. It holds the row's lock until the page commits, and it matches only a row that is still at [floor],
     * so of two writers of one range the second changes nothing: [ProgressionProgressOutOfOrderException].
     */
    fun advance(floor: Long, ceiling: Long): StorageOperation = if (floor == 0L) First(ceiling) else Next(floor, ceiling)

    private inner class First(private val ceiling: Long) : StorageOperation {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("delete from ").appendIdentifier(table).append(" where name = ").appendParameter(shard.identity())
                .append(" and last_seq_id = 0")
            builder.startNewCommand()
            builder.append("insert into ").appendIdentifier(table).append(" (name, last_seq_id) values (")
                .appendParameter(shard.identity()).append(", ").appendParameter(ceiling).append(")")
        }

        override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == table.name.value

        override fun transform(e: PSQLException): Throwable? =
            if (e.sqlState == UNIQUE_VIOLATION) outOfOrder(0, ceiling).also { it.initCause(e) } else null
    }

    private inner class Next(private val floor: Long, private val ceiling: Long) : StorageOperation {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("update ").appendIdentifier(table).append(" set last_seq_id = ").appendParameter(ceiling)
                .append(", last_updated = transaction_timestamp() where name = ").appendParameter(shard.identity())
                .append(" and last_seq_id = ").appendParameter(floor)
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount == 0L) failures.add(outOfOrder(floor, ceiling))
        }
    }

    private fun outOfOrder(floor: Long, ceiling: Long) = ProgressionProgressOutOfOrderException(shard.identity(), floor, ceiling)

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
    }
}
