package net.jasperfx.spikes.sequences

import net.jasperfx.events.EventAppendMode
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.StoreObserver
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/*
 * A file of its own because of the injection gate (#1), which reads every `append(...)` in a file that builds SQL as an
 * append to SQL: the tests call `events.append(...)` and build none.
 */

/** One schema of the study: its store, what the observer was told, and a function that refuses its first calls. */
internal class Bench(val schema: String, private val pool: DataSource) : AutoCloseable {
    val rows = Rows(schema)
    val told = ConcurrentLinkedQueue<Pair<Int, String?>>()
    lateinit var store: DocumentStore

    private val observer = object : StoreObserver {
        override fun eventSequencesUnfilled(events: Int, sqlState: String?) { told.add(events to sqlState) }
    }

    fun fresh(mode: EventAppendMode, tagged: Boolean = false, timeout: Duration? = null, configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore {
        if (::store.isInitialized) store.close()
        told.clear()
        TestSchemas.drop(TestDataSource(), schema)
        store = open(mode, tagged) { if (timeout != null) it.commandTimeout(timeout); configure(it) }
        store.lightweightSession().use { s ->
            s.events.startStream(UUID.randomUUID(), ItemPicked("first", 1))
            s.store(Parcel(title = "taken"))
            s.saveChanges()
        }
        // refuses the first calls with a SQLSTATE the store retries: a sequence counts, because a rollback does not undo it
        rows.exec(SqlText().append("create sequence ").appendIdentifier(rows.name("refusals")))
        rows.exec(SqlText().append("create function ").appendIdentifier(rows.name("refuse")).append("(counter regclass, times integer, state text) returns integer language plpgsql as \$\$ begin if nextval(counter) <= times then raise exception 'refused' using errcode = state; end if; return 1; end \$\$"))
        return store
    }

    /** Another store on the schema, as another process would have. */
    fun open(mode: EventAppendMode, tagged: Boolean = false, configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        StudyModel.options(TestDataSource(), schema, mode, tagged, observer, configure)

    fun stored(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use { s -> s.events.startStream(id, ItemPicked("a", 1), ItemPicked("b", 1)); s.saveChanges() }
    }

    fun study(way: Way) = SequenceStudy(store, pool, way)

    /** Refuses its first [times] calls with 40P01, as the victim of a deadlock is. */
    fun refuses(times: Int) = object : StorageOperation {
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("select ").appendIdentifier(rows.name("refuse")).append('(').appendParameter(rows.name("refusals").toString()).append("::regclass, ")
                .appendParameter(times).append(", '40P01')")
        }
        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {}
        override val returnsRows get() = true
    }

    override fun close() { if (::store.isInitialized) store.close() }
}

/** Refuses the save on the client, after every answer was read. */
internal object RefusesItsAnswer : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select 1") }
    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) { failures.add(ArithmeticException("refused by the client")) }
    override val returnsRows get() = true
}
