package net.jasperfx.marten

import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.Accounts
import net.jasperfx.marten.testing.InsertUser
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CallerOwnedTransaction
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlStates
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.WireCounter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Duration
import java.util.UUID

/**
 * The command pipeline on sessions and on the store's own schema objects (#33): each attempt opens a session bound to
 * the attempt's transaction, loads through the session's batch, queues the append and the snapshot on the session and
 * saves them as one composite. The events go through the store's own `mt_quick_append_events` into its `mt_streams`
 * and `mt_events`.
 */
class PipelineOnSessionsTests {
    companion object {
        const val METADATA_SCHEMA = "pipeline_metadata"

        @JvmStatic @BeforeAll fun schema() { PipelineStore.reset() }
    }

    @Test
    fun a_command_writes_through_the_stores_own_function_into_its_own_tables() {
        Db.dataSource().use { ds ->
            val pipeline = PipelineStore.pipeline(ds)
            val stream = UUID.randomUUID()
            pipeline.handle(Accounts, Accounts.Open(stream))
            val result = pipeline.handle(Accounts, Accounts.Deposit(stream, 40))

            assertEquals(2L, result.version)
            // Marten's columns: the tenant, the timestamp, the archive flag
            assertEquals(2L, Db.scalarLong(
                "select count(*) from command_pipeline.mt_events where stream_id = ? and tenant_id = '*DEFAULT*' and timestamp > now() - interval '1 hour' and not is_archived", stream))
            assertEquals(2L, Db.scalarLong("select version from command_pipeline.mt_streams where id = ? and tenant_id = '*DEFAULT*'", stream))
            assertEquals(40L, Db.scalarLong("select (data->>'balance')::bigint from command_pipeline.mt_doc_target where id = ?", stream))
            assertEquals(1L, Db.scalarLong(
                "select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = 'command_pipeline' and p.proname = 'mt_quick_append_events' and p.pronargs > 6"),
                "Marten's function, with Marten's parameters")
        }
    }

    @Test
    fun one_command_is_a_load_a_save_and_a_commit_on_the_wire() {
        SingleConnectionDataSource().use { connection ->
            val pipeline = PipelineStore.pipeline(connection)
            val stream = UUID.randomUUID()
            pipeline.handle(Accounts, Accounts.Open(stream)) // the store's first use makes its startup check
            WireCounter().use { wire ->
                pipeline.handle(Accounts, Accounts.Deposit(stream, 5))
                // BEGIN rides with the load; the append and the snapshot are one composite; then the COMMIT
                assertEquals(3, wire.syncs.get(), wire.lines.joinToString("\n"))
            }
        }
    }

    @Test
    fun the_sessions_listeners_run_before_each_save_and_after_the_commit_that_stands() {
        Db.dataSource().use { ds ->
            val calls = ArrayList<String>()
            val listener = object : DocumentSessionListener {
                override fun beforeSaveChanges(session: DocumentSession) { calls.add("before:" + session.pendingChanges.operations().size) }
                override fun afterCommit(session: DocumentSession, commit: ChangeSet) { calls.add("after:" + commit.operations().size) }
            }
            val pipeline = PipelineStore.pipelineBuilder(ds)
                .sessionOptions(SessionOptions.builder().timeout(Duration.ZERO).listener(listener).build()).build()
            val other = PipelineStore.pipeline(ds)
            val stream = UUID.randomUUID().also { other.handle(Accounts, Accounts.Open(it)) }

            // attempt 1 loses to another writer and is rolled back: its after-commit never runs
            pipeline.beforeAppend = CommandPipeline.AttemptHook { attempt, _ -> if (attempt == 1) other.handle(Accounts, Accounts.Deposit(stream, 1000)) }
            val result = pipeline.handle(Accounts, Accounts.Deposit(stream, 7))

            assertEquals(2, result.attempts)
            assertEquals(listOf("before:2", "before:2", "after:2"), calls, "the append and the snapshot, saved twice, committed once")
        }
    }

    /** Marten's `IChangeSet.GetEvents()`, which an outbox's listener reads (Wolverine's `PublishIncomingEventsBeforeCommit`). */
    @Test
    fun a_listener_is_given_a_deciders_events_as_objects_and_the_deciders_json_is_what_is_stored() {
        Db.dataSource().use { ds ->
            for (options in listOf(PipelineOptions.DEFAULTS, PipelineOptions.builder().rerun(RerunMode.BatchReplay).build())) {
                val before = ArrayList<net.jasperfx.events.EventEnvelope<*>>()
                val versions = ArrayList<Long>()
                val listener = object : DocumentSessionListener {
                    override fun beforeSaveChanges(session: DocumentSession) {
                        before.addAll(session.pendingChanges.events())
                        versions.addAll(before.map { it.version() })
                        // asking again gives the same events
                        assertEquals(before.map { it.data() }, session.pendingChanges.events().map { it.data() })
                    }
                }
                val stream = UUID.randomUUID().also { PipelineStore.pipeline(ds).handle(Accounts, Accounts.Open(it)) }
                PipelineStore.pipeline(ds, options, listOf(listener)).handle(Accounts, Accounts.Deposit(stream, 7))

                val event = before.single()
                assertEquals(Accounts.Deposited(7), event.data())
                assertEquals("deposited", event.eventTypeName())
                assertEquals(stream, event.streamId())
                assertEquals(listOf(2L), versions, "known before the save: the version the command read, and one")
                // the event is the one the save wrote
                assertEquals(2L, event.version())
                assertEquals(event.sequence(), Db.scalarLong("select seq_id from command_pipeline.mt_events where id = ?", event.id()))
                assertEquals(1L, Db.scalarLong("select count(*) from command_pipeline.mt_events where id = ? and mt_dotnet_type is null and data = '{\"amount\":7}'::jsonb", event.id()))
            }
        }
    }

    @Test
    fun a_command_is_not_committed_after_a_save_of_its_handler_failed_whatever_the_handler_does() {
        Db.dataSource().use { ds ->
            val refusing = object : DocumentSessionListener {
                override fun beforeSaveChanges(session: DocumentSession) { if (session.pendingChanges.operations().size == 1) error("the listener refuses") }
            }
            val pipeline = PipelineStore.pipeline(ds, PipelineOptions.DEFAULTS, listOf(refusing))
            val id = UUID.randomUUID()
            fun insert(session: DocumentSession, user: UUID) = session.queueOperation(InsertUser(PipelineStore.USER, user, "{}", UUID.randomUUID(), "user-$user", 30))
            val failure = assertThrows(IllegalStateException::class.java) {
                pipeline.execute("", SessionHandler<String, Int> { _, session ->
                    insert(session, id)
                    insert(session, UUID.randomUUID())
                    session.saveChanges() // two operations: accepted, and in the transaction
                    insert(session, UUID.randomUUID())
                    assertThrows(IllegalStateException::class.java) { session.saveChanges() }
                    session.ejectAllPendingChanges()
                    1
                })
            }
            assertEquals("the listener refuses", failure.message)
            assertEquals(0L, Db.scalarLong("select count(*) from command_pipeline.mt_doc_user where id = ?", id))
        }
    }

    @Test
    fun after_commit_waits_for_the_callers_commit_when_the_caller_owns_the_transaction() {
        Db.dataSource().use { ds ->
            val calls = ArrayList<String>()
            val listener = object : DocumentSessionListener {
                override fun afterCommit(session: DocumentSession, commit: ChangeSet) { calls.add("after") }
            }
            val pipeline = PipelineStore.pipelineBuilder(ds)
                .sessionOptions(SessionOptions.builder().timeout(Duration.ZERO).listener(listener).build()).build()
            val stream = UUID.randomUUID()
            ds.connection.use { conn ->
                val tx = CallerOwnedTransaction(conn)
                pipeline.handle(Accounts, Accounts.Open(stream), tx)
                assertEquals(emptyList<String>(), calls, "written, not committed")
                tx.commit()
                assertEquals(listOf("after"), calls)
            }
        }
    }

    @Test
    fun a_session_handler_is_given_the_session_and_its_work_is_saved_in_the_attempts_transaction() {
        Db.dataSource().use { ds ->
            val pipeline = PipelineStore.pipeline(ds)
            val id = UUID.randomUUID()
            val handler = SessionHandler<String, Int> { name, session ->
                session.queueOperation(InsertUser(PipelineStore.USER, id, "{}", UUID.randomUUID(), name, 30))
                session.queueSqlCommand("update command_pipeline.mt_doc_user set age = age + ? where id = ?", 1, id)
                session.pendingChanges.operations().size
            }
            val queued = pipeline.execute("handler-" + id, handler)

            assertEquals(2, queued)
            assertEquals(31L, Db.scalarLong("select age from command_pipeline.mt_doc_user where id = ?", id))
            // the same command again violates the primary key: nothing of the second attempt stays
            assertThrows(net.jasperfx.weasel.DocumentAlreadyExistsException::class.java) { pipeline.execute("handler-" + id, handler) }
            assertEquals(31L, Db.scalarLong("select age from command_pipeline.mt_doc_user where id = ?", id))
        }
    }

    /** A store in [METADATA_SCHEMA] that keeps every metadata column of an event, with the decider's snapshot table. */
    private fun metadataStore(dataSource: TestDataSource): DocumentStore {
        TestSchemas.drop(dataSource, METADATA_SCHEMA)
        val snapshots = net.jasperfx.weasel.tables.Table(DbObjectName(METADATA_SCHEMA, "mt_doc_target")).also {
            it.addColumn("id", "uuid").asPrimaryKey()
            it.addColumn("data", "jsonb").notNull()
            it.addColumn("mt_version", "uuid").notNull()
            it.addColumn("mt_last_modified", "timestamp with time zone").defaultValueByExpression("now()")
        }
        val store = StoreOptions.builder(dataSource).databaseSchemaName(METADATA_SCHEMA).addSchemaObject(snapshots)
            .events { it.enableAllMetadata() }
            .correlationSource(object : CorrelationSource {
                override fun correlationId(): String = "trace-1"
                override fun causationId(): String = "span-9"
            })
            .buildStore()
        store.storage.applyAllConfiguredChangesToDatabase() // the snapshot table is an application object: not part of the event storage check
        return store
    }

    /**
     * How many events of [stream] carry the tenant `acme` and the correlation source's ids, and either the user name
     * `pat` with the header `region` = `eu` ([named]) or neither a user name nor a header.
     */
    private fun eventsWith(dataSource: TestDataSource, stream: UUID, named: Boolean): Long {
        val events = DbObjectName(METADATA_SCHEMA, "mt_events")
        val sql = net.jasperfx.weasel.SqlText().append("select count(*) from ").appendIdentifier(events)
            .append(" where stream_id = ? and tenant_id = 'acme' and correlation_id = 'trace-1' and causation_id = 'span-9'")
        if (named) sql.append(" and user_name = 'pat' and headers->>'region' = 'eu'")
        else sql.append(" and user_name is null and headers is null")
        return StoreTesting.scalarLong(dataSource, sql.toString(), stream)
    }

    /**
     * The pipeline appends through the session's event store (#8), which copies the session's values onto the events
     * when the save begins, before the before-save listeners, as Marten does: the tenant and the ids the session
     * started with reach the event, and what a listener sets on the session at the save does not. Measured on
     * Marten 10.7.0 (the interop console's `listener-metadata`): the row has no user name and no header.
     */
    @Test
    fun the_sessions_tenant_and_correlation_reach_the_events_it_appends() {
        val dataSource = TestDataSource()
        val store = metadataStore(dataSource)
        val who = object : DocumentSessionListener {
            override fun beforeSaveChanges(session: DocumentSession) {
                session.lastModifiedBy = "pat"
                session.setHeader("region", "eu")
            }
        }
        val pipeline = CommandPipeline.builder(store).sessionOptions(SessionOptions.builder().tenantId("acme").listener(who).build()).build()
        val stream = UUID.randomUUID()

        pipeline.handle(Accounts, Accounts.Open(stream))

        assertEquals(1L, eventsWith(dataSource, stream, named = false))
    }

    /** What a handler sets on the session before it appends is on the events, as in Marten. */
    @Test
    fun a_handler_that_sets_the_user_name_and_a_header_before_it_appends_has_them_on_its_events() {
        val dataSource = TestDataSource()
        val store = metadataStore(dataSource)
        val pipeline = CommandPipeline.builder(store).sessionOptions(SessionOptions.builder().tenantId("acme").build()).build()
        val stream = UUID.randomUUID()

        pipeline.execute(stream, SessionHandler<UUID, Unit> { id, session ->
            session.lastModifiedBy = "pat"
            session.setHeader("region", "eu")
            session.events.startStream(id, net.jasperfx.marten.events.AEvent())
        })

        assertEquals(1L, eventsWith(dataSource, stream, named = true))
    }

    @Test
    fun a_statement_past_the_sessions_timeout_is_cancelled_and_the_command_is_not_re_run() {
        Db.dataSource().use { ds ->
            val stream = UUID.randomUUID().also { PipelineStore.pipeline(ds).handle(Accounts, Accounts.Open(it)) }
            val pipeline = PipelineStore.pipelineBuilder(ds).sessionOptions(SessionOptions.builder().timeout(Duration.ofMillis(300)).build()).build()
            ds.connection.use { holder ->
                holder.autoCommit = false
                Db.execOn(holder, "select 1 from command_pipeline.mt_streams where id = ? for update", stream)
                val started = System.nanoTime()
                val failure = assertThrows(Exception::class.java) { pipeline.handle(Accounts, Accounts.Deposit(stream, 5)) }
                val ms = (System.nanoTime() - started) / 1_000_000
                holder.rollback()

                val cancelled = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().any { it.sqlState == SqlStates.QUERY_CANCELED }
                assertTrue(cancelled, "cancelled by the session's timeout (57014): $failure")
                assertTrue(ms < 3_000, "one attempt, cancelled after $ms ms")
            }
            assertEquals(1L, Db.scalarLong("select version from command_pipeline.mt_streams where id = ?", stream))
        }
    }
}
