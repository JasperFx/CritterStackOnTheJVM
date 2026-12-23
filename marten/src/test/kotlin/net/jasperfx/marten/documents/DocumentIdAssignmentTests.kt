package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentIdRequiredException
import net.jasperfx.marten.checkExists
import net.jasperfx.marten.load
import net.jasperfx.marten.test.StoreContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

private val NIL = UUID(0L, 0L)

internal class NullableIdDoc(var id: UUID? = null, var text: String = "")
internal class NilIdDoc(var id: UUID = NIL, var text: String = "")
internal data class ReadOnlyIdDoc(val id: UUID? = null, val text: String = "")
internal class PrivateSetterDoc(id: UUID? = null, var text: String = "") {
    var id: UUID? = id
        private set
}
internal class StringIdDoc(var id: String? = null, var text: String = "")
internal data class TicketId(val value: UUID)
internal class Ticket(var id: TicketId? = null, var subject: String = "")
internal class NilTicket(var id: TicketId = TicketId(NIL), var subject: String = "")

/** A wrapping type the store cannot build: its only constructor is not the one taking the wrapped value alone. */
internal class SealedId private constructor(text: String, @Suppress("UNUSED_PARAMETER") checked: Boolean) {
    val value: UUID = UUID.fromString(text)
    companion object { fun parse(text: String) = SealedId(text, true) }
}
internal class NameTag(var id: NameTagId? = null)
internal data class NameTagId(val value: String)

/**
 * The id assignment rule (#36): the store assigns an id only to a settable member holding the empty value, at the
 * call that hands the document over; a read-only member with an empty id fails that call, naming the ways out; and
 * the store never copies a document to give it an id. Only a `UUID`, bare or wrapped, is ever generated.
 */
class DocumentIdAssignmentTests : StoreContext<DocumentCallsFixture>(DocumentCallsFixture::class.java) {
    @Test
    fun a_settable_null_id_is_assigned_at_the_call_not_at_the_save() {
        val document = NullableIdDoc(text = "assigned")

        store.lightweightSession().use { session ->
            session.store(document)
            val assigned = document.id
            assertNotNull(assigned, "assigned by store(), before saveChanges()")
            session.saveChanges()
            assertEquals(assigned, document.id, "and not changed by the save")
        }

        assertEquals("assigned", store.querySession().use { it.load<NullableIdDoc>(document.id!!) }!!.text)
    }

    @Test
    fun a_settable_nil_uuid_is_assigned_and_insert_assigns_as_store_does() {
        val stored = NilIdDoc(text = "stored")
        val inserted = NilIdDoc(text = "inserted")

        store.lightweightSession().use { session ->
            session.store(stored)
            session.insert(inserted)
            assertNotEquals(NIL, stored.id)
            assertNotEquals(NIL, inserted.id)
            assertNotEquals(stored.id, inserted.id)
            session.saveChanges()
        }

        assertTrue(store.querySession().use { it.checkExists<NilIdDoc>(inserted.id) })
    }

    @Test
    fun assigned_ids_sort_in_the_order_they_were_assigned() {
        val documents = (0 until 50).map { NilIdDoc(text = "n$it") }
        store.lightweightSession().use { session -> session.store(documents) }

        val ids = documents.map { it.id }
        // PostgreSQL compares a uuid byte by byte, which is how these compare as unsigned 128-bit numbers
        assertEquals(ids, ids.sortedWith(compareBy<UUID>({ it.mostSignificantBits.toULong() }, { it.leastSignificantBits.toULong() })))
    }

    @Test
    fun an_id_the_caller_set_is_never_replaced() {
        val id = UUID.randomUUID()
        val document = NullableIdDoc(id, "mine")
        store.lightweightSession().use { it.store(document); it.saveChanges() }
        assertEquals(id, document.id)
    }

    @Test
    fun a_read_only_member_with_an_empty_id_fails_the_call_and_names_the_ways_out() {
        store.lightweightSession().use { session ->
            val refused = assertThrows(DocumentIdRequiredException::class.java) { session.store(ReadOnlyIdDoc(text = "val")) }

            val message = refused.message!!
            assertTrue(message.contains(ReadOnlyIdDoc::class.java.name + ".id"), message)
            assertTrue(message.contains("read-only"), message)
            assertTrue(message.contains("set the id before storing"), message)
            assertTrue(message.contains("make the member settable"), message)
            assertTrue(message.contains("never copies"), message)
            assertFalse(session.pendingChanges.hasOutstandingWork(), "nothing was queued")

            assertThrows(DocumentIdRequiredException::class.java) { session.insert(ReadOnlyIdDoc(text = "val")) }
        }
    }

    @Test
    fun a_read_only_member_with_its_id_set_is_stored_as_it_is() {
        val document = ReadOnlyIdDoc(UUID.randomUUID(), "val, set")
        store.lightweightSession().use { it.store(document); it.saveChanges() }
        assertEquals(document, store.querySession().use { it.load<ReadOnlyIdDoc>(document.id!!) })
    }

    @Test
    fun a_var_with_a_private_setter_is_read_only_to_the_store() {
        store.lightweightSession().use { session ->
            assertThrows(DocumentIdRequiredException::class.java) { session.store(PrivateSetterDoc(text = "private set")) }
        }
    }

    @Test
    fun a_string_id_is_never_generated() {
        store.lightweightSession().use { session ->
            val nullId = assertThrows(DocumentIdRequiredException::class.java) { session.store(StringIdDoc(text = "null")) }
            assertTrue(nullId.message!!.contains("only a UUID id is ever generated"), nullId.message)
            assertThrows(DocumentIdRequiredException::class.java) { session.store(StringIdDoc("", "empty")) }
            assertThrows(DocumentIdRequiredException::class.java) { session.store(NameTag()) }

            session.store(StringIdDoc("string-" + UUID.randomUUID(), "set"))
            session.saveChanges()
        }
    }

    @Test
    fun a_strong_typed_id_is_assigned_through_its_constructor() {
        val nullId = Ticket(subject = "null")
        val nilId = NilTicket(subject = "nil")

        store.lightweightSession().use { session ->
            session.store(nullId, nilId)
            assertNotNull(nullId.id)
            assertNotEquals(NIL, nullId.id!!.value)
            assertNotEquals(NIL, nilId.id.value)
            session.saveChanges()
        }

        assertEquals("null", store.querySession().use { it.load<Ticket>(nullId.id!!) }!!.subject)
        assertEquals("nil", store.querySession().use { it.load<NilTicket>(nilId.id) }!!.subject)
    }

    @Test
    fun a_wrapping_type_with_no_constructor_for_the_store_is_refused_with_its_name() {
        class Sealed(var id: SealedId? = null)

        store.lightweightSession().use { session ->
            val refused = assertThrows(DocumentIdRequiredException::class.java) { session.store(Sealed()) }
            assertTrue(refused.message!!.contains(SealedId::class.java.name), refused.message)
            assertTrue(refused.message!!.contains("no constructor taking a UUID"), refused.message)
        }
    }
}
