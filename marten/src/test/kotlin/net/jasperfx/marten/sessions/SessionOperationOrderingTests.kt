package net.jasperfx.marten.sessions

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.StorageOperation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Marten's test `Company`, `User` with `AdminUser`, and `Issue` with `CriticalIssue`, cut to what these tests read. */
internal class OrderingCompany(var id: UUID = UUID.randomUUID(), var name: String = "")
internal open class OrderingUser(var id: UUID = UUID.randomUUID(), var firstName: String = "")
internal class OrderingAdminUser(id: UUID = UUID.randomUUID(), firstName: String = "") : OrderingUser(id, firstName)
internal open class OrderingIssue(var id: UUID = UUID.randomUUID(), var assigneeId: UUID? = null, var tags: MutableList<String> = ArrayList())
internal class OrderingCriticalIssue(id: UUID = UUID.randomUUID(), assigneeId: UUID? = null) : OrderingIssue(id, assigneeId)

/** A tree and its leaves, for the order inside one table. */
internal class OrderingFolder(var id: UUID = UUID.randomUUID(), var parentId: UUID? = null)

/**
 * The order a session writes in when document types reference each other (#42, `docs/marten/INDEXES.md`, "Foreign
 * keys"): Marten's `UnitOfWork.Sort`.
 *
 * The first part is Marten's `DocumentDbTests/SessionMechanics/UnitOfWork_Operation_Ordering_Tests.cs`, test for
 * test under the same names: a company, a user hierarchy and an issue hierarchy whose `assigneeId` is a foreign key
 * to the user. Each test hands the session a valid change set in some order and passes when the save goes through
 * and leaves the expected number of documents. Marten's sessions are opened for the tenant `Bug_1229`; so are these.
 *
 * The rest is the JVM's own: where each kind of operation lands, read from the statements the save sent.
 */
class SessionOperationOrderingTests : OneOffConfigurationsContext("sessions_operation_ordering") {
    private val schema = "sessions_operation_ordering"
    private val tenant = "Bug_1229"

    private val company = OrderingCompany()
    private val userNoIssues = OrderingUser()
    private val userWithIssues = OrderingUser()
    private val user1Issue1 = OrderingIssue(assigneeId = userWithIssues.id)
    private val user1Issue2 = OrderingIssue(assigneeId = userWithIssues.id)

    private val existingCompanyCount = 1
    private val existingUserCount = 2
    private val existingIssueCount = 2

    private fun arrange() {
        storeOptions {
            it.registerDocumentType(OrderingCompany::class.java)
            it.document(OrderingUser::class.java) { m -> m.addSubClass(OrderingAdminUser::class.java) }
            it.document(OrderingIssue::class.java) { m -> m.addSubClass(OrderingCriticalIssue::class.java).foreignKey("assigneeId", OrderingUser::class.java) }
            it.document(OrderingFolder::class.java) { m -> m.foreignKey("parentId", OrderingFolder::class.java) }
        }
        store.lightweightSession(tenant).use { s ->
            s.store(company)
            s.store(userNoIssues, userWithIssues)
            s.store(user1Issue1, user1Issue2)
            s.saveChanges()
        }
    }

    private fun count(table: String): Int = TestDataSource().connection.use { c ->
        c.createStatement().use { s ->
            s.executeQuery("select count(*) from $schema.$table").use { rs -> rs.next(); rs.getInt(1) } // sql-gate: SQL written in this test, over this class's schema
        }
    }

    /** Marten's `RunTest`. */
    private fun runTest(expectedCompanyCount: Int, expectedUserCount: Int, expectedIssueCount: Int, act: (DocumentSession) -> Unit) {
        arrange()
        store.lightweightSession(tenant).use { s ->
            act(s)
            s.saveChanges()
        }
        assertEquals(expectedCompanyCount, count("mt_doc_orderingcompany"))
        assertEquals(expectedUserCount, count("mt_doc_orderinguser"))
        assertEquals(expectedIssueCount, count("mt_doc_orderingissue"))
    }

    // =========================== Marten: DocumentDbTests/SessionMechanics/UnitOfWork_Operation_Ordering_Tests.cs

    @Test
    fun unrelated_inserts_ordered_correctly() = runTest(existingCompanyCount + 1, existingUserCount + 1, existingIssueCount + 1) { s ->
        s.insert(OrderingCompany())
        s.insert(OrderingUser())
        s.insert(OrderingIssue(assigneeId = userWithIssues.id))
    }

    @Test
    fun unrelated_updates_ordered_correctly() = runTest(existingCompanyCount, existingUserCount, existingIssueCount) { s ->
        company.name = "Something else"
        user1Issue1.tags = arrayListOf("new tag")
        userNoIssues.firstName = "A different name"

        s.update(company)
        s.update(user1Issue1)
        s.update(userNoIssues)
    }

    @Test
    fun related_inserts_ordered_correctly() = runTest(existingCompanyCount, existingUserCount + 1, existingIssueCount + 1) { s ->
        val newUser = OrderingUser()

        s.insert(newUser)
        s.insert(OrderingIssue(assigneeId = newUser.id))
    }

    @Test
    fun related_upserts_ordered_correctly() = runTest(existingCompanyCount, existingUserCount + 1, existingIssueCount + 1) { s ->
        val newUser = OrderingUser()

        s.store(newUser)
        s.store(OrderingIssue(assigneeId = newUser.id))
    }

    @Test
    fun related_inserts_ordered_incorrectly() = runTest(existingCompanyCount, existingUserCount + 1, existingIssueCount + 1) { s ->
        val newUser = OrderingUser()

        s.insert(OrderingIssue(assigneeId = newUser.id))
        s.insert(newUser)
    }

    @Test
    fun related_inserts_on_subclass_fk_in_ordered_incorrectly() = runTest(existingCompanyCount, existingUserCount + 1, existingIssueCount + 1) { s ->
        val newUser = OrderingAdminUser()

        s.insert(OrderingIssue(assigneeId = newUser.id))
        s.insert(newUser)
    }

    @Test
    fun related_inserts_on_subclass_fk_out_ordered_incorrectly() = runTest(existingCompanyCount, existingUserCount + 1, existingIssueCount + 1) { s ->
        val newUser = OrderingAdminUser()

        s.insert(OrderingCriticalIssue(assigneeId = newUser.id))
        s.insert(newUser)
    }

    @Test
    fun unrelated_deletes() = runTest(existingCompanyCount - 1, existingUserCount - 1, existingIssueCount - 1) { s ->
        s.delete(company)
        s.delete(userNoIssues)
        s.delete(user1Issue1)
    }

    @Test
    fun related_deletes_ordered_correctly() = runTest(existingCompanyCount - 1, existingUserCount - 1, existingIssueCount - 2) { s ->
        s.delete(company)
        s.delete(user1Issue1)
        s.delete(user1Issue2)
        s.delete(userWithIssues)
    }

    @Test
    fun related_deletes_ordered_incorrectly() = runTest(existingCompanyCount - 1, existingUserCount - 1, existingIssueCount - 2) { s ->
        s.delete(company)
        s.delete(user1Issue1)
        s.delete(userWithIssues)
        s.delete(user1Issue2)
    }

    @Test
    fun related_deletes_and_unrelated_inserts_ordered_incorrectly() = runTest(existingCompanyCount + 1, existingUserCount + 1 - 1, existingIssueCount - 2) { s ->
        s.insert(OrderingCompany())
        s.insert(OrderingUser())
        s.delete(user1Issue1)
        s.delete(userWithIssues)
        s.delete(user1Issue2)
    }

    @Test
    fun related_deletes_and_unrelated_inserts_ordered_correctly() = runTest(existingCompanyCount + 1, existingUserCount + 1 - 1, existingIssueCount - 2) { s ->
        s.insert(OrderingCompany())
        s.insert(OrderingUser())
        s.delete(user1Issue1)
        s.delete(user1Issue2)
        s.delete(userWithIssues)
    }

    @Test
    fun related_deletes_and_related_inserts_ordered_incorrectly() = runTest(existingCompanyCount, existingUserCount + 1 - 1, existingIssueCount + 1 - 2) { s ->
        val newUser = OrderingUser()

        s.insert(OrderingIssue(assigneeId = newUser.id))
        s.delete(user1Issue1)
        s.delete(userWithIssues)
        s.delete(user1Issue2)
        s.insert(newUser)
    }

    @Test
    fun related_deletes_and_related_upserts_ordered_incorrectly() = runTest(existingCompanyCount, existingUserCount + 1 - 1, existingIssueCount + 1 - 2) { s ->
        val newUser = OrderingUser()

        s.store(OrderingIssue(assigneeId = newUser.id))
        s.delete(user1Issue1)
        s.delete(userWithIssues)
        s.delete(user1Issue2)
        s.store(newUser)
    }

    /**
     * Marten deletes with `DeleteWhere<User>(x => x.Id == newUser.Id)`; a delete by a where clause is the query
     * nodes', so the delete is by id here. One document type, so nothing is moved and the delete follows the upsert.
     */
    @Test
    fun upsert_followed_by_delete_should_order_correctly() = runTest(existingCompanyCount, existingUserCount, existingIssueCount) { s ->
        val newUser = OrderingUser()

        s.store(newUser)
        s.delete(OrderingUser::class.java, newUser.id)
    }

    // =========================================================================================== the JVM's own

    /** The tables the last save wrote, in the order of its statements. */
    private fun writes(): List<String> {
        val statement = Regex("(insert into|update|delete from) sessions_operation_ordering\\.(mt_doc_\\w+)|(select 'queued')")
        return statement.findAll(sql.statements().last()).map { m ->
            if (m.groupValues[3].isNotEmpty()) "queued" else m.groupValues[1].substringBefore(' ') + " " + m.groupValues[2].removePrefix("mt_doc_ordering")
        }.toList()
    }

    private class Queued : StorageOperation {
        override val returnsRows get() = true
        override fun configureCommand(builder: CommandBuilder) { builder.append("select 'queued'") }
    }

    @Test
    fun deletes_come_first_referencing_types_first_then_writes_with_referenced_types_first() {
        arrange()
        val newUser = OrderingUser()
        store.lightweightSession(tenant).use { s ->
            s.store(OrderingIssue(assigneeId = newUser.id))
            s.delete(userWithIssues)
            s.store(OrderingCompany())
            s.delete(user1Issue1)
            s.store(newUser)
            s.delete(user1Issue2)
            sql.clear()
            s.saveChanges()
        }
        // Marten's order of the types: the ones in the unit of work as they first appear (issue, user, company), each
        // after what it references, so the company, which references nothing and is referenced by nothing, is last
        assertEquals(listOf("delete issue", "delete issue", "delete user", "insert user", "insert issue", "insert company"), writes())
    }

    @Test
    fun an_operation_that_names_no_document_goes_between_the_deletes_and_the_writes() {
        arrange()
        val newUser = OrderingUser()
        store.lightweightSession(tenant).use { s ->
            s.store(OrderingIssue(assigneeId = newUser.id))
            s.queueOperation(Queued())
            s.store(newUser)
            s.delete(user1Issue1)
            sql.clear()
            s.saveChanges()
        }
        assertEquals(listOf("delete issue", "queued", "insert user", "insert issue"), writes())
    }

    @Test
    fun nothing_moves_while_the_types_written_do_not_reference_each_other() {
        arrange()
        store.lightweightSession(tenant).use { s ->
            s.store(OrderingIssue(assigneeId = userNoIssues.id))
            s.queueOperation(Queued())
            s.delete(company)
            s.store(OrderingCompany())
            s.store(OrderingFolder())
            sql.clear()
            s.saveChanges()
        }
        // an issue, a company and a folder: three tables, and no key between any two of them
        assertEquals(listOf("insert issue", "queued", "delete company", "insert company", "insert folder"), writes())
    }

    @Test
    fun the_writes_of_one_table_keep_their_order_sub_classes_included() {
        arrange()
        val root = OrderingFolder()
        val child = OrderingFolder(parentId = root.id)
        val admin = OrderingAdminUser()
        val user = OrderingUser()
        store.lightweightSession(tenant).use { s ->
            s.store(OrderingCriticalIssue(assigneeId = admin.id))
            s.store(root)
            s.store(admin)
            s.store(child)
            s.store(user)
            s.store(OrderingIssue(assigneeId = user.id))
            sql.clear()
            s.saveChanges()
        }
        assertEquals(listOf("insert user", "insert user", "insert issue", "insert issue", "insert folder", "insert folder"), writes())
        assertEquals(2, count("mt_doc_orderingfolder"))
    }

    @Test
    fun a_patch_is_ordered_as_a_write_of_its_type() {
        arrange()
        val newUser = OrderingUser()
        store.lightweightSession(tenant).use { s ->
            s.patch(OrderingIssue::class.java, user1Issue1.id).set("assigneeId", newUser.id)
            s.store(newUser)
            sql.clear()
            s.saveChanges()
        }
        val order = writes()
        assertEquals("insert user", order.first())
        assertTrue(order.drop(1).all { it == "update issue" }, order.toString())
        assertEquals(1, TestDataSource().connection.use { c ->
            c.prepareStatement("select count(*) from sessions_operation_ordering.mt_doc_orderingissue where assignee_id = ?").use { ps ->
                ps.setObject(1, newUser.id)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        })
    }

    /** A failed save keeps its work in the order it was sent, and the next save sends the same order. */
    @Test
    fun a_save_that_failed_and_is_tried_again_is_ordered_again() {
        arrange()
        val newUser = OrderingUser()
        store.lightweightSession(tenant).use { s ->
            s.store(OrderingIssue(assigneeId = newUser.id))
            s.store(OrderingIssue(assigneeId = UUID.randomUUID()))
            s.store(newUser)
            val missing = runCatching { s.saveChanges() }.exceptionOrNull()
            assertTrue(missing is net.jasperfx.weasel.CommandException, missing.toString())
            s.ejectAllOfType(OrderingIssue::class.java)
            s.store(OrderingIssue(assigneeId = newUser.id))
            sql.clear()
            s.saveChanges()
        }
        assertEquals(listOf("insert user", "insert issue"), writes())
    }
}
