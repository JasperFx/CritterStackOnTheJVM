@file:JvmName("SchemaObjectsExtensions")

package critterstack.weasel.schema

import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import java.sql.Connection

/**
 * Weasel's `SchemaObjectsExtensions` (PostgreSQL): create, drop and migrate schema objects and schemas on a
 * connection. Plain static methods for Java; Kotlin also gets the extension functions below.
 */
object SchemaObjects {
    /** `drop schema if exists x CASCADE;`: Weasel's `DropStatementFor`. */
    @JvmStatic
    @JvmOverloads
    fun dropStatementFor(schemaName: String, option: CascadeAction = CascadeAction.CASCADE): String =
        SqlText().also { writeDropSchema(it, schemaName, option) }.toString().trimEnd()

    internal fun writeDropSchema(writer: SqlText, schemaName: String, option: CascadeAction) {
        writer.append("drop schema if exists ").appendIdentifier(Identifier.of(SchemaUtils.unquote(schemaName)))
        when (option) {
            CascadeAction.CASCADE -> writer.append(" CASCADE")
            CascadeAction.RESTRICT -> writer.append(" RESTRICT")
            else -> {}
        }
        writer.append(";").appendLine()
    }

    /** Determine [schemaObject]'s delta and apply it under CREATE_OR_UPDATE: Weasel's `ApplyChangesAsync`. */
    @JvmStatic
    fun applyChanges(schemaObject: SchemaObject, conn: Connection) {
        val migrator = PostgresqlMigrator()
        val migration = SchemaMigration.determine(conn, migrator, listOf(schemaObject))
        migrator.applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)
    }

    /** Run [schemaObject]'s create DDL: Weasel's `CreateAsync`. */
    @JvmStatic
    fun create(schemaObject: SchemaObject, conn: Connection) {
        conn.createStatement().use { it.execute(schemaObject.toCreateSql()) } // sql-gate: DDL written by the schema model (SqlText)
    }

    /** Run [schemaObject]'s drop DDL: Weasel's `DropAsync`. */
    @JvmStatic
    fun drop(schemaObject: SchemaObject, conn: Connection) {
        conn.createStatement().use { it.execute(schemaObject.toDropSql()) } // sql-gate: DDL written by the schema model (SqlText)
    }

    /**
     * Apply [schemaObjects]' migration as [autoCreate] allows, batched by the migrator's parameter budget; false when
     * there was nothing to do: Weasel's `MigrateAsync`.
     */
    @JvmStatic
    @JvmOverloads
    fun migrate(schemaObjects: List<SchemaObject>, conn: Connection, autoCreate: AutoCreate = AutoCreate.CREATE_OR_UPDATE): Boolean {
        val migrator = PostgresqlMigrator()
        val migration = SchemaMigration.determine(conn, migrator, schemaObjects)
        if (migration.difference == SchemaPatchDifference.NONE) return false
        migration.assertPatchingIsValid(autoCreate)
        migrator.applyAll(conn, migration, autoCreate)
        return true
    }

    /** `create schema if not exists`: Weasel's `CreateSchemaAsync` / `EnsureSchemaExists`. */
    @JvmStatic
    fun createSchema(conn: Connection, schemaName: String) {
        conn.createStatement().use { it.execute(PostgresqlMigrator.createSchemaStatementFor(schemaName)) } // sql-gate: built from an Identifier
    }

    /** `drop schema if exists … cascade`: Weasel's `DropSchemaAsync`. */
    @JvmStatic
    fun dropSchema(conn: Connection, schemaName: String) {
        conn.createStatement().use { it.execute(dropStatementFor(schemaName)) } // sql-gate: built from an Identifier
    }

    /** Drop then create: Weasel's `ResetSchemaAsync`. */
    @JvmStatic
    fun resetSchema(conn: Connection, schemaName: String) {
        dropSchema(conn, schemaName)
        createSchema(conn, schemaName)
    }

    /** Every schema in the database, by name: Weasel's `ActiveSchemaNamesAsync`. */
    @JvmStatic
    fun activeSchemaNames(conn: Connection): List<String> =
        conn.createStatement().use { st ->
            st.executeQuery("select nspname from pg_catalog.pg_namespace order by nspname").use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

    /** Whether a non-trigger function of that name exists: Weasel's `FunctionExistsAsync`. */
    @JvmStatic
    fun functionExists(conn: Connection, function: DbObjectName): Boolean =
        conn.prepareStatement(
            "SELECT specific_schema, routine_name FROM information_schema.routines WHERE type_udt_name != 'trigger' and routine_name like ? and specific_schema = ?",
        ).use { ps ->
            ps.setString(1, function.name.value)
            ps.setString(2, function.schema.value)
            ps.executeQuery().use { it.next() }
        }

    /** The user tables, optionally by a `like` pattern and in [schemas]: Weasel's `ExistingTablesAsync`. */
    @JvmStatic
    @JvmOverloads
    fun existingTables(conn: Connection, namePattern: String? = null, schemas: List<String>? = null): List<DbObjectName> {
        val builder = CommandBuilder().append("SELECT schemaname, relname FROM pg_stat_user_tables WHERE true")
        if (!namePattern.isNullOrEmpty()) builder.append(" and relname like ").appendParameter(namePattern)
        if (schemas != null) builder.append(" and schemaname = ANY(").appendParameter(schemas.toTypedArray<String?>()).append(")")
        return readNames(conn, builder)
    }

    /** The non-trigger functions, optionally by a `like` pattern and in [schemas]: Weasel's `ExistingFunctionsAsync`. */
    @JvmStatic
    @JvmOverloads
    fun existingFunctions(conn: Connection, namePattern: String? = null, schemas: List<String>? = null): List<DbObjectName> {
        val builder = CommandBuilder().append("SELECT specific_schema, routine_name FROM information_schema.routines WHERE type_udt_name != 'trigger'")
        if (!namePattern.isNullOrEmpty()) builder.append(" and routine_name like ").appendParameter(namePattern)
        if (schemas != null) builder.append(" and specific_schema = ANY(").appendParameter(schemas.toTypedArray<String?>()).append(")")
        return readNames(conn, builder)
    }

    private fun readNames(conn: Connection, builder: CommandBuilder): List<DbObjectName> =
        conn.prepareStatement(builder.compose(null)).use { ps ->
            builder.bind(ps)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(DbObjectName(rs.getString(1), rs.getString(2))) } }
        }
}

/** Kotlin: `schemaObject.applyChanges(conn)`. */
fun SchemaObject.applyChanges(conn: Connection) = SchemaObjects.applyChanges(this, conn)

/** Kotlin: `schemaObject.create(conn)`. */
fun SchemaObject.create(conn: Connection) = SchemaObjects.create(this, conn)

/** Kotlin: `schemaObject.drop(conn)`. */
fun SchemaObject.drop(conn: Connection) = SchemaObjects.drop(this, conn)

/** Kotlin: `schemaObject.migrate(conn)`. */
@JvmOverloads
fun SchemaObject.migrate(conn: Connection, autoCreate: AutoCreate = AutoCreate.CREATE_OR_UPDATE): Boolean =
    SchemaObjects.migrate(listOf(this), conn, autoCreate)
