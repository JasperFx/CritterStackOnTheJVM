package net.jasperfx.marten

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.postgresql.util.ServerErrorMessage
import java.util.UUID

// The upsert the command pipeline writes a decider's snapshot with, on a schema-qualified table of the store's
// schema (#33). It is queued on a session (`DocumentSession.queueOperation`) or added to a unit of work. It is what
// is left of the spikes' operations: the event operations are gone (#43; the store's own are in `.events`), and
// document storage (`snapshot-documents`) replaces this one.

private fun upsertSql(table: DbObjectName) = SqlText()
    .append("insert into ").appendIdentifier(table).append(" (id, data, mt_version) values (?, ?::jsonb, ?) ")
    .append("on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()")
    .toString()

/** An unversioned upsert: one statement, one row affected. */
class UpsertDocument(val table: DbObjectName, val id: UUID, val json: String, val version: UUID) : StorageOperation {
    private val sql = SQL_CACHE.computeIfAbsent(table, ::upsertSql)

    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: cached text built by SqlText from a DbObjectName
        builder.bindUuid(id); builder.bindString(json); builder.bindUuid(version)
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount != 1L) failures.add(CommandException("upsert into $table affected ${result.updateCount} rows", null))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage) = sem.table == table.name.value
    override fun identifies(sem: ServerErrorMessage) = sem.detail?.contains(id.toString()) == true

    // Read by every upsert, written once per table (#27). Document storage keeps its SQL on the store.
    // shared-state: the text is derived from the qualified table name alone, so it is the same for every store
    companion object { private val SQL_CACHE = net.jasperfx.internal.KeyLookup<DbObjectName, String>() }
}
