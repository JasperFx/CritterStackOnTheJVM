package net.jasperfx.marten.compliance

import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.projections.FlatRows
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.flattened.FlatTableProjection
import net.jasperfx.projections.flattened.SchemaNameSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class FlatValuesSet(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0, val memberCount: Int = 0)
class FlatValuesAdded(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0)

/** Maps every column but the key, so its first event makes a row on every store (marten#4255). */
class FlatValuesAccrued(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0, val memberCount: Int = 0)

/** The decrementing mirror of [FlatValuesAccrued]. */
class FlatValuesDrawnDown(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0, val memberCount: Int = 0)
class FlatValuesSubtracted(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0)
class FlatValuesDeleted

/** The flat table projection under compliance: one table keyed by the stream id. */
class ComplianceFlatTableProjection : FlatTableProjection(TABLE_NAME, SchemaNameSource.EVENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        name("ComplianceFlatTable")

        project(FlatValuesSet::class.java) { map ->
            // No explicit column names: deriving the column from the event's member is part of the contract
            map.map("a")
            map.map("b")
            map.map("c")
            map.map("d")
            map.map("memberCount")
            map.setValue("status", "new")
            map.setValue("revision", 1)
        }
        project(FlatValuesAdded::class.java) { map ->
            for (member in listOf("a", "b", "c", "d")) map.incrementBy(member)
            map.increment("revision")
            map.setValue("status", "old")
        }
        project(FlatValuesAccrued::class.java) { map ->
            for (member in listOf("a", "b", "c", "d", "memberCount")) map.incrementBy(member)
            map.increment("revision")
            map.setValue("status", "accrued")
        }
        project(FlatValuesDrawnDown::class.java) { map ->
            for (member in listOf("a", "b", "c", "d", "memberCount")) map.decrementBy(member)
            // mapped because the row needs every column, and not asserted: jasperfx#773's open half
            map.decrement("revision")
            map.setValue("status", "drawn down")
        }
        project(FlatValuesSubtracted::class.java) { map ->
            for (member in listOf("a", "b", "c", "d")) map.decrementBy(member)
            map.decrement("revision")
            map.setValue("status", "old")
        }
        delete(FlatValuesDeleted::class.java)
    }

    companion object {
        const val TABLE_NAME: String = "compliance_flat_values"
    }
}

/**
 * An event projection that writes into a relational table keyed by the stream id, rather than into a document.
 * JasperFx.Events.ComplianceTests' `Suites/FlatTableProjectionCompliance.cs` at JasperFx 3.35.0.
 *
 * `an_async_projection_produces_the_same_row_as_an_inline_one` waits for `daemon-core` and
 * `a_rebuild_empties_the_table_before_replaying_it` for `stream-lifecycle`.
 */
class FlatTableProjectionCompliance :
    EventStoreComplianceSuite<ComplianceFlatTableFixture>(ComplianceFlatTableFixture::class.java) {

    private fun append(streamId: UUID, vararg events: Any) = openSession().let { session ->
        session.events.append(streamId, *events)
        session.saveChanges()
    }

    /** The single row this test appended under, or null when the projection deleted it. */
    private fun row(streamId: UUID): Map<String, Any?>? {
        val mine = FlatRows.all(fixture.schemaName, ComplianceFlatTableProjection.TABLE_NAME).filter { it["id"] == streamId }
        assertTrue(mine.size <= 1, "The flat table holds ${mine.size} rows for one stream")
        return mine.singleOrNull()
    }

    private fun assertInts(row: Map<String, Any?>, vararg expected: Pair<String, Int>) {
        for ((column, value) in expected) assertEquals(value, (row[column] as Number).toInt(), column)
    }

    @Test
    fun the_projected_table_carries_the_mapped_columns() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesSet(1, 2, 3, 4, 5))

        val row = shouldNotBeNull(row(streamId))
        for (column in listOf("id", "a", "b", "c", "d", "member_count", "status", "revision")) {
            assertTrue(column in row.keys, "Expected the flat table to have a '$column' column, but it has: ${row.keys}")
        }
    }

    @Test
    fun mapping_an_event_writes_a_new_row() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesSet(3, 4, 5, 6, 7))

        val row = shouldNotBeNull(row(streamId))
        assertInts(row, "a" to 3, "b" to 4, "c" to 5, "d" to 6, "revision" to 1)
        assertEquals("new", row["status"])
    }

    @Test
    fun column_names_are_derived_from_the_event_members() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesSet(1, 2, 3, 4, 11))

        // A single-word member maps to its lower-cased name, a multi-word member to snake case
        assertInts(shouldNotBeNull(row(streamId)), "a" to 1, "member_count" to 11)
    }

    @Test
    fun a_later_event_updates_the_row_rather_than_inserting_a_second_one() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesSet(1, 2, 3, 4, 5))
        append(streamId, FlatValuesAdded(10, 10, 10, 10))

        val row = shouldNotBeNull(row(streamId))
        assertInts(row, "a" to 11, "b" to 12, "c" to 13, "d" to 14, "revision" to 2)
        assertEquals("old", row["status"])
    }

    @Test
    fun increment_and_decrement_move_the_column_in_both_directions() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesSet(10, 20, 30, 40, 1), FlatValuesAdded(5, 5, 5, 5), FlatValuesSubtracted(2, 2, 2, 2))

        // the revision is set to 1, incremented once and decremented once
        assertInts(shouldNotBeNull(row(streamId)), "a" to 13, "b" to 23, "c" to 33, "d" to 43, "revision" to 1)
    }

    @Test
    fun an_increment_on_a_row_that_does_not_exist_yet_counts_the_creating_event() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesAccrued(3, 4, 5, 6, 7))

        val row = shouldNotBeNull(row(streamId))
        assertInts(row, "a" to 3, "b" to 4, "c" to 5, "d" to 6, "member_count" to 7)
        assertEquals("accrued", row["status"])
        // the creating event counts, so a single increment reads 1 and not 0 (marten#5341)
        assertInts(row, "revision" to 1)
    }

    @Test
    fun a_decrement_on_a_row_that_does_not_exist_yet_goes_negative() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesDrawnDown(3, 4, 5, 6, 7))

        // decremented from an implicit zero (jasperfx#773)
        val row = shouldNotBeNull(row(streamId))
        assertInts(row, "a" to -3, "b" to -4, "c" to -5, "d" to -6, "member_count" to -7)
        assertEquals("drawn down", row["status"])
    }

    @Test
    fun a_delete_event_removes_the_row() {
        val streamId = UUID.randomUUID()
        append(streamId, FlatValuesSet(1, 2, 3, 4, 5))
        shouldNotBeNull(row(streamId))

        append(streamId, FlatValuesDeleted())
        assertNull(row(streamId))
    }
}

/** `FlatTableProjectionCompliance`'s configuration, in the schema `compliance_flat_table`. */
class ComplianceFlatTableFixture : StoreFixture("compliance_flat_table") {
    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.addEventType(FlatValuesSet::class.java).addEventType(FlatValuesAdded::class.java).addEventType(FlatValuesAccrued::class.java)
                .addEventType(FlatValuesDrawnDown::class.java).addEventType(FlatValuesSubtracted::class.java).addEventType(FlatValuesDeleted::class.java)
        }
        options.projections { it.add(ComplianceFlatTableProjection(), ProjectionLifecycle.INLINE) }
    }
}
