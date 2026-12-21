package critterstack.weasel.schema

import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText

/**
 * A bookkeeping object that reads which of the other objects' schemas are missing, so a migration created for
 * validation reports them: Weasel's `SchemaExistenceCheck`. Owns no names of its own.
 */
class SchemaExistenceCheck(others: List<SchemaObject>) : SchemaObject {
    private val schemas: List<String> = others.flatMap { it.allNames() }.map { it.schema.value }.distinct()
    private var missing: List<String> = emptyList()

    override val identifier: DbObjectName = DbObjectName("Database", "Schemas")

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        if (missing.isNotEmpty()) migrator.writeSchemaCreationSql(missing, writer)
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {}

    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("SELECT schema_name FROM information_schema.schemata")
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val existing = results.next().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        missing = schemas.filter { it !in existing }
        return MissingSchemaDelta(this, missing)
    }

    override fun allNames(): List<DbObjectName> = emptyList()

    override fun toString(): String = "Schema existence check"

    private class MissingSchemaDelta(override val schemaObject: SchemaObject, private val missing: List<String>) : SchemaObjectDelta {
        override val difference: SchemaPatchDifference =
            if (missing.isNotEmpty()) SchemaPatchDifference.CREATE else SchemaPatchDifference.NONE

        override fun writeUpdate(migrator: Migrator, writer: SqlText) = migrator.writeSchemaCreationSql(missing, writer)

        override fun writeRollback(migrator: Migrator, writer: SqlText) {
            for (schema in missing) SchemaObjects.writeDropSchema(writer, schema, CascadeAction.NO_ACTION)
        }

        override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {}

        override fun toString(): String = "Missing schemas: " + missing.joinToString(", ")
    }

    companion object {
        /** The check first, then [others]: Weasel's `WithSchemaCheck`. */
        @JvmStatic
        fun withSchemaCheck(others: List<SchemaObject>): List<SchemaObject> = listOf(SchemaExistenceCheck(others)) + others
    }
}
