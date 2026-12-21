package critterstack.weasel

import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SimpleSchemaObjectDelta
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaUtils

/**
 * A sequence: Weasel's `Sequence` (with `SequenceBase`), its DDL. A name part the caller delimited is unquoted on the
 * way in, as Weasel's `PostgresqlObjectName` does. Its existence check and delta are issue #6.
 */
class Sequence @JvmOverloads constructor(identifier: DbObjectName, var startWith: Long? = null) : SchemaObject {
    /** `schema.name`, or `name` in `public`. */
    constructor(name: String) : this(SchemaUtils.parseObjectName(name))

    override val identifier: DbObjectName = SchemaUtils.normalize(identifier)

    /** The increment; PostgreSQL's default (1) when null. EF Core's HiLo depends on it. */
    var incrementBy: Long? = null

    /** The table that owns it (`ALTER SEQUENCE … OWNED BY table.column`), if any. */
    var owner: DbObjectName? = null

    /** The column of [owner] the sequence is bound to. */
    var ownerColumn: String? = null

    /** `CREATE SEQUENCE name[ START n][ INCREMENT BY n];`, then the `OWNED BY` when an owner is set. */
    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writer.append("CREATE SEQUENCE ").appendIdentifier(identifier)
        startWith?.let { writer.append(" START ").appendNumber(it) }
        incrementBy?.let { writer.append(" INCREMENT BY ").appendNumber(it) }
        writer.append(";").appendLine()
        val ownerTable = owner ?: return
        val column = requireNotNull(ownerColumn) { "Sequence ${identifier.qualifiedName} has an owner table but no owner column" }
        writer.append("ALTER SEQUENCE ").appendIdentifier(identifier).append(" OWNED BY ").appendIdentifier(ownerTable)
            .append(".").appendIdentifier(Identifier.of(column)).append(";").appendLine()
    }

    /** Whether the sequence exists: Weasel's `Sequence.ConfigureQueryCommand`. */
    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("select count(*) from information_schema.sequences where sequence_schema = ")
            .appendParameter(identifier.schema.value).append(" and sequence_name = ").appendParameter(identifier.name.value)
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val exists = results.next().use { rs -> rs.next() && rs.getLong(1) > 0 }
        return SimpleSchemaObjectDelta(this, if (exists) SchemaPatchDifference.NONE else SchemaPatchDifference.CREATE)
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP SEQUENCE IF EXISTS ").appendIdentifier(identifier).append(";").appendLine()
    }

    override fun toString(): String = "Sequence: " + identifier.sql
}
