package net.jasperfx.interop

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Every read of events under conjoined tenancy, both ways against released .NET Marten (#44): two store
 * configurations, Guid ids and string keys, each in a schema .NET created.
 *
 * In each one Marten starts a stream under the tenant `red` and a stream **of the same id** under the tenant
 * `blue`, and the JVM does the same with a second id. Then sessions of `red`, of `blue` and of the default tenant,
 * on both runtimes, make the same reads of the same rows, and the answers are compared: the stream within bounds,
 * the stream's state, every event by its id, the same in one batch, and queries by an `EventQuery`, with and
 * without a tenant of the query's own.
 *
 * What the answers pin, on Marten's side, which the JVM's equal: a stream and its state are the session's tenant's;
 * a query is the session's tenant's unless it names one, and then it is that tenant's whatever the session's.
 *
 * **One read differs, on purpose (#47):** Marten 10.7.0 loads an event by its id whatever the session's tenant
 * (`SingleEventQueryHandler`: `where id = ?` and nothing else; JasperFx/marten#6464), and the JVM loads it for a
 * session of the event's own tenant only, alone and in a batch. The two tests of the loads assert both halves, so
 * they fail on the day a Marten release filters too: revisit them then, and make the answers equal again.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EventReadTenancyInteropTests {
    private companion object {
        const val RED = "red"
        const val BLUE = "blue"

        /** The end of every string stream key of these tests: a key is a value, and is only ever bound. */
        const val QUOTED_SUFFIX = "-o'k"

        /** The sessions that read: of each tenant that wrote, and of the default tenant (no tenant named). */
        val readers: List<String?> = listOf(RED, BLUE, null)
    }

    private val file = "event-read-tenancy-interop"

    private val bounds = listOf(EventReadInteropTests.Bound(), EventReadInteropTests.Bound(version = 1), EventReadInteropTests.Bound(fromVersion = 2))

    /** One store configuration: a stream identity, under conjoined tenancy. */
    inner class Config(val keyed: Boolean) {
        val shape = EventOptionShapes.conjoined(keyed)
        val schema = InteropShapes.schemaFor(shape, "_reads")
        val dotnetStream = newStream()
        val jvmStream = newStream()
        val streams = listOf(dotnetStream, jvmStream)

        lateinit var writer: DocumentStore

        /** A store that wrote nothing: every read of the tests is its. */
        lateinit var store: DocumentStore

        /** The ids of every stored event, of both streams under both tenants. */
        lateinit var eventIds: List<UUID>

        /** The tenant each stored event was written under, by the event's id. */
        val tenantOf = HashMap<UUID, String>()

        /** The ids of the four `TripLeg` events: the second event of each stream under each tenant. */
        lateinit var legIds: List<UUID>

        /** Marten's answers: the `reads` step of each stream for each reader, and the `query` step of each reader. */
        val reads = HashMap<Pair<String?, String>, JsonNode>()
        val queries = HashMap<String?, List<JsonNode>>()
        lateinit var asked: List<Pair<String, EventQuery>>

        fun newStream(): String = if (keyed) "tenants/" + UUID.randomUUID() + QUOTED_SUFFIX else UUID.randomUUID().toString()

        fun quoted(stream: String): String = DotnetHarness.json.writeValueAsString(stream)

        fun session(tenant: String?): QuerySession = if (tenant == null) store.querySession() else store.querySession(tenant)

        fun jvmEvents(session: QuerySession, stream: String, bound: EventReadInteropTests.Bound): List<EventEnvelope<*>> =
            if (keyed) session.events.fetchStream(stream, bound.version, bound.timestamp, bound.fromVersion)
            else session.events.fetchStream(UUID.fromString(stream), bound.version, bound.timestamp, bound.fromVersion)

        fun close() {
            if (::writer.isInitialized) writer.close()
            if (::store.isInitialized) store.close()
        }

        override fun toString(): String = shape
    }

    private val all = listOf(Config(keyed = false), Config(keyed = true))

    fun configs(): List<Config> = all

    private fun steps(steps: List<String>): String = """{"steps":[${steps.joinToString(",")}]}"""

    private fun tenantMember(tenant: String?): String = if (tenant == null) "" else ""","tenant":"$tenant""""

    @BeforeAll
    fun writeAndRead() {
        DotnetHarness.assumeAvailable()
        Results.line(file, "# The reads of events under conjoined tenancy, both ways with Marten ${DotnetHarness.martenVersion} (PostgreSQL ${postgresMajor()})")

        // 1. Marten creates each schema and starts ONE stream id under two tenants: three events for red, two for blue
        val first = DotnetHarness.batch(all.flatMap { c ->
            listOf(
                DotnetHarness.Call("create-schema", c.shape, c.schema),
                DotnetHarness.Call("event-calls", c.shape, c.schema, steps(listOf(
                    """{"op":"start","stream":${c.quoted(c.dotnetStream)},"tenant":"$RED","aggregate":"trip","events":[""" +
                        """{"kind":"started","rider":"ann","seats":2},{"kind":"leg","km":4},{"kind":"ended","paid":true}]}""",
                    """{"op":"start","stream":${c.quoted(c.dotnetStream)},"tenant":"$BLUE","aggregate":"trip","events":[""" +
                        """{"kind":"started","rider":"bea","seats":1},{"kind":"leg","km":9}]}""",
                ))),
            )
        })
        val dotnetIds = HashMap<Config, List<UUID>>()
        val dotnetLegs = HashMap<Config, List<UUID>>()
        all.forEachIndexed { i, c ->
            val written = first[2 * i + 1]["steps"].items()
            for (step in written) assertTrue(step["ok"].asBoolean(), "Marten's write for ${c.shape}: $step")
            dotnetIds[c] = written.flatMap { step -> step["events"].items().map { UUID.fromString(it["id"].asString()) } }
            dotnetLegs[c] = written.map { step -> UUID.fromString(step["events"].items()[1]["id"].asString()) }
            for (step in written) for (event in step["events"].items()) {
                assertTrue(event["tenantId"].asString() in setOf(RED, BLUE), "${c.shape}: Marten's event carries its tenant: $event")
                c.tenantOf[UUID.fromString(event["id"].asString())] = event["tenantId"].asString()
            }
        }

        // 2. the JVM does the same with a second id, into the schema Marten created
        for (c in all) {
            c.writer = DocumentStore.forOptions(JvmStoreSchema.optionsFor(c.shape, c.schema, TestDataSource()))
            c.store = DocumentStore.forOptions(JvmStoreSchema.optionsFor(c.shape, c.schema, TestDataSource()))
            val jvmIds = ArrayList<UUID>()
            val jvmLegs = ArrayList<UUID>()
            for ((tenant, events) in listOf(
                RED to arrayOf<Any>(TripStarted("ann", 2), TripLeg(4), TripEnded(true)),
                BLUE to arrayOf<Any>(TripStarted("bea", 1), TripLeg(9)),
            )) {
                c.writer.lightweightSession(tenant).use { session ->
                    val start = if (c.keyed) session.events.startStream(InteropKeyedTrip::class.java, c.jvmStream, *events)
                    else session.events.startStream(InteropTrip::class.java, UUID.fromString(c.jvmStream), *events)
                    session.saveChanges()
                    for (event in start.events()) {
                        assertEquals(tenant, event.tenantId(), "${c.shape}: the JVM's event carries its tenant")
                        jvmIds.add(event.id())
                        c.tenantOf[event.id()] = tenant
                    }
                    jvmLegs.add(start.events()[1].id())
                }
            }
            c.eventIds = dotnetIds.getValue(c) + jvmIds
            check(c.eventIds.size == 10) { "${c.shape}: ${c.eventIds.size} events" }
            c.legIds = dotnetLegs.getValue(c) + jvmLegs
            check(c.legIds.size == 4) { "${c.shape}: ${c.legIds.size} legs" }

            val leg = c.session(RED).use { session -> c.jvmEvents(session, c.jvmStream, bounds[0]).first { it.data() is TripLeg }.eventTypeName() }
            fun wide(): EventQuery.Builder = EventQuery.builder().pageSize(1000)
            c.asked = listOf(
                "no filter" to wide(),
                "Marten's stream" to wide().streamId(c.dotnetStream),
                "the JVM's stream" to wide().streamId(c.jvmStream),
                "one type" to wide().eventTypeName(leg),
                "the second page of two" to EventQuery.builder().pageNumber(2).pageSize(2),
                "the tenant red" to wide().tenantId(RED),
                "the tenant blue" to wide().tenantId(BLUE),
                "the tenant blue and Marten's stream" to wide().tenantId(BLUE).streamId(c.dotnetStream),
                "the default tenant" to wide().tenantId("*DEFAULT*"),
                "a tenant nobody wrote as" to wide().tenantId("green"),
            ).map { it.first to it.second.build() }
        }

        // 3. Marten makes every read as each tenant and as the default tenant
        val second = DotnetHarness.batch(all.map { c ->
            DotnetHarness.Call("event-calls", c.shape, c.schema, steps(readers.flatMap { tenant ->
                c.streams.map { stream ->
                    """{"op":"reads","stream":${c.quoted(stream)}${tenantMember(tenant)},"bounds":[${bounds.joinToString(",") { it.json() }}],""" +
                        """"load":[${c.eventIds.joinToString(",") { "\"$it\"" }}],"loadLegs":[${c.legIds.joinToString(",") { "\"$it\"" }}]}"""
                } + """{"op":"query","stream":""${tenantMember(tenant)},"queries":[${c.asked.joinToString(",") { eventQueryJson(it.second) }}]}"""
            }))
        })
        all.forEachIndexed { i, c ->
            val answers = second[i]["steps"].items()
            for (answer in answers) assertTrue(answer["ok"].asBoolean(), "Marten's reads for ${c.shape}: $answer")
            readers.forEachIndexed { r, tenant ->
                c.streams.forEachIndexed { s, stream -> c.reads[tenant to stream] = answers[3 * r + s] }
                c.queries[tenant] = answers[3 * r + 2]["answers"].items()
            }
        }
    }

    @AfterAll
    fun close() {
        for (c in all) c.close()
    }

    private fun versions(node: JsonNode): List<Long> = node.items().map { it.asLong() }

    // ---------------------------------------------------------------- a stream and its state

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `a stream and its state are the session's tenant's on both runtimes`(c: Config) {
        for (tenant in readers) for (stream in c.streams) {
            val dotnet = c.reads.getValue(tenant to stream)
            val what = "${c.shape}, the tenant $tenant, $stream"
            c.session(tenant).use { session ->
                bounds.forEachIndexed { i, bound ->
                    assertEquals(versions(dotnet["bounded"].items()[i]["versions"]), c.jvmEvents(session, stream, bound).map { it.version() }, "$what, $bound")
                }
                for (event in c.jvmEvents(session, stream, bounds[0])) assertEquals(tenant, event.tenantId(), what)

                val state = if (c.keyed) session.events.fetchStreamState(stream) else session.events.fetchStreamState(UUID.fromString(stream))
                if (dotnet["state"].isNull) {
                    assertNull(state, what)
                } else {
                    assertNotNull(state, what)
                    assertEquals(dotnet["state"]["version"].asLong(), state!!.version(), what)
                    assertEquals(java.time.OffsetDateTime.parse(dotnet["state"]["created"].asString()).toInstant(), state.created(), what)
                }
            }

            // what Marten answers is what the tenancy means: one id, two streams, and none for the default tenant
            val whole = versions(dotnet["bounded"].items()[0]["versions"])
            when (tenant) {
                RED -> {
                    assertEquals(listOf(1L, 2L, 3L), whole, what)
                    assertEquals(3L, dotnet["state"]["version"].asLong(), what)
                }
                BLUE -> {
                    assertEquals(listOf(1L, 2L), whole, what)
                    assertEquals(2L, dotnet["state"]["version"].asLong(), what)
                }
                else -> {
                    assertEquals(emptyList<Long>(), whole, what)
                    assertTrue(dotnet["state"].isNull, "$what: ${dotnet["state"]}")
                }
            }
        }
        Results.line(file, "- `${c.shape}`: one stream id started under `red` (three events) and under `blue` (two), by Marten and again by the JVM. " +
            "`FetchStreamAsync` / `fetchStream` within three bounds and `FetchStreamStateAsync` / `fetchStreamState` answer the same from a session of " +
            "each tenant: red's three events and version 3, blue's two and version 2, and for a session of the default tenant no events and no state.")
    }

    // ---------------------------------------------------------------- one event by its id

    /**
     * The one read the runtimes answer differently, on purpose (#47). Marten 10.7.0's `LoadAsync` is
     * `where id = ?` and nothing else (JasperFx/marten#6464): revisit this test when a Marten release has the fix,
     * for the assertions on Marten's side then fail.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `Marten loads another tenant's event by its id and the JVM does not`(c: Config) {
        var own = 0
        var others = 0
        for (tenant in readers) {
            // the loads of a reader are the same whichever stream its step named: the first one's are compared
            val step = c.reads.getValue(tenant to c.dotnetStream)
            val dotnet = step["loaded"].items()
            val dotnetLegs = step["legs"].items()
            assertEquals(c.eventIds.size, dotnet.size)
            assertEquals(c.legIds.size, dotnetLegs.size)
            c.session(tenant).use { session ->
                c.eventIds.forEachIndexed { i, id ->
                    val owner = c.tenantOf.getValue(id)
                    val what = "${c.shape}, a session of the tenant $tenant, the event $id of the tenant $owner"
                    // Marten: whatever the session's tenant
                    assertTrue(!dotnet[i].isNull, "$what: Marten loads it")
                    assertEquals(owner, dotnet[i]["tenantId"].asString(), "$what: the event's own tenant, on Marten")

                    val event = session.events.load(id)
                    if (tenant == owner) {
                        assertNotNull(event, what)
                        assertEquals(owner, event!!.tenantId(), "$what: the event's own tenant")
                        assertEquals(dotnet[i]["version"].asLong(), event.version(), what)
                        assertEquals(dotnet[i]["sequence"].asLong(), event.sequence(), what)
                        assertEquals(dotnet[i]["eventTypeName"].asString(), event.eventTypeName(), what)
                        own++
                    } else {
                        assertNull(event, "$what: the JVM loads no event of another tenant")
                        others++
                    }
                }

                // with the event's type: Marten's `LoadAsync<TripLeg>` and the JVM's `load(TripLeg, id)`
                c.legIds.forEachIndexed { i, id ->
                    val owner = c.tenantOf.getValue(id)
                    val what = "${c.shape}, a session of the tenant $tenant, the leg $id of the tenant $owner"
                    assertEquals(2L, dotnetLegs[i]["version"]?.asLong(), "$what: Marten loads it by its type: ${dotnetLegs[i]}")
                    val leg = session.events.load(TripLeg::class.java, id)
                    if (tenant == owner) assertEquals(dotnetLegs[i]["kilometres"].asInt(), leg!!.data().kilometres, what)
                    else assertNull(leg, "$what: the JVM loads no event of another tenant by its type")
                }
            }
        }
        // red's six events and blue's four are each loaded by their own tenant's session, and by nobody else's
        assertEquals(10, own)
        assertEquals(20, others)
        Results.line(file, "- `${c.shape}`: **the one read that differs, on purpose (#47).** Marten's `LoadAsync(Guid)` gives each of the ten events, " +
            "with the tenant it was written under, to a session of `red`, of `blue` and of the default tenant alike, and `LoadAsync<TripLeg>` each of " +
            "the four legs (30 of 30 loads, 12 of 12 by type): its statement is `where id = ?` and nothing else (JasperFx/marten#6464). The JVM's " +
            "`load(id)` and `load(TripLeg, id)` give an event to a session of the event's own tenant and null to every other: $own of 30 loads answer, " +
            "equal to Marten's in tenant, version, sequence and type name, and $others are null, the default tenant's ten among them.")
    }

    // ---------------------------------------------------------------- in a batch

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `a batch reads what the single calls read under each tenant on both runtimes`(c: Config) {
        for (tenant in readers) for (stream in c.streams) {
            val alone = c.reads.getValue(tenant to stream)
            val batched = alone["batched"]
            val what = "${c.shape}, the tenant $tenant, $stream"
            assertEquals(alone["state"], batched["state"], "$what: Marten's state alone and in a batch")

            c.session(tenant).use { session ->
                val batch = session.createBatchQuery()
                val state = if (c.keyed) batch.events.fetchStreamState(stream) else batch.events.fetchStreamState(UUID.fromString(stream))
                val bounded = bounds.map { bound ->
                    if (c.keyed) batch.events.fetchStream(stream, bound.version, bound.timestamp, bound.fromVersion)
                    else batch.events.fetchStream(UUID.fromString(stream), bound.version, bound.timestamp, bound.fromVersion)
                }
                val loaded = c.eventIds.map { batch.events.load(it) }
                batch.execute()
                assertEquals(1, session.requestCount, "$what: the JVM's batch is one request")

                if (batched["state"].isNull) assertNull(state.get(), what) else assertEquals(batched["state"]["version"].asLong(), state.get()!!.version(), what)
                bounds.forEachIndexed { i, bound ->
                    val dotnetAlone = versions(alone["bounded"].items()[i]["versions"])
                    assertEquals(dotnetAlone, versions(batched["bounded"].items()[i]), "$what, $bound: Marten alone and in a batch")
                    assertEquals(dotnetAlone, bounded[i].get().map { it.version() }, "$what, $bound: Marten's and the JVM's batch")
                }
                // the loads differ on purpose (#47, JasperFx/marten#6464): Marten's batch loads each event whatever the
                // session's tenant, the JVM's those of the session's own tenant
                c.eventIds.forEachIndexed { i, id ->
                    val marten = batched["loaded"].items()[i]
                    assertTrue(!marten.isNull, "$what: Marten's batch loads the event $id")
                    if (tenant == c.tenantOf.getValue(id)) assertEquals(marten["version"].asLong(), loaded[i].get()!!.version(), "$what: the event $id")
                    else assertNull(loaded[i].get(), "$what: the JVM's batch loads no event of another tenant, and $id is one")
                }
            }
        }
        Results.line(file, "- `${c.shape}`: the state, the three bounds and the ten loads of each stream, sent as one batch by a session of each tenant, " +
            "answer what the single calls answer, on both runtimes: so Marten's batch loads all ten events for every session, and the JVM's batch the " +
            "session's own tenant's and null for the others (#47, JasperFx/marten#6464).")
    }

    // ---------------------------------------------------------------- a query over the events

    @ParameterizedTest(name = "{0}")
    @MethodSource("configs")
    fun `a query is the session's tenant's unless it names one on both runtimes`(c: Config) {
        val totals = HashMap<Pair<String?, String>, Long>()
        for (tenant in readers) {
            val answers = c.queries.getValue(tenant)
            c.session(tenant).use { session ->
                c.asked.forEachIndexed { i, (label, query) ->
                    val dotnet = answers[i]
                    val what = "${c.shape}, a session of the tenant $tenant, $label"
                    assertTrue(dotnet["ok"].asBoolean(), "$what: Marten's answer $dotnet")
                    val page = session.events.queryEvents(query)
                    assertEquals(dotnet["total"].asLong(), page.totalCount(), "$what: the total")
                    assertEquals(dotnet["ids"].items().map { it.asString() }, page.events().map { it.id().toString() }, "$what: the events of the page, in order")
                    assertEquals(dotnet["pageNumber"].asInt(), page.pageNumber(), what)
                    assertEquals(dotnet["pageSize"].asInt(), page.pageSize(), what)
                    val expectedTenant = query.tenantId() ?: tenant
                    for (event in page.events()) assertEquals(expectedTenant, event.tenantId(), "$what: every event is of the tenant asked for")
                    totals[tenant to label] = page.totalCount()
                }
            }
        }

        // red wrote three events to each of the two streams, blue two to each, the default tenant none
        assertEquals(6L, totals[RED to "no filter"])
        assertEquals(4L, totals[BLUE to "no filter"])
        assertEquals(0L, totals[null to "no filter"])
        assertEquals(3L, totals[RED to "Marten's stream"])
        assertEquals(2L, totals[BLUE to "Marten's stream"])
        assertEquals(0L, totals[null to "Marten's stream"])
        assertEquals(3L, totals[RED to "the JVM's stream"])
        assertEquals(2L, totals[RED to "one type"])
        assertEquals(2L, totals[BLUE to "one type"])
        assertEquals(6L, totals[RED to "the second page of two"])
        // a tenant the query names is read whatever the session's
        for (tenant in readers) {
            assertEquals(6L, totals[tenant to "the tenant red"], "a session of $tenant")
            assertEquals(4L, totals[tenant to "the tenant blue"], "a session of $tenant")
            assertEquals(2L, totals[tenant to "the tenant blue and Marten's stream"], "a session of $tenant")
            assertEquals(0L, totals[tenant to "the default tenant"], "a session of $tenant")
            assertEquals(0L, totals[tenant to "a tenant nobody wrote as"], "a session of $tenant")
        }
        Results.line(file, "- `${c.shape}`: ${c.asked.size} queries from a session of `red`, of `blue` and of the default tenant answer the same from " +
            "`QueryEventsAsync` and `queryEvents` (the total, the page as reported, the page's events by id in order). With no tenant of its own a query " +
            "matches the session's tenant's events (6, 4 and 0 of the ten); with one it matches that tenant's whatever the session's (red 6, blue 4, " +
            "the default tenant 0, a tenant nobody wrote as 0).")
    }
}
