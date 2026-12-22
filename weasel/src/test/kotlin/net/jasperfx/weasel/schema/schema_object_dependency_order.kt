package net.jasperfx.weasel.schema

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.migrations.FeatureSchema
import net.jasperfx.weasel.migrations.FeatureSchemaOrdering
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `Migrations/schema_object_dependency_order` (weasel#677): the ordering itself, of objects
 * ([SchemaObjectOrdering]) and of feature schemas ([FeatureSchemaOrdering], #26). That the resulting script runs is
 * `generated_script_runs_in_dependency_order`. The SQL Server row is not PostgreSQL's (ledger).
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
        override fun writeCreateStatement(migrator: Migrator, writer: SqlText) { writer.append("-- ").appendIdentifier(identifier.name).appendLine() }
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

    // ---- features ----

    private fun identifiersOf(features: List<FeatureSchema>): List<String> = features.map { it.identifier }

    private fun feature(identifier: String, vararg objects: SchemaObject): FeatureSchema = StubFeature(identifier, objects.toList())

    private class StubFeature(
        override val identifier: String,
        override val objects: List<SchemaObject>,
        override val storageType: Class<*> = StubFeature::class.java,
        private val dependentTypes: List<Class<*>> = emptyList(),
    ) : FeatureSchema {
        override val migrator: Migrator = PostgresqlMigrator()
        override fun dependentTypes(): List<Class<*>> = dependentTypes
    }

    /**
     * Why the per-object sort is not enough on its own: a table's referenced table can belong to another feature, and
     * `writeScriptsByType` puts every feature in its own file, so nothing inside a feature can reach across.
     */
    @Test
    fun orders_features_by_where_their_objects_point() {
        val features = listOf(feature("children", table("child", "parent")), feature("parents", table("parent")))
        assertEquals(listOf("parents", "children"), identifiersOf(FeatureSchemaOrdering.inDependencyOrder(features)))
    }

    /** A dependency that is not an object reference still orders, through the declared dependent types. */
    @Test
    fun honours_declared_dependent_types() {
        val features = listOf(
            StubFeature("second", listOf(table("b")), String::class.java, listOf(Int::class.java)),
            StubFeature("first", listOf(table("a")), Int::class.java),
        )
        assertEquals(listOf("first", "second"), identifiersOf(FeatureSchemaOrdering.inDependencyOrder(features)))
    }

    @Test
    fun leaves_mutually_dependent_features_in_encounter_order() {
        val features = listOf(feature("a", table("a1", "b1")), feature("b", table("b1", "a1")))
        assertEquals(listOf("b", "a"), identifiersOf(FeatureSchemaOrdering.inDependencyOrder(features)))
    }

    /** Not in Weasel's class: features with no relationship keep their order, and one feature comes back as it is. */
    @Test
    fun is_stable_for_features_with_no_relationship() {
        val features = listOf(feature("c", table("c1")), feature("a", table("a1")), feature("b", table("b1")))
        assertEquals(listOf("c", "a", "b"), identifiersOf(FeatureSchemaOrdering.inDependencyOrder(features)))

        val only = listOf(feature("one", table("one")))
        assertSame(only, FeatureSchemaOrdering.inDependencyOrder(only))
    }

    /**
     * Not in Weasel's class: a reference inside a feature, a feature that names its own storage type, and a type or a
     * table no feature in the set has are not edges.
     */
    @Test
    fun a_feature_is_not_ordered_by_itself_or_by_what_the_set_does_not_have() {
        val features = listOf(
            StubFeature("own", listOf(table("child", "parent"), table("parent")), String::class.java, listOf(String::class.java)),
            StubFeature("outward", listOf(table("x", "elsewhere")), Int::class.java, listOf(Long::class.java)),
        )
        assertEquals(listOf("own", "outward"), identifiersOf(FeatureSchemaOrdering.inDependencyOrder(features)))
    }

    /** Not in Weasel's class: an object's declared dependency ([SchemaObjectWithDependencies]) orders features too. */
    @Test
    fun orders_features_by_a_declared_non_foreign_key_dependency() {
        val features = listOf(
            feature("triggers", DependentObject("trigger", DbObjectName("dep", "tokens"))),
            feature("tables", table("tokens")),
        )
        assertEquals(listOf("tables", "triggers"), identifiersOf(FeatureSchemaOrdering.inDependencyOrder(features)))
    }

    /**
     * Not in Weasel's class: Weasel's `WriteFeatureCreation` writes a feature's own objects in dependency order, so the
     * order a feature yields them in is not load-bearing.
     */
    @Test
    fun a_feature_writes_its_own_objects_in_dependency_order() {
        val writer = SqlText()
        val feature = feature("f", DependentObject("trigger", DbObjectName("dep", "tokens")), RecordingObject("tokens"))
        feature.writeFeatureCreation(feature.migrator, writer)

        assertEquals(listOf("-- tokens", "-- trigger"), writer.toString().lines().filter { it.isNotBlank() })
    }

    private class RecordingObject(name: String) : SchemaObject {
        override val identifier = DbObjectName("dep", name)
        override fun writeCreateStatement(migrator: Migrator, writer: SqlText) { writer.append("-- ").appendIdentifier(identifier.name).appendLine() }
        override fun writeDropStatement(migrator: Migrator, writer: SqlText) { writer.append("-- stub").appendLine() }
    }
}
