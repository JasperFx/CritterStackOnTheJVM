package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.compliance.fixture.ComplianceStringIdFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.projections.SingleStreamProjection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- String identity events and aggregates ----

data class StringQuestStarted(val name: String)

data class StringMembersJoined(val day: Int, val location: String, val members: List<String>)

data class StringMembersDeparted(val members: List<String>)

data class StringArrivedAtLocation(val location: String, val day: Int)

data class StringMonsterSlain(val name: String)

data class StringQuestEnded(val name: String)

/** Aggregate keyed by the stream's string key rather than a Guid. */
class StringQuestParty {
    var id: String = ""
    var name: String = ""
    var members: MutableList<String> = ArrayList()
    var location: String? = null
    var monstersSlain: MutableList<String> = ArrayList()
}

/**
 * The same aggregate shape, but self-aggregating, so it can be registered with a plain `snapshot(type, …)` and the
 * store has to derive `String` as the identity type from the document itself.
 */
class SelfAggregatingStringQuest {
    var id: String = ""
    var name: String = ""
    var members: MutableList<String> = ArrayList()

    fun apply(e: StringMembersJoined) { members.addAll(e.members) }

    companion object {
        @JvmStatic
        fun create(e: StringQuestStarted): SelfAggregatingStringQuest = SelfAggregatingStringQuest().also { it.name = e.name }
    }
}

/**
 * A custom single stream projection closed over `String`. C#'s is a projection class with conventional methods; on
 * the JVM a projection class is an explicit `evolve`, the path every language has.
 */
class StringQuestPartyProjection : SingleStreamProjection<StringQuestParty, String, Any>() {
    override fun evolve(snapshot: StringQuestParty?, id: String, event: EventEnvelope<out Any>): StringQuestParty? {
        val data = event.data()
        if (data is StringQuestStarted) return StringQuestParty().also { it.id = event.streamKey()!!; it.name = data.name }
        if (data is StringQuestEnded) return null
        val party = snapshot ?: return null
        when (data) {
            is StringMembersJoined -> {
                party.members.addAll(data.members)
                party.location = data.location
            }
            is StringMembersDeparted -> party.members.removeAll(data.members)
            is StringArrivedAtLocation -> party.location = data.location
            is StringMonsterSlain -> party.monstersSlain.add(data.name)
        }
        return party
    }
}

/**
 * Single stream aggregation against string-keyed streams, through both routes a store offers: an explicit
 * `SingleStreamProjection` over `String` and a self-aggregating type registered as a snapshot.
 * JasperFx.Events.ComplianceTests' `Suites/StringIdentitySingleStreamCompliance.cs` at JasperFx 3.35.0.
 *
 * The assertions all load the persisted document rather than re-folding the stream, so a projection that never wrote
 * anything fails. Deletion is covered too: the projection ending the aggregate has to remove the row, not merely
 * stop updating it.
 */
class StringIdentitySingleStreamCompliance : EventStoreComplianceSuite<ComplianceStringIdFixture>(ComplianceStringIdFixture::class.java) {
    private fun streamKey(): String = "quest-" + UUID.randomUUID()

    @Test
    fun custom_projection_creates_aggregate_on_start_stream() {
        val key = streamKey()

        val session = openSession()
        session.events.startStream(key, StringQuestStarted("Destroy the Ring"))
        session.saveChanges()

        val party = shouldNotBeNull(session.load(StringQuestParty::class.java, key))

        assertEquals(key, party.id)
        assertEquals("Destroy the Ring", party.name)
    }

    @Test
    fun custom_projection_applies_multiple_events() {
        val key = streamKey()

        val session = openSession()
        session.events.startStream(
            key,
            StringQuestStarted("Fellowship"),
            StringMembersJoined(1, "Rivendell", listOf("Aragorn", "Legolas", "Gimli")),
        )
        session.saveChanges()

        val party = shouldNotBeNull(session.load(StringQuestParty::class.java, key))

        assertEquals("Fellowship", party.name)
        assertEquals(listOf("Aragorn", "Legolas", "Gimli"), party.members)
        assertEquals("Rivendell", party.location)
    }

    @Test
    fun custom_projection_updates_on_append() {
        val key = streamKey()

        val session = openSession()
        session.events.startStream(key, StringQuestStarted("Adventure"), StringMembersJoined(1, "Start", listOf("Hero")))
        session.saveChanges()

        session.events.append(key, StringArrivedAtLocation("Dungeon", 2), StringMonsterSlain("Goblin"))
        session.saveChanges()

        val party = shouldNotBeNull(session.load(StringQuestParty::class.java, key))

        assertEquals("Dungeon", party.location)
        assertTrue(party.monstersSlain.contains("Goblin"))
    }

    @Test
    fun custom_projection_should_delete_removes_aggregate() {
        val key = streamKey()

        val session = openSession()
        session.events.startStream(key, StringQuestStarted("Doomed Quest"), StringMembersJoined(1, "Start", listOf("Hero")))
        session.saveChanges()

        session.events.append(key, StringQuestEnded("Doomed Quest"))
        session.saveChanges()

        val party = session.load(StringQuestParty::class.java, key)
        assertNull(party)
    }

    @Test
    fun multiple_string_keyed_streams_projected_independently() {
        val first = streamKey()
        val second = streamKey()

        val session = openSession()
        session.events.startStream(first, StringQuestStarted("Quest 1"), StringMembersJoined(1, "Town A", listOf("Alpha")))
        session.events.startStream(second, StringQuestStarted("Quest 2"), StringMembersJoined(1, "Town B", listOf("Beta", "Gamma")))
        session.saveChanges()

        val partyOne = shouldNotBeNull(session.load(StringQuestParty::class.java, first))
        val partyTwo = shouldNotBeNull(session.load(StringQuestParty::class.java, second))

        assertEquals("Quest 1", partyOne.name)
        assertEquals(listOf("Alpha"), partyOne.members)

        assertEquals("Quest 2", partyTwo.name)
        assertEquals(listOf("Beta", "Gamma"), partyTwo.members)
    }

    @Test
    fun self_aggregating_snapshot_with_string_identity() {
        val key = "snap-" + UUID.randomUUID()

        val session = openSession()
        session.events.startStream(key, StringQuestStarted("Snapshot Quest"), StringMembersJoined(1, "Castle", listOf("Knight")))
        session.saveChanges()

        val quest = shouldNotBeNull(session.load(SelfAggregatingStringQuest::class.java, key))

        assertEquals(key, quest.id)
        assertEquals("Snapshot Quest", quest.name)
        assertEquals(listOf("Knight"), quest.members)
    }
}
