package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentForeignKey
import net.jasperfx.marten.DocumentIndex
import net.jasperfx.marten.ForeignKey
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MultiTenanted
import net.jasperfx.marten.query
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.CascadeAction
import net.jasperfx.weasel.schema.PostgresqlIdentifier
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID

private val NO_ID = UUID(0L, 0L)

/** Marten's test `User` and `Issue`, cut to what the foreign key tests read. */
internal class FkUser(var id: UUID = UUID.randomUUID(), var firstName: String = "")
internal class FkIssue(var id: UUID = UUID.randomUUID(), var title: String = "", var assigneeId: UUID? = null, var reporterId: UUID? = null)

/** `configuring_foreign_key_fields`: `Issue` with `[ForeignKey(typeof(User))] UserId` and a second member for the registry. */
internal class FkAnnotatedIssue(var id: UUID = UUID.randomUUID(), @ForeignKey(FkUser::class) var userId: UUID? = null, var otherUserId: UUID? = null)

/** `configuring_foreign_key_fields.Employee`: a key to its own type. */
internal class FkEmployee(var id: UUID = UUID.randomUUID(), @ForeignKey(FkEmployee::class) var managerId: UUID? = null)

/** `configuring_foreign_key_fields.Foo`, `FooExtra` and `Bar`. */
internal class Foo(var fooId: UUID = UUID.randomUUID())
internal class FooExtra(var fooId: UUID = UUID.randomUUID())
internal class Bar(var barId: UUID = UUID.randomUUID(), var fooId: UUID? = null)

/** `foreign_keys.Node1`, `Node2` and `Node3`. */
internal class Node1(var id: UUID = UUID.randomUUID(), var link: UUID? = null)
internal class Node2(var id: UUID = UUID.randomUUID(), var link: UUID? = null, var nonStandardId: UUID = NO_ID)
internal class Node3(var id: UUID = UUID.randomUUID(), var link: UUID? = null)

/** `Bug_1416`: `ClassWithIdAsReference` under an alias. */
internal class ClassWithRelatedId(var id: UUID = UUID.randomUUID(), var relatedId: UUID? = null)
internal class RelatedDocument(var id: UUID = UUID.randomUUID())

/** `Bug_1779`: `HierarchyEntity`. */
internal class HierarchyEntity(var id: UUID = UUID.randomUUID(), var name: String = "", var parentId: UUID? = null)

/** `Bug_628`: `TreeNode`. */
internal class TreeNode(var id: UUID = UUID.randomUUID(), var parentId: UUID? = null)

/** `Bug_961`: a target with its own identity member, referenced by a document with an `int` id. */
internal class FkTargetWithCustomId(var someId: Int = 0)
internal class FkDocWithIntReference(var id: Int = 0, var targetId: Int? = null)

/** `Bug_5672`. */
internal class VeryLongReferenceDocument(var id: UUID = UUID.randomUUID())
internal class VeryLongDocumentNameDetails(var id: UUID = UUID.randomUUID(), var veryLongReferenceDocumentId: UUID? = null)
internal class ShortReference(var id: UUID = UUID.randomUUID())
internal class ShortDetails(var id: UUID = UUID.randomUUID(), var shortReferenceId: UUID? = null)

/** `SelfForeignKeyBugs`: `Folder` and `File`. */
internal class FkFolder(var id: UUID = UUID.randomUUID(), var parentId: UUID? = null)
internal class FkFile(var id: UUID = UUID.randomUUID(), var folderId: UUID? = null)

/** `SubClassForeignKeyBugs`: `Person` with `Employee`, `Address` and `Department`, all with `int` ids. */
internal open class FkPerson(var id: Int = 0, var departmentId: Int? = null)
internal class FkPersonEmployee(id: Int = 0, departmentId: Int? = null) : FkPerson(id, departmentId)
internal class FkAddress(var id: Int = 0, var parentId: Int? = null)
internal class FkDepartment(var id: Int = 0)

/** `bug_1338`: a document that points at a table the store does not own. */
internal class ClassWithExternalForeignKey(var id: Int = 0, var foreignId: Int? = null)

/** `Bug_553`. */
internal class DocWithFK(var id: UUID = UUID.randomUUID(), @ForeignKey(FkUser::class) var userId: UUID? = null)

/** The JVM's own. */
internal class FkOrder(var id: UUID = UUID.randomUUID(), var customerId: UUID? = null, var customerName: String? = null, var customerNumber: Int? = null, var shipping: FkShipping = FkShipping())
internal class FkShipping(var carrierId: UUID? = null)
internal class FkCustomer(var id: UUID = UUID.randomUUID(), var name: String = "")
internal class FkNamedCustomer(var id: String = "", var name: String = "")
internal class FkNumberedCustomer(var id: Int = 0)
internal class FkCarrier(var id: UUID = UUID.randomUUID())

@MultiTenanted
internal class FkTenantedParent(var id: UUID = UUID.randomUUID())

@MultiTenanted
internal class FkTenantedChild(var id: UUID = UUID.randomUUID(), @ForeignKey(FkTenantedParent::class) var parentId: UUID? = null)

internal open class FkAnimal(var id: UUID = UUID.randomUUID())
internal class FkDog(id: UUID = UUID.randomUUID()) : FkAnimal(id)
internal class FkLeash(var id: UUID = UUID.randomUUID(), var dogId: UUID? = null)

/**
 * Foreign keys on a document table (#42, `docs/marten/INDEXES.md`): a key to another document type, to the type
 * itself and to a table the store does not own, with the duplicated column and the index that come with it, the
 * order tables are created in, and the order a session writes in.
 *
 * The first parts are Marten's tests by name, each under a comment naming its file. Where Marten's test asserts
 * through a LINQ query the same rows are read by SQL here: the query model is the query nodes'. The rest is the
 * JVM's own: the definition of each shape against what Marten 10.7.0 printed for it, the refusals, and the
 * exception a refused write raises.
 */
class DocumentForeignKeyTests : OneOffConfigurationsContext("documents_foreign_keys") {
    private val schema = "documents_foreign_keys"

    private fun configured(type: Class<*>): Table {
        val name = store.mappingFor(type).tableName.qualifiedName
        return store.storage.allObjects().filterIsInstance<Table>().single { it.identifier.qualifiedName == name }
    }

    private fun existing(type: Class<*>): Table = TestDataSource().connection.use { configured(type).fetchExisting(it)!! }

    private fun key(type: Class<*>): net.jasperfx.weasel.tables.ForeignKey = configured(type).foreignKeys.single()

    private fun ddl(type: Class<*>): List<String> = configured(type).let { table -> table.foreignKeys.map { it.toDDL(table).trim().replace(Regex("\\s*\\n\\s*"), " ") } }

    /** The document tables in the order the store creates them, without the store's own dead letter table. */
    private fun tableOrder(): List<String> =
        store.storage.allObjects().filterIsInstance<Table>().map { it.identifier.name.value }.filter { it.startsWith("mt_doc_") && it != "mt_doc_deadletterevent" }

    private fun sqlState(e: Throwable): String? {
        var at: Throwable? = e
        while (at != null) { if (at is SQLException) return at.sqlState; at = at.cause }
        return null
    }

    private fun count(table: String): Int = TestDataSource().connection.use { c ->
        c.createStatement().use { s ->
            s.executeQuery("select count(*) from $schema.$table").use { rs -> rs.next(); rs.getInt(1) } // sql-gate: SQL written in this test, over this class's schema
        }
    }

    private fun execute(sql: String) = TestDataSource().connection.use { c -> c.createStatement().use { s -> s.execute(sql) } } // sql-gate: SQL written in this test

    private fun save(vararg documents: Any) = store.lightweightSession().use { s -> s.store(*documents); s.saveChanges() }

    private fun refused(work: Runnable): CommandException {
        val e = assertThrows(CommandException::class.java) { work.run() }
        assertEquals("23503", sqlState(e), "a foreign key violation")
        return e
    }

    // ======================================= Marten: DocumentDbTests/ForeignKeys/configuring_foreign_key_fields.cs

    @Test
    fun should_get_foreign_key_from_attribute() {
        storeOptions { it.registerDocumentType(FkAnnotatedIssue::class.java) }
        assertTrue(configured(FkAnnotatedIssue::class.java).foreignKeys.any { it.columnNames[0] == "user_id" })
    }

    @Test
    fun should_get_foreign_key_from_registry() {
        storeOptions { it.document(FkAnnotatedIssue::class.java) { m -> m.foreignKey("otherUserId", FkUser::class.java) } }
        assertTrue(configured(FkAnnotatedIssue::class.java).foreignKeys.any { it.columnNames[0] == "other_user_id" })
    }

    @Test
    fun should_allow_self_reference() {
        storeOptions { it.registerDocumentType(FkEmployee::class.java) }
        assertTrue(configured(FkEmployee::class.java).foreignKeys.any { it.columnNames[0] == "manager_id" })
        assertEquals(store.mappingFor(FkEmployee::class.java).tableName, key(FkEmployee::class.java).linkedTable)
    }

    @Test
    fun should_allow_foreign_key_on_id_field() {
        storeOptions {
            it.document(Foo::class.java) { m -> m.identity("fooId") }
            it.document(FooExtra::class.java) { m -> m.identity("fooId").foreignKey("fooId", Foo::class.java) }
        }
        assertTrue(configured(FooExtra::class.java).foreignKeys.any { it.columnNames[0] == "id" })
    }

    @Test
    fun should_not_include_tenant_id_in_foreign_key_from_tenanted_doc_to_not_tenanted_doc() {
        storeOptions {
            it.document(Foo::class.java) { m -> m.singleTenanted().identity("fooId") }
            it.document(Bar::class.java) { m -> m.multiTenanted().identity("barId").foreignKey("fooId", Foo::class.java) }
        }
        assertFalse("tenant_id" in key(Bar::class.java).columnNames)
    }

    @Test
    fun should_include_tenant_id_in_foreign_key_between_tenanted_docs() {
        storeOptions {
            it.document(Foo::class.java) { m -> m.multiTenanted().identity("fooId") }
            it.document(Bar::class.java) { m -> m.multiTenanted().identity("barId").foreignKey("fooId", Foo::class.java) }
        }
        assertTrue("tenant_id" in key(Bar::class.java).columnNames)
    }

    @Test
    fun should_not_include_tenant_id_between_single_tenanted_docs() {
        storeOptions {
            it.document(Foo::class.java) { m -> m.singleTenanted().identity("fooId") }
            it.document(Bar::class.java) { m -> m.singleTenanted().identity("barId").foreignKey("fooId", Foo::class.java) }
        }
        assertFalse("tenant_id" in key(Bar::class.java).columnNames)
    }

    // ===================================================================== Marten: CoreTests/ForeignKeys/foreign_keys.cs

    /** Marten throws `InvalidOperationException` when the mappings are built; the JVM builds them with the store. */
    @Test
    fun throws_exception_on_cyclic_dependency() {
        val e = assertThrows(InvalidDocumentException::class.java) {
            storeOptions {
                it.document(Node1::class.java) { m -> m.foreignKey("link", Node3::class.java) }
                it.document(Node2::class.java) { m -> m.foreignKey("link", Node1::class.java) }
                it.document(Node3::class.java) { m -> m.foreignKey("link", Node2::class.java) }
            }
        }
        assertTrue(e.message!!.contains("Cyclic", ignoreCase = true), e.message)
        assertTrue(listOf("Node1", "Node2", "Node3").all { it in e.message!! }, e.message)
    }

    @Test
    fun non_standard_id_can_be_a_foreign_key() {
        storeOptions {
            it.document(Node2::class.java) { m ->
                m.identity("nonStandardId").foreignKey("nonStandardId", Node1::class.java) { key -> key.onDelete = CascadeAction.CASCADE }
            }
        }
        val node1 = Node1()
        val node2 = Node2(nonStandardId = node1.id)
        save(node1, node2)

        store.lightweightSession().use { s ->
            assertNotNull(s.load(Node1::class.java, node1.id))
            assertNotNull(s.load(Node2::class.java, node2.nonStandardId))
            s.delete(node1)
            s.saveChanges()
        }
        store.querySession().use { s -> assertNull(s.load(Node2::class.java, node2.nonStandardId)) }
    }

    // ========================================================================= Marten: DocumentDbTests/Bugs/ForeignKeys

    /** `Bug_1416_foreign_key_with_document_alias.use_the_correct_naming`. */
    @Test
    fun use_the_correct_naming() {
        storeOptions {
            it.document(ClassWithRelatedId::class.java) { m -> m.alias("alias_name").foreignKey("relatedId", RelatedDocument::class.java) }
        }
        assertTrue(store.storage.toDatabaseScript().contains("ADD CONSTRAINT mt_doc_alias_name_related_id_fkey"))
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /**
     * `Bug_1779_null_comparison_to_foreign_key_column_not_generating_is_null.half_null_comparison` and
     * `.fully_null_comparison`: Marten asks through LINQ for `ParentId == null` and `!= null`; the query is the query
     * nodes', so the column is read by SQL here.
     */
    @Test
    fun half_null_comparison() {
        storeOptions { it.document(HierarchyEntity::class.java) { m -> m.foreignKey("parentId", HierarchyEntity::class.java) } }
        val parent = HierarchyEntity(name = "Parent")
        val child = HierarchyEntity(name = "Child", parentId = parent.id)
        save(parent, child)

        store.querySession().use { s ->
            assertEquals(listOf("Parent"), s.query(HierarchyEntity::class.java, "where d.parent_id is null").map { it!!.name })
            assertEquals(listOf("Child"), s.query(HierarchyEntity::class.java, "where d.parent_id is not null").map { it!!.name })
        }
    }

    @Test
    fun fully_null_comparison() {
        storeOptions { it.document(HierarchyEntity::class.java) { m -> m.foreignKey("parentId", HierarchyEntity::class.java) } }
        save(HierarchyEntity(name = "One"), HierarchyEntity(name = "Two"))

        store.querySession().use { s ->
            assertEquals(2, s.query(HierarchyEntity::class.java, "where d.parent_id is null").size)
            assertEquals(0, s.query(HierarchyEntity::class.java, "where d.parent_id is not null").size)
        }
    }

    /** `Bug_274_cyclic_dependency_found_Tests.save`: two keys to one type are no ring. */
    @Test
    fun save() {
        storeOptions {
            it.document(FkIssue::class.java) { m -> m.foreignKey("assigneeId", FkUser::class.java).foreignKey("reporterId", FkUser::class.java) }
        }
        save(FkIssue())
        assertEquals(1, count("mt_doc_fkissue"))
        assertEquals(listOf("mt_doc_fkissue_assignee_id_fkey", "mt_doc_fkissue_reporter_id_fkey"), existing(FkIssue::class.java).foreignKeys.map { it.name.value }.sorted())
    }

    /** `Bug_5672_custom_foreign_key_name_under_conjoined_tenancy.a_custom_name_survives_the_tenant_id_reordering`. */
    @Test
    fun a_custom_name_survives_the_tenant_id_reordering() {
        storeOptions {
            it.allDocumentsAreMultiTenanted()
            it.document(VeryLongDocumentNameDetails::class.java) { m ->
                m.foreignKey("veryLongReferenceDocumentId", VeryLongReferenceDocument::class.java) { key -> key.named("mt_doc_details_reference_id_fkey") }
            }
        }
        val fk = key(VeryLongDocumentNameDetails::class.java)
        assertEquals("mt_doc_details_reference_id_fkey", fk.name.value)
        assertEquals("tenant_id", fk.columnNames[0])
        assertEquals("tenant_id", fk.linkedNames[0])
    }

    @Test
    fun the_schema_applies_at_the_real_identifier_limit_with_a_custom_name() {
        storeOptions {
            it.nameDataLength(64).allDocumentsAreMultiTenanted()
            it.document(VeryLongDocumentNameDetails::class.java) { m ->
                m.foreignKey("veryLongReferenceDocumentId", VeryLongReferenceDocument::class.java) { key -> key.named("mt_doc_details_reference_id_fkey") }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_schema_applies_at_the_real_identifier_limit_with_the_generated_name() {
        storeOptions {
            it.nameDataLength(64).allDocumentsAreMultiTenanted()
            it.document(VeryLongDocumentNameDetails::class.java) { m -> m.foreignKey("veryLongReferenceDocumentId", VeryLongReferenceDocument::class.java) }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_generated_name_is_still_regenerated_with_tenant_id_first() {
        storeOptions {
            it.allDocumentsAreMultiTenanted()
            it.document(ShortDetails::class.java) { m -> m.foreignKey("shortReferenceId", ShortReference::class.java) }
        }
        val fk = key(ShortDetails::class.java)
        assertEquals("mt_doc_shortdetails_tenant_id_short_reference_id_fkey", fk.name.value)
        assertEquals("tenant_id", fk.columnNames[0])
    }

    @Test
    fun a_generated_name_over_the_identifier_limit_is_shortened_rather_than_refused() {
        storeOptions {
            it.allDocumentsAreMultiTenanted()
            it.document(VeryLongDocumentNameDetails::class.java) { m -> m.foreignKey("veryLongReferenceDocumentId", VeryLongReferenceDocument::class.java) }
        }
        val fk = key(VeryLongDocumentNameDetails::class.java)
        assertTrue(fk.name.value.length <= 63)
        assertEquals(PostgresqlIdentifier.shorten("mt_doc_verylongdocumentnamedetails_tenant_id_very_long_reference_document_id_fkey"), fk.name.value)
    }

    @Test
    fun single_tenancy_is_untouched() {
        storeOptions {
            it.document(ShortDetails::class.java) { m -> m.foreignKey("shortReferenceId", ShortReference::class.java) { key -> key.named("my_own_name_fkey") } }
        }
        val fk = key(ShortDetails::class.java)
        assertEquals("my_own_name_fkey", fk.name.value)
        assertEquals(listOf("short_reference_id"), fk.columnNames)
    }

    /** `Bug_628_fk_from_doc_to_itself.can_reference_itself_as_an_fk`. */
    @Test
    fun can_reference_itself_as_an_fk() {
        storeOptions { it.document(TreeNode::class.java) { m -> m.foreignKey("parentId", TreeNode::class.java) } }
        val root = TreeNode()
        val child = TreeNode(parentId = root.id)
        save(root, child)
        assertEquals(2, count("mt_doc_treenode"))
    }

    /** `Bug_961_custom_identity_field_with_fk.can_build_the_fk_correctly`. */
    @Test
    fun can_build_the_fk_correctly() {
        storeOptions {
            it.document(FkTargetWithCustomId::class.java) { m -> m.identity("someId") }
            it.document(FkDocWithIntReference::class.java) { m -> m.foreignKey("targetId", FkTargetWithCustomId::class.java) }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(listOf("ALTER TABLE documents_foreign_keys.mt_doc_fkdocwithintreference ADD CONSTRAINT mt_doc_fkdocwithintreference_target_id_fkey FOREIGN KEY(target_id) " +
            "REFERENCES documents_foreign_keys.mt_doc_fktargetwithcustomid(id);"), ddl(FkDocWithIntReference::class.java))
        save(FkTargetWithCustomId(someId = 7), FkDocWithIntReference(id = 1, targetId = 7))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // ================================================================ Marten: DocumentDbTests/Bugs/SelfForeignKeyBugs.cs

    /** A folder is stored before its children and a file after its folder, in the order the application stored them. */
    @Test
    fun unitofwork_sort_doesnt_break_self_foreign_keys() {
        storeOptions {
            it.document(FkFolder::class.java) { m -> m.foreignKey("parentId", FkFolder::class.java) }
            it.document(FkFile::class.java) { m -> m.foreignKey("folderId", FkFolder::class.java) }
        }
        store.lightweightSession().use { s ->
            for (i in 0 until 30) {
                val root = FkFolder()
                s.store(root)
                for (j in 0 until 5) {
                    val child = FkFolder(parentId = root.id)
                    s.store(child)
                    for (k in 0 until 5) s.store(FkFile(folderId = child.id))
                }
            }
            s.saveChanges()
        }
        assertEquals(30 + 150, count("mt_doc_fkfolder"))
        assertEquals(750, count("mt_doc_fkfile"))
    }

    // ============================================================ Marten: DocumentDbTests/Bugs/SubClassForeignKeyBugs.cs

    private fun subClassStore() = storeOptions {
        it.document(FkPerson::class.java) { m -> m.addSubClass(FkPersonEmployee::class.java).foreignKey("departmentId", FkDepartment::class.java) }
        it.document(FkAddress::class.java) { m -> m.foreignKey("parentId", FkPerson::class.java) }
    }

    @Test
    fun ForeignKeyEntitiesToSubClassesShouldBeInsertedFirst() {
        subClassStore()
        save(FkDepartment(id = 37))
        store.lightweightSession().use { s ->
            // the employee is written before the address that points at it
            s.store(FkPersonEmployee(id = 222, departmentId = 37))
            s.store(FkAddress(id = 42, parentId = 222))
            s.saveChanges()
        }
        assertEquals(1, count("mt_doc_fkaddress"))
    }

    @Test
    fun ForeignKeysOnSubClassesShouldInsertedFirst() {
        subClassStore()
        store.lightweightSession().use { s ->
            s.store(FkDepartment(id = 1))
            s.store(FkPersonEmployee(id = 2, departmentId = 1))
            s.saveChanges()
        }
        assertEquals(1, count("mt_doc_fkperson"))
    }

    // ===== Marten: DocumentDbTests/Bugs/bug_1338_Validate_Null_ForeignKeyDefinition_ReferenceDocumenType.cs

    private fun externalStore() {
        execute("create schema if not exists other")
        execute("create table if not exists other.external_table (id integer constraint pkey_external_table_id primary key)")
        storeOptions { it.document(ClassWithExternalForeignKey::class.java) { m -> m.foreignKey("foreignId", "other", "external_table", "id") } }
    }

    /** Marten enumerates `AllActiveFeatures`; here the store's objects are listed, which orders the features. */
    @Test
    fun StorageFeatures_AllActiveFeatures_Should_Not_Throw_With_ExternalForeignKeyDefinitions() {
        externalStore()
        assertEquals(listOf("mt_doc_classwithexternalforeignkey"), tableOrder())
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Marten asks its unit of work for the type's dependencies; here a save of two types asks for them. */
    @Test
    fun UnitOfWork_GetTypeDependencies_Should_Not_Throw_With_ExternalForeignKeyDefinitions() {
        externalStore()
        execute("insert into other.external_table (id) values (1) on conflict do nothing")
        save(ClassWithExternalForeignKey(id = 1, foreignId = 1), FkUser())
        assertEquals(1, count("mt_doc_classwithexternalforeignkey"))
    }

    // ============================ Marten: DocumentDbTests/Bugs/Querying/Bug_553_ForeignKey_attribute_is_not_creating_an_index.cs

    @Test
    fun should_create_an_index_for_the_fk() {
        storeOptions { it.registerDocumentType(DocWithFK::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertTrue(existing(DocWithFK::class.java).hasIndex("mt_doc_docwithfk_idx_user_id"))
    }

    // =============================== Marten: DocumentDbTests/Bugs/Bug_1872_concurrent_creation_of_document_mappings.cs

    /** Twenty threads ask for the storage of a type with a key, of the type it references and of a third, all at once. */
    @Test
    fun try_to_make_it_crash() {
        storeOptions { it.document(FkIssue::class.java) { m -> m.foreignKey("assigneeId", FkUser::class.java) } }
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val start = java.util.concurrent.CountDownLatch(1)
        val threads = (1..20).map {
            Thread.ofVirtual().unstarted {
                try {
                    start.await()
                    store.mappingFor(FkIssue::class.java)
                    store.mappingFor(FkUser::class.java)
                    store.mappingFor(FkCarrier::class.java)
                } catch (e: Throwable) {
                    failures.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(emptyList<Throwable>(), failures.toList())
        assertEquals(listOf("mt_doc_fkuser", "mt_doc_fkissue"), tableOrder().filter { it != "mt_doc_fkcarrier" })
    }

    // =========================================================================================== the JVM's own

    /** Each shape against what Marten 10.7.0 printed for it (the probe of `docs/marten/INDEXES.md`), with the JVM's table names. */
    @Test
    fun the_definition_of_each_kind_of_key_is_martens() {
        storeOptions {
            it.document(FkOrder::class.java) { m ->
                m.foreignKey("customerId", FkCustomer::class.java)
                    .foreignKey("customerName", FkNamedCustomer::class.java)
                    .foreignKey("customerNumber", FkNumberedCustomer::class.java)
                    .foreignKey("shipping.carrierId", FkCarrier::class.java)
            }
        }
        val table = configured(FkOrder::class.java)
        assertEquals(listOf("customer_id uuid NULL", "customer_name varchar NULL", "customer_number integer NULL", "shippingcarrier_id uuid NULL"),
            listOf("customer_id", "customer_name", "customer_number", "shippingcarrier_id").map { table.columnFor(it)!!.toDeclaration().trim() })
        assertEquals(listOf(
            "ALTER TABLE documents_foreign_keys.mt_doc_fkorder ADD CONSTRAINT mt_doc_fkorder_customer_id_fkey FOREIGN KEY(customer_id) REFERENCES documents_foreign_keys.mt_doc_fkcustomer(id);",
            "ALTER TABLE documents_foreign_keys.mt_doc_fkorder ADD CONSTRAINT mt_doc_fkorder_customer_name_fkey FOREIGN KEY(customer_name) REFERENCES documents_foreign_keys.mt_doc_fknamedcustomer(id);",
            "ALTER TABLE documents_foreign_keys.mt_doc_fkorder ADD CONSTRAINT mt_doc_fkorder_customer_number_fkey FOREIGN KEY(customer_number) REFERENCES documents_foreign_keys.mt_doc_fknumberedcustomer(id);",
            "ALTER TABLE documents_foreign_keys.mt_doc_fkorder ADD CONSTRAINT mt_doc_fkorder_shippingcarrier_id_fkey FOREIGN KEY(shippingcarrier_id) REFERENCES documents_foreign_keys.mt_doc_fkcarrier(id);",
        ), ddl(FkOrder::class.java))
        assertEquals(listOf("mt_doc_fkorder_idx_customer_id", "mt_doc_fkorder_idx_customer_name", "mt_doc_fkorder_idx_customer_number", "mt_doc_fkorder_idx_shippingcarrier_id"),
            table.indexes.map { it.name.value })
        assertTrue(table.foreignKeys.all { it is DocumentForeignKey })
        assertEquals(FkCustomer::class.java, (table.foreignKeys[0] as DocumentForeignKey).referenceDocumentType)

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(4, existing(FkOrder::class.java).foreignKeys.size)
    }

    @Test
    fun the_cascade_actions_the_name_and_the_index_are_set_through_the_callbacks() {
        storeOptions {
            it.document(FkOrder::class.java) { m ->
                m.foreignKey("customerId", FkCustomer::class.java,
                    { key -> key.onDelete = CascadeAction.CASCADE; key.onUpdate = CascadeAction.SET_NULL; key.named("my_fk") },
                    { index -> index.method = IndexMethod.HASH })
            }
        }
        assertEquals(listOf("ALTER TABLE documents_foreign_keys.mt_doc_fkorder ADD CONSTRAINT my_fk FOREIGN KEY(customer_id) REFERENCES documents_foreign_keys.mt_doc_fkcustomer(id)ON DELETE CASCADE ON UPDATE SET NULL ;"),
            ddl(FkOrder::class.java))
        assertEquals(IndexMethod.HASH, (configured(FkOrder::class.java).indexFor("mt_doc_fkorder_idx_customer_id") as DocumentIndex).method)
        assertFalse((key(FkOrder::class.java) as DocumentForeignKey).hasGeneratedName)

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        val customer = FkCustomer()
        save(customer, FkOrder(customerId = customer.id))
        store.lightweightSession().use { s -> s.delete(customer); s.saveChanges() }
        assertEquals(0, count("mt_doc_fkorder"), "the delete cascades")
    }

    @Test
    fun a_key_between_two_conjoined_types_leads_with_tenant_id_and_keeps_the_tenants_apart() {
        storeOptions { it.registerDocumentType(FkTenantedChild::class.java) }
        assertEquals(listOf("ALTER TABLE documents_foreign_keys.mt_doc_fktenantedchild ADD CONSTRAINT mt_doc_fktenantedchild_tenant_id_parent_id_fkey FOREIGN KEY(tenant_id, parent_id) " +
            "REFERENCES documents_foreign_keys.mt_doc_fktenantedparent(tenant_id, id);"), ddl(FkTenantedChild::class.java))
        assertEquals("mt_doc_fktenantedchild_idx_parent_id", configured(FkTenantedChild::class.java).indexes.single().name.value)
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        val parent = FkTenantedParent()
        store.lightweightSession("red").use { s -> s.store(parent, FkTenantedChild(parentId = parent.id)); s.saveChanges() }
        // the same parent id under another tenant is no parent of that tenant's
        refused { store.lightweightSession("blue").use { s -> s.store(FkTenantedChild(parentId = parent.id)); s.saveChanges() } }
    }

    /** Marten builds the key where it is declared, so the tenancy said after it comes too late for the key's name and columns. */
    @Test
    fun the_tenancy_at_the_declaration_decides_whether_tenant_id_is_in_the_key() {
        storeOptions {
            it.document(FkCustomer::class.java) { m -> m.multiTenanted() }
            it.document(FkOrder::class.java) { m -> m.foreignKey("customerId", FkCustomer::class.java).multiTenanted() }
        }
        val fk = key(FkOrder::class.java)
        assertEquals("mt_doc_fkorder_customer_id_fkey", fk.name.value)
        // weasel widens the key to the linked table's primary key when the schema is applied, as Weasel does for Marten
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        val applied = existing(FkOrder::class.java).foreignKeys.single()
        assertEquals(listOf("customer_id", "tenant_id"), applied.columnNames)
        assertEquals(listOf("id", "tenant_id"), applied.linkedNames)
    }

    /** A conjoined type may reference a type that is not: the key has no tenant in it, and every tenant may use the document. */
    @Test
    fun a_conjoined_type_references_a_single_tenanted_one_with_a_key_on_the_id_alone() {
        storeOptions { it.document(FkOrder::class.java) { m -> m.multiTenanted().foreignKey("customerId", FkCustomer::class.java) } }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        val applied = existing(FkOrder::class.java).foreignKeys.single()
        assertEquals("mt_doc_fkorder_customer_id_fkey", applied.name.value)
        assertEquals(listOf("customer_id"), applied.columnNames)
        assertEquals(listOf("id"), applied.linkedNames)

        val customer = FkCustomer()
        store.lightweightSession().use { s -> s.store(customer); s.saveChanges() }
        for (tenant in listOf("red", "blue")) store.lightweightSession(tenant).use { s -> s.store(FkOrder(customerId = customer.id)); s.saveChanges() }
    }

    /**
     * The other way around there is no key to make: the referenced table's primary key is `(tenant_id, id)` and the
     * referencing table has no `tenant_id`. Weasel refuses it for Marten when the tables are put together
     * (`InvalidForeignKeyException`), and weasel refuses it here at the same point.
     */
    @Test
    fun a_single_tenanted_type_cannot_reference_a_conjoined_one() {
        storeOptions {
            it.document(FkCustomer::class.java) { m -> m.multiTenanted() }
            it.document(FkOrder::class.java) { m -> m.foreignKey("customerId", FkCustomer::class.java) }
        }
        val refused = assertThrows(net.jasperfx.weasel.tables.InvalidForeignKeyException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
        assertTrue(refused.message!!.contains("mt_doc_fkorder") && refused.message!!.contains("mt_doc_fkcustomer"), refused.message)
    }

    @Test
    fun a_key_to_a_table_the_store_does_not_own_has_the_column_and_no_index() {
        execute("create schema if not exists other")
        execute("create table if not exists other.external_table (id integer constraint pkey_external_table_id primary key)")
        execute("insert into other.external_table (id) values (1) on conflict do nothing")
        storeOptions {
            it.document(ClassWithExternalForeignKey::class.java) { m ->
                m.foreignKey("foreignId", "other", "external_table", "id") { key -> key.onDelete = CascadeAction.CASCADE }
            }
        }
        val table = configured(ClassWithExternalForeignKey::class.java)
        assertEquals(listOf("ALTER TABLE documents_foreign_keys.mt_doc_classwithexternalforeignkey ADD CONSTRAINT mt_doc_classwithexternalforeignkey_foreign_id_fkey FOREIGN KEY(foreign_id) " +
            "REFERENCES other.external_table(id)ON DELETE CASCADE ;"), ddl(ClassWithExternalForeignKey::class.java))
        assertTrue(table.indexes.isEmpty())
        assertFalse(table.foreignKeys.single() is DocumentForeignKey)
        store.storage.applyAllConfiguredChangesToDatabase()

        save(ClassWithExternalForeignKey(id = 1, foreignId = 1), ClassWithExternalForeignKey(id = 2, foreignId = null))
        refused { save(ClassWithExternalForeignKey(id = 3, foreignId = 99)) }
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** With no schema named, the other table is looked for in the document's own schema: Marten's `schemaName ?? m.DatabaseSchemaName`. */
    @Test
    fun a_key_to_another_table_with_no_schema_named_is_in_the_documents_schema() {
        storeOptions { it.document(ClassWithExternalForeignKey::class.java) { m -> m.foreignKey("foreignId", null, "codes", "code") } }
        assertEquals("$schema.codes", key(ClassWithExternalForeignKey::class.java).linkedTable!!.qualifiedName)
    }

    @Test
    fun a_referenced_type_nobody_registered_becomes_a_document_type_and_its_table_comes_first() {
        storeOptions {
            it.registerDocumentType(FkCarrier::class.java)
            it.document(FkOrder::class.java) { m -> m.foreignKey("customerId", FkCustomer::class.java) }
        }
        // by alias, then each one after what it references: Marten's OrderBy and TopologicalSort
        assertEquals(listOf("mt_doc_fkcarrier", "mt_doc_fkcustomer", "mt_doc_fkorder"), tableOrder())
        // first use of the order makes the customer's table first
        save(FkOrder())
        assertEquals(0, count("mt_doc_fkcustomer"))
    }

    @Test
    fun the_tables_are_ordered_by_their_keys_whatever_order_they_are_registered_in() {
        storeOptions {
            it.document(FkAddress::class.java) { m -> m.foreignKey("parentId", FkPerson::class.java) }
            it.document(FkPerson::class.java) { m -> m.addSubClass(FkPersonEmployee::class.java).foreignKey("departmentId", FkDepartment::class.java) }
        }
        assertEquals(listOf("mt_doc_fkdepartment", "mt_doc_fkperson", "mt_doc_fkaddress"), tableOrder())
        val script = store.storage.toDatabaseScript()
        assertTrue(script.indexOf("mt_doc_fkdepartment (") < script.indexOf("mt_doc_fkperson ("))
        assertTrue(script.indexOf("mt_doc_fkperson (") < script.indexOf("mt_doc_fkaddress ("))
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** A member that is duplicated and a key: one column, one index; the key takes `NOT NULL` off it, as Marten's `DuplicateField(members)` does. */
    @Test
    fun a_key_on_a_duplicated_member_shares_its_column_and_its_index() {
        storeOptions {
            it.document(FkOrder::class.java) { m ->
                m.duplicate("customerId") { f -> f.notNull().index { i -> i.method = IndexMethod.HASH } }.foreignKey("customerId", FkCustomer::class.java)
            }
        }
        val table = configured(FkOrder::class.java)
        assertEquals("customer_id uuid NULL", table.columnFor("customer_id")!!.toDeclaration().trim())
        assertEquals(listOf("mt_doc_fkorder_idx_customer_id"), table.indexes.map { it.name.value })
        assertEquals(IndexMethod.HASH, (table.indexes.single() as DocumentIndex).method)
        assertEquals(1, table.foreignKeys.size)
    }

    @Test
    fun a_write_the_key_refuses_is_a_command_exception_and_leaves_nothing() {
        storeOptions { it.document(FkOrder::class.java) { m -> m.foreignKey("customerId", FkCustomer::class.java) } }
        val customer = FkCustomer()
        val e = refused { save(customer, FkOrder(customerId = UUID.randomUUID())) }
        assertTrue(e.message!!.contains("mt_doc_fkorder_customer_id_fkey"), e.message)
        assertEquals(0, count("mt_doc_fkcustomer"), "the whole save is one transaction")

        // insert, update and bulk insert are refused alike, and a patch that moves the reference too
        val order = FkOrder(customerId = null)
        save(customer, order)
        refused { store.lightweightSession().use { s -> s.insert(FkOrder(customerId = UUID.randomUUID())); s.saveChanges() } }
        refused { store.lightweightSession().use { s -> order.customerId = UUID.randomUUID(); s.update(order); s.saveChanges() } }
        refused { store.lightweightSession().use { s -> s.patch(FkOrder::class.java, order.id).set("customerId", UUID.randomUUID()); s.saveChanges() } }
        val bulk = assertThrows(RuntimeException::class.java) { store.bulkInsert(listOf(FkOrder(customerId = UUID.randomUUID()))) }
        assertEquals("23503", sqlState(bulk))
        assertEquals(1, count("mt_doc_fkorder"))

        // and a delete of a referenced document, by default
        store.lightweightSession().use { s -> s.patch(FkOrder::class.java, order.id).set("customerId", customer.id); s.saveChanges() }
        refused { store.lightweightSession().use { s -> s.delete(customer); s.saveChanges() } }
    }

    @Test
    fun a_key_to_a_class_of_a_hierarchy_is_refused_and_the_root_is_named() {
        val e = assertThrows(InvalidDocumentException::class.java) {
            storeOptions {
                it.document(FkAnimal::class.java) { m -> m.addSubClass(FkDog::class.java) }
                it.document(FkLeash::class.java) { m -> m.foreignKey("dogId", FkDog::class.java) }
            }
        }
        assertTrue(e.message!!.contains("FkDog") && e.message!!.contains("Reference " + FkAnimal::class.java.name), e.message)

        // whichever of the two is registered first
        assertThrows(InvalidDocumentException::class.java) {
            storeOptions {
                it.document(FkLeash::class.java) { m -> m.foreignKey("dogId", FkDog::class.java) }
                it.document(FkAnimal::class.java) { m -> m.addSubClass(FkDog::class.java) }
            }
        }

        // the root works, and a dog can be referenced through it
        storeOptions {
            it.document(FkAnimal::class.java) { m -> m.addSubClass(FkDog::class.java) }
            it.document(FkLeash::class.java) { m -> m.foreignKey("dogId", FkAnimal::class.java) }
        }
        val dog = FkDog()
        store.lightweightSession().use { s -> s.store(FkLeash(dogId = dog.id)); s.store(dog); s.saveChanges() }
        assertEquals(1, count("mt_doc_fkleash"))
    }

    @Test
    fun declarations_that_cannot_be_a_key_are_refused_when_the_store_is_built() {
        fun refusedAtBuild(configure: java.util.function.Consumer<net.jasperfx.marten.DocumentMapping.Builder<FkOrder>>): String =
            assertThrows(InvalidDocumentException::class.java) { storeOptions { it.document(FkOrder::class.java, configure) } }.message!!

        assertTrue(refusedAtBuild { m -> m.foreignKey("noSuchMember", FkCustomer::class.java) }.contains("noSuchMember"))
        assertTrue(refusedAtBuild { m -> m.foreignKey("shipping", FkCarrier::class.java) }.contains("shipping"))
        // the same member twice with other settings: two different keys of one name
        val twice = refusedAtBuild { m ->
            m.foreignKey("customerId", FkCustomer::class.java).foreignKey("customerId", FkCustomer::class.java) { key -> key.onDelete = CascadeAction.CASCADE }
        }
        assertTrue(twice.contains("two different foreign keys named 'mt_doc_fkorder_customer_id_fkey'"), twice)
        // the message names both declarations, and the action that tells them apart
        assertEquals(2, Regex("ADD CONSTRAINT mt_doc_fkorder_customer_id_fkey FOREIGN KEY\\(customer_id\\)").findAll(twice).count(), twice)
        assertEquals(1, Regex("ON DELETE CASCADE").findAll(twice).count(), twice)
        // every setting that reaches the definition counts: the action on update, and the name
        assertTrue(refusedAtBuild { m ->
            m.foreignKey("customerId", FkCustomer::class.java).foreignKey("customerId", FkCustomer::class.java) { key -> key.onUpdate = CascadeAction.SET_NULL }
        }.contains("two different foreign keys named"))
        // a key to another table on the id: the id is a column already
        assertTrue(refusedAtBuild { m -> m.foreignKey("id", "other", "external_table", "id") }.contains("'id'"))
    }

    /**
     * The same key declared twice, by the mapping twice or by the annotation and the mapping, is one key, as in Marten
     * 10.7.0, whose table ends with the one constraint (measured by the interop harness). With other settings the
     * second is another key of the same name, and is refused.
     */
    @Test
    fun the_same_key_declared_twice_is_one_key() {
        storeOptions {
            it.document(DocWithFK::class.java) { m -> m.foreignKey("userId", FkUser::class.java) }
            it.document(FkOrder::class.java) { m -> m.foreignKey("customerId", FkCustomer::class.java).foreignKey("customerId", FkCustomer::class.java) }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        for (type in listOf(DocWithFK::class.java, FkOrder::class.java)) {
            assertEquals(1, configured(type).foreignKeys.size, type.simpleName)
            assertEquals(1, TestDataSource().connection.use { configured(type).fetchExisting(it)!! }.foreignKeys.size, type.simpleName)
            assertEquals(1, configured(type).indexes.size, "one index on the key's column: " + configured(type).indexes.map { it.name.value })
        }

        val message = assertThrows(InvalidDocumentException::class.java) {
            storeOptions { it.document(DocWithFK::class.java) { m -> m.foreignKey("userId", FkUser::class.java) { key -> key.onDelete = CascadeAction.CASCADE } } }
        }.message!!
        assertTrue(message.contains("two different foreign keys named"), message)
    }

    /** `Bug_1821…schema_validation_should_succeed_when_document_has_foreign_key` is in `DocumentIndexTests`, beside its three index tests. */
    @Test
    fun a_migration_adds_a_key_to_a_table_that_exists_and_finds_nothing_to_do_afterwards() {
        storeOptions { it.autoCreate(AutoCreate.ALL).registerDocumentType(FkOrder::class.java).registerDocumentType(FkCustomer::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()
        val customer = FkCustomer()
        save(customer, FkOrder(customerId = customer.id), FkOrder(customerId = null))

        // another store on the same schema, as the application's next version: the rows stay
        val next = separateStore { it.autoCreate(AutoCreate.ALL).document(FkOrder::class.java) { m -> m.foreignKey("customerId", FkCustomer::class.java) } }
        next.storage.applyAllConfiguredChangesToDatabase()
        next.storage.assertDatabaseMatchesConfiguration()
        // the column the key needs was filled from the documents in the same migration, so the key holds for the rows that were there
        val table = next.storage.allObjects().filterIsInstance<Table>().single { it.identifier.name.value == "mt_doc_fkorder" }
        assertEquals(listOf("mt_doc_fkorder_customer_id_fkey"), TestDataSource().connection.use { table.fetchExisting(it)!! }.foreignKeys.map { it.name.value })
        next.querySession().use { s -> assertEquals(1, s.query(FkOrder::class.java, "where d.customer_id = ?", customer.id).size) }
        assertEquals(2, count("mt_doc_fkorder"))
    }
}
