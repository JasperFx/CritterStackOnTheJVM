package net.jasperfx.marten.compliance

import net.jasperfx.documents.PatchExpression
import net.jasperfx.documents.RemoveAction
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.CompliancePatchingFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.CompliancePatchChild
import net.jasperfx.marten.compliance.model.CompliancePatchInner
import net.jasperfx.marten.compliance.model.CompliancePatchTarget
import net.jasperfx.marten.compliance.model.ComplianceShipment
import net.jasperfx.marten.compliance.model.ComplianceWidget
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.util.UUID

/**
 * `PatchExpression<T>` (C#: `IPatchExpression<T>`): every operation, by id, read back through a fresh load
 * (jasperfx#1474).
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/PatchingCompliance.cs`, JasperFx 3.35.0, which was ported
 * from Marten's `PatchingTests.Patching.patching_api`; each fact names its source. Where C# names a member with an
 * expression (`x => x.Inner!.Number`), the JVM names it with a path of the members' names (`"inner.number"`), and a
 * dictionary indexer (`x.NumberByKey["whatever"]`) is the key after the member (`"numberByKey.whatever"`). C#'s
 * `Set(name, …)`, `Delete(name)` and the old name of `Rename`, which take a stored name, are `setByName`,
 * `deleteByName` and `rename`'s first argument.
 *
 * Here are the facts that patch by id and name a list element by its value. The ledger lists the others under
 * `query-where-order`: the facts that patch by a filter (`PatchWhere`), the facts that pick a list element by a
 * predicate, and the two that read their result through a query.
 *
 * Floating-point increments compare within a tolerance. Marten's facts compare `13.6` exactly, which holds on
 * PostgreSQL's numeric arithmetic and not necessarily on a store that adds IEEE doubles.
 */
class PatchingCompliance : DocumentStorageComplianceSuite<CompliancePatchingFixture>(CompliancePatchingFixture::class.java) {
    /** C#'s `stored(memberName)`: the name the store's serializer gives a member. */
    private fun stored(type: Class<*>, member: String): String = shouldNotBeNull(store.serializer.jsonNames(type)[member])

    private fun patch(session: DocumentSession, id: UUID): PatchExpression<CompliancePatchTarget> =
        session.patch(CompliancePatchTarget::class.java, id)

    /** C#'s `patchAsync`: one patch of one target, committed in its own session. */
    private fun patch(id: UUID, configure: (PatchExpression<CompliancePatchTarget>) -> Unit) {
        store.lightweightSession().use { session ->
            configure(patch(session, id))
            session.saveChanges()
        }
    }

    private fun load(id: UUID): CompliancePatchTarget =
        store.querySession().use { query -> shouldNotBeNull(query.load(CompliancePatchTarget::class.java, id)) }

    /** C#'s `exceptFirst`: [values] without the first one equal to [item]. */
    private fun exceptFirst(values: IntArray, item: Int): IntArray {
        val out = ArrayList<Int>()
        var encountered = false
        for (value in values) {
            if (!encountered && value == item) {
                encountered = true
                continue
            }
            out.add(value)
        }
        return out.toIntArray()
    }

    private fun shouldBe(expected: BigDecimal, actual: BigDecimal) =
        assertEquals(0, expected.compareTo(actual), "expected $expected and got $actual")

    // ------------------------------------------------------------ Set

    // Marten and Polecat patching_api.set_an_immediate_property_by_id
    @Test
    fun set_an_immediate_property_by_id() {
        val target = CompliancePatchTarget.random(true)
        target.number = 5
        persist(target)

        patch(target.id) { it.set("number", 10) }

        assertEquals(10, load(target.id).number)
    }

    // Marten and Polecat patching_api.set_a_deep_property_by_id
    @Test
    fun set_a_deep_property_by_id() {
        val target = CompliancePatchTarget.random(true)
        target.inner!!.number = 5
        persist(target)

        patch(target.id) { it.set("inner.number", 10) }

        assertEquals(10, load(target.id).inner!!.number)
    }

    // Polecat patching_api.set_nested_property_by_name_and_parent; Fisher set_and_delete_relative_to_a_parent
    @Test
    fun set_a_nested_property_by_name_and_parent() {
        val target = CompliancePatchTarget.random(true)
        persist(target)

        patch(target.id) { it.setByName(stored(CompliancePatchInner::class.java, "string"), "inner", "nested by name") }

        val loaded = load(target.id)
        assertEquals("nested by name", loaded.inner!!.string)
        assertEquals(target.string, loaded.string)
    }

    // ------------------------------------------------------------ Duplicate

    // Marten patching_api.duplicate_to_new_field; Polecat duplicate_primitive_element_to_new_field
    @Test
    fun duplicate_to_new_field() {
        val target = CompliancePatchTarget.random()
        target.anotherString = null
        persist(target)

        patch(target.id) { it.duplicate("string", "anotherString") }

        assertEquals(target.string, load(target.id).anotherString)
    }

    // Marten patching_api.duplicate_to_multiple_new_fields; Polecat duplicate_primitive_element_to_multiple_fields;
    // Fisher duplicate_copies_the_stored_value_to_every_destination
    @Test
    fun duplicate_to_multiple_new_fields() {
        val target = CompliancePatchTarget.random()
        target.stringField = null
        target.inner = null
        persist(target)

        patch(target.id) { it.duplicate("string", "stringField", "inner.string", "inner.anotherString") }

        val result = load(target.id)
        assertEquals(target.string, result.stringField)
        val inner = shouldNotBeNull(result.inner)
        assertEquals(target.string, inner.string)
        assertEquals(target.string, inner.anotherString)
    }

    // ------------------------------------------------------------ Increment

    // Marten and Polecat patching_api.increment_for_int
    @Test
    fun increment_for_int() {
        val target = CompliancePatchTarget.random()
        target.number = 6
        persist(target)

        patch(target.id) { it.increment("number") }

        assertEquals(7, load(target.id).number)
    }

    // Marten and Polecat patching_api.increment_for_int_with_explicit_increment
    @Test
    fun increment_for_int_with_explicit_increment() {
        val target = CompliancePatchTarget.random()
        target.number = 6
        persist(target)

        patch(target.id) { it.increment("number", 3) }

        assertEquals(9, load(target.id).number)
    }

    // Marten and Polecat patching_api.increment_for_long
    @Test
    fun increment_for_long() {
        val target = CompliancePatchTarget.random()
        target.long = 13
        persist(target)

        patch(target.id) { it.increment("long") }

        assertEquals(14L, load(target.id).long)
    }

    // Marten and Polecat patching_api.increment_for_double
    @Test
    fun increment_for_double() {
        val target = CompliancePatchTarget.random()
        target.double = 11.2
        persist(target)

        patch(target.id) { it.increment("double", 2.4) }

        assertEquals(13.6, load(target.id).double, 0.000001)
    }

    // Marten and Polecat patching_api.increment_for_float; Fisher increment_a_float
    @Test
    fun increment_for_float() {
        val target = CompliancePatchTarget.random()
        target.float = 11.2f
        persist(target)

        patch(target.id) { it.increment("float", 2.4f) }

        assertEquals(13.6f, load(target.id).float, 0.0001f)
    }

    /**
     * Marten's version stores and patches in ONE session, so the patch has to be ordered after the insert it
     * depends on; that ordering is part of what is pinned.
     */
    // Marten and Polecat patching_api.increment_for_decimal
    @Test
    fun increment_for_decimal() {
        val target = CompliancePatchTarget.random()
        target.decimal = BigDecimal("11.2")

        lightweightSession().use { session ->
            session.store(target)
            patch(session, target.id).increment("decimal", BigDecimal("2.4"))
            session.saveChanges()
        }

        shouldBe(BigDecimal("13.6"), load(target.id).decimal)
    }

    /** Every way a dictionary key can be written has to evaluate to the same stored key. */
    // Marten patching_api.increment_for_int_from_dictionary (the DictionaryKeyTestCases theory); Polecat
    // increment_for_int_from_dictionary
    @ParameterizedTest
    @MethodSource("DictionaryKeyShapes")
    fun increment_for_int_from_dictionary(shape: String) {
        val guid = UUID.randomUUID()
        val key = if (shape == "method call") guid.toString() else "whatever"
        val target = CompliancePatchTarget.random()
        target.numberByKey[key] = 6
        persist(target)

        patch(target.id) { it.increment(dictionaryKeyPath(shape, guid)) }

        assertEquals(7, load(target.id).numberByKey[key])
    }

    // Marten patching_api.increment_for_int_from_dictionary_with_guid_key
    @Test
    fun increment_for_int_from_dictionary_with_guid_key() {
        val target = CompliancePatchTarget.random()
        val guidKey = UUID.randomUUID()
        target.numberByGuidKey[guidKey] = 6
        persist(target)

        patch(target.id) { it.increment("numberByGuidKey.$guidKey") }

        assertEquals(7, load(target.id).numberByGuidKey[guidKey])
    }

    // Marten and Polecat patching_api.increment_for_int_with_explicit_increment_from_dictionary
    @Test
    fun increment_for_int_with_explicit_increment_from_dictionary() {
        val target = CompliancePatchTarget.random()
        target.numberByKey["whatever"] = 6
        persist(target)

        patch(target.id) { it.increment("numberByKey.whatever", 3) }

        assertEquals(9, load(target.id).numberByKey["whatever"])
    }

    // Marten and Polecat patching_api.increment_for_long_from_dictionary
    @Test
    fun increment_for_long_from_dictionary() {
        val target = CompliancePatchTarget.random()
        target.longByKey["whatever"] = 13
        persist(target)

        patch(target.id) { it.increment("longByKey.whatever") }

        assertEquals(14L, load(target.id).longByKey["whatever"])
    }

    // Marten and Polecat patching_api.increment_for_double_from_dictionary
    @Test
    fun increment_for_double_from_dictionary() {
        val target = CompliancePatchTarget.random()
        target.doubleByKey["whatever"] = 11.2
        persist(target)

        patch(target.id) { it.increment("doubleByKey.whatever", 2.4) }

        assertEquals(13.6, shouldNotBeNull(load(target.id).doubleByKey["whatever"]), 0.000001)
    }

    // Marten and Polecat patching_api.increment_for_float_from_dictionary
    @Test
    fun increment_for_float_from_dictionary() {
        val target = CompliancePatchTarget.random()
        target.floatByKey["whatever"] = 11.2f
        persist(target)

        patch(target.id) { it.increment("floatByKey.whatever", 2.4f) }

        assertEquals(13.6f, shouldNotBeNull(load(target.id).floatByKey["whatever"]), 0.0001f)
    }

    // Marten and Polecat patching_api.increment_for_decimal_from_dictionary
    @Test
    fun increment_for_decimal_from_dictionary() {
        val target = CompliancePatchTarget.random()
        target.decimalByKey["whatever"] = BigDecimal("11.2")

        lightweightSession().use { session ->
            session.store(target)
            patch(session, target.id).increment("decimalByKey.whatever", BigDecimal("2.4"))
            session.saveChanges()
        }

        shouldBe(BigDecimal("13.6"), shouldNotBeNull(load(target.id).decimalByKey["whatever"]))
    }

    // ------------------------------------------------------------ Append

    // Marten and Polecat patching_api.append_to_a_primitive_array
    @Test
    fun append_to_a_primitive_array() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.append("numberArray", 4) }

        assertArrayEquals(intArrayOf(1, 2, 3, 4), load(target.id).numberArray)
    }

    // Marten and Polecat patching_api.append_if_not_exists_to_a_primitive_array
    @Test
    fun append_if_not_exists_to_a_primitive_array() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.appendIfNotExists("numberArray", 3) }
        assertArrayEquals(intArrayOf(1, 2, 3), load(target.id).numberArray)

        patch(target.id) { it.appendIfNotExists("numberArray", 4) }
        assertArrayEquals(intArrayOf(1, 2, 3, 4), load(target.id).numberArray)
    }

    // Fisher patching_documents.append_to_an_empty_array
    @Test
    fun append_to_an_empty_array() {
        val target = CompliancePatchTarget.random()
        target.words = ArrayList()
        persist(target)

        patch(target.id) { it.append("words", "first") }

        assertEquals(listOf("first"), load(target.id).words)
    }

    // Marten and Polecat patching_api.append_complex_element
    @Test
    fun append_complex_element() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.children.size
        val child = CompliancePatchChild.random()
        persist(target)

        patch(target.id) { it.append("children", child) }

        val loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.children.size)
        assertEquals(child.id, loaded.children.last().id)
    }

    // Marten and Polecat patching_api.append_complex_element_key_value
    @Test
    fun append_complex_element_key_value() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.childrenDictionary.size
        val child = CompliancePatchChild.random()
        persist(target)

        patch(target.id) { it.append("childrenDictionary", "whatever", child) }

        val loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.childrenDictionary.size)
        assertTrue(loaded.childrenDictionary.containsKey("whatever"))
        assertEquals(child.id, loaded.childrenDictionary["whatever"]!!.id)
    }

    // Marten and Polecat patching_api.append_if_not_exists_complex_element
    @Test
    fun append_if_not_exists_complex_element() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.children.size
        val child = CompliancePatchChild.random()
        val child2 = CompliancePatchChild.random()
        persist(target)

        patch(target.id) { it.append("children", child) }
        patch(target.id) { it.appendIfNotExists("children", child) }

        var loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.children.size)
        assertEquals(child.id, loaded.children.last().id)

        patch(target.id) { it.appendIfNotExists("children", child2) }

        loaded = load(target.id)
        assertEquals(initialCount + 2, loaded.children.size)
        assertEquals(child2.id, loaded.children.last().id)
    }

    // Marten and Polecat patching_api.append_if_not_exists_complex_element_key_value
    @Test
    fun append_if_not_exists_complex_element_key_value() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.childrenDictionary.size
        val child = CompliancePatchChild.random()
        val child2 = CompliancePatchChild.random()
        persist(target)

        patch(target.id) { it.append("childrenDictionary", "value1", child) }
        patch(target.id) { it.appendIfNotExists("childrenDictionary", "value1", child) }

        var loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.childrenDictionary.size)
        assertTrue(loaded.childrenDictionary.containsKey("value1"))

        patch(target.id) { it.appendIfNotExists("childrenDictionary", "value2", child2) }

        loaded = load(target.id)
        assertEquals(initialCount + 2, loaded.childrenDictionary.size)
        assertEquals(child2.id, loaded.childrenDictionary["value2"]!!.id)
    }

    // ------------------------------------------------------------ Insert

    /**
     * Marten calls this `insert_first_to_a_primitive_array`, but with no index the element goes to the END on
     * every store; Fisher's name says so (fisher#465).
     */
    // Marten patching_api.insert_first_to_a_primitive_array; Polecat insert_to_a_primitive_array; Fisher
    // insert_with_no_index_appends
    @Test
    fun insert_with_no_index_appends() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.insert("numberArray", 4) }

        assertArrayEquals(intArrayOf(1, 2, 3, 4), load(target.id).numberArray)
    }

    // Marten and Polecat patching_api.insert_if_not_exists_last_to_a_primitive_array
    @Test
    fun insert_if_not_exists_last_to_a_primitive_array() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.insertIfNotExists("numberArray", 1) }
        assertArrayEquals(intArrayOf(1, 2, 3), load(target.id).numberArray)

        patch(target.id) { it.insertIfNotExists("numberArray", 4) }
        assertArrayEquals(intArrayOf(1, 2, 3, 4), load(target.id).numberArray)
    }

    // Marten patching_api.insert_first_to_a_primitive_array_at_a_certain_position; Polecat
    // insert_to_a_primitive_array_at_a_certain_position
    @Test
    fun insert_to_a_primitive_array_at_a_certain_position() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.insert("numberArray", 4, 2) }

        assertArrayEquals(intArrayOf(1, 2, 4, 3), load(target.id).numberArray)
    }

    // Marten patching_api.insert_if_not_exists_first_to_a_primitive_array_at_a_certain_position; Polecat
    // insert_if_not_exists_at_a_certain_position
    @Test
    fun insert_if_not_exists_at_a_certain_position() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.insertIfNotExists("numberArray", 3, 2) }
        assertArrayEquals(intArrayOf(1, 2, 3), load(target.id).numberArray)

        patch(target.id) { it.insertIfNotExists("numberArray", 4, 2) }
        assertArrayEquals(intArrayOf(1, 2, 4, 3), load(target.id).numberArray)
    }

    // Fisher patching_documents.insert_at_the_front_the_middle_and_the_end
    @Test
    fun insert_at_the_front_the_middle_and_the_end() {
        val target = CompliancePatchTarget.random()
        target.words = arrayListOf("dun", "olive")
        persist(target)

        patch(target.id) { it.insert("words", "first", 0) }
        assertEquals(listOf("first", "dun", "olive"), load(target.id).words)

        patch(target.id) { it.insert("words", "middle", 2) }
        assertEquals(listOf("first", "dun", "middle", "olive"), load(target.id).words)

        patch(target.id) { it.insert("words", "last", 4) }
        assertEquals(listOf("first", "dun", "middle", "olive", "last"), load(target.id).words)
    }

    // Fisher patching_documents.insert_past_the_end_appends
    @Test
    fun insert_past_the_end_appends() {
        val target = CompliancePatchTarget.random()
        target.words = arrayListOf("dun", "olive")
        persist(target)

        patch(target.id) { it.insert("words", "way out", 99) }

        assertEquals(listOf("dun", "olive", "way out"), load(target.id).words)
    }

    // Fisher patching_documents.insert_into_an_empty_array
    @Test
    fun insert_into_an_empty_array() {
        val target = CompliancePatchTarget.random()
        target.words = ArrayList()
        persist(target)

        patch(target.id) { it.insert("words", "only", 3) }

        assertEquals(listOf("only"), load(target.id).words)
    }

    // Fisher patching_documents.insert_into_an_absent_member
    @Test
    fun insert_into_an_absent_member() {
        val target = CompliancePatchTarget.random()
        target.words = arrayListOf("dun")
        persist(target)

        patch(target.id) { it.delete("words") }
        patch(target.id) { it.insert("words", "reborn") }

        assertEquals(listOf("reborn"), load(target.id).words)
    }

    // Marten patching_api.insert_first_complex_element; Polecat insert_complex_element
    @Test
    fun insert_complex_element() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.children.size
        val child = CompliancePatchChild.random()
        persist(target)

        patch(target.id) { it.insert("children", child) }

        val loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.children.size)
        assertEquals(child.id, loaded.children.last().id)
    }

    // Marten and Polecat patching_api.insert_if_not_exists_last_complex_element
    @Test
    fun insert_if_not_exists_last_complex_element() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.children.size
        val child = CompliancePatchChild.random()
        val child2 = CompliancePatchChild.random()
        persist(target)

        patch(target.id) { it.insert("children", child) }
        var loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.children.size)
        assertEquals(child.id, loaded.children.last().id)

        patch(target.id) { it.insertIfNotExists("children", child) }
        loaded = load(target.id)
        assertEquals(initialCount + 1, loaded.children.size)
        assertEquals(child.id, loaded.children.last().id)

        patch(target.id) { it.insertIfNotExists("children", child2) }
        loaded = load(target.id)
        assertEquals(initialCount + 2, loaded.children.size)
        assertEquals(child2.id, loaded.children.last().id)
    }

    // ------------------------------------------------------------ Rename

    // Marten and Polecat patching_api.rename_shallow_prop
    @Test
    fun rename_shallow_prop() {
        val target = CompliancePatchTarget.random(true)
        target.string = "Foo"
        target.anotherString = "Bar"
        persist(target)

        patch(target.id) { it.rename(stored(CompliancePatchTarget::class.java, "string"), "anotherString") }

        val loaded = load(target.id)
        assertEquals("Foo", loaded.anotherString)
        assertNull(loaded.string)
    }

    // Marten and Polecat patching_api.rename_deep_prop
    @Test
    fun rename_deep_prop() {
        val target = CompliancePatchTarget.random(true)
        target.inner!!.string = "Foo"
        target.inner!!.anotherString = "Bar"
        persist(target)

        patch(target.id) { it.rename(stored(CompliancePatchInner::class.java, "string"), "inner.anotherString") }

        val loaded = load(target.id)
        assertEquals("Foo", loaded.inner!!.anotherString)
        assertNull(loaded.inner!!.string)
    }

    // ------------------------------------------------------------ Remove

    // Marten and Polecat patching_api.remove_primitive_element
    @Test
    fun remove_primitive_element() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3)
        persist(target)

        patch(target.id) { it.remove("numberArray", 2) }

        val loaded = load(target.id)
        assertEquals(2, loaded.numberArray.size)
        assertArrayEquals(exceptFirst(target.numberArray, 2), loaded.numberArray)
    }

    // Fisher patching_documents.remove_takes_the_first_match_by_default
    @Test
    fun remove_takes_the_first_match_by_default() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 3, 2)
        persist(target)

        patch(target.id) { it.remove("numberArray", 2) }

        assertArrayEquals(intArrayOf(1, 3, 2), load(target.id).numberArray)
    }

    // Marten and Polecat patching_api.remove_repeated_primitive_elements; Fisher remove_all_takes_every_match
    @Test
    fun remove_repeated_primitive_elements() {
        val target = CompliancePatchTarget.random()
        target.numberArray = intArrayOf(1, 2, 1, 3, 1)
        persist(target)

        patch(target.id) { it.remove("numberArray", 1, RemoveAction.REMOVE_ALL) }

        assertArrayEquals(intArrayOf(2, 3), load(target.id).numberArray)
    }

    // Marten and Polecat patching_api.remove_complex_element
    @Test
    fun remove_complex_element() {
        val target = CompliancePatchTarget.random(true)
        val initialCount = target.children.size
        val child = target.children[1]
        persist(target)

        patch(target.id) { it.remove("children", child) }

        val loaded = load(target.id)
        assertEquals(initialCount - 1, loaded.children.size)
        assertFalse(loaded.children.any { it.id == child.id })
    }

    // Marten and Polecat patching_api.remove_complex_element_key; Fisher dictionary_append_and_remove
    @Test
    fun remove_complex_element_key() {
        val target = CompliancePatchTarget.random(true)
        target.childrenDictionary["whatever"] = CompliancePatchChild.random()
        val initialCount = target.childrenDictionary.size
        persist(target)

        patch(target.id) { it.remove("childrenDictionary", "whatever") }

        val loaded = load(target.id)
        assertEquals(initialCount - 1, loaded.childrenDictionary.size)
        assertFalse(loaded.childrenDictionary.containsKey("whatever"))
    }

    // ------------------------------------------------------------ Delete

    // Marten and Polecat patching_api.delete_redundant_property
    @Test
    fun delete_redundant_property() {
        val target = CompliancePatchTarget.random()
        persist(target)

        patch(target.id) { it.deleteByName(stored(CompliancePatchTarget::class.java, "string")) }

        assertNull(load(target.id).string)
    }

    // Marten and Polecat patching_api.delete_redundant_nested_property; Fisher set_and_delete_relative_to_a_parent
    @Test
    fun delete_redundant_nested_property() {
        val target = CompliancePatchTarget.random(true)
        persist(target)

        patch(target.id) { it.deleteByName(stored(CompliancePatchInner::class.java, "string"), "inner") }

        assertNull(load(target.id).inner!!.string)
    }

    // Marten and Polecat patching_api.delete_existing_property
    @Test
    fun delete_existing_property() {
        val target = CompliancePatchTarget.random(true)
        persist(target)

        patch(target.id) { it.delete("inner") }

        assertNull(load(target.id).inner)
    }

    // ------------------------------------------------------------ Composition and the unit of work

    // Marten and Polecat patching_api.able_to_chain_patch_operations; Fisher chained_steps_compose_in_one_statement
    @Test
    fun able_to_chain_patch_operations() {
        val target = CompliancePatchTarget.random(true)
        target.number = 5
        persist(target)

        patch(target.id) { it.set("number", 10).increment("number", 10) }

        assertEquals(20, load(target.id).number)
    }

    // Polecat patching_api.patch_and_load_should_return_updated_result: a patch is not visible until it commits
    @Test
    fun a_patch_is_not_visible_until_it_commits() {
        val target = CompliancePatchTarget.random()
        target.number = 1
        persist(target)

        val session = lightweightSession()
        patch(session, target.id).set("number", 2)

        assertEquals(1, load(target.id).number)

        session.saveChanges()

        assertEquals(2, load(target.id).number)
    }

    /**
     * The version is not in the JSON, so nothing in the JSON mutation moves it: the store has to. Without that an
     * optimistic-concurrency type stops seeing patched writes. Observed through the version member (C#: `IVersioned`).
     */
    // Fisher patching_documents.a_patch_moves_the_version_and_the_timestamp (the version half)
    @Test
    fun a_patch_moves_the_version() {
        val shipment = ComplianceShipment(id = UUID.randomUUID(), supplier = "Acme", status = "one")
        persist(shipment)

        val query = querySession()
        val before = shouldNotBeNull(query.load(ComplianceShipment::class.java, shipment.id)).version

        lightweightSession().use { session ->
            session.patch(ComplianceShipment::class.java, shipment.id).set("status", "two")
            session.saveChanges()
        }

        val after = querySession()
        val loaded = shouldNotBeNull(after.load(ComplianceShipment::class.java, shipment.id))
        assertEquals("two", loaded.status)
        assertNotEquals(before, loaded.version)
    }

    // ------------------------------------------------------------ An empty patch (marten#6361, polecat#1242)

    private fun storeWidget(): ComplianceWidget {
        val widget = ComplianceWidget(id = UUID.randomUUID(), name = "original", weight = 1)
        persist(widget)
        return widget
    }

    private fun loadWidget(id: UUID): ComplianceWidget =
        store.querySession().use { query -> shouldNotBeNull(query.load(ComplianceWidget::class.java, id)) }

    // Marten Bug_6361_an_empty_patch_is_a_no_op.an_empty_patch_by_id_alone; Polecat
    // Bug_1242_an_empty_patch_is_a_no_op.an_empty_patch_by_id_alone_saves_nothing; Fisher an_empty_patch_does_nothing
    @Test
    fun an_empty_patch_by_id_alone_saves_nothing() {
        val widget = storeWidget()

        lightweightSession().use { session ->
            session.patch(ComplianceWidget::class.java, widget.id)
            session.saveChanges()
        }

        val loaded = loadWidget(widget.id)
        assertEquals("original", loaded.name)
        assertEquals(1, loaded.weight)
    }

    // Marten Bug_6361.an_empty_patch_beside_other_work; Polecat
    // Bug_1242.an_empty_patch_beside_other_work_leaves_that_work_to_save
    @Test
    fun an_empty_patch_beside_other_work_leaves_that_work_to_save() {
        val widget = storeWidget()
        val other = ComplianceWidget(id = UUID.randomUUID(), name = "other")

        lightweightSession().use { session ->
            session.patch(ComplianceWidget::class.java, widget.id)
            session.store(other)
            session.patch(ComplianceWidget::class.java, widget.id).set("weight", 5)
            session.patch(ComplianceWidget::class.java, UUID.randomUUID())
            session.saveChanges()
        }

        assertEquals(5, loadWidget(widget.id).weight)
        assertEquals("other", loadWidget(other.id).name)
    }

    /**
     * Marten's version also shrinks the batch page to three operations (`UpdateBatchSize`), which is store
     * configuration; this keeps the interleaving, which is the part every store has to get right.
     */
    // Marten Bug_6361.empty_patches_spanning_more_than_one_page
    @Test
    fun many_empty_patches_interleaved_with_other_work() {
        val widget = storeWidget()
        val others = arrayOfNulls<ComplianceWidget>(4)

        lightweightSession().use { session ->
            for (i in others.indices) {
                session.patch(ComplianceWidget::class.java, widget.id)
                others[i] = ComplianceWidget(id = UUID.randomUUID(), name = "other$i")
                session.store(others[i]!!)
            }

            session.patch(ComplianceWidget::class.java, widget.id).increment("weight")
            session.patch(ComplianceWidget::class.java, widget.id)
            session.saveChanges()
        }

        assertEquals(2, loadWidget(widget.id).weight)
        for (other in others) assertEquals(other!!.name, loadWidget(other.id).name)
    }

    companion object {
        private const val DICTIONARY_KEY = "whatever"

        private class Holder(val key: String)

        /** C#'s `DictionaryKeyShapes`. */
        @JvmStatic
        @Suppress("FunctionName")
        fun DictionaryKeyShapes(): List<String> =
            listOf("string constant", "local variable", "const field", "method call", "member access", "interpolation", "substring")

        /**
         * C#'s `dictionaryKeyExpression`: `x => x.NumberByKey[<key>]` with the key written in each of the seven
         * ways, as the path the JVM names the same entry by.
         */
        private fun dictionaryKeyPath(shape: String, guid: UUID): String {
            val local = "whatever"
            val holder = Holder("whatever")

            return when (shape) {
                "string constant" -> "numberByKey.whatever"
                "local variable" -> "numberByKey.$local"
                "const field" -> "numberByKey.$DICTIONARY_KEY"
                "method call" -> "numberByKey." + guid.toString()
                "member access" -> "numberByKey." + holder.key
                "interpolation" -> "numberByKey.${"what${"ever"}"}"
                "substring" -> "numberByKey." + "whatever_suffix".substring(0, 8)
                else -> throw IllegalArgumentException(shape)
            }
        }
    }
}
