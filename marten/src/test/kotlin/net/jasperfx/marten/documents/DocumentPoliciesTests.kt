package net.jasperfx.marten.documents

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DatabaseSchemaName
import net.jasperfx.marten.DocumentAlias
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentPolicy
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MultiTenanted
import net.jasperfx.marten.SingleTenanted
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.NoDatabase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

internal data class PolicyTarget(val id: UUID = UUID.randomUUID())
internal data class PolicyIssue(val id: UUID = UUID.randomUUID())
internal data class PolicyUser(val id: UUID = UUID.randomUUID())

@MultiTenanted internal class TenantedDoc { @JvmField var id: UUID = UUID.randomUUID() }
@SingleTenanted internal data class SharedLookup(val id: UUID = UUID.randomUUID())
@DocumentAlias("Folks") internal data class AliasedPerson(val id: UUID = UUID.randomUUID())
@DatabaseSchemaName("Archive") internal data class ArchivedThing(val id: UUID = UUID.randomUUID())
@MultiTenanted @SingleTenanted internal data class Undecided(val id: UUID = UUID.randomUUID())
@DocumentAlias("base_alias") @MultiTenanted internal open class AnnotatedBase { val id: UUID = UUID.randomUUID() }
internal class PlainChild : AnnotatedBase()

/** A policy as an object: every type whose simple name starts with `Policy` keeps numeric revisions. */
internal class RevisionsForPolicyTypes : DocumentPolicy {
    override fun apply(mapping: DocumentMapping.Builder<*>) {
        if (mapping.documentType.simpleName.startsWith("Policy")) mapping.useNumericRevisions(true)
    }
}

/**
 * Policies and annotations on a document mapping (#36). No database.
 *
 * The first five tests are ports of Marten's `document_policies`
 * (marten `src/DocumentDbTests/Configuration/document_policies.cs`), under its names, with Marten's own policy:
 * optimistic concurrency for every document (#37). The rest are the JVM's own.
 */
class DocumentPoliciesTests {
    private fun options(configure: (StoreOptions.Builder) -> Unit): StoreOptions =
        StoreOptions.builder(NoDatabase).also(configure).build()

    /** The mapping a store gives [type]: the registered one, or the one made at the type's first use. */
    private fun StoreOptions.mappingFor(type: Class<*>): DocumentMapping<*> =
        documentMappings.firstOrNull { it.documentType == type } ?: mappingForUnregistered(type.asSubclass(Any::class.java))

    private val martens = options {
        it.registerDocumentType(PolicyTarget::class.java)
        it.document(PolicyUser::class.java) { m -> m.useOptimisticConcurrency(false) }
        it.forAllDocuments { m -> m.useOptimisticConcurrency(true) }
    }

    // ---------------------------------------------------------------- Marten's document_policies

    @Test
    fun applies_to_all_document_types_that_are_not_otherwise_configured() {
        assertTrue(martens.mappingFor(PolicyTarget::class.java).useOptimisticConcurrency)
        // never registered: mapped at its first use, by the same policy
        assertTrue(martens.mappingFor(PolicyIssue::class.java).useOptimisticConcurrency)
    }

    @Test
    fun can_be_overridden_by_explicits() {
        assertFalse(martens.mappingFor(PolicyUser::class.java).useOptimisticConcurrency)
    }

    @Test
    fun attribute_can_override_a_policy() {
        val options = options { it.forAllDocuments { m -> m.tenancyStyle(TenancyStyle.SINGLE) } }

        assertEquals(TenancyStyle.CONJOINED, options.mappingFor(TenantedDoc::class.java).tenancyStyle)
    }

    @Test
    fun fluent_interface_overrides_policies() {
        val options = options {
            it.forAllDocuments { m -> m.tenancyStyle(TenancyStyle.SINGLE) }
            it.document(PolicyTarget::class.java) { m -> m.multiTenanted() }
        }

        assertEquals(TenancyStyle.CONJOINED, options.mappingFor(PolicyTarget::class.java).tenancyStyle)
    }

    @Test
    fun fluent_interface_overrides_policies_with_single_tenancy() {
        val options = options {
            it.forAllDocuments { m -> m.tenancyStyle(TenancyStyle.CONJOINED) }
            it.document(PolicyTarget::class.java) { m -> m.singleTenanted() }
        }

        assertEquals(TenancyStyle.SINGLE, options.mappingFor(PolicyTarget::class.java).tenancyStyle)
    }

    // ---------------------------------------------------------------- the order: policies, annotations, the type's own settings

    @Test
    fun the_order_does_not_depend_on_which_was_called_first() {
        // the type's own setting is given before the policy exists, and still wins over it
        val options = options {
            it.document(PolicyTarget::class.java) { m -> m.alias("mine") }
            it.forAllDocuments { m -> m.alias("policy_" + m.documentType.simpleName).multiTenanted() }
        }

        val target = options.mappingFor(PolicyTarget::class.java)
        assertEquals("mine", target.alias)
        assertEquals(TenancyStyle.CONJOINED, target.tenancyStyle, "what the type did not set stays the policy's")
        assertEquals("policy_policyissue", options.mappingFor(PolicyIssue::class.java).alias)
        assertEquals("folks", options.mappingFor(AliasedPerson::class.java).alias, "an annotation wins over the policy")
    }

    @Test
    fun of_two_policies_that_set_the_same_value_the_one_added_first_wins() {
        // Marten puts each new policy in front of the earlier ones (StoreOptions: `_policies.Insert(0, policy)`), so
        // the one added last runs first and the one added first has the last word
        val options = options {
            it.forAllDocuments { m -> m.alias("first") }
            it.forAllDocuments { m -> m.alias("second").useNumericRevisions(true) }
        }

        val mapping = options.mappingFor(PolicyIssue::class.java)
        assertEquals("first", mapping.alias)
        assertTrue(mapping.useNumericRevisions, "what the first policy left alone stays the later one's")
    }

    @Test
    fun a_shorthand_is_a_policy_like_any_other_and_takes_its_place_in_the_order() {
        val firstWins = options {
            it.forAllDocuments { m -> m.useOptimisticConcurrency(false) }
            it.allDocumentsEnforceOptimisticConcurrency()
        }
        assertFalse(firstWins.mappingFor(PolicyIssue::class.java).useOptimisticConcurrency)

        val shorthandFirst = options {
            it.allDocumentsEnforceOptimisticConcurrency()
            it.forAllDocuments { m -> m.useOptimisticConcurrency(false) }
        }
        assertTrue(shorthandFirst.mappingFor(PolicyIssue::class.java).useOptimisticConcurrency)
    }

    @Test
    fun every_document_is_optimistically_concurrent_except_the_ones_with_numeric_revisions() {
        val options = options {
            it.allDocumentsEnforceOptimisticConcurrency()
            it.document(PolicyUser::class.java) { m -> m.useNumericRevisions(true) }
        }

        assertTrue(options.mappingFor(PolicyTarget::class.java).useOptimisticConcurrency)
        val revisioned = options.mappingFor(PolicyUser::class.java)
        assertTrue(revisioned.useNumericRevisions)
        assertFalse(revisioned.useOptimisticConcurrency, "the two share mt_version: the type's own choice wins")
    }

    @Test
    fun a_policy_object_decides_by_the_document_type() {
        val options = options { it.documentPolicy(RevisionsForPolicyTypes()) }

        assertTrue(options.mappingFor(PolicyIssue::class.java).useNumericRevisions)
        assertFalse(options.mappingFor(User::class.java).useNumericRevisions)
        assertEquals(1, options.documentPolicies.size)
    }

    @Test
    fun a_copy_of_the_options_keeps_the_policies_and_applies_them_again() {
        val original = options {
            it.forAllDocuments { m -> m.multiTenanted() }
            it.document(PolicyTarget::class.java) { m -> m.alias("targets") }
            it.registerDocumentType(PolicyIssue::class.java)
        }

        val copy = original.toBuilder().databaseSchemaName("elsewhere").document(PolicyIssue::class.java) { m -> m.singleTenanted() }.build()

        assertEquals(listOf("elsewhere.mt_doc_targets", "elsewhere.mt_doc_policyissue"), copy.documentMappings.map { it.tableName.qualifiedName })
        assertEquals(listOf(TenancyStyle.CONJOINED, TenancyStyle.SINGLE), copy.documentMappings.map { it.tenancyStyle })
        assertEquals(TenancyStyle.CONJOINED, copy.mappingFor(PolicyUser::class.java).tenancyStyle)
        // and the original is as it was
        assertEquals(TenancyStyle.CONJOINED, original.mappingFor(PolicyIssue::class.java).tenancyStyle)
    }

    // ---------------------------------------------------------------- all documents are multi-tenanted

    @Test
    fun all_documents_are_multi_tenanted_except_the_ones_that_say_otherwise() {
        val options = options {
            it.allDocumentsAreMultiTenanted()
            it.document(PolicyUser::class.java) { m -> m.singleTenanted() }
        }

        assertEquals(TenancyStyle.CONJOINED, options.mappingFor(PolicyTarget::class.java).tenancyStyle)
        assertEquals(TenancyStyle.SINGLE, options.mappingFor(SharedLookup::class.java).tenancyStyle, "@SingleTenanted")
        assertEquals(TenancyStyle.SINGLE, options.mappingFor(PolicyUser::class.java).tenancyStyle, "singleTenanted() in the options")
    }

    // ---------------------------------------------------------------- the annotations

    @Test
    fun an_alias_annotation_names_the_table_lower_cased() {
        val mapping = options { }.mappingFor(AliasedPerson::class.java)
        assertEquals("folks", mapping.alias)
        assertEquals("public.mt_doc_folks", mapping.tableName.qualifiedName)
    }

    @Test
    fun a_schema_annotation_moves_the_table_and_the_options_win_over_it() {
        assertEquals("archive.mt_doc_archivedthing", options { }.mappingFor(ArchivedThing::class.java).tableName.qualifiedName)

        val moved = options { it.document(ArchivedThing::class.java) { m -> m.databaseSchemaName("cold") } }
        assertEquals("cold.mt_doc_archivedthing", moved.mappingFor(ArchivedThing::class.java).tableName.qualifiedName)
    }

    @Test
    fun a_tenancy_annotation_sets_the_tenancy_and_both_at_once_are_refused() {
        assertEquals(TenancyStyle.CONJOINED, options { }.mappingFor(TenantedDoc::class.java).tenancyStyle)

        val refused = assertThrows(InvalidDocumentException::class.java) { options { }.mappingFor(Undecided::class.java) }
        assertTrue(refused.message!!.contains("@MultiTenanted and @SingleTenanted"), refused.message)
    }

    @Test
    fun annotations_are_read_from_the_document_class_itself_not_from_a_superclass() {
        val child = options { }.mappingFor(PlainChild::class.java)

        assertEquals("plainchild", child.alias, "two types sharing an alias would share a table")
        assertEquals(TenancyStyle.SINGLE, child.tenancyStyle)
    }
}
