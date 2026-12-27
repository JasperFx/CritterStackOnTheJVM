package net.jasperfx.spikes.daemon

import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.postgresql.util.ServerErrorMessage
import java.util.UUID

/**
 * Marten's `OverwriteProjected`, which is how its daemon stores a projected document: the upsert at the version of the
 * last event applied, with no guard. The progression row is the guard of the whole page.
 *
 * The store's own guarded upsert must not be used here. For a snapshot it writes only when `mt_streams` is not ahead
 * of the revision, and a daemon is behind the streams nearly always: a stream goes on while its page is applied, or
 * ends in an event the projection does not handle. The write is then left out without a word.
 *
 * A stand-in: `marten`'s `DocumentStorage` has this write only at the stream's version and not at a given one, and
 * this spike does not change `marten`. It knows a `UUID` id, one tenant and the default metadata columns.
 */
internal class OverwriteProjected<T : Any>(
    private val mapping: DocumentMapping<T>,
    private val serializer: StoreSerializer,
    private val id: UUID,
    private val document: T,
    private val revision: Long,
) : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(mapping.tableName)
            .append(" as d (id, data, mt_dotnet_type, mt_last_modified, mt_version) values (").appendParameter(id)
            .append(", ").appendParameter(serializer.toJson(document))
            .append("::jsonb, ").appendParameter(document.javaClass.name)
            .append(", transaction_timestamp(), ").appendParameter(revision)
            .append(") on conflict (id) do update set data = excluded.data, mt_dotnet_type = excluded.mt_dotnet_type, ")
            .append("mt_last_modified = excluded.mt_last_modified, mt_version = excluded.mt_version")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        // never silent: a projected document that was not written is a wrong document from here on
        if (result.updateCount != 1L) failures.add(IllegalStateException("A projected document was not written"))
    }

    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value
}
