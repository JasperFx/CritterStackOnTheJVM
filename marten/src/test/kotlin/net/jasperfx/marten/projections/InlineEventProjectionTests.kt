package net.jasperfx.marten.projections

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.EventProjection
import net.jasperfx.marten.events.ProjectionOperations
import net.jasperfx.marten.events.TestRows
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.projections.Handles
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.util.UUID

// ---- Marten's EventProjectionTests.cs ----

open class UserCreated(val userName: String = "")
class OtherCreationEvent(userName: String = "") : UserCreated(userName)
class UserDeleted(val userName: String = "")
class UserGreeted(val userName: String = "", var greeting: String? = null)

/** Marten's `User`, keyed by its name: Marten's tests delete by a query on the name, and a delete by query waits for the query model. */
class NamedUser(var id: String = "")

/** Marten's `EmptyProjection`. */
class EmptyProjection : EventProjection()

/** Marten's `SimpleProjection` and `LambdaProjection`. */
class SimpleProjection : EventProjection() {
    init {
        project(UserCreated::class.java) { e, operations -> operations.store(NamedUser(e.userName)) }
        project(UserDeleted::class.java) { e, operations -> operations.delete(NamedUser::class.java, e.userName) }
    }
}

/** Marten's `SimpleCreatorProjection` and `SimpleTransformProjection`: `Create` and `Transform` are one thing here. */
class SimpleCreatorProjection : EventProjection() {
    init {
        create(UserCreated::class.java, NamedUser::class.java) { NamedUser(it.userName) }
        project(UserDeleted::class.java) { e, operations -> operations.delete(NamedUser::class.java, e.userName) }
    }
}

/** Marten's `SimpleCreatorProjection2`: an explicit `apply`. */
class SimpleCreatorProjection2 : EventProjection() {
    override fun apply(operations: ProjectionOperations, event: EventEnvelope<*>) {
        when (val e = event.data()) {
            is UserCreated -> operations.store(NamedUser(e.userName))
            is UserDeleted -> operations.delete(NamedUser::class.java, e.userName)
        }
    }
}

/** Marten's `SimpleTransformProjectionUsingMetadata`. */
class SimpleTransformProjectionUsingMetadata : EventProjection() {
    init {
        createFromEvent(UserCreated::class.java, NamedUser::class.java) { named(it) }
        createFromEvent(OtherCreationEvent::class.java, NamedUser::class.java) { named(it) }
        project(UserDeleted::class.java) { e, operations -> operations.delete(NamedUser::class.java, e.userName) }
    }

    private fun named(e: EventEnvelope<out UserCreated>): NamedUser {
        check(e.streamId() != UUID(0L, 0L) || !e.streamKey().isNullOrEmpty()) { "StreamKey and StreamId are both missing" }
        return NamedUser(e.data().userName)
    }
}

// ---- Marten's inline_transformation_of_events.cs ----

data class PartyJoined(val day: Int, val location: String, val members: List<String>)
data class MonsterSlayed(val name: String)
class MonsterDefeated(var id: UUID = UUID(0L, 0L), var monster: String = "")

class MonsterDefeatedTransform : EventProjection() {
    init {
        createFromEvent(MonsterSlayed::class.java, MonsterDefeated::class.java) { MonsterDefeated(it.id(), it.data().name) }
    }
}

// ---- Marten's EventProjectionOrderingTests.cs ----

data class DummyEventForOrdering(val order: Int)
class OrderingTracker(var id: UUID = UUID(0L, 0L), var streamId: UUID = UUID(0L, 0L), var order: Int = 0)

class TestOrderingEventProjection : EventProjection() {
    private var counter = 0

    init {
        createFromEvent(DummyEventForOrdering::class.java, OrderingTracker::class.java) { OrderingTracker(it.id(), it.streamId(), ++counter) }
    }
}

// ---- Marten's include_extra_schema_objects_from_projections.cs ----

data class NameAdded(val name: String)

class TableCreatingProjection(schema: String) : EventProjection() {
    init {
        val table = Table(DbObjectName(schema, "names"))
        table.addColumn("name", "varchar").asPrimaryKey()
        schemaObjects.add(table)
        project(NameAdded::class.java) { _, _ -> }
    }
}

// ---- Marten's Flattened/using_event_projection_for_flat_tables.cs ----

data class ImportStarted(val started: Instant, val activityType: String, val customerId: String, val plannedSteps: Int)
data class ImportFinished(val finished: Instant)
class ImportFailed

class ImportSqlProjection(schema: String) : EventProjection() {
    init {
        val name = DbObjectName(schema, "import_history")
        val table = Table(name)
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("activity_type", "varchar").notNull()
        table.addColumn("customer_id", "varchar").notNull()
        table.addColumn("started", "timestamptz").notNull()
        table.addColumn("finished", "timestamptz")
        schemaObjects.add(table)
        options().deleteDataInTableOnTeardown(name.qualifiedName)

        projectEvent(ImportStarted::class.java) { e, operations ->
            operations.queueSqlCommand(
                "insert into ${name.sql} (id, activity_type, customer_id, started) values (?, ?, ?, ?)", // sql-gate: the projection's own table, a quoted identifier
                e.streamId(), e.data().activityType, e.data().customerId, e.data().started)
        }
        projectEvent(ImportFinished::class.java) { e, operations ->
            operations.queueSqlCommand("update ${name.sql} set finished = ? where id = ?", e.data().finished, e.streamId()) // sql-gate: the projection's own table, a quoted identifier
        }
        projectEvent(ImportFailed::class.java) { e, operations ->
            operations.queueSqlCommand("delete from ${name.sql} where id = ?", e.streamId()) // sql-gate: the projection's own table, a quoted identifier
        }
    }
}

// ---- Marten's Bug_3113_do_not_reorder_sql_operations.cs ----

data class ThingCreated(val id: UUID, val name: String)
data class ThingUsersAssigned(val id: UUID, val userIds: List<UUID>)
data class ThingWithName(val id: UUID, val name: String, val userIds: List<UUID>)
data class ThingWithUsers(val id: UUID, val userIds: List<UUID>)

@Handles(ThingCreated::class, ThingUsersAssigned::class)
class ThingWithNameProjection : SingleStreamProjection<ThingWithName, UUID, Any>() {
    override fun evolve(snapshot: ThingWithName?, id: UUID, event: EventEnvelope<*>): ThingWithName? = when (val e = event.data()) {
        is ThingCreated -> ThingWithName(e.id, e.name, emptyList())
        is ThingUsersAssigned -> snapshot?.copy(userIds = e.userIds)
        else -> snapshot
    }
}

@Handles(ThingCreated::class, ThingUsersAssigned::class)
class ThingWithUsersProjection : SingleStreamProjection<ThingWithUsers, UUID, Any>() {
    override fun evolve(snapshot: ThingWithUsers?, id: UUID, event: EventEnvelope<*>): ThingWithUsers? = when (val e = event.data()) {
        is ThingCreated -> ThingWithUsers(e.id, emptyList())
        is ThingUsersAssigned -> snapshot?.copy(userIds = e.userIds)
        else -> snapshot
    }
}

class ThingTablesProjection(schema: String) : EventProjection() {
    private val things = DbObjectName(schema, "bug_3113")
    private val users = DbObjectName(schema, "bug_3113_users")

    init {
        schemaObjects.add(Table(things).also { it.addColumn("id", "uuid").asPrimaryKey(); it.addColumn("name", "varchar").asPrimaryKey() })
        schemaObjects.add(Table(users).also { it.addColumn("id", "uuid").asPrimaryKey(); it.addColumn("user_id", "uuid").asPrimaryKey() })
        project(ThingCreated::class.java) { e, operations ->
            operations.queueSqlCommand("insert into ${things.sql} (id, name) values (?, ?)", e.id, e.name) // sql-gate: the projection's own table, a quoted identifier
        }
        project(ThingUsersAssigned::class.java) { e, operations ->
            operations.queueSqlCommand("delete from ${users.sql} where id = ?", e.id) // sql-gate: the projection's own table, a quoted identifier
            for (user in e.userIds) {
                operations.queueSqlCommand("insert into ${users.sql} (id, user_id) values (?, ?)", e.id, user) // sql-gate: the projection's own table, a quoted identifier
            }
        }
    }
}

// ---- Marten's EventProjection_follow_up_operations.cs and using_custom_projection_that_depends_on_identity_map_behavior.cs ----

data class EntityPublished(val id: UUID, val entities: Map<UUID, String>)
data class SomeOtherEntityWithNestedIdentifierPublished(val id: UUID)
data class NestedEntityProjection(val id: UUID, val entity: List<String>)

class NestedEntityEventProjection : EventProjection() {
    var loaded: NestedEntityProjection? = null

    init {
        project(EntityPublished::class.java) { e, operations -> operations.store(NestedEntityProjection(e.id, e.entities.values.toList())) }
        project(SomeOtherEntityWithNestedIdentifierPublished::class.java) { e, operations -> loaded = operations.load(NestedEntityProjection::class.java, e.id) }
    }
}

/**
 * Event projections run by the save that appends their events (#50): Marten's own tests of them, by name, and the
 * JVM store's.
 */
class InlineEventProjectionTests : OneOffConfigurationsContext("projections_event") {
    private val rows = TestRows(::dataSource) { schemaName }

    private fun useProjection(projection: EventProjection, more: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        options.projections { it.add(projection, ProjectionLifecycle.INLINE) }
        more(options)
    }

    private fun userNames(): List<String> = rows.select("id", "mt_doc_nameduser", "order by id").map { it[0] as String }

    private fun usersAreCreatedAndDeleted(projection: EventProjection) {
        useProjection(projection)
        val stream = UUID.randomUUID()
        session.events.startStream(stream, UserCreated("one"), UserCreated("two"))
        session.saveChanges()
        assertEquals(listOf("one", "two"), userNames())

        session.events.append(stream, UserDeleted("one"))
        session.saveChanges()
        assertEquals(listOf("two"), userNames())
    }

    // ---- Marten: EventProjectionTests

    @Test
    fun documents_created_by_event_projection_should_be_registered_as_document_types() {
        useProjection(SimpleTransformProjectionUsingMetadata())
        assertTrue(store.options.documentMappings.any { it.documentType == NamedUser::class.java })
    }

    @Test
    fun use_simple_synchronous_project_methods() = usersAreCreatedAndDeleted(SimpleProjection())

    @Test
    fun synchronous_create_method() = usersAreCreatedAndDeleted(SimpleCreatorProjection())

    @Test
    fun using_explicit_apply_method() = usersAreCreatedAndDeleted(SimpleCreatorProjection2())

    @Test
    fun use_event_metadata() {
        useProjection(SimpleTransformProjectionUsingMetadata())
        session.events.append(UUID.randomUUID(), UserCreated("one"), OtherCreationEvent("two"))
        session.saveChanges()
        assertEquals(listOf("one", "two"), userNames())
    }

    @Test
    fun use_event_metadata_with_string_stream_identity() {
        useProjection(SimpleTransformProjectionUsingMetadata()) { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }
        val stream = UUID.randomUUID().toString()
        session.events.startStream(stream, UserCreated("one"), UserCreated("two"))
        session.saveChanges()
        session.events.append(stream, UserCreated("three"))
        session.saveChanges()
        assertEquals(listOf("one", "three", "two"), userNames())
    }

    @Test
    fun empty_projection_throws_validation_error() {
        assertThrows(InvalidProjectionException::class.java) { EmptyProjection().assembleAndAssertValidity() }
        assertThrows(InvalidProjectionException::class.java) { useProjection(EmptyProjection()) }
    }

    // ---- Marten: inline_transformation_of_events.sync_projection_of_events (and its two twins, the same but for the options)

    @ParameterizedTest
    @EnumSource(TenancyStyle::class)
    fun sync_projection_of_events(tenancyStyle: TenancyStyle) {
        useProjection(MonsterDefeatedTransform()) { options -> options.events { it.tenancyStyle(tenancyStyle) } }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, PartyJoined(2, "Faldor's Farm", listOf("Garion")), MonsterSlayed("Troll"),
            MonsterSlayed("Dragon"), PartyJoined(5, "Sendaria", listOf("Silk", "Barak")))
        session.saveChanges()

        val slayed = session.events.fetchStream(stream).filter { it.data() is MonsterSlayed }
        assertEquals(2, slayed.size)
        for (e in slayed) assertEquals((e.data() as MonsterSlayed).name, session.load(MonsterDefeated::class.java, e.id())!!.monster)
    }

    // Marten: EventProjectionOrderingTests.ShouldRespectGlobalOrdering, its inline half (the rebuild is the daemon's).
    // Marten orders by the event's sequence, which no quick append knows inline; the order of the saves is the same
    @Test
    fun ShouldRespectGlobalOrdering() {
        useProjection(TestOrderingEventProjection())
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        for ((i, stream) in listOf(first, second, first, second, second).withIndex()) {
            session.events.append(stream, DummyEventForOrdering(i + 1))
            session.saveChanges()
        }
        val stored = rows.select("e.seq_id, (d.data ->> 'order')::int", "mt_events",
            "e join ${rows.table("mt_doc_orderingtracker").sql} d on d.id = e.id order by e.seq_id")
        assertEquals(listOf(1, 2, 3, 4, 5), stored.map { it[1] })
    }

    // ---- Marten: include_extra_schema_objects_from_projections

    @Test
    fun has_the_additional_table_in_events_schema_feature() {
        useProjection(TableCreatingProjection("projections_event_extra"))
        val names = store.storage.allObjects().map { it.identifier.qualifiedName }
        val table = DbObjectName("projections_event_extra", "names").qualifiedName
        assertTrue(table in names, names.toString())
        // Marten's place for it: behind the append function, before the daemon's skipped sequences
        assertTrue(names.indexOf(rows.table("mt_quick_append_events").qualifiedName) < names.indexOf(table))
        assertTrue(names.indexOf(table) < names.indexOf(rows.table("mt_high_water_skips").qualifiedName))
    }

    @Test
    fun build_feature_adds_the_table() {
        TestSchemas.drop(dataSource(), "projections_event_extra")
        useProjection(TableCreatingProjection("projections_event_extra"))
        store.storage.applyAllConfiguredChangesToDatabase()
        val extra = TestRows(::dataSource) { "projections_event_extra" }
        assertEquals("character varying", extra.columnType("names", "name"))
        store.storage.assertDatabaseMatchesConfiguration()
        TestSchemas.drop(dataSource(), "projections_event_extra")
    }

    // ---- Marten: using_event_projection_for_flat_tables (a sample; Marten has no test that runs it)

    @Test
    fun a_projection_writes_to_a_table_of_its_own_in_the_same_unit_of_work() {
        useProjection(ImportSqlProjection(schemaName))
        val import = UUID.randomUUID()
        val started = Instant.parse("2026-12-26T10:00:00Z")
        session.events.startStream(import, ImportStarted(started, "customers", "Robert'); drop table students;--", 3))
        session.saveChanges()
        assertEquals(listOf<Any?>("customers", "Robert'); drop table students;--", null),
            rows.select("activity_type, customer_id, finished", "import_history", "where id = ?", import).single())

        session.events.append(import, ImportFinished(started.plusSeconds(60)))
        session.saveChanges()
        assertNotNull(rows.select("finished", "import_history", "where id = ?", import).single()[0])

        session.events.append(import, ImportFailed())
        session.saveChanges()
        assertEquals(0L, rows.count("import_history"))
    }

    // ---- Marten: Bug_3113_do_not_reorder_sql_operations

    private fun sqlCommandsKeepTheirOrder(vararg snapshots: SingleStreamProjection<*, *, *>) {
        storeOptions { options ->
            options.projections { projections ->
                for (snapshot in snapshots) projections.add(snapshot, ProjectionLifecycle.INLINE)
                projections.add(ThingTablesProjection(schemaName), ProjectionLifecycle.INLINE)
            }
        }
        val things = listOf("First", "Second").map { name -> UUID.randomUUID().also { session.events.startStream(it, ThingCreated(it, name)) } }
        session.saveChanges()
        fun users(count: Int) = List(count) { UUID.randomUUID() }
        // assigned twice: a delete that ran after its inserts would leave none
        repeat(2) {
            val assigned = things.zip(listOf(users(2), users(20)))
            for ((thing, theirs) in assigned) session.events.append(thing, ThingUsersAssigned(thing, theirs))
            session.saveChanges()
            for ((thing, theirs) in assigned) {
                assertEquals(theirs.toSet(), rows.select("user_id", "bug_3113_users", "where id = ?", thing).map { it[0] }.toSet())
            }
        }
    }

    @Test
    fun does_not_reorder_sql_commands_randomly_single_document_projections() = sqlCommandsKeepTheirOrder(ThingWithNameProjection())

    @Test
    fun does_not_reorder_sql_commands_randomly_multiple_document_projections() =
        sqlCommandsKeepTheirOrder(ThingWithNameProjection(), ThingWithUsersProjection())

    // ---- Marten: the two `rebuild_with_follow_up_operations_should_work`, the inline half: the rebuild is `rebuilds`'

    @Test
    fun a_later_event_of_the_save_reads_what_an_earlier_one_stored_in_an_identity_session() {
        val projection = NestedEntityEventProjection()
        useProjection(projection)
        val id = UUID.randomUUID()
        store.identitySession().use { session ->
            session.events.startStream(id, EntityPublished(id, mapOf(UUID.randomUUID() to "etc")))
            session.events.append(id, SomeOtherEntityWithNestedIdentifierPublished(id))
            session.saveChanges()
        }
        assertEquals(NestedEntityProjection(id, listOf("etc")), projection.loaded)
    }

    // ---- the unit of work

    @Test
    fun a_refused_save_writes_nothing_and_the_next_one_projects_its_events_once() {
        useProjection(SimpleCreatorProjection())
        val taken = UUID.randomUUID()
        store.lightweightSession().use { it.events.startStream(taken, UserCreated("zero")); it.saveChanges() }

        store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), UserCreated("one"))
            session.events.startStream(taken, UserCreated("two"))
            session.store(MonsterDefeated(UUID.randomUUID(), "kept"))
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
            assertEquals(listOf("zero"), userNames())
            assertEquals(1, session.pendingChanges.operations().size, "the application's own write is kept, the projection's is built anew")
        }
    }

    @Test
    fun a_projection_can_write_another_tenants_documents() {
        class Copying : EventProjection() {
            init {
                project(UserCreated::class.java) { e, operations -> operations.forTenant("other").store(NamedUser(e.userName)) }
            }
        }
        useProjection(Copying()) { options -> options.document(NamedUser::class.java) { it.multiTenanted() } }
        session.events.append(UUID.randomUUID(), UserCreated("one"))
        session.saveChanges()
        assertNull(session.load(NamedUser::class.java, "one"))
        assertNotNull(store.querySession("other").use { it.load(NamedUser::class.java, "one") })
    }

    @Test
    fun a_failing_handler_fails_the_save_and_names_the_event_it_failed_on() {
        class Failing : EventProjection() {
            init {
                project(UserCreated::class.java) { _, _ -> throw IllegalArgumentException("no") }
            }
        }
        useProjection(Failing())
        session.events.append(UUID.randomUUID(), UserCreated("one"))
        val e = assertThrows(net.jasperfx.events.daemon.ApplyEventException::class.java) { session.saveChanges() }
        assertTrue(e.cause is IllegalArgumentException)
        assertEquals(0L, rows.count("mt_events"))
    }

    /** Marten writes the events after its inline projections ran, so an enrichment's change of an event's data is stored (`ProjectionInteropTests`). */
    @ParameterizedTest
    @EnumSource(EventAppendMode::class, names = ["QUICK", "QUICK_WITH_SERVER_TIMESTAMPS"])
    fun what_the_enrichment_puts_on_an_events_data_is_in_the_stored_event(mode: EventAppendMode) {
        class Greeting : EventProjection() {
            init {
                project(UserGreeted::class.java) { e, operations -> operations.store(NamedUser(e.greeting!!)) }
            }

            override fun enrichEvents(session: ProjectionSession, events: List<EventEnvelope<*>>) {
                for (e in events) (e.data() as? UserGreeted)?.let { it.greeting = "hello ${it.userName}" }
            }
        }
        useProjection(Greeting()) { options -> options.events { it.appendMode(mode) } }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, UserGreeted("one"))
        session.saveChanges()
        session.events.append(stream, UserGreeted("two"))
        session.saveChanges()
        assertEquals(listOf("hello one", "hello two"), userNames())
        assertEquals(listOf("hello one", "hello two"), session.events.fetchStream(stream).map { (it.data() as UserGreeted).greeting })
    }
}
