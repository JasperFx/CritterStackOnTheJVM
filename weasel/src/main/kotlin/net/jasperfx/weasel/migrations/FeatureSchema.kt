package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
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

    /** The feature's identity, used with [dependentTypes] to order creation. */
    val storageType: Class<*>

    /** Permission DDL written after the feature's objects when it is exported. */
    fun writePermissions(migrator: Migrator, writer: SqlText) {}

    /** The storage types this feature depends on, created first. */
    fun dependentTypes(): List<Class<*>> = emptyList()

    /**
     * The feature's creation DDL, then its permissions: Weasel's `WriteFeatureCreation`. In the order the feature
     * yields its objects; Weasel orders them by dependency (`SchemaObjectOrdering`), which comes with the table port.
     */
    fun writeFeatureCreation(migrator: Migrator, writer: SqlText) {
        for (schemaObject in objects) schemaObject.writeCreateStatement(migrator, writer)
        writePermissions(migrator, writer)
    }
}

/** Base class for a feature: Weasel's `FeatureSchemaBase`. */
abstract class FeatureSchemaBase(final override val identifier: String, final override val migrator: Migrator) : FeatureSchema {
    final override val objects: List<SchemaObject> get() = schemaObjects().toList()

    override val storageType: Class<*> get() = javaClass

    protected abstract fun schemaObjects(): Iterable<SchemaObject>
}
