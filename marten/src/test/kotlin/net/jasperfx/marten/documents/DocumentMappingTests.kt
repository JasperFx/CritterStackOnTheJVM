package net.jasperfx.marten.documents

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.projections.Identity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- the document shapes of these tests: how a JVM type can hold its id ----

internal data class User(val id: UUID = UUID.randomUUID(), var userName: String = "")
internal class UpperCaseField { @JvmField var Id: UUID = UUID.randomUUID() }
internal class LowerCaseField { @JvmField var id: UUID = UUID.randomUUID() }
internal class UpperCaseProperty { private val key = UUID.randomUUID(); fun getID(): UUID = key }
internal class LowerCaseProperty { private val key = UUID.randomUUID(); fun getId(): UUID = key }
@JvmRecord internal data class RecordDocument(val id: String, val text: String)
internal data class AnnotatedField(@field:Identity val key: UUID = UUID.randomUUID(), val id: Int = 0)
internal class AnnotatedGetter { private val key = "k-1"; @Identity fun documentKey(): String = key }
internal data class NamedMember(val reference: String = "r-1", val text: String = "")
internal open class BaseDocument { val id: UUID = UUID.randomUUID() }
internal class InheritedId : BaseDocument()
internal class Outer { internal data class Inner(val id: UUID = UUID.randomUUID()) }

@JvmRecord internal data class OrderId(val value: UUID)
internal data class Order(val id: OrderId = OrderId(UUID.randomUUID()), var total: Int = 0)
internal class CustomerCode(val code: String) {
    override fun equals(other: Any?): Boolean = other is CustomerCode && other.code == code
    override fun hashCode(): Int = code.hashCode()
}
internal data class Customer(val id: CustomerCode = CustomerCode("c-1"), var name: String = "")

internal data class NoIdentity(val name: String = "")
internal data class NumericId(val id: Long = 1)
internal data class TwoValueId(val id: Pair<UUID, UUID> = UUID.randomUUID() to UUID.randomUUID())
internal data class NullableId(val id: UUID? = null)

/**
 * The default mapping of a document type (#34): alias, schema, table name, the id member and its column, and the
 * table's columns. No database. The tests named as in Marten's `DocumentMappingTests` are ports of it
 * (marten `src/DocumentDbTests/Configuration/DocumentMappingTests.cs`); the others are the JVM's own.
 */
class DocumentMappingTests {
    private fun <T : Any> mappingFor(type: Class<T>, schema: String = "public", configure: (DocumentMapping.Builder<T>) -> Unit = {}): DocumentMapping<T> {
        val options = StoreOptions.builder(NoDatabase).databaseSchemaName(schema).document(type) { configure(it) }.build()
        @Suppress("UNCHECKED_CAST")
        return options.documentMappings.single() as DocumentMapping<T>
    }

    private fun columns(mapping: DocumentMapping<*>): List<String> = DocumentTables.tableFor(mapping).columns.map { it.name + " " + it.type }

    // ---------------------------------------------------------------- alias, schema and table name

    @Test
    fun default_alias_for_a_type_that_is_not_nested() {
        assertEquals("user", mappingFor(User::class.java).alias)
    }

    @Test
    fun default_alias_for_a_type_that_is_nested() {
        assertEquals("outer_inner", mappingFor(Outer.Inner::class.java).alias)
    }

    @Test
    fun default_table_name() {
        assertEquals("public.mt_doc_user", mappingFor(User::class.java).tableName.qualifiedName)
    }

    @Test
    fun default_table_name_on_other_schema() {
        assertEquals("other.mt_doc_user", mappingFor(User::class.java, schema = "other").tableName.qualifiedName)
    }

    @Test
    fun default_table_name_on_overriden_schema() {
        val mapping = mappingFor(User::class.java, schema = "other") { it.databaseSchemaName("Overriden") }
        assertEquals("overriden.mt_doc_user", mapping.tableName.qualifiedName)
        assertEquals("overriden", mapping.databaseSchemaName)
    }

    @Test
    fun override_the_alias() {
        val mapping = mappingFor(User::class.java) { it.alias("users") }
        assertEquals("users", mapping.alias)
        assertEquals("public.mt_doc_users", mapping.tableName.qualifiedName)
    }

    @Test
    fun override_the_alias_converts_alias_to_lowercase() {
        assertEquals("users", mappingFor(User::class.java) { it.alias("Users") }.alias)
    }

    @Test
    fun override_the_alias_converts_table_name_to_lowercase() {
        assertEquals("mt_doc_users", mappingFor(User::class.java) { it.alias("Users") }.tableName.name.value)
    }

    @Test
    fun an_alias_that_cannot_be_a_table_name_is_refused_when_it_is_set() {
        assertThrows(IllegalArgumentException::class.java) { mappingFor(User::class.java) { it.alias("x".repeat(80)) } }
    }

    @Test
    fun an_anonymous_class_cannot_be_a_document() {
        val anonymous = object : Any() { val id: UUID = UUID.randomUUID() }
        assertThrows(InvalidDocumentException::class.java) { DocumentMapping.defaultAlias(anonymous.javaClass) }
    }

    // ---------------------------------------------------------------- the id member

    @Test
    fun pick_up_lower_case_field_id() {
        val mapping = mappingFor(LowerCaseField::class.java)
        assertEquals("id", mapping.idMember)
        assertEquals(UUID::class.java, mapping.idType)
    }

    @Test
    fun pick_up_upper_case_field_id() {
        val document = UpperCaseField()
        val mapping = mappingFor(UpperCaseField::class.java)
        assertEquals("Id", mapping.idMember)
        assertEquals(document.Id, mapping.identity.idOf(document))
    }

    @Test
    fun pick_up_lower_case_property_id() {
        val document = LowerCaseProperty()
        val mapping = mappingFor(LowerCaseProperty::class.java)
        assertEquals("id", mapping.idMember)
        assertEquals(document.getId(), mapping.identity.idOf(document))
    }

    @Test
    fun pick_up_upper_case_property_id() {
        val document = UpperCaseProperty()
        assertEquals(document.getID(), mappingFor(UpperCaseProperty::class.java).identity.idOf(document))
    }

    @Test
    fun a_records_component_is_its_id() {
        val mapping = mappingFor(RecordDocument::class.java)
        assertEquals(String::class.java, mapping.idType)
        assertEquals("r-7", mapping.identity.idOf(RecordDocument("r-7", "text")))
    }

    @Test
    fun an_inherited_member_is_found() {
        val document = InheritedId()
        assertEquals(document.id, mappingFor(InheritedId::class.java).identity.idOf(document))
    }

    @Test
    fun the_identity_annotation_wins_over_a_member_called_id() {
        val document = AnnotatedField()
        val mapping = mappingFor(AnnotatedField::class.java)
        assertEquals("key", mapping.idMember)
        assertEquals(document.key, mapping.identity.idOf(document))
    }

    @Test
    fun the_identity_annotation_on_a_method() {
        val mapping = mappingFor(AnnotatedGetter::class.java)
        assertEquals("documentKey", mapping.idMember)
        assertEquals("k-1", mapping.identity.idOf(AnnotatedGetter()))
    }

    @Test
    fun a_member_named_in_the_mapping_wins_over_everything() {
        val mapping = mappingFor(NamedMember::class.java) { it.identity("reference") }
        assertEquals("reference", mapping.idMember)
        assertEquals("r-1", mapping.identity.idOf(NamedMember()))
        assertThrows(InvalidDocumentException::class.java) { mappingFor(NamedMember::class.java) { it.identity("missing") } }
    }

    @Test
    fun a_strong_typed_id_is_stored_as_the_value_it_wraps() {
        val order = Order()
        val mapping = mappingFor(Order::class.java)
        assertEquals(OrderId::class.java, mapping.idType)
        assertTrue(mapping.identity.isStrongTyped)
        assertSame(order.id, mapping.identity.idOf(order), "the identity map's key is the id as the document holds it")
        assertEquals(order.id.value, mapping.identity.columnValue(order.id))
        assertEquals("id uuid", columns(mapping).first())

        val customers = mappingFor(Customer::class.java)
        assertEquals("c-9", customers.identity.columnValue(CustomerCode("c-9")))
        assertEquals("id varchar", columns(customers).first())
    }

    @Test
    fun an_id_of_another_type_is_refused() {
        val mapping = mappingFor(Order::class.java)
        val refused = assertThrows(IllegalArgumentException::class.java) { mapping.identity.columnValue(UUID.randomUUID()) }
        assertTrue(refused.message!!.contains(OrderId::class.java.name)) { refused.message }
        assertFalse(mappingFor(User::class.java).identity.isStrongTyped)
        assertThrows(IllegalArgumentException::class.java) { mappingFor(User::class.java).identity.columnValue("not a uuid") }
    }

    @Test
    fun a_type_without_an_id_or_with_an_id_the_store_has_no_column_for_is_refused() {
        assertTrue(assertThrows(InvalidDocumentException::class.java) { mappingFor(NoIdentity::class.java) }.message!!.contains("has no id member"))
        assertTrue(assertThrows(InvalidDocumentException::class.java) { mappingFor(NumericId::class.java) }.message!!.contains("numeric ids are not supported yet"))
        assertTrue(assertThrows(InvalidDocumentException::class.java) { mappingFor(TwoValueId::class.java) }.message!!.contains("cannot be an id"))
    }

    @Test
    fun a_null_id_is_refused_when_the_document_is_read() {
        val refused = assertThrows(IllegalArgumentException::class.java) { mappingFor(NullableId::class.java).identity.idOf(NullableId()) }
        assertTrue(refused.message!!.contains("is null")) { refused.message }
    }

    // ---------------------------------------------------------------- the table

    @Test
    fun default_metadata_columns() {
        assertEquals(
            listOf("id uuid", "data jsonb", "mt_last_modified timestamp with time zone", "mt_version uuid", "mt_dotnet_type varchar"),
            columns(mappingFor(User::class.java)))
    }

    @Test
    fun no_tenant_id_column_when_not_conjoined_tenancy() {
        val mapping = mappingFor(User::class.java)
        assertEquals(TenancyStyle.SINGLE, mapping.tenancyStyle)
        assertFalse(DocumentTables.tableFor(mapping).columns.any { it.name == "tenant_id" })
        assertEquals("pkey_mt_doc_user_id", DocumentTables.tableFor(mapping).primaryKeyName)
    }

    @Test
    fun add_the_tenant_id_column_when_it_is_conjoined_tenancy() {
        val table = DocumentTables.tableFor(mappingFor(User::class.java) { it.multiTenanted() })
        assertEquals("tenant_id", table.columns.first().name)
        assertEquals(listOf("tenant_id", "id"), table.primaryKeyColumns, "tenant_id leads the key: Marten's TenantId_Then_Id")
        assertEquals("pkey_mt_doc_user_tenant_id_id", table.primaryKeyName)
        assertTrue(table.indexes.isEmpty(), "the key's leading column serves tenant lookups; Marten adds no index in this ordering")
    }

    @Test
    fun numeric_revisions_replace_the_guid_version_with_a_bigint_after_the_type_column() {
        assertEquals(
            listOf("id varchar", "data jsonb", "mt_last_modified timestamp with time zone", "mt_dotnet_type varchar", "mt_version bigint"),
            columns(mappingFor(RecordDocument::class.java) { it.useNumericRevisions(true) }))
    }

    // ---------------------------------------------------------------- registration

    @Test
    fun configuring_a_type_twice_goes_on_from_the_first_call_and_a_copy_of_the_options_keeps_it() {
        val options = StoreOptions.builder(NoDatabase)
            .registerDocumentType(User::class.java)
            .document(User::class.java) { it.alias("people") }
            .document(User::class.java) { it.useNumericRevisions(true) }
            .registerDocumentType(Order::class.java)
            .build()
        assertEquals(listOf(User::class.java, Order::class.java), options.documentMappings.map { it.documentType })
        val users = options.documentMappings.first()
        assertEquals("people", users.alias)
        assertTrue(users.useNumericRevisions)

        val copy = options.toBuilder().databaseSchemaName("elsewhere").build()
        assertEquals(listOf("elsewhere.mt_doc_people", "elsewhere.mt_doc_order"), copy.documentMappings.map { it.tableName.qualifiedName })
        assertTrue(copy.documentMappings.first().useNumericRevisions)
    }
}
