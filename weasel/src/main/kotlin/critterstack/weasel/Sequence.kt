package critterstack.weasel

import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObject

/** A sequence: Weasel's `Sequence`, its DDL. */
class Sequence @JvmOverloads constructor(override val identifier: DbObjectName, var startWith: Long? = null) : SchemaObject {
    constructor(name: String) : this(DbObjectName.parse(name))

    var incrementBy: Long? = null

    /** The table that owns it (`OWNED BY table.column`), if any. */
    var owner: DbObjectName? = null
    var ownerColumn: String? = null

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writer.append("CREATE SEQUENCE ").appendIdentifier(identifier)
        startWith?.let { writer.append(" START ").appendNumber(it) }
        incrementBy?.let { writer.append(" INCREMENT BY ").appendNumber(it) }
        writer.append(";").appendLine()
        val ownerTable = owner
        val column = ownerColumn
        if (ownerTable != null && column != null) {
            writer.append("ALTER SEQUENCE ").appendIdentifier(identifier).append(" OWNED BY ").appendIdentifier(ownerTable)
                .append(".").appendIdentifier(Identifier.of(column)).append(";").appendLine()
        }
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP SEQUENCE IF EXISTS ").appendIdentifier(identifier).append(";").appendLine()
    }
}
