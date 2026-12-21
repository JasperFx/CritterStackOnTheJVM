package critterstack.weasel.migrations

import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SimpleSchemaObjectDelta

/** Records what was asked of it: the stand-in for Weasel's NSubstitute `ISchemaObject`. */
class RecordingSchemaObject(name: String = "thing", schema: String = "public") : SchemaObject {
    override val identifier: DbObjectName = DbObjectName(schema, name)
    val calls = ArrayList<String>()

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        calls += "create"
        writer.append("CREATE ").appendIdentifier(identifier.name).append(";")
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        calls += "drop"
        writer.append("DROP ").appendIdentifier(identifier.name).append(";")
    }
}

/** Records what was asked of it: the stand-in for Weasel's NSubstitute `ISchemaObjectDelta`. */
class RecordingDelta(
    override val difference: SchemaPatchDifference,
    override val schemaObject: RecordingSchemaObject = RecordingSchemaObject(),
) : SchemaObjectDelta {
    val calls = ArrayList<String>()

    override fun writeUpdate(migrator: Migrator, writer: SqlText) { calls += "update" }
    override fun writeRollback(migrator: Migrator, writer: SqlText) { calls += "rollback" }
    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) { calls += "restore" }
}

/**
 * Counts its renders and reads `select count(*) from pg_class where relname = ?`: the stand-in for Weasel.Core's
 * SQLite `CountingSchemaObject`, on PostgreSQL.
 */
open class CountingSchemaObject(name: String) : SchemaObject {
    override val identifier: DbObjectName = DbObjectName("public", name)
    var configureCount = 0
    var attempts = 0

    override fun configureQueryCommand(builder: CommandBuilder) {
        configureCount++
        builder.append("select count(*) from pg_class where relname = ").appendParameter(identifier.name.value)
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        attempts++
        val count = results.next().use { rs -> rs.next(); rs.getLong(1) }
        onRead()
        return SimpleSchemaObjectDelta(this, if (count == 0L) SchemaPatchDifference.CREATE else SchemaPatchDifference.NONE)
    }

    protected open fun onRead() {}

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) = throw UnsupportedOperationException()
    override fun writeDropStatement(migrator: Migrator, writer: SqlText) = throw UnsupportedOperationException()
}
