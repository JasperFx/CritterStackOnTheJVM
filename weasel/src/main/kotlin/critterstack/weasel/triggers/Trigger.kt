package critterstack.weasel.triggers

import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.DropAndCreateDelta
import critterstack.weasel.SqlText
import critterstack.weasel.readBack
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SchemaUtils
import java.sql.Connection
import java.util.EnumSet

/** When a trigger fires relative to the statement that caused it: Weasel's `TriggerTiming`. */
enum class TriggerTiming { BEFORE, AFTER, INSTEAD_OF }

/**
 * A statement a trigger fires on: one flag of Weasel's `TriggerEvents`. A trigger holds a set of them; they render
 * in this order (`INSERT OR UPDATE OR DELETE OR TRUNCATE`) whatever order they were added in.
 */
enum class TriggerEvent { INSERT, UPDATE, DELETE, TRUNCATE }

/**
 * A PostgreSQL trigger: Weasel's `Trigger` (with `TriggerBase`). It has no body of its own: [functionCall] is the
 * function to execute (`audit.stamp()`), SQL the developer writes, and that function is a [critterstack.weasel.functions.Function]
 * of its own. A trigger is an independent schema object that names its [target] (weasel#452).
 *
 * The trigger's name is written unqualified (a trigger lives on its table); its schema is the schema of [identifier],
 * which Weasel also keeps. The create statement drops first, guarded, since there is no `CREATE OR REPLACE TRIGGER`
 * before PostgreSQL 14. The delta compares `pg_get_triggerdef` with [createStatement] after [normalizeBody]: CREATE
 * when missing, UPDATE when different (dropped and created again), NONE when the same.
 */
class Trigger(identifier: DbObjectName, target: DbObjectName, val functionCall: String) : SchemaObject {
    /** `schema.name` for each, or a bare name in `public`. */
    constructor(name: String, target: String, functionCall: String) :
        this(SchemaUtils.parseObjectName(name), SchemaUtils.parseObjectName(target), functionCall)

    override val identifier: DbObjectName = SchemaUtils.normalize(identifier)

    /** The table or view the trigger fires on. */
    val target: DbObjectName = SchemaUtils.normalize(target)

    var timing: TriggerTiming = TriggerTiming.BEFORE

    /** The statements it fires on; [TriggerEvent.INSERT] by default. */
    var events: Set<TriggerEvent> = EnumSet.of(TriggerEvent.INSERT)

    /** Once per row (the default) rather than once per statement. */
    var forEachRow: Boolean = true

    /** An optional `WHEN (…)` condition, SQL the developer writes. */
    var condition: String? = null

    /** The single `CREATE TRIGGER` statement: Weasel's `CreateStatement`. */
    fun createStatement(): String = SqlText().also { writeCreateTrigger(it) }.toString()

    private fun writeCreateTrigger(writer: SqlText) {
        writer.append("CREATE TRIGGER ").appendIdentifier(identifier.name).append(" ")
        when (timing) {
            TriggerTiming.BEFORE -> writer.append("BEFORE")
            TriggerTiming.AFTER -> writer.append("AFTER")
            TriggerTiming.INSTEAD_OF -> writer.append("INSTEAD OF")
        }
        writer.append(" ")
        eventList().forEachIndexed { i, e ->
            if (i > 0) writer.append(" OR ")
            when (e) {
                TriggerEvent.INSERT -> writer.append("INSERT")
                TriggerEvent.UPDATE -> writer.append("UPDATE")
                TriggerEvent.DELETE -> writer.append("DELETE")
                TriggerEvent.TRUNCATE -> writer.append("TRUNCATE")
            }
        }
        writer.append(" ON ").appendIdentifier(target)
        if (forEachRow) writer.append(" FOR EACH ROW") else writer.append(" FOR EACH STATEMENT")
        val when_ = condition
        if (!when_.isNullOrEmpty()) writer.append(" WHEN (").appendFragment(when_).append(")")
        writer.append(" EXECUTE FUNCTION ").appendFragment(functionCall.trim().trimEnd(';')).append(";")
    }

    /** [events] in their stable order: Weasel's `EventList`. Refuses an empty set. */
    private fun eventList(): List<TriggerEvent> {
        val ordered = TriggerEvent.entries.filter { it in events }
        check(ordered.isNotEmpty()) {
            "Trigger ${identifier.qualifiedName} declares no events. Set events to at least one of INSERT, UPDATE, DELETE or TRUNCATE."
        }
        return ordered
    }

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writeDropStatement(migrator, writer)
        writeCreateTrigger(writer)
        writer.appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP TRIGGER IF EXISTS ").appendIdentifier(identifier.name).append(" ON ").appendIdentifier(target).append(";").appendLine()
    }

    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("SELECT pg_get_triggerdef(t.oid) FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid ")
            .append("JOIN pg_namespace n ON n.oid = c.relnamespace WHERE NOT t.tgisinternal AND t.tgname = ")
            .appendParameter(identifier.name.value)
            .append(" AND c.relname = ").appendParameter(target.name.value)
            .append(" AND n.nspname = ").appendParameter(target.schema.value)
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val existing = readDefinition(results) ?: return DropAndCreateDelta(this, SchemaPatchDifference.CREATE)
        return DropAndCreateDelta(this, if (matches(existing)) SchemaPatchDifference.NONE else SchemaPatchDifference.UPDATE)
    }

    /** Whether `pg_get_triggerdef`'s rendering is this trigger: Weasel's `Matches`. */
    fun matches(definition: String): Boolean = normalizeBody(definition) == normalizeBody(createStatement())

    /** `pg_get_triggerdef` for this trigger, or null: Weasel's `FetchExistingDefinitionAsync`. */
    fun fetchExistingDefinition(conn: Connection): String? = readBack(conn, this) { readDefinition(it) }

    fun existsInDatabase(conn: Connection): Boolean = fetchExistingDefinition(conn) != null

    override fun allNames(): List<DbObjectName> = listOf(identifier)

    override fun toString(): String = "Trigger: " + identifier.name.sql + " on " + target.sql

    companion object {
        /**
         * Weasel's `TriggerBase.NormalizeBody`: line breaks, tabs and spaces removed, a trailing `;` dropped,
         * upper-cased.
         */
        @JvmStatic
        fun normalizeBody(body: String): String =
            body.replace("\r\n", "").replace("\n", "").replace("\r", "").replace("\t", "").replace(" ", "")
                .trim().trimEnd(';').uppercase()

        private fun readDefinition(results: IntrospectionResults): String? =
            results.next().use { rs -> if (rs.next()) rs.getString(1)?.takeIf { it.isNotBlank() } else null }
    }
}
