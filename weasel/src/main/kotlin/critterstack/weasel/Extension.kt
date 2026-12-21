package critterstack.weasel

import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.ProvisioningSchemaObject
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SimpleSchemaObjectDelta

/**
 * A PostgreSQL extension: Weasel's `Extension`. The name is trimmed and lower-cased, as Weasel does, and written as an
 * [Identifier]. It is there or not: CREATE when missing (`CREATE EXTENSION IF NOT EXISTS`), NONE when installed.
 * The drop cascades, as Weasel's does, and takes everything that uses the extension with it. Its install is
 * provisioning ([ProvisioningSchemaObject], weasel#875): the migrator runs it as a command of its own, under
 * [critterstack.weasel.schema.Migrator.provisioningCommandTimeout].
 */
class Extension(extensionName: String) : ProvisioningSchemaObject {
    val extensionName: String = extensionName.trim().lowercase()

    private val name: Identifier = Identifier.of(this.extensionName)

    /** `public.<name>`, as Weasel reports it. */
    override val identifier: DbObjectName = DbObjectName(Identifier.of("public"), name)

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writer.append("CREATE EXTENSION IF NOT EXISTS ").appendIdentifier(name).append(";").appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP EXTENSION IF EXISTS ").appendIdentifier(name).append(" CASCADE;").appendLine()
    }

    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("select extname from pg_extension where extname = ").appendParameter(extensionName)
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val exists = results.next().use { it.next() }
        return SimpleSchemaObjectDelta(this, if (exists) SchemaPatchDifference.NONE else SchemaPatchDifference.CREATE)
    }

    override fun toString(): String = "Extension: " + name.sql
}
