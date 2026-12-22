package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaObjectOrdering
import java.sql.Connection

/** Run on a connection before a migration is determined: Weasel's `IDatabaseInitializer<T>`. */
fun interface DatabaseInitializer {
    fun initialize(connection: Connection)
}

/**
 * A distinct part of a database, and the order it is created in: Weasel's `IFeatureSchema`.
 */
interface FeatureSchema {
    val objects: List<SchemaObject>

    /** The file name the feature is exported under. */
    val identifier: String

    val migrator: Migrator

    /** The feature's identity, used with [dependentTypes] to order creation ([FeatureSchemaOrdering]). */
    val storageType: Class<*>

    /** Permission DDL written after the feature's objects when it is exported. */
    fun writePermissions(migrator: Migrator, writer: SqlText) {}

    /**
     * The storage types this feature depends on, created first: when its storage is ensured
     * ([DatabaseBase.ensureStorageExists]) and when scripts are written ([FeatureSchemaOrdering]).
     */
    fun dependentTypes(): List<Class<*>> = emptyList()

    /**
     * The feature's creation DDL in dependency order ([SchemaObjectOrdering]), then its permissions: Weasel's
     * `WriteFeatureCreation` (weasel#677). The order a feature yields its objects in is not load-bearing: a table
     * yielded before the table its foreign key references is still written after it. A mutual reference is left as
     * it was yielded.
     */
    fun writeFeatureCreation(migrator: Migrator, writer: SqlText) {
        for (schemaObject in SchemaObjectOrdering.inDependencyOrder(objects)) schemaObject.writeCreateStatement(migrator, writer)
        writePermissions(migrator, writer)
    }
}

/**
 * Orders feature schemas so that each one follows every feature it depends on: Weasel's
 * `SchemaObjectOrdering.InDependencyOrder(IReadOnlyList<IFeatureSchema>)` (weasel#677).
 *
 * Needed as well as the per-object sort, because both script paths are written a feature at a time and
 * [Database.writeScriptsByType] puts each feature in its own file: sorting inside a feature cannot help a table whose
 * referenced table belongs to another one.
 *
 * Edges come from where the objects point (a table's foreign keys, a declared
 * [net.jasperfx.weasel.schema.SchemaObjectWithDependencies.dependsOn]) and from the declared
 * [FeatureSchema.dependentTypes], so a dependency that is not an object reference still orders. The sort is stable,
 * and a cycle is left in encounter order rather than refused, as for objects. Names match exactly
 * ([DbObjectName] equality; Weasel ignores case, which on PostgreSQL would pair two different tables).
 */
object FeatureSchemaOrdering {
    /** The same features, each after every feature in the set it depends on. */
    @JvmStatic
    fun inDependencyOrder(features: List<FeatureSchema>): List<FeatureSchema> {
        if (features.size < 2) return features

        // Each feature's objects are read once: `objects` may build a new list on every call
        val objectsOf = features.map { it.objects }
        val featureOfObject = HashMap<DbObjectName, Int>()
        val featureOfType = HashMap<Class<*>, Int>()
        features.forEachIndexed { i, feature ->
            featureOfType.putIfAbsent(feature.storageType, i)
            for (schemaObject in objectsOf[i]) featureOfObject.putIfAbsent(schemaObject.identifier, i)
        }

        val ordered = ArrayList<FeatureSchema>(features.size)
        // 0 untouched, 1 on the current path (re-entering one is following a cycle's edge, which is dropped), 2 placed
        val state = ByteArray(features.size)
        fun visit(index: Int) {
            if (state[index] != 0.toByte()) return
            state[index] = 1
            for (schemaObject in objectsOf[index]) {
                for (dependency in SchemaObjectOrdering.dependenciesOf(schemaObject)) {
                    val target = featureOfObject[dependency]
                    if (target != null && target != index) visit(target)
                }
            }
            for (dependentType in features[index].dependentTypes()) {
                val target = featureOfType[dependentType]
                if (target != null && target != index) visit(target)
            }
            state[index] = 2
            ordered += features[index]
        }
        for (i in features.indices) visit(i)
        return ordered
    }
}

/** Base class for a feature: Weasel's `FeatureSchemaBase`. */
abstract class FeatureSchemaBase(final override val identifier: String, final override val migrator: Migrator) : FeatureSchema {
    final override val objects: List<SchemaObject> get() = schemaObjects().toList()

    override val storageType: Class<*> get() = javaClass

    protected abstract fun schemaObjects(): Iterable<SchemaObject>
}
