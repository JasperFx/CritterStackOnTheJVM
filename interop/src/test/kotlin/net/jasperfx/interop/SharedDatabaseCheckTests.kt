package net.jasperfx.interop

import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.migrations.DatabaseValidationException
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import java.sql.SQLException
import java.util.UUID

/**
 * A JVM store on a schema released .NET Marten created with other event settings (#43): the store migrates, it is not
 * refused. What its migration leaves is compared with what Marten's own migration to the same settings leaves, each
 * runtime checking the other's result with its own diff, so the comparison is object by object. Where Marten's
 * migration fails, the JVM's fails over the same SQLSTATE and neither changes the schema.
 *
 * The requirement on a .NET store that shares a schema stays (the same event settings), and its measured consequence
 * is here too: each store's migration replaces the other's form of `mt_quick_append_events`, and the store whose form
 * is gone fails its next append over 42883 until it migrates again. No row is lost on the way.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedDatabaseCheckTests {
    private val file = "interop-shared-database-check"

    /** The shapes whose event settings differ from the JVM store's defaults, and what differs. */
    private val mismatched = linkedMapOf(
        InteropShapes.RICH to "Events.AppendMode = Rich",
        InteropShapes.QUICK to "Events.AppendMode = Quick",
        "no-bigint-events" to "Events.EnableBigIntEvents = false",
        InteropShapes.METADATA to "Events.MetadataConfig.EnableAll()",
        InteropShapes.STRING_STREAMS to "Events.StreamIdentity = AsString",
    )

    private fun schemaOf(shape: String) = InteropShapes.schemaFor(shape, "_shared")
    private fun byMarten(shape: String) = InteropShapes.schemaFor(shape, "_mig_net")
    private fun byJvm(shape: String) = InteropShapes.schemaFor(shape, "_mig_jvm")

    @BeforeAll
    fun createTheDotnetSchemas() {
        DotnetHarness.assumeAvailable()
        DotnetHarness.run("create-schema", InteropShapes.DEFAULT, schemaOf(InteropShapes.DEFAULT))
        for (shape in mismatched.keys) {
            DotnetHarness.run("create-schema", shape, byMarten(shape))
            DotnetHarness.run("create-schema", shape, byJvm(shape))
        }
    }

    private fun sqlStatesOf(failure: Throwable): List<String> =
        generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().mapNotNull { it.sqlState }.toList()

    private fun deltaNames(answer: JsonNode): List<String> =
        answer["deltas"].items().map { it["name"].asString().substringAfter('.') + ": " + it["difference"].asString() }.sorted()

    @Test
    fun a_schema_a_dotnet_store_with_other_event_settings_created_is_migrated_as_marten_migrates_it() {
        for ((shape, setting) in mismatched) {
            // Marten moves its copy to the default settings, and the JVM store its copy
            val marten = runCatching { DotnetHarness.run("apply-schema", InteropShapes.DEFAULT, byMarten(shape)) }
            val store = JvmStoreSchema.storeFor(InteropShapes.DEFAULT, byJvm(shape))
            val before = runCatching { store.storage.assertDatabaseMatchesConfiguration() }.exceptionOrNull()
            assertTrue(before is DatabaseValidationException, "'$shape': the JVM's assert reports the difference, and is not a refusal: $before")
            val jvm = runCatching { store.storage.applyAllConfiguredChangesToDatabase() }

            if (marten.isSuccess) {
                assertTrue(jvm.isSuccess, "'$shape': Marten migrated and the JVM did not: ${jvm.exceptionOrNull()}")
                val planned = deltaNames(marten.getOrThrow()["applied"])
                // each runtime finds the other's result to be what its own default settings ask for
                assertEquals("None", DotnetHarness.run("assert-schema", InteropShapes.DEFAULT, byJvm(shape))["difference"].asString(), "'$shape': Marten on the schema the JVM migrated")
                JvmStoreSchema.storeFor(InteropShapes.DEFAULT, byMarten(shape)).storage.assertDatabaseMatchesConfiguration()
                store.storage.assertDatabaseMatchesConfiguration()
                // and the store with the settings the schema was created with now finds the same differences on both
                val left = deltaNames(DotnetHarness.run("assert-schema", shape, byMarten(shape)))
                assertEquals(left, deltaNames(DotnetHarness.run("assert-schema", shape, byJvm(shape))), "'$shape': what the first store finds changed")
                Results.line(file, "- `$shape` ($setting, Marten ${DotnetHarness.martenVersion}) to the default settings: Marten's migration is `$planned`; " +
                    "the JVM's leaves a schema Marten's default store finds no difference in, and Marten's leaves one the JVM finds none in. " +
                    "The store with the old settings then finds `$left` on both.")
            } else {
                val failure = jvm.exceptionOrNull()
                assertTrue(failure != null, "'$shape': Marten's migration failed and the JVM's did not:\n${marten.exceptionOrNull()?.message?.take(600)}")
                val martenState = Regex("\\b([0-9A-Z]{5}): ").find(marten.exceptionOrNull()!!.message!!.substringAfter("PostgresException"))?.groupValues?.get(1)
                assertTrue(martenState != null && martenState in sqlStatesOf(failure!!), "'$shape': Marten failed over $martenState, the JVM over ${sqlStatesOf(failure!!)}: $failure")
                // neither left the schema half changed: the store that created it still finds it whole
                assertEquals("None", DotnetHarness.run("assert-schema", shape, byMarten(shape))["difference"].asString(), "'$shape': after Marten's failed migration")
                assertEquals("None", DotnetHarness.run("assert-schema", shape, byJvm(shape))["difference"].asString(), "'$shape': after the JVM's failed migration")
                Results.line(file, "- `$shape` ($setting) to the default settings: neither runtime can migrate it. Marten's apply fails over `$martenState` " +
                    "and the JVM's over the same; both leave the schema as it was.")
            }
        }
    }

    /**
     * A metadata setting turned on or off over a schema that has events: Marten migrates one copy and the JVM store
     * the other, the JVM at its first use, as an application would meet it. The function either leaves is the same
     * in the catalog, the rows that were there are untouched in every column, and each runtime reads them in the
     * schema the other migrated and appends after them.
     */
    @Test
    fun a_metadata_setting_turned_on_or_off_is_migrated_over_rows_as_marten_migrates_it() {
        for ((keyed, from, to) in listOf(Triple(false, 0, 4), Triple(false, 15, 0), Triple(false, 5, 10), Triple(true, 0, 15), Triple(true, 15, 2))) {
            migratedOverRows(EventOptionShapes.metadata(keyed, from), EventOptionShapes.metadata(keyed, to), keyed, "_to_$to")
        }
    }

    /**
     * The append mode changed from `Quick` to the default mode and back, and the exclusive lock turned on and off,
     * over a schema that has events (the lead's condition on the migration): the same comparison, object by object
     * and row by row. The mode is in the function's parameters and the lock in its body; both runtimes replace the
     * function and touch nothing else.
     */
    @Test
    fun the_append_mode_or_the_exclusive_lock_changed_is_migrated_over_rows_as_marten_migrates_it() {
        for (keyed in listOf(false, true)) {
            val default = EventOptionShapes.metadata(keyed, 0)
            val quick = EventOptionShapes.append(EventOptionShapes.QUICK, keyed)
            migratedOverRows(quick, default, keyed, "_to_default")
            migratedOverRows(default, quick, keyed, "_to_quick")
        }
        val default = EventOptionShapes.metadata(false, 0)
        val locking = EventOptionShapes.append(EventOptionShapes.EXCLUSIVE_LOCK, false)
        migratedOverRows(default, locking, false, "_to_lock")
        migratedOverRows(locking, default, false, "_to_default")
        // with every metadata setting, where a start's insert under Quick wrote the columns
        migratedOverRows(EventOptionShapes.append(EventOptionShapes.QUICK_METADATA, false), EventOptionShapes.metadata(false, 15), false, "_to_default")
    }

    /** One change of the event settings, from the shape [before] to the shape [after], over a stream of two events. */
    private fun migratedOverRows(before: String, after: String, keyed: Boolean, suffix: String) {
        val function = "select pg_get_function_identity_arguments(p.oid), pg_get_function_result(p.oid), pg_get_functiondef(p.oid) " +
            "from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname = 'mt_quick_append_events'"
        // Every column of the two tables, whatever they are: the row as PostgreSQL writes it.
        val events = "select to_jsonb(e)::text from mt_events e order by seq_id"
        val streams = "select to_jsonb(s)::text from mt_streams s order by id"
        fun steps(step: String) = """{"steps":[$step]}"""

        run {
            val net = InteropShapes.schemaFor(before, suffix + "_net")
            val jvm = InteropShapes.schemaFor(before, suffix + "_jvm")
            val stream = if (keyed) "trip-" + UUID.randomUUID() else UUID.randomUUID().toString()
            val start = steps("""{"op":"start","stream":"$stream","aggregate":"none","correlationId":"corr-before","causationId":"cause-before",""" +
                """"userName":"user-before","headers":{"region":"eu"},"events":[{"kind":"started","rider":"ann","seats":2},{"kind":"leg","km":3}]}""")
            for (schema in listOf(net, jvm)) {
                DotnetHarness.run("create-schema", before, schema)
                assertTrue(DotnetHarness.run("event-calls", before, schema, start)["steps"].items().single()["ok"].asBoolean(), "$before: Marten's start")
            }
            val rowsBefore = listOf(net, jvm).associateWith { rowsIn(it, events) to rowsIn(it, streams) }

            // Marten migrates its copy by an apply; the JVM store meets the other at its first append
            assertEquals(listOf("mt_quick_append_events: Update"), deltaNames(DotnetHarness.run("apply-schema", after, net)["applied"]), "$before to $after")
            val store = JvmStoreSchema.storeFor(after, jvm, TestDataSource())
            store.lightweightSession().use { session ->
                assertEquals(listOf(1L, 2L), fetch(session, keyed, stream).map { it.version() }, "$before to $after: the JVM reads Marten's rows first")
            }
            for (schema in listOf(net, jvm)) {
                assertEquals(rowsBefore.getValue(schema).first, rowsIn(schema, events), "$before to $after: mt_events in $schema, every column")
                assertEquals(rowsBefore.getValue(schema).second, rowsIn(schema, streams), "$before to $after: mt_streams in $schema, every column")
            }

            // the function, as the catalog holds it: one of the name, and the same whichever runtime migrated
            val byMarten = rowsIn(net, function, net).map { row -> row.map { it!!.replace(net, "<schema>").replace(Regex("\\s+"), " ") } }
            val byJvm = rowsIn(jvm, function, jvm).map { row -> row.map { it!!.replace(jvm, "<schema>").replace(Regex("\\s+"), " ") } }
            assertEquals(1, byJvm.size, "$before to $after: one function of the name")
            assertEquals(byMarten, byJvm, "$before to $after: the function's parameters, result and definition")
            assertEquals("None", DotnetHarness.run("assert-schema", after, jvm)["difference"].asString(), "$before to $after: Marten on the JVM's migration")
            JvmStoreSchema.storeFor(after, net).storage.assertDatabaseMatchesConfiguration()

            // each reads and appends in the schema the other migrated
            val martenInJvms = DotnetHarness.run("event-calls", after, jvm, steps(
                """{"op":"read","stream":"$stream","snapshots":[],"log":false},{"op":"append","stream":"$stream","events":[{"kind":"leg","km":5}]}"""))["steps"].items()
            assertEquals(listOf(1L, 2L), martenInJvms[0]["events"].items().map { it["version"].asLong() }, "$before to $after: Marten reads in the JVM's")
            assertTrue(martenInJvms[1]["ok"].asBoolean(), "$before to $after: Marten appends in the JVM's: ${martenInJvms[1]}")
            JvmStoreSchema.storeFor(after, net, TestDataSource()).lightweightSession().use { session ->
                if (keyed) session.events.append(stream, TripLeg(7)) else session.events.append(UUID.fromString(stream), TripLeg(7))
                session.saveChanges()
                assertEquals(listOf(1L, 2L, 3L), fetch(session, keyed, stream).map { it.version() }, "$before to $after: the JVM in Marten's")
            }
            Results.line(file, "- `$before` to `$after` over a stream of two events: Marten's apply and the JVM's first use leave the same " +
                "`mt_quick_append_events` in the catalog (`(${byJvm.single()[0]}) returns ${byJvm.single()[1]}`), every column of the rows that were there " +
                "is unchanged in both, and each runtime reads them and appends in the schema the other migrated.")
        }
    }

    /**
     * Marten's own test of two stores on one schema,
     * `always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created`, run step by
     * step with its own options. It is green, and its last step (the first store's assert) passes while the
     * function is in the second store's form: neither store registers an event type, and a Marten store's migration
     * then leaves the event store out. With one type registered in both, that assert fails over the function, which
     * is what the JVM store's assert always says, since it always holds the event store. The finding is filed
     * upstream as JasperFx/marten#6459.
     */
    @Test
    fun martens_two_store_test_is_green_because_its_stores_register_no_event_type() {
        val schema = "interop_always_create_event_store_objects"
        fun run(input: String) = DotnetHarness.run("two-store-apply", InteropShapes.DEFAULT, schema, input)["steps"].items()
        fun forms(step: JsonNode) = step["function"].items().map { it.asString() }

        // The function's parameters as the catalog prints them: Marten 10.7.0's for a Guid-identified store under the
        // default append mode, with the four metadata settings and with none. A change upstream shows here.
        val head = "stream uuid, stream_type character varying, tenantid character varying, event_ids uuid[], " +
            "event_types character varying[], dotnet_types character varying[], bodies jsonb[], bdatas bytea[], "
        val tail = "timestamps timestamp with time zone[], expected_version bigint"
        val allFour = head + "causation_ids character varying[], correlation_ids character varying[], headers jsonb[], " +
            "user_names character varying[], " + tail
        val none = head + tail
        val formsByStep = listOf(allFour, allFour, none, none, none, none).map(::listOf)

        val asWritten = run("""{"as":"marten-test"}""")
        assertEquals(listOf(true, true, true, true, true, true), asWritten.map { it["ok"].asBoolean() }, asWritten.toString())
        assertEquals(formsByStep, asWritten.map(::forms), "the first store's assert passed over the second store's form")

        val withATypeRegistered = run("""{"as":"marten-test","eventTypes":true}""")
        assertEquals(listOf(true, true, true, true, true, false), withATypeRegistered.map { it["ok"].asBoolean() }, withATypeRegistered.toString())
        assertEquals(formsByStep, withATypeRegistered.map(::forms), "the same forms, and this time the first store's assert reports it")
        val last = withATypeRegistered[5]
        assertEquals("Weasel.Core.Migrations.DatabaseValidationException", last["error"].asString())
        assertTrue(last["message"].asString().contains("mt_quick_append_events"), last.toString())
        val second = none

        Results.line(file, "- Marten's `a_flags_off_store_does_not_drop_what_a_flags_on_store_created`, step by step with its own options: every step " +
            "passes, and the function is `($second)`, the second store's form, when the first store's assert passes. With one event type registered " +
            "in both stores the first store's assert fails: `${last["error"].asString()}` over `mt_quick_append_events` (JasperFx/marten#6459).")
    }

    private fun fetch(session: net.jasperfx.marten.QuerySession, keyed: Boolean, stream: String) =
        if (keyed) session.events.fetchStream(stream) else session.events.fetchStream(UUID.fromString(stream))

    @Test
    fun each_stores_migration_replaces_the_others_form_and_the_other_fails_its_append_until_it_migrates_again() {
        val on = EventOptionShapes.metadata(false, 15)
        val off = EventOptionShapes.metadata(false, 0)
        val schema = InteropShapes.schemaFor(on, "_flip")
        val stream = UUID.randomUUID()
        fun steps(step: String) = """{"steps":[$step]}"""
        fun dotnetAppend(): JsonNode = DotnetHarness.run("event-calls", on, schema,
            steps("""{"op":"append","stream":"$stream","events":[{"kind":"leg","km":3}]}"""))["steps"].items().single()

        // Marten, with every metadata setting on, creates the schema and starts a stream
        DotnetHarness.run("create-schema", on, schema)
        val started = DotnetHarness.run("event-calls", on, schema,
            steps("""{"op":"start","stream":"$stream","aggregate":"none","events":[{"kind":"started","rider":"ann","seats":2}]}"""))["steps"].items().single()
        assertTrue(started["ok"].asBoolean(), started.toString())

        // the JVM store, with every one off, migrates at its first use and appends
        val store = JvmStoreSchema.storeFor(off, schema, TestDataSource())
        store.lightweightSession().use { session ->
            session.events.append(stream, TripLeg(4))
            session.saveChanges()
        }
        store.storage.assertDatabaseMatchesConfiguration()

        // Marten's store finds its form gone: an append without a migration fails on the server
        val refused = dotnetAppend()
        assertFalse(refused["ok"].asBoolean(), refused.toString())
        assertEquals("42883", refused["sqlState"].asString(), refused.toString())
        assertEquals(listOf("mt_quick_append_events: Update"), deltaNames(DotnetHarness.run("assert-schema", on, schema)))

        // Marten migrates back, and now the JVM store's form is gone
        DotnetHarness.run("apply-schema", on, schema)
        assertTrue(dotnetAppend()["ok"].asBoolean())
        val failed = assertThrows(CommandException::class.java) {
            store.lightweightSession().use { session ->
                session.events.append(stream, TripLeg(5))
                session.saveChanges()
            }
        }
        assertTrue("42883" in sqlStatesOf(failed), failed.toString())
        assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }

        // an apply brings the JVM's form back; every event either wrote is still there
        store.storage.applyAllConfiguredChangesToDatabase()
        store.lightweightSession().use { session ->
            session.events.append(stream, TripLeg(6))
            session.saveChanges()
            assertEquals(listOf(1L, 2L, 3L, 4L), session.events.fetchStream(stream).map { it.version() })
        }
        Results.line(file, "- Two stores with different metadata settings on one schema (Marten with all four on, the JVM with none): each one's migration " +
            "replaces the other's `mt_quick_append_events`; the other's next append fails over `42883` (Marten: `${refused["error"].asString()}`; the JVM: " +
            "`CommandException`) and its assert reports the function as the one change; an apply by either restores its own form; no event is lost.")
    }

    @Test
    fun a_dotnet_store_with_the_same_event_settings_passes() {
        val schema = schemaOf(InteropShapes.DEFAULT)
        val store = JvmStoreSchema.storeFor(InteropShapes.DEFAULT, schema)
        store.storage.assertDatabaseMatchesConfiguration()
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("None", DotnetHarness.run("assert-schema", InteropShapes.DEFAULT, schema)["difference"].asString(), "the JVM store's apply left .NET Marten's schema as it was")
        Results.line(file, "- `default`: the JVM store asserts and applies against the .NET store's schema, and changes nothing.")
    }
}
