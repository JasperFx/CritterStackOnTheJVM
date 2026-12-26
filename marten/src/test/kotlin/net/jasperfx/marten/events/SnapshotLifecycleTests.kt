package net.jasperfx.marten.events

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentAlias
import net.jasperfx.marten.SoftDeleted
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.DeleteOn
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

// ---- Marten's QuestMonsters.cs: the same view under different constructors and id members ----

/** Marten's `IMonstersView`. */
interface MonstersView {
    val id: UUID
    val monsters: List<String>
}

/** Marten's `Root`: the id is declared on a base class. */
open class ViewRoot {
    open var id: UUID = UUID(0L, 0L)
}

class QuestMonstersWithBaseClass : ViewRoot(), MonstersView {
    override var monsters: MutableList<String> = ArrayList()
    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `QuestMonstersWithBaseClassAndIdOverloaded` (and `…WithNew`): the id declared again on the view. */
class QuestMonstersWithBaseClassAndIdOverloaded : ViewRoot(), MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()
    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `QuestMonstersWithProtectedIdSetter`. */
open class QuestMonstersWithProtectedIdSetter : MonstersView {
    override var id: UUID = UUID(0L, 0L)
        protected set
    override var monsters: MutableList<String> = ArrayList()
    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `QuestMonstersWithPrivateConstructor`: the only constructor is private and takes nothing. */
class QuestMonstersWithPrivateConstructor private constructor() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()
    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `QuestMonstersWithNonDefaultPublicConstructor`: a public constructor with values, a private one with none. */
class QuestMonstersWithNonDefaultPublicConstructor private constructor() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()

    constructor(id: UUID, monsters: MutableList<String>) : this() {
        this.id = id
        this.monsters = monsters
    }

    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `WithDefaultPrivateConstructorNonDefaultPublicConstructor`: both constructors public (as Marten has it). */
class WithDefaultPrivateConstructorNonDefaultPublicConstructor() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()

    constructor(id: UUID, monsters: MutableList<String>) : this() {
        this.id = id
        this.monsters = monsters
    }

    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `WithMultiplePublicNonDefaultConstructors`. */
class WithMultiplePublicNonDefaultConstructors private constructor() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()

    constructor(id: UUID) : this() { this.id = id }

    constructor(id: UUID, monsters: MutableList<String>) : this() {
        this.id = id
        this.monsters = monsters
    }

    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `WithMultiplePrivateNonDefaultConstructors`: the constructors with values are private. */
class WithMultiplePrivateNonDefaultConstructors() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()

    private constructor(id: UUID) : this() { this.id = id }

    private constructor(id: UUID, monsters: MutableList<String>) : this() {
        this.id = id
        this.monsters = monsters
    }

    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `WithMultiplePrivateNonDefaultConstructorsAndAttribute`: the serializer is told which constructor to call. */
class WithMultiplePrivateNonDefaultConstructorsAndAttribute private constructor() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()

    @JsonCreator
    private constructor(@JsonProperty("id") id: UUID, @JsonProperty("monsters") monsters: MutableList<String>) : this() {
        this.id = id
        this.monsters = monsters
    }

    private constructor(id: UUID) : this() { this.id = id }

    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/**
 * Marten's `WithNonDefaultConstructorsPrivateAndPublicWithEqualParamsCount`. Its table name is over PostgreSQL's 63
 * bytes, which the server cuts for Marten and the JVM's identifiers refuse, so it takes an alias.
 */
@DocumentAlias("equal_params_count_view")
class WithNonDefaultConstructorsPrivateAndPublicWithEqualParamsCount private constructor() : MonstersView {
    override var id: UUID = UUID(0L, 0L)
    override var monsters: MutableList<String> = ArrayList()

    private constructor(id: UUID) : this() { this.id = id }

    constructor(monsters: MutableList<String>) : this() { this.monsters = monsters }

    fun apply(slayed: MonsterSlayed) { monsters.add(slayed.name) }
}

/** Marten's `AggregateWithPrivateConstructor`: what the constructor and the initializers did is read at the first apply. */
class AggregateWithPrivateConstructor private constructor() {
    var id: UUID = UUID(0L, 0L)
    private val constructorRan: Boolean
    private val initializedByFieldInitializer: List<String>? = ArrayList()
    var constructorHadRunByFirstApply: Boolean = false
    var initializerHadRunByFirstApply: Boolean = false
    var applied: Int = 0

    init { constructorRan = true }

    @Suppress("UNUSED_PARAMETER")
    fun apply(slayed: MonsterSlayed) {
        if (applied == 0) {
            constructorHadRunByFirstApply = constructorRan
            initializerHadRunByFirstApply = initializedByFieldInitializer != null
        }
        applied++
    }
}

/** Marten's `AggregateWithProtectedConstructor`. */
open class AggregateWithProtectedConstructor protected constructor() {
    var id: UUID = UUID(0L, 0L)
    private val constructorRan: Boolean
    private val initializedByFieldInitializer: List<String>? = ArrayList()
    var constructorHadRunByFirstApply: Boolean = false
    var initializerHadRunByFirstApply: Boolean = false
    var applied: Int = 0

    init { constructorRan = true }

    @Suppress("UNUSED_PARAMETER")
    fun apply(slayed: MonsterSlayed) {
        if (applied == 0) {
            constructorHadRunByFirstApply = constructorRan
            initializerHadRunByFirstApply = initializedByFieldInitializer != null
        }
        applied++
    }
}

// ---- Marten's stream_aggregation.cs ----

/**
 * Marten's `SpecialUsages`: a private constructor, a constructor that takes an event, a static `create` that reads
 * through the session, and an `apply` that returns a new aggregate.
 */
class SpecialUsages private constructor() {
    var id: UUID = UUID(0L, 0L)
    var a: Int = 0
    var b: Int = 0
    var userName: String? = null

    @Suppress("UNUSED_PARAMETER")
    constructor(event: BEvent) : this() { b = 1 }

    @Suppress("UNUSED_PARAMETER")
    fun apply(event: AEvent): SpecialUsages {
        val next = SpecialUsages()
        next.a = a + 1
        next.userName = userName
        next.b = b
        next.id = id
        return next
    }

    companion object {
        @JvmStatic
        @Suppress("RedundantSuspendModifier")
        suspend fun create(started: UserStarted, session: ProjectionSession): SpecialUsages {
            val user = session.load(AggregationUser::class.java, started.userId)
            return SpecialUsages().also { it.userName = user?.userName }
        }
    }
}

// ---- Marten's inline_aggregation_with_custom_projection_configuration.cs ----

class TodoCreated(var id: UUID = UUID(0L, 0L), var task: String = "")
class TodoDeleted(var id: UUID = UUID(0L, 0L))

/** Marten's `TodoAggregate`. Marten's `DeleteEvent<TodoDeleted>()` on the projection is `@DeleteOn` on the type. */
@DeleteOn(TodoDeleted::class)
class TodoAggregate {
    var id: UUID = UUID(0L, 0L)
    var task: String = ""

    companion object {
        @JvmStatic
        fun create(created: TodoCreated): TodoAggregate = TodoAggregate().also { it.task = created.task }
    }
}

// ---- Marten's using_non_concrete_types_in_projections.cs ----

/** Marten's `ITabulator`: an event that says itself what it adds to the aggregate. */
interface Tabulator {
    fun apply(aggregate: MyAggregate)
}

class TabulatedA : Tabulator { override fun apply(aggregate: MyAggregate) { aggregate.aCount++ } }
class TabulatedB : Tabulator { override fun apply(aggregate: MyAggregate) { aggregate.bCount++ } }
class TabulatedC : Tabulator { override fun apply(aggregate: MyAggregate) { aggregate.cCount++ } }
class TabulatedD : Tabulator { override fun apply(aggregate: MyAggregate) { aggregate.dCount++ } }

/** Marten's `NonConcreteTabulatorProjection`: one `apply` for an interface, one for a class. */
class NonConcreteTabulatorProjection : SingleStreamProjection<MyAggregate, UUID, Any>() {
    fun apply(e: Tabulator, a: MyAggregate): MyAggregate {
        e.apply(a)
        return a
    }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: EEvent, a: MyAggregate): MyAggregate {
        a.eCount++
        return a
    }
}

// ---- the JVM's own ----

class TripStarted
class TripMoved
class TripEnded

/** A conventional aggregate that an event ends: `shouldDelete`. */
class EndingTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var moves: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: TripMoved) { moves++ }
    @Suppress("UNUSED_PARAMETER") fun shouldDelete(e: TripEnded): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: TripStarted): EndingTrip = EndingTrip().also { it.starts = 1 }
    }
}

/** The same, kept as a soft-deleted document: an ending event marks the row. */
@SoftDeleted
class SoftEndingTrip {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var starts: Int = 0
    var moves: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: TripMoved) { moves++ }
    @Suppress("UNUSED_PARAMETER") fun shouldDelete(e: TripEnded): Boolean = true

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER")
        fun create(e: TripStarted): SoftEndingTrip = SoftEndingTrip().also { it.starts = 1 }
    }
}

/**
 * The life of an inline snapshot and of a live aggregate (#46): how an aggregate is constructed, where its id is
 * declared, when a save reads the stored snapshot, and what an ending event does to the document. Marten's tests,
 * under their names:
 *
 * - `Projections/inline_snapshot_reads_when_starting_streams.cs` (five, each for both values of
 *   `useIdentityMapForAggregates`);
 * - `Projections/stream_aggregation.cs` (five; the sixth is skipped in Marten);
 * - `Projections/inline_aggregation_with_private_constructor.cs` (three of seven, the first over Marten's seven
 *   views: the four that pin an aggregate
 *   built with no constructor run are the difference `ConstructionTests` of `jasperfx-ksp` holds, the JVM never
 *   builds an uninitialized object);
 * - `Projections/inline_aggregation_with_non_public_setter.cs`, `…_with_base_view_class.cs`,
 *   `…_with_custom_projection_configuration.cs` (the delete; the JVM's `snapshot` takes no callback) and
 *   `Projections/using_non_concrete_types_in_projections.cs`.
 *
 * Marten's `Query<T>().SingleAsync(x => x.Id == streamId)` is a query by SQL here until the query model is built.
 */
class SnapshotLifecycleTests : OneOffConfigurationsContext("events_snapshot_lifecycle") {
    private val slayed1 = MonsterSlayed("Troll")
    private val slayed2 = MonsterSlayed("Dragon")

    private fun snapshots(vararg types: Class<*>, useIdentityMapForAggregates: Boolean = true, more: (StoreOptions.Builder) -> Unit = {}) {
        storeOptions { options ->
            more(options)
            options.events { it.useIdentityMapForAggregates(useIdentityMapForAggregates) }
            options.projections { p -> for (type in types) p.snapshot(type, SnapshotLifecycle.INLINE) }
        }
    }

    /** How many round trips since the last `sql.clear()` read the type's document table: Marten's `SnapshotReadCounter`. */
    private fun readsOf(table: String): Int {
        val select = Regex("""\bfrom\s+${Regex.escape("$schemaName.$table")}\s+as\s+d\b""", RegexOption.IGNORE_CASE)
        return sql.statements().count { select.containsMatchIn(it) }
    }

    private fun <T : MonstersView> verifyProjection(type: Class<T>, streamId: UUID) {
        val loadedView: MonstersView? = session.load(type, streamId)
        assertNotNull(loadedView, type.simpleName)
        assertEquals(streamId, loadedView!!.id, type.simpleName)
        assertEquals(listOf("Troll", "Dragon"), loadedView.monsters, type.simpleName)

        val queriedView: MonstersView = session.query(type, "where d.id = ?", streamId).single()!!
        assertEquals(streamId, queriedView.id, type.simpleName)
        assertEquals(listOf("Troll", "Dragon"), queriedView.monsters, type.simpleName)
    }

    // =========== Marten: Projections/inline_snapshot_reads_when_starting_streams.cs

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun starting_a_stream_does_not_look_for_an_existing_snapshot(useIdentityMapForAggregates: Boolean) {
        snapshots(SimpleAggregate::class.java, useIdentityMapForAggregates = useIdentityMapForAggregates)
        store.storage.applyAllConfiguredChangesToDatabase()
        val streamId = UUID.randomUUID()

        sql.clear()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
            session.saveChanges()
        }
        assertEquals(0, readsOf("mt_doc_simpleaggregate"), sql.executedSql())

        store.querySession().use { query ->
            val aggregate = query.load(SimpleAggregate::class.java, streamId)
            assertNotNull(aggregate)
            assertEquals(1, aggregate!!.aCount)
            assertEquals(1, aggregate.bCount)
            assertEquals(2, aggregate.version)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun appending_to_an_existing_stream_still_loads_its_snapshot(useIdentityMapForAggregates: Boolean) {
        snapshots(SimpleAggregate::class.java, useIdentityMapForAggregates = useIdentityMapForAggregates)
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
        session.saveChanges()

        sql.clear()
        store.lightweightSession().use { session ->
            session.events.append(streamId, BEvent())
            session.saveChanges()
        }
        assertEquals(1, readsOf("mt_doc_simpleaggregate"), sql.executedSql())

        store.querySession().use { query ->
            val aggregate = query.load(SimpleAggregate::class.java, streamId)!!
            assertEquals(1, aggregate.aCount)
            assertEquals(1, aggregate.bCount)
            assertEquals(2, aggregate.version)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun starting_string_keyed_streams_in_several_tenants_does_not_look_for_snapshots(useIdentityMapForAggregates: Boolean) {
        snapshots(SimpleAggregateAsString::class.java, useIdentityMapForAggregates = useIdentityMapForAggregates) { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED) }.allDocumentsAreMultiTenanted()
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        val streamKey = UUID.randomUUID().toString()

        sql.clear()
        store.lightweightSession().use { session ->
            session.forTenant("one").events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent())
            session.forTenant("two").events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent())
            session.saveChanges()
        }
        assertEquals(0, readsOf("mt_doc_simpleaggregateasstring"), sql.executedSql())

        for ((tenant, bCount, version) in listOf(Triple("one", 0, 1), Triple("two", 1, 2))) store.querySession(tenant).use { query ->
            val aggregate = query.load(SimpleAggregateAsString::class.java, streamKey)!!
            assertEquals(1, aggregate.aCount)
            assertEquals(bCount, aggregate.bCount)
            assertEquals(version, aggregate.version)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_start_and_an_append_in_one_commit_load_only_the_appended_snapshot(useIdentityMapForAggregates: Boolean) {
        snapshots(SimpleAggregate::class.java, useIdentityMapForAggregates = useIdentityMapForAggregates)
        val existing = UUID.randomUUID()
        val started = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, existing, AEvent())
        session.saveChanges()

        sql.clear()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, started, AEvent(), CEvent())
            session.events.append(existing, BEvent())
            session.saveChanges()
        }
        assertEquals(1, readsOf("mt_doc_simpleaggregate"), sql.executedSql())

        store.querySession().use { query ->
            val appended = query.load(SimpleAggregate::class.java, existing)!!
            assertEquals(1, appended.aCount)
            assertEquals(1, appended.bCount)
            assertEquals(2, appended.version)

            val fresh = query.load(SimpleAggregate::class.java, started)!!
            assertEquals(1, fresh.aCount)
            assertEquals(1, fresh.cCount)
            assertEquals(2, fresh.version)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun starting_a_stream_with_an_existing_id_still_fails_and_leaves_the_snapshot_alone(useIdentityMapForAggregates: Boolean) {
        snapshots(SimpleAggregate::class.java, useIdentityMapForAggregates = useIdentityMapForAggregates)
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
        session.saveChanges()

        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, BEvent(), CEvent())
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }

        store.querySession().use { query ->
            val aggregate = query.load(SimpleAggregate::class.java, streamId)!!
            assertEquals(1, aggregate.aCount)
            assertEquals(0, aggregate.bCount)
            assertEquals(0, aggregate.cCount)
            assertEquals(1, aggregate.version)
        }
    }

    // =========== Marten: Projections/stream_aggregation.cs

    @Test
    fun create_with_static_create_method() {
        storeOptions { }
        val user = AggregationUser(userName = "jamesworthy")
        session.store(user)
        session.saveChanges()

        val stream = UUID.randomUUID()
        session.events.startStream(stream, UserStarted(user.id))
        session.saveChanges()

        store.querySession().use { query -> assertNotNull(query.load(AggregationUser::class.java, user.id)) }

        val aggregate = session.events.aggregateStream(SpecialUsages::class.java, stream)
        assertEquals(user.userName, aggregate!!.userName)
    }

    @Test
    fun create_with_private_constructor() {
        storeOptions { }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, AEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream(SpecialUsages::class.java, stream)
        assertEquals(1, aggregate!!.a)
    }

    @Test
    fun create_with_event_constructor() {
        storeOptions { }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, BEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream(SpecialUsages::class.java, stream)
        assertEquals(1, aggregate!!.b)
    }

    @Test
    fun use_immutable_apply() {
        storeOptions { }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, BEvent(), AEvent(), AEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream(SpecialUsages::class.java, stream)!!
        assertEquals(1, aggregate.b)
        assertEquals(2, aggregate.a)
    }

    @Test
    fun stream_id_is_set() {
        storeOptions { }
        val stream = UUID.randomUUID()
        session.events.startStream(stream, BEvent(), AEvent(), AEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream(SpecialUsages::class.java, stream)!!
        assertEquals(stream, aggregate.id)
    }

    // =========== Marten: Projections/inline_aggregation_with_private_constructor.cs

    @Test
    fun run_inline_aggregation_with_private_constructor() {
        val views: List<Class<out MonstersView>> = listOf(
            QuestMonstersWithPrivateConstructor::class.java,
            QuestMonstersWithNonDefaultPublicConstructor::class.java,
            WithDefaultPrivateConstructorNonDefaultPublicConstructor::class.java,
            WithMultiplePublicNonDefaultConstructors::class.java,
            WithMultiplePrivateNonDefaultConstructors::class.java,
            WithMultiplePrivateNonDefaultConstructorsAndAttribute::class.java,
            WithNonDefaultConstructorsPrivateAndPublicWithEqualParamsCount::class.java,
        )
        snapshots(*views.toTypedArray())
        for (view in views) {
            val streamId = session.events.startStream(UUID.randomUUID(), slayed1, slayed2).id()
            session.saveChanges()
            verifyProjection(view, streamId)
        }
    }

    private fun <T : Any> aggregateOneEvent(type: Class<T>): T {
        storeOptions { }
        val streamId = session.events.startStream(UUID.randomUUID(), MonsterSlayed("Troll")).id()
        session.saveChanges()
        val aggregate = session.events.aggregateStream(type, streamId)
        assertNotNull(aggregate)
        return aggregate!!
    }

    @Test
    fun an_aggregate_with_a_private_parameterless_constructor_runs_it_and_its_initializers() {
        val aggregate = aggregateOneEvent(AggregateWithPrivateConstructor::class.java)
        assertEquals(1, aggregate.applied)
        assertTrue(aggregate.constructorHadRunByFirstApply)
        assertTrue(aggregate.initializerHadRunByFirstApply)
    }

    @Test
    fun an_aggregate_with_a_protected_parameterless_constructor_runs_it_and_its_initializers() {
        val aggregate = aggregateOneEvent(AggregateWithProtectedConstructor::class.java)
        assertEquals(1, aggregate.applied)
        assertTrue(aggregate.constructorHadRunByFirstApply)
        assertTrue(aggregate.initializerHadRunByFirstApply)
    }

    // =========== Marten: Projections/inline_aggregation_with_non_public_setter.cs
    // run_inline_aggregation_with_private_id_setter has no Kotlin twin: a Kotlin `private set` declares no setter,
    // so the id is a read-only member, which a_snapshot_with_a_read_only_id_… of InlineSnapshotTests covers.

    @Test
    fun run_inline_aggregation_with_protected_id_setter() {
        snapshots(QuestMonstersWithProtectedIdSetter::class.java)
        val streamId = session.events.startStream(UUID.randomUUID(), slayed1, slayed2).id()
        session.saveChanges()
        verifyProjection(QuestMonstersWithProtectedIdSetter::class.java, streamId)
    }

    // =========== Marten: Projections/inline_aggregation_with_base_view_class.cs

    @Test
    fun run_inline_aggregation_with_base_view_class() {
        snapshots(QuestMonstersWithBaseClass::class.java, QuestMonstersWithBaseClassAndIdOverloaded::class.java)
        val streamId = session.events.startStream(QuestMonstersWithBaseClass::class.java, UUID.randomUUID(), slayed1, slayed2).id()
        session.saveChanges()
        verifyProjection(QuestMonstersWithBaseClass::class.java, streamId)
    }

    // Marten's run_inline_aggregation_with_base_class_and_id_overloaded_with_new is the same declaration in C# (both
    // hide the base member with `new`); Kotlin has the override alone.
    @Test
    fun run_inline_aggregation_with_base_class_and_id_overloaded() {
        snapshots(QuestMonstersWithBaseClass::class.java, QuestMonstersWithBaseClassAndIdOverloaded::class.java)
        val streamId = session.events.startStream(QuestMonstersWithBaseClass::class.java, UUID.randomUUID(), slayed1, slayed2).id()
        session.saveChanges()
        verifyProjection(QuestMonstersWithBaseClassAndIdOverloaded::class.java, streamId)
    }

    // =========== Marten: Projections/inline_aggregation_with_custom_projection_configuration.cs

    @Test
    fun does_delete_document_upon_deleted_event() {
        snapshots(TodoAggregate::class.java)
        val todoId = UUID.randomUUID()
        session.events.startStream(TodoAggregate::class.java, todoId, TodoCreated(todoId, "Write code"))
        session.saveChanges()

        // Make sure the document has been created
        assertNotNull(session.load(TodoAggregate::class.java, todoId))

        // Append the delete
        session.events.append(todoId, TodoDeleted(todoId))
        session.saveChanges()

        // Make sure the document now has been deleted
        store.querySession().use { query -> assertNull(query.load(TodoAggregate::class.java, todoId)) }
    }

    // =========== Marten: Projections/using_non_concrete_types_in_projections.cs

    @Test
    fun live_aggregation() {
        storeOptions { it.projections { p -> p.add(NonConcreteTabulatorProjection(), ProjectionLifecycle.LIVE) } }
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, TabulatedB(), TabulatedC(), TabulatedB(), TabulatedC(), TabulatedC(), TabulatedA(), TabulatedD())
        session.saveChanges()

        val aggregate = session.events.aggregateStream(MyAggregate::class.java, streamId)!!
        assertEquals(1, aggregate.aCount)
        assertEquals(2, aggregate.bCount)
        assertEquals(3, aggregate.cCount)
        assertEquals(1, aggregate.dCount)
    }

    @Test
    fun inline_projection() {
        storeOptions { it.projections { p -> p.add(NonConcreteTabulatorProjection(), ProjectionLifecycle.INLINE) } }
        val stream1 = UUID.randomUUID()
        session.events.startStream(
            stream1,
            TabulatedA(), TabulatedB(), TabulatedA(), TabulatedD(), TabulatedA(), TabulatedB(), TabulatedB(),
            TabulatedC(), TabulatedC(), EEvent(), EEvent(), EEvent(), EEvent(), TabulatedA(),
        )
        session.saveChanges()

        store.querySession().use { query ->
            val aggregate = query.load(MyAggregate::class.java, stream1)
            assertNotNull(aggregate)
            assertEquals(4, aggregate!!.aCount)
            assertEquals(3, aggregate.bCount)
            assertEquals(2, aggregate.cCount)
            assertEquals(1, aggregate.dCount)
            assertEquals(4, aggregate.eCount)
        }
    }

    // =========== the JVM's own: an ending event, measured on Marten 10.7.0 (AggregationEdgeInteropTests)

    @Test
    fun an_ending_event_ends_the_aggregate_where_it_stands_and_the_events_behind_it_go_on() {
        storeOptions { }
        val id = UUID.randomUUID()
        session.events.startStream(id, TripStarted(), TripMoved(), TripEnded(), TripStarted(), TripMoved())
        session.saveChanges()

        // the events behind the ending one build the aggregate anew: nothing of the first one is left
        val live = session.events.aggregateStream(EndingTrip::class.java, id)!!
        assertEquals(1, live.starts)
        assertEquals(1, live.moves)
        assertEquals(5, live.version)

        // at the ending event there is no aggregate, and the last known one is the one before it
        assertNull(session.events.aggregateStream(EndingTrip::class.java, id, 3))
        assertEquals(1, session.events.aggregateStreamToLastKnown(EndingTrip::class.java, id, 3)!!.moves)

        // an event with an apply alone builds the aggregate through its constructor
        val other = UUID.randomUUID()
        session.events.startStream(other, TripStarted(), TripMoved(), TripEnded(), TripMoved())
        session.saveChanges()
        val built = session.events.aggregateStream(EndingTrip::class.java, other)!!
        assertEquals(0, built.starts)
        assertEquals(1, built.moves)
    }

    @Test
    fun an_ending_event_in_the_middle_of_a_save_deletes_the_snapshot_and_the_events_behind_it_store_a_new_one() {
        snapshots(EndingTrip::class.java)
        val id = UUID.randomUUID()
        session.events.startStream(EndingTrip::class.java, id, TripStarted(), TripMoved(), TripMoved())
        session.saveChanges()

        session.events.append(id, TripEnded(), TripStarted())
        session.saveChanges()

        store.querySession().use { query ->
            val stored = query.load(EndingTrip::class.java, id)!!
            assertEquals(1, stored.starts)
            assertEquals(0, stored.moves, "the moves of the aggregate that ended are gone")
            assertEquals(5, stored.version)
        }

        // an ending event last in its save leaves no document
        session.events.append(id, TripMoved(), TripEnded())
        session.saveChanges()
        store.querySession().use { query -> assertNull(query.load(EndingTrip::class.java, id)) }
    }

    @Test
    fun a_soft_deleted_snapshot_built_by_conventional_methods_is_marked_and_a_later_event_brings_it_back_with_what_it_held() {
        snapshots(SoftEndingTrip::class.java)
        val id = UUID.randomUUID()
        session.events.startStream(SoftEndingTrip::class.java, id, TripStarted(), TripMoved())
        session.saveChanges()

        session.events.append(id, TripEnded())
        session.saveChanges()

        // the row stays, marked, at the revision of the last event that was applied; a load by id returns it
        store.querySession().use { query ->
            val marked = query.load(SoftEndingTrip::class.java, id)!!
            assertEquals(1, marked.moves)
            assertEquals(2, marked.version)
            assertTrue(query.metadataFor(marked)!!.deleted)
        }

        // a later event is applied onto what the marked row held, where a live aggregation starts anew
        session.events.append(id, TripMoved())
        session.saveChanges()
        store.querySession().use { query ->
            val back = query.load(SoftEndingTrip::class.java, id)!!
            assertEquals(1, back.starts)
            assertEquals(2, back.moves)
            assertEquals(4, back.version)
            assertFalse(query.metadataFor(back)!!.deleted)
        }
        val live = session.events.aggregateStream(SoftEndingTrip::class.java, id)!!
        assertEquals(0, live.starts)
        assertEquals(1, live.moves)
    }
}
