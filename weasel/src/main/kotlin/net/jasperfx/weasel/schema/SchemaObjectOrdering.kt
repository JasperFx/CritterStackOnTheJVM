package net.jasperfx.weasel.schema

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.Table

/**
 * A schema object that has to be created after other objects, where the dependency is not a foreign key (a trigger
 * writing to another table, a view selecting from one): Weasel's `ISchemaObjectWithDependencies` (weasel#677). A name
 * the script does not create is ignored.
 */
interface SchemaObjectWithDependencies : SchemaObject {
    val dependsOn: List<DbObjectName>
}

/**
 * Orders schema objects so that a creation script written top to bottom creates referenced objects before the
 * objects referencing them: Weasel's `SchemaObjectOrdering` (weasel#677). Its overload for feature schemas is
 * `FeatureSchemaOrdering` in the migrations package, where the feature schemas live.
 *
 * A table's foreign keys need no opt-in; anything else declares itself through [SchemaObjectWithDependencies]. The
 * sort is stable (unrelated objects keep their relative order) and a cycle is left in encounter order rather than
 * refused: two tables referencing each other have no valid creation order, and the migration path handles them by
 * deferring a key ([SchemaObjectDeltaWithDeferrableForeignKeys]).
 *
 * Names match exactly ([DbObjectName] equality). Weasel matches the qualified name ignoring case, which on PostgreSQL
 * pairs `"PARENT"` with `"Parent"`, two different tables; the port does not.
 */
object SchemaObjectOrdering {
    /** The same objects, each after everything in the set it depends on. */
    @JvmStatic
    fun inDependencyOrder(objects: List<SchemaObject>): List<SchemaObject> {
        if (objects.size < 2) return objects
        val byName = HashMap<DbObjectName, Int>()
        objects.forEachIndexed { i, o -> byName.putIfAbsent(o.identifier, i) }

        val ordered = ArrayList<SchemaObject>(objects.size)
        // 0 untouched, 1 on the current path (re-entering one is following a cycle's edge, which is dropped), 2 placed
        val state = ByteArray(objects.size)
        fun visit(index: Int) {
            if (state[index] != 0.toByte()) return
            state[index] = 1
            for (dependency in dependenciesOf(objects[index])) {
                val target = byName[dependency]
                if (target != null && target != index) visit(target)
            }
            state[index] = 2
            ordered += objects[index]
        }
        for (i in objects.indices) visit(i)
        return ordered
    }

    /**
     * Write the creation script for [objects] in dependency order, after the `create schema` of every schema they
     * live in: the PostgreSQL half of Weasel's `DatabaseBase.ToDatabaseScript` / `WriteFeatureCreation`. Foreign keys
     * are written as guarded adds, so the script re-runs (weasel#681).
     */
    @JvmStatic
    fun writeCreationScript(objects: List<SchemaObject>, migrator: Migrator, writer: SqlText) {
        migrator.writeSchemaCreationSql(objects.flatMap { o -> o.allNames().map { it.schema.value } }.distinct(), writer)
        for (o in inDependencyOrder(objects)) o.writeCreateStatement(migrator, writer)
    }

    /** As [writeCreationScript], as text. */
    @JvmStatic
    @JvmOverloads
    fun toCreationScript(objects: List<SchemaObject>, migrator: Migrator = PostgresqlMigrator()): String =
        SqlText().also { writeCreationScript(objects, migrator, it) }.toString()

    /**
     * What [schemaObject] has to be created after: a table's foreign keys (no opt-in), and whatever it declares through
     * [SchemaObjectWithDependencies]. Shared with the ordering of feature schemas (`FeatureSchemaOrdering`).
     */
    internal fun dependenciesOf(schemaObject: SchemaObject): List<DbObjectName> {
        val result = ArrayList<DbObjectName>()
        if (schemaObject is Table) {
            for (fk in schemaObject.foreignKeys) {
                // A self-reference is satisfied by the table's own creation: not an ordering constraint
                val linked = fk.linkedTable ?: continue
                if (linked != schemaObject.identifier) result += linked
            }
        }
        if (schemaObject is SchemaObjectWithDependencies) result += schemaObject.dependsOn
        return result
    }
}

/**
 * Orders tables so that every table comes before the tables it references through a foreign key, the order data has
 * to be removed in: Weasel's `ReferencingTablesFirst` (weasel#890), for managed tenant partitions. Only keys between
 * members of the set count; a self-reference is ignored, and a cycle is broken at the edge met last, so every table
 * still comes back exactly once. Names match exactly ([DbObjectName] equality; Weasel ignores case).
 */
object ReferencingTablesFirst {
    @JvmStatic
    fun <T : Table> sort(tables: List<T>): List<T> {
        if (tables.size < 2) return tables.toList()
        // JasperFx's TopologicalSort: a node's "dependencies" (here: the tables referencing it) come out before it
        val sorted = ArrayList<T>(tables.size)
        val visited = HashSet<T>()
        fun visit(table: T) {
            if (!visited.add(table)) return
            for (other in tables) {
                if (other !== table && other.foreignKeys.any { it.linkedTable == table.identifier }) visit(other)
            }
            sorted += table
        }
        for (table in tables) visit(table)
        return sorted
    }
}
