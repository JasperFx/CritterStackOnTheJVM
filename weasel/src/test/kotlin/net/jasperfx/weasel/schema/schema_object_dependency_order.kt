package net.jasperfx.weasel.schema

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `Migrations/schema_object_dependency_order` (weasel#677): the ordering itself. That the
 * resulting script runs is `generated_script_runs_in_dependency_order`. The feature-level rows need feature schemas,
 * which the port does not have, and the SQL Server row is not PostgreSQL's (ledger).
 */
class schema_object_dependency_order {
    private fun table(name: String, vararg references: String): Table {
        val result = Table(DbObjectName("dep", name))
        result.addColumn("id", "uuid").asPrimaryKey()
        for (reference in references) result.addColumn("${reference}_id", "uuid").foreignKeyTo(DbObjectName("dep", reference), "id")
        return result
    }

    private fun namesOf(objects: List<SchemaObject>): List<String> = objects.map { it.identifier.name.value }

    @Test
    fun puts_a_referenced_table_before_the_table_referencing_it() {
        assertEquals(listOf("parent", "child"), namesOf(SchemaObjectOrdering.inDependencyOrder(listOf(table("child", "parent"), table("parent")))))
    }

    @Test
    fun leaves_an_order_that_is_already_valid_alone() {
        assertEquals(listOf("parent", "child"), namesOf(SchemaObjectOrdering.inDependencyOrder(listOf(table("parent"), table("child", "parent")))))
    }

    @Test
    fun resolves_a_chain() {
        val objects = listOf(table("grandchild", "child"), table("child", "parent"), table("parent"))
        assertEquals(listOf("parent", "child", "grandchild"), namesOf(SchemaObjectOrdering.inDependencyOrder(objects)))
    }

    /** Unrelated objects keep their original relative order. */
    @Test
    fun is_stable_for_objects_with_no_relationship() {
        assertEquals(listOf("c", "a", "b"), namesOf(SchemaObjectOrdering.inDependencyOrder(listOf(table("c"), table("a"), table("b")))))
    }

    /** A self-reference is satisfied by the table's own creation: not an edge, and not a cycle. */
    @Test
    fun a_self_reference_is_not_an_edge() {
        assertEquals(listOf("other", "tree"), namesOf(SchemaObjectOrdering.inDependencyOrder(listOf(table("other"), table("tree", "tree")))))
    }

    /** No valid creation order: left in encounter order, nothing thrown, nothing dropped. */
    @Test
    fun a_mutual_reference_is_left_in_encounter_order() {
        val objects = listOf(table("a", "b"), table("b", "a"), table("c"))
        assertEquals(listOf("b", "a", "c"), namesOf(SchemaObjectOrdering.inDependencyOrder(objects)))
    }

    @Test
    fun ignores_a_reference_to_something_this_script_does_not_create() {
        assertEquals(listOf("child", "parent"), namesOf(SchemaObjectOrdering.inDependencyOrder(listOf(table("child", "elsewhere"), table("parent")))))
    }

    /**
     * Not in Weasel's class, the PostgreSQL side of its SQL Server row: names match exactly, because `"PARENT"` and
     * `parent` are different tables on PostgreSQL. A reference the script does not create is left in place.
     */
    @Test
    fun a_name_that_differs_only_in_case_is_another_table() {
        val child = Table(DbObjectName("dep", "child"))
        child.addColumn("id", "uuid").asPrimaryKey()
        child.addColumn("parent_id", "uuid").foreignKeyTo(DbObjectName("dep", "PARENT"), "id")
        val parent = table("parent")

        assertEquals(listOf("child", "parent"), namesOf(SchemaObjectOrdering.inDependencyOrder(listOf(child, parent))))
    }

    /** A trigger or a view declares its non-foreign-key dependency. */
    private class DependentObject(name: String, vararg dependsOn: DbObjectName) : SchemaObjectWithDependencies {
        override val identifier = DbObjectName("dep", name)
        override val dependsOn: List<DbObjectName> = dependsOn.toList()
        override fun writeCreateStatement(migrator: Migrator, writer: SqlText) { writer.append("-- stub").appendLine() }
        override fun writeDropStatement(migrator: Migrator, writer: SqlText) { writer.append("-- stub").appendLine() }
    }

    @Test
    fun honours_a_declared_non_foreign_key_dependency() {
        val objects = listOf(DependentObject("trigger", DbObjectName("dep", "tokens")), table("tokens"))
        assertEquals(listOf("tokens", "trigger"), namesOf(SchemaObjectOrdering.inDependencyOrder(objects)))
    }

    @Test
    fun an_empty_or_single_set_is_returned_as_is() {
        assertTrue(SchemaObjectOrdering.inDependencyOrder(emptyList()).isEmpty())
        val only = table("one")
        assertSame(only, SchemaObjectOrdering.inDependencyOrder(listOf(only)).single())
    }
}
