package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.WireCounter
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.ApplicationEventPublisher
import org.springframework.modulith.events.CompletedEventPublications
import org.springframework.modulith.events.FailedEventPublications
import org.springframework.modulith.events.ResubmissionOptions
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.PublicationTargetIdentifier
import org.springframework.modulith.events.core.TargetEventPublication
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * #13: Modulith's publications in the store's composite, against a running Modulith. Also what
 * `./gradlew modulithCompatibilityTest` runs on each supported Modulith minor: a Modulith that writes its row in
 * another way, or keeps its state through another method, fails here.
 */
class PublicationFoldInTests {
    companion object {
        private const val SCHEMA = "modulith_fold_in"
        lateinit var app: FoldInApplication

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset()
            Db.exec("drop schema if exists modulith_fold_in cascade")
            app = FoldInApplication(SCHEMA)
        }

        @JvmStatic @AfterAll fun stop() = app.close()

        fun eventually(what: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (!condition()) { check(System.nanoTime() < deadline) { "not within 10 seconds: $what" }; Thread.sleep(20) }
        }
    }

    private fun publications(stream: UUID) = Db.scalarLong("select count(*) from modulith_fold_in.event_publication where serialized_event like ?", "%$stream%")
    private fun publications(stream: UUID, status: String) =
        Db.scalarLong("select count(*) from modulith_fold_in.event_publication where serialized_event like ? and status = ?", "%$stream%", status)
    private fun events(stream: UUID) = Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ?", stream)

    /** Every column of the publication [id] by name, whatever columns the table has, and the row is gone afterwards. */
    private fun takeRow(application: FoldInApplication, table: String, id: UUID): Map<String, String?> = application.dataSource.connection.use { connection ->
        // `table` is one of this test's own constants
        connection.prepareStatement("delete from $table where id = ? returning *").use { statement -> // sql-gate: a constant of the test's
            statement.setObject(1, id)
            statement.executeQuery().use { rows ->
                assertTrue(rows.next(), "no publication was written")
                (1..rows.metaData.columnCount).associate { rows.metaData.getColumnName(it) to rows.getString(it) }
            }
        }
    }

    /** The same publications through Modulith's own insert and through the fold-in. */
    private fun sameRows(application: FoldInApplication, table: String) {
        val modulith = application.context.getBean("jdbcEventPublicationRepository", EventPublicationRepository::class.java)
        val foldIn = application.context.getBean(PublicationFoldIn::class.java)
        val folding = foldIn.wrap(modulith)
        val store = PipelineStore.pipeline(application.dataSource).store
        val base = Instant.parse("2026-12-26T10:15:30Z")
        for (nanos in longArrayOf(0, 1_499, 123_456_500, 999_999_999)) {
            val event = Noted(UUID.randomUUID(), "it's \"quoted\" ? \\ \u00e9 \uD83E\uDDAB")
            val publication = TargetEventPublication.of(event, PublicationTargetIdentifier.of("a.Listener.on(${nanos})"), base.plusNanos(nanos))
            modulith.create(publication)
            val expected = takeRow(application, table, publication.identifier)
            store.lightweightSession().use { session ->
                foldIn.publish(event, session, ApplicationEventPublisher { folding.create(publication) })
                assertEquals(0L, application.dataSource.connection.use { connection ->
                    connection.prepareStatement("select count(*) from $table where id = ?").use { s -> s.setObject(1, publication.identifier); s.executeQuery().use { it.next(); it.getLong(1) } } // sql-gate: a constant of the test's
                }, "the publication was sent before the save")
                session.saveChanges()
            }
            assertEquals(expected, takeRow(application, table, publication.identifier))
            assertNotNull(expected["serialized_event"])
        }
    }

    @Test
    fun the_row_is_the_row_modulith_writes() = sameRows(app, "modulith_fold_in.event_publication")

    @Test
    fun a_schema_is_read_as_postgresql_reads_modulith_s_statement() {
        for ((configured, table) in listOf("Modulith_Folded" to "modulith_folded.event_publication", "\"Modulith Quoted\"" to "\"Modulith Quoted\".event_publication")) {
            Db.exec("drop schema if exists modulith_folded cascade")
            Db.exec("drop schema if exists \"Modulith Quoted\" cascade")
            FoldInApplication(configured).use { sameRows(it, table) }
        }
        Db.exec("drop schema if exists modulith_folded cascade")
        Db.exec("drop schema if exists \"Modulith Quoted\" cascade")
    }

    @Test
    fun with_no_schema_the_table_is_the_one_on_the_search_path() {
        Db.exec("drop schema if exists modulith_path cascade")
        Db.exec("create schema modulith_path")
        FoldInApplication("", "spring.datasource.hikari.schema" to "modulith_path").use { sameRows(it, "modulith_path.event_publication") }
    }

    @ParameterizedTest
    @ValueSource(chars = ['B', 'C'])
    fun a_command_costs_three_round_trips_whatever_the_number_of_events_and_listeners(mode: Char) {
        for (folded in listOf(true, false)) for (count in listOf(1, 5)) {
            val pipeline = app.pipeline(mode, folded)
            val stream = UUID.randomUUID()
            app.append(mode, pipeline, stream, count)
            val syncs = WireCounter(onlyThread = Thread.currentThread()).use { wire -> app.append(mode, pipeline, stream, count); wire.syncs.get() }
            // two listeners: Modulith's own inserts are a round trip each
            assertEquals(if (folded) 3 else 3 + 2 * count, syncs, "mode $mode, folded in $folded, $count events")
            assertEquals(4L * count, publications(stream))
            eventually("completed") { publications(stream, "COMPLETED") == 4L * count }
            assertEquals(2 * count, app.listeners.first.count { it.stream == stream })
            assertEquals((1L..2L * count).toList(), app.listeners.second.filter { it.stream == stream }.map { it.version }.sorted())
        }
    }

    @Test
    fun a_command_that_is_run_again_leaves_the_publications_of_its_last_attempt_only() {
        val pipeline = app.pipeline('B')
        val stream = UUID.randomUUID()
        app.append('B', pipeline, stream, 1)
        pipeline.beforeAppend = CommandPipeline.AttemptHook { attempt, _ -> if (attempt == 1) PipelineStore.pipeline(app.dataSource, net.jasperfx.marten.PipelineOptions.builder().allowAmbientTransaction(true).build()).handle(Bursts, Bursts.Burst(stream, 1)) }
        assertEquals(2, app.append('B', pipeline, stream, 3).attempts)
        assertEquals(5, events(stream)) // the other writer's event has no sink
        assertEquals(2L * 4, publications(stream))
        eventually("delivered") { app.listeners.first.count { it.stream == stream } == 4 }
        assertEquals(listOf(1L, 3L, 4L, 5L), app.listeners.first.filter { it.stream == stream }.map { it.version }.sorted())
    }

    @Test
    fun a_failed_save_leaves_no_publication() {
        val pipeline = app.pipeline('C')
        val stream = UUID.randomUUID()
        app.append('C', pipeline, stream, 1)
        pipeline.beforeAppend = CommandPipeline.AttemptHook { _, _ -> PipelineStore.pipeline(app.dataSource, net.jasperfx.marten.PipelineOptions.builder().allowAmbientTransaction(true).build()).handle(Bursts, Bursts.Burst(stream, 1)) }
        assertThrows(net.jasperfx.ConcurrencyException::class.java) { app.append('C', pipeline, stream, 1) }
        assertEquals(2, events(stream))
        assertEquals(2, publications(stream))
    }

    @Test
    fun a_rollback_leaves_no_publication() {
        val stream = UUID.randomUUID()
        app.transactions.executeWithoutResult { status -> app.pipeline('C').handle(Bursts, Bursts.Burst(stream, 2)); status.setRollbackOnly() }
        assertEquals(0, events(stream))
        assertEquals(0, publications(stream))
        assertTrue(app.listeners.first.none { it.stream == stream })
    }

    @Test
    fun an_event_of_the_applications_own_is_modulith_s_own_insert() {
        val stream = UUID.randomUUID()
        app.transactions.executeWithoutResult {
            app.pipeline('C').handle(Bursts, Bursts.Burst(stream, 1))
            app.context.publishEvent(Noted(stream, "beside the command"))
        }
        assertEquals(3, publications(stream))
        eventually("delivered") { app.listeners.notes.any { it.stream == stream } && publications(stream, "COMPLETED") == 3L }
    }

    @Test
    fun what_a_synchronous_listener_publishes_belongs_to_its_own_transaction() {
        val stream = UUID.randomUUID()
        app.listeners.noted.add(stream)
        app.transactions.executeWithoutResult { status -> app.pipeline('C').handle(Bursts, Bursts.Burst(stream, 1)); status.setRollbackOnly() }
        // the command was rolled back and the listener's transaction was not
        assertEquals(0, events(stream))
        assertEquals(1, publications(stream))
        eventually("the note") { app.listeners.notes.any { it.stream == stream } }
    }

    @Test
    fun a_publication_whose_listener_failed_is_marked_and_can_be_submitted_again() {
        val stream = UUID.randomUUID()
        app.listeners.refused.add(stream)
        app.append('B', app.pipeline('B'), stream, 1)
        eventually("failed") { publications(stream, "FAILED") == 1L && publications(stream, "COMPLETED") == 1L }
        app.listeners.refused.remove(stream)
        app.context.getBean(FailedEventPublications::class.java).resubmit(ResubmissionOptions.defaults())
        eventually("completed") { publications(stream, "COMPLETED") == 2L }
        // read back by the store's serializer, and equal to the event that was published
        assertEquals(listOf(StreamEvent(stream, "burst", """{"number":0}""", 1)), app.listeners.first.filter { it.stream == stream })
        assertEquals(1, Db.scalarLong("select count(*) from modulith_fold_in.event_publication where serialized_event like ? and completion_attempts = 2", "%$stream%"))
        assertTrue(app.context.getBean(CompletedEventPublications::class.java).findAll().any { (it.event as? StreamEvent)?.stream == stream })
    }

    @Test
    fun the_completion_modes_delete_and_archive_find_the_rows() {
        for (mode in listOf("delete", "archive")) {
            Db.exec("drop schema if exists modulith_completion cascade")
            FoldInApplication("modulith_completion", "spring.modulith.events.completion-mode" to mode).use { application ->
                val stream = UUID.randomUUID()
                application.append('B', application.pipeline('B'), stream, 3)
                eventually("$mode: completed") { Db.scalarLong("select count(*) from modulith_completion.event_publication") == 0L }
                assertEquals(3, application.listeners.first.size)
                if (mode == "archive") assertEquals(6, Db.scalarLong("select count(*) from modulith_completion.event_publication_archive where status = 'COMPLETED'"))
            }
        }
    }

    @Test
    fun a_text_that_is_no_schema_name_is_refused() {
        for (text in listOf("a.b", "a b", "a;drop table x", "\"a", "\"\"", "1a", "a-b", " a")) assertThrows(IllegalArgumentException::class.java, { PublicationFoldIn.schemaOf(text) }, text)
        assertEquals("a\"b", PublicationFoldIn.schemaOf("\"a\"\"b\"")!!.value)
        assertEquals(null, PublicationFoldIn.schemaOf(null))
    }
}
