package net.jasperfx.marten.events

import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID
import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.migrations.DatabaseValidationException
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaPatchDifference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource

data class TicketId(val value: UUID)
data class TicketOpened(val title: String)
data class TicketResolved(val resolution: String)

/** Its strong-typed id makes `TicketId` a tag type. */
class TicketSummary {
    var id: TicketId? = null
    var title: String = ""
    var resolution: String? = null

    fun apply(e: TicketOpened) { title = e.title }
    fun apply(e: TicketResolved) { resolution = e.resolution }
}

data class PlainHappened(val id: UUID)
class PlainAggregate {
    var id: UUID = UUID(0L, 0L)
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: PlainHappened) { count++ }
}

data class BootstrapTokenResourceName(val value: String)
data class MomentTagId(val value: LocalDateTime)

/** An aggregate whose id no tag table and no document table can hold. */
class MomentTally {
    var id: MomentTagId? = null
    var count: Int = 0
}

class MomentTallyProjection : SingleStreamProjection<MomentTally, MomentTagId, Any>() {
    override fun evolve(snapshot: MomentTally?, id: MomentTagId, event: EventEnvelope<out Any>): MomentTally = (snapshot ?: MomentTally()).also { it.count++ }
}

/**
 * The tag types of a store and the schema they give it (#51), in `events_tag_schema`.
 *
 * Marten's tests ported here, by their names (Marten 10.7.0, `src/EventSourcingTests`):
 *
 * - `Dcb/auto_discover_tag_types_from_projections.cs`: 7 of 8; the eighth fetches a boundary.
 * - `Dcb/Bug_5649_tag_type_discovery_diagnostics.cs`: the silence of the discovery; the other is about .NET's
 *   ahead-of-time compiler.
 * - `Dcb/Bug_6331_unsupported_tag_value_types_are_refused_at_registration.cs`: 9 of 9, the options object standing
 *   for `EventGraph`.
 * - `Dcb/explicit_tag_type_registration.cs`: what the store's builder adds to JasperFx's registry, whose own tests
 *   hold the rest (`EventRegistryTagTypeTests`, `TagTypeRegistrationTests`).
 * - `Dcb/Bug_6035_dcb_tag_version_sequence.cs`: 6 of 7; the seventh fetches a boundary.
 * - `Dcb/conjoined_tenancy_dcb_tag_tests.cs`: 2 of 3; the third partitions by archived streams, which no store here does.
 * - `Dcb/deleting_tagged_events.cs`: the three about the index on the sequence.
 * - `Bugs/Schema/Bug_4224_long_identifier_names.cs`: the schema, without the partitioning. The three on shortening a
 *   name are weasel's `PostgresqlIdentifierTests`.
 *
 * `Dcb/Bug_6081_v9_tag_tables_upgrade_to_10_defaults.cs` has no twin for the same reason; the upgrade there is here is
 * from a store that knew no tags ([a_store_made_before_tag_types_were_known_migrates]).
 */
class EventTagSchemaTests : OneOffConfigurationsContext("events_tag_schema") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun ticketStore(cleanAll: Boolean = true, tenancy: TenancyStyle = TenancyStyle.SINGLE, configure: (net.jasperfx.marten.EventStoreOptions.Builder) -> Unit = {}) = storeOptions(cleanAll) { options ->
        options.events { it.addEventTypes(listOf(TicketOpened::class.java, TicketResolved::class.java)).tenancyStyle(tenancy); configure(it) }
        options.projections { it.snapshot(TicketSummary::class.java, SnapshotLifecycle.INLINE) }
        if (tenancy == TenancyStyle.CONJOINED) options.allDocumentsAreMultiTenanted()
    }

    private fun tables(): List<String> = store.storage.allObjects().map { it.identifier.name.value }.filter { it.contains("tag") }

    // =========== Marten: auto_discover_tag_types_from_projections.cs

    @Test
    fun tag_type_is_auto_registered_from_single_stream_projection() {
        ticketStore()

        val registration = store.events.registry.findTagType(TicketId::class.java)!!
        assertEquals(TicketId::class.java, registration.tagType())
        assertEquals(TicketSummary::class.java, registration.aggregateType())
        assertEquals("ticket_id", registration.tableSuffix())
    }

    @Test
    fun explicit_registration_takes_precedence_over_auto_discovery() {
        ticketStore { events -> events.registerTagType(TicketId::class.java, "custom_ticket") { it.forAggregate(TicketSummary::class.java) } }

        assertEquals("custom_ticket", store.events.registry.findTagType(TicketId::class.java)!!.tableSuffix())
        assertEquals(1, store.events.registry.tagTypes().size)
    }

    @Test
    fun primitive_identity_types_are_not_auto_registered() {
        storeOptions { options -> options.projections { it.snapshot(PlainAggregate::class.java, SnapshotLifecycle.INLINE) } }

        assertNull(store.events.registry.findTagType(UUID::class.java))
        assertEquals(emptyList<String>(), tables())
    }

    @Test
    fun auto_discovery_is_on_by_default() {
        assertTrue(StoreOptions.builder(dataSource()).build().events.autoDiscoverTagTypes)
    }

    @Test
    fun nothing_is_registered_or_built_when_auto_discovery_is_turned_off() {
        ticketStore { it.autoDiscoverTagTypes(false) }

        assertEquals(emptyList<TagTypeRegistration>(), store.events.registry.tagTypes())
        session.events.startStream(UUID.randomUUID(), TicketOpened("Fix bug"))
        session.saveChanges()

        assertNull(rows.columnType("mt_event_tag_ticket_id", "value"))
        assertNull(rows.columnType("mt_dcb_tag_version", "version"))
        assertFalse(rows.functionDefinition("mt_quick_append_events").contains("tag_ticket"))
    }

    @Test
    fun explicit_registration_still_works_when_auto_discovery_is_turned_off() {
        ticketStore { events -> events.autoDiscoverTagTypes(false).registerTagType(TicketId::class.java, "custom_ticket") { it.forAggregate(TicketSummary::class.java) } }

        assertEquals("custom_ticket", store.events.registry.findTagType(TicketId::class.java)!!.tableSuffix())
    }

    @Test
    fun auto_discovered_tag_type_works_for_querying() {
        ticketStore()
        val ticketId = TicketId(UUID.randomUUID())

        session.events.append(UUID.randomUUID(), session.events.buildEvent(TicketOpened("Fix bug")).withTag(ticketId))
        session.saveChanges()

        assertEquals("Fix bug", (session.events.queryByTags(EventTagQuery().or(ticketId)).single().data() as TicketOpened).title)
    }

    // =========== Marten: Bug_5649_tag_type_discovery_diagnostics.cs and Bug_6331_…_are_refused_at_registration.cs

    private fun warningsWhile(work: () -> Unit): List<String> {
        val logger = java.util.logging.Logger.getLogger(StoreEventRegistry::class.java.name)
        val warnings = ArrayList<String>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) { if (record.level.intValue() >= java.util.logging.Level.WARNING.intValue()) warnings.add(record.message) }
            override fun flush() {}
            override fun close() {}
        }
        logger.addHandler(handler)
        try { work() } finally { logger.removeHandler(handler) }
        return warnings
    }

    @Test
    fun discovery_is_silent_for_a_store_it_has_nothing_to_complain_about() {
        val warnings = warningsWhile {
            storeOptions { options ->
                options.projections { it.snapshot(TicketSummary::class.java, SnapshotLifecycle.INLINE).snapshot(PlainAggregate::class.java, SnapshotLifecycle.INLINE) }
            }
        }

        assertNotNull(store.events.registry.findTagType(TicketId::class.java))
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun discovery_passes_over_an_identity_wrapping_an_unsupported_type() {
        storeOptions { options -> options.projections { it.add(MomentTallyProjection(), ProjectionLifecycle.LIVE) } }

        assertEquals(emptyList<TagTypeRegistration>(), store.events.registry.tagTypes())
    }

    private fun refused(register: (net.jasperfx.marten.EventStoreOptions.Builder) -> Unit): String =
        assertThrows(IllegalArgumentException::class.java) { StoreOptions.builder(dataSource()).events { register(it) } }.message!!

    @Test
    fun register_tag_type_refuses_a_date_time_tag() {
        val message = refused { it.registerTagType(MomentTagId::class.java) }

        assertTrue(message.contains("Unsupported tag value type 'LocalDateTime'"), message)
        assertTrue(message.contains("MomentTagId"), message)
        assertTrue(message.contains("Supported types: String, UUID, Integer, Long, Short, LocalDate"), message)
    }

    @Test
    fun register_tag_type_with_a_table_suffix_refuses_a_date_time_tag() {
        assertTrue(refused { it.registerTagType(MomentTagId::class.java, "moment") }.contains("Unsupported tag value type 'LocalDateTime'"))
    }

    @Test
    fun the_explicit_unwrapper_overload_refuses_an_unsupported_inner_type() {
        assertTrue(
            refused { it.registerTagType(MomentTagId::class.java, LocalDateTime::class.java, { m -> m.value }, "moment") }
                .contains("Unsupported tag value type 'LocalDateTime'"),
        )
    }

    @Test
    fun a_refused_registration_leaves_nothing_registered() {
        val options = StoreOptions.builder(dataSource()).events { events ->
            assertThrows(IllegalArgumentException::class.java) { events.registerTagType(MomentTagId::class.java) }
        }.build()

        assertEquals(0, options.events.tagTypes.size)
    }

    @Test
    fun register_tag_type_accepts_a_date_only_tag() {
        val options = StoreOptions.builder(dataSource()).events { it.registerTagType(DayTagId::class.java) }.build()

        assertEquals(LocalDate::class.java, options.events.tagTypes.single().simpleType())
    }

    @Test
    fun supported_inner_types_still_register() {
        val options = StoreOptions.builder(dataSource()).events {
            it.registerTagType(SeasonCode::class.java).registerTagType(TicketId::class.java)
                .registerTagType(DayTagId::class.java, LocalDate::class.java, { d -> d.value }, "day")
        }.build()

        assertEquals(listOf<Class<*>>(String::class.java, UUID::class.java, LocalDate::class.java), options.events.tagTypes.map { it.simpleType() })
        assertEquals(listOf("season_code", "ticket_id", "day"), options.events.tagTypes.map { it.tableSuffix() })
    }

    // =========== The builder's own refusals

    @Test
    fun a_table_suffix_with_a_colon_is_refused() {
        // `suffix:event type` is the key of a version per event type
        assertTrue(refused { it.registerTagType(TicketId::class.java, "a:b") }.contains("cannot contain a colon"))
    }

    @Test
    fun two_tag_types_with_one_table_suffix_are_refused_when_the_store_is_built() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            storeOptions { options -> options.events { it.registerTagType(TicketId::class.java, "same").registerTagType(SeasonCode::class.java, "same") } }
        }
        assertTrue(e.message!!.contains("would share the table suffix 'same'"), e.message)
    }

    @Test
    fun a_table_suffix_too_long_for_a_table_name_is_refused_when_the_store_is_built() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            storeOptions { options -> options.events { it.registerTagType(TicketId::class.java, "x".repeat(60)) } }
        }
        assertTrue(e.message!!.contains("Register it with another table suffix"), e.message)
    }

    @Test
    fun a_string_stream_identity_tag_on_a_guid_store_is_refused_when_the_store_is_built() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            storeOptions { options -> options.events { events -> events.registerTagType(SeasonCode::class.java) { it.asStreamIdentity() } } }
        }
        assertTrue(e.message!!.contains("SeasonCode"), e.message)
    }

    // =========== Marten: Bug_6035_dcb_tag_version_sequence.cs

    private fun configure(autoCreate: AutoCreate = AutoCreate.ALL, cleanAll: Boolean = true) = storeOptions(cleanAll) { options ->
        options.autoCreate(autoCreate)
        options.events { it.addEventType(MatchNoted::class.java).registerTagType(TeamId::class.java, "sequenced_course") }
    }

    private fun sequences(): Int = store.storage.allObjects().count { it.identifier.name.value == "mt_dcb_tag_version_sequence" }

    private fun appendTagged(tag: Any) = store.lightweightSession().use {
        it.events.append(UUID.randomUUID(), it.events.buildEvent(MatchNoted("one")).withTag(tag))
        it.saveChanges()
    }

    private fun plainVersion(): Long = rows.select("version", "mt_dcb_tag_version", "where position(':' in tag_table) = 0").single()[0] as Long

    /** What a Marten 9 store has: rows counted from 1, and no sequence. */
    private fun becomeAnOlderStore(tag: TeamId, version: Long) {
        configure()
        store.storage.applyAllConfiguredChangesToDatabase()
        appendTagged(tag)
        rows.update("mt_dcb_tag_version", "version = ?", "", version)
        rows.dropSequence("mt_dcb_tag_version_sequence")
    }

    @Test
    fun the_sequence_starts_above_a_counted_row() {
        configure()
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(1_000_000_000_000_000L, rows.sequenceStart("mt_dcb_tag_version_sequence"))
    }

    @Test
    fun a_store_with_no_tag_types_has_no_sequence() {
        storeOptions { options -> options.events { it.addEventType(MatchNoted::class.java) } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(0, sequences())
        assertNull(rows.sequenceStart("mt_dcb_tag_version_sequence"))
    }

    @Test
    fun completely_remove_all_takes_the_sequence() {
        configure()
        store.storage.applyAllConfiguredChangesToDatabase()

        store.advanced.clean.completelyRemoveAll()

        assertNull(rows.sequenceStart("mt_dcb_tag_version_sequence"))
        assertNull(rows.columnType("mt_dcb_tag_version", "version"))
        assertNull(rows.columnType("mt_event_tag_sequenced_course", "value"))
    }

    @Test
    fun the_first_migration_of_an_upgraded_store_only_adds_the_sequence() {
        val course = TeamId(UUID.randomUUID())
        becomeAnOlderStore(course, 7)

        configure(cleanAll = false)
        val migration = store.storage.createMigration()

        assertEquals(SchemaPatchDifference.CREATE, migration.difference)
        assertEquals(
            listOf("mt_dcb_tag_version_sequence"),
            migration.deltas.filter { it.difference != SchemaPatchDifference.NONE }.map { it.schemaObject.identifier.name.value },
        )
        assertThrows(Exception::class.java) { store.storage.assertDatabaseMatchesConfiguration() }

        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(SchemaPatchDifference.NONE, store.storage.createMigration().difference)
        store.storage.assertDatabaseMatchesConfiguration()

        // The row kept its value, because a boundary in flight across the upgrade may have captured it
        assertEquals(7L, plainVersion())
    }

    @ParameterizedTest
    @EnumSource(AutoCreate::class, names = ["ALL", "CREATE_OR_UPDATE", "CREATE_ONLY"])
    fun a_session_on_an_upgraded_store_creates_the_sequence_for_itself(autoCreate: AutoCreate) {
        val course = TeamId(UUID.randomUUID())
        becomeAnOlderStore(course, 7)

        configure(autoCreate, cleanAll = false)
        appendTagged(course)

        assertTrue(plainVersion() >= 1_000_000_000_000_000L)
    }

    @Test
    fun an_upgraded_row_moves_above_its_old_value_and_a_capture_of_it_still_works() {
        val course = TeamId(UUID.randomUUID())
        becomeAnOlderStore(course, 7)
        configure(cleanAll = false)
        store.storage.applyAllConfiguredChangesToDatabase()

        fun decide(session: DocumentSession) = session.events.fetchForWritingByTags<EnrollmentFolds>(EventTagQuery().or(course)).also {
            it.appendOne(session.events.buildEvent(MatchNoted("decided")).withTag(course))
        }

        // Read the old value, then let a second boundary move the row past it
        store.lightweightSession().use { stale ->
            decide(stale)
            store.lightweightSession().use { session ->
                decide(session)
                session.saveChanges()
            }
            assertTrue(plainVersion() >= 1_000_000_000_000_000L)

            assertThrows(DcbConcurrencyException::class.java) { stale.saveChanges() }
        }
    }

    @Test
    fun auto_create_none_reports_the_missing_sequence() {
        val course = TeamId(UUID.randomUUID())
        becomeAnOlderStore(course, 7)

        configure(AutoCreate.NONE, cleanAll = false)

        val e = assertThrows(Exception::class.java) { appendTagged(course) }
        assertTrue(e.stackTraceToString().contains("mt_dcb_tag_version_sequence"), e.stackTraceToString())
    }

    // =========== Marten: conjoined_tenancy_dcb_tag_tests.cs, deleting_tagged_events.cs, Bug_4224_long_identifier_names.cs

    private fun twoTagTypes(tenancy: TenancyStyle, options: StoreOptions.Builder) {
        options.events {
            it.tenancyStyle(tenancy).addEventType(MatchNoted::class.java)
            it.registerTagType(TeamId::class.java, "ledger").registerTagType(SeasonCode::class.java, "auditor")
        }
    }

    @ParameterizedTest
    @EnumSource(TenancyStyle::class, names = ["SINGLE", "CONJOINED"])
    fun every_tag_table_has_an_index_leading_with_seq_id(tenancy: TenancyStyle) {
        storeOptions { twoTagTypes(tenancy, it) }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(listOf("idx_mt_event_tag_ledger_seq_id", "pk_mt_event_tag_ledger"), rows.indexNames("mt_event_tag_ledger"))
        assertEquals(listOf("idx_mt_event_tag_auditor_seq_id", "pk_mt_event_tag_auditor"), rows.indexNames("mt_event_tag_auditor"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun an_existing_tag_table_gains_the_index_by_an_additive_migration() {
        storeOptions { twoTagTypes(TenancyStyle.SINGLE, it) }
        store.storage.applyAllConfiguredChangesToDatabase()
        appendTagged(TeamId(UUID.randomUUID()))
        rows.dropIndex("idx_mt_event_tag_ledger_seq_id")

        val migration = store.storage.createMigration()
        assertEquals(SchemaPatchDifference.UPDATE, migration.difference)
        assertEquals(
            listOf("mt_event_tag_ledger"),
            migration.deltas.filter { it.difference != SchemaPatchDifference.NONE }.map { it.schemaObject.identifier.name.value },
        )

        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(listOf("idx_mt_event_tag_ledger_seq_id", "pk_mt_event_tag_ledger"), rows.indexNames("mt_event_tag_ledger"))
        assertEquals(1L, rows.count("mt_event_tag_ledger"))
    }

    @Test
    fun an_index_built_out_of_band_is_left_alone_by_the_migration() {
        storeOptions { twoTagTypes(TenancyStyle.SINGLE, it) }
        store.storage.applyAllConfiguredChangesToDatabase()
        appendTagged(TeamId(UUID.randomUUID()))
        rows.dropIndex("idx_mt_event_tag_ledger_seq_id")
        rows.createIndex("idx_mt_event_tag_ledger_seq_id", "mt_event_tag_ledger", "seq_id")

        assertEquals(SchemaPatchDifference.NONE, store.storage.createMigration().difference)
    }

    @Test
    fun schema_is_idempotent_with_conjoined_tenancy_and_tag_types() {
        storeOptions { twoTagTypes(TenancyStyle.CONJOINED, it) }
        store.storage.applyAllConfiguredChangesToDatabase()

        separateStore { twoTagTypes(TenancyStyle.CONJOINED, it) }.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun can_create_schema_with_long_tag_type_name() {
        storeOptions { options -> options.events { it.registerTagType(BootstrapTokenResourceName::class.java) } }

        store.storage.ensureEventStorageExists()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // =========== The JVM's own

    /**
     * A store built before the JVM knew tags, whose aggregate has a strong-typed id: the discovery that is on by
     * default adds the tag's table, the versions and a parameter of the append function, and touches no row.
     */
    @ParameterizedTest
    @CsvSource("SINGLE,QUICK_WITH_SERVER_TIMESTAMPS,true", "CONJOINED,QUICK_WITH_SERVER_TIMESTAMPS,false", "SINGLE,QUICK,false", "CONJOINED,QUICK,true")
    fun a_store_made_before_tag_types_were_known_migrates(tenancy: TenancyStyle, mode: EventAppendMode, explicitly: Boolean) {
        ticketStore(tenancy = tenancy) { it.appendMode(mode).autoDiscoverTagTypes(false) }
        store.storage.applyAllConfiguredChangesToDatabase()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, TicketOpened("before"))
        session.saveChanges()
        val events = rows.select("*", "mt_events")
        val streams = rows.select("*", "mt_streams")

        ticketStore(cleanAll = false, tenancy = tenancy) { it.appendMode(mode) }
        // By an apply, or by the first use of the event storage
        if (explicitly) {
            store.storage.applyAllConfiguredChangesToDatabase()
            assertEquals(events.map { it.toString() }, rows.select("*", "mt_events").map { it.toString() })
            assertEquals(streams.map { it.toString() }, rows.select("*", "mt_streams").map { it.toString() })
            store.storage.assertDatabaseMatchesConfiguration()
        }

        val ticket = TicketId(streamId)
        store.lightweightSession().use {
            it.events.append(streamId, it.events.buildEvent(TicketResolved("after")).withTag(ticket))
            it.saveChanges()
            assertEquals(2L, it.events.fetchStreamState(streamId)!!.version())
            assertEquals("after", it.events.queryByTags(EventTagQuery().or(ticket)).map { e -> (e.data() as TicketResolved).resolution }.single())
            assertEquals("before", it.load(TicketSummary::class.java, ticket)!!.title)
        }
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(1L, rows.functionCount("mt_quick_append_events"))
    }

    @Test
    fun the_tag_parameters_of_the_function_are_in_the_order_the_types_were_registered() {
        storeOptions { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING).registerTagType(SeasonCode::class.java, "b_second").registerTagType(TeamId::class.java, "a_first") }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        val definition = rows.functionDefinition("mt_quick_append_events")
        val second = definition.indexOf("tag_b_second_values")
        assertTrue(second in 1 until definition.indexOf("tag_a_first_values"), definition)
    }

    /**
     * The function takes a tag array for each type, and two stores on one schema may have the types in another order
     * (JasperFx/marten#6490). The JVM names the parameters in its call, so a store that does not migrate still writes each
     * tag to its own table; a type the function has no parameter for fails the save, and nothing is written.
     */
    @Test
    fun a_function_with_the_tag_types_in_another_order_never_swaps_two_tags() {
        fun types(vararg tags: Pair<Class<*>, String>, autoCreate: AutoCreate = AutoCreate.ALL) = storeOptions(cleanAll = autoCreate != AutoCreate.NONE) { options ->
            options.autoCreate(autoCreate)
            options.events { events ->
                events.addEventType(MatchNoted::class.java)
                for ((type, suffix) in tags) events.registerTagType(type, suffix)
            }
        }
        val team = TeamId(UUID.randomUUID())
        val student = EnrollmentStudentId(UUID.randomUUID())
        types(TeamId::class.java to "team", EnrollmentStudentId::class.java to "student")
        store.storage.applyAllConfiguredChangesToDatabase()

        types(EnrollmentStudentId::class.java to "student", TeamId::class.java to "team", autoCreate = AutoCreate.NONE)
        assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        store.lightweightSession().use {
            it.events.append(UUID.randomUUID(), it.events.buildEvent(MatchNoted("both")).withTags(listOf(team, student)))
            it.saveChanges()
        }
        assertEquals(listOf(listOf<Any?>(team.value)), rows.select("value", "mt_event_tag_team"))
        assertEquals(listOf(listOf<Any?>(student.value)), rows.select("value", "mt_event_tag_student"))

        types(EnrollmentStudentId::class.java to "student", EnrollmentCourseId::class.java to "course", autoCreate = AutoCreate.NONE)
        store.lightweightSession().use {
            it.events.append(UUID.randomUUID(), it.events.buildEvent(MatchNoted("one unknown")).withTags(listOf(student, EnrollmentCourseId(UUID.randomUUID()))))
            assertEquals("42883", (assertThrows(CommandException::class.java) { it.saveChanges() }.cause as java.sql.SQLException).sqlState)
        }
        assertEquals(1L, rows.count("mt_events"))
    }

    /** A suffix is an identifier wherever it is used: quoted in the tables and in the function, escaped in a key. */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["MixedCase", "select", "it's \"odd\"", "with space", "dollar\$1"])
    fun any_table_suffix_works(suffix: String) {
        storeOptions { options -> options.events { it.registerTagType(TeamId::class.java, suffix) } }
        store.storage.applyAllConfiguredChangesToDatabase()
        val team = TeamId(UUID.randomUUID())
        val other = TeamId(UUID.randomUUID())
        val streamId = UUID.randomUUID()
        store.lightweightSession().use {
            it.events.append(streamId, it.events.buildEvent(MatchNoted("one")).withTags(listOf(team, other)))
            it.saveChanges()
        }

        for (tag in listOf(team, other)) {
            val read = store.querySession().use { it.events.queryByTags(EventTagQuery().or(tag), true) }.single()
            assertEquals(setOf(team, other), read.tags().map { it.value() }.toSet())
        }
        store.storage.assertDatabaseMatchesConfiguration()
        store.advanced.clean.deleteSingleEventStream(streamId)
        assertEquals(0L, rows.count("mt_dcb_tag_version"))
    }
}
