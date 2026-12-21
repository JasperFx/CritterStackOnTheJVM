package critterstack.weasel.schema

/** How DDL is laid out: Weasel's `SqlFormatting`. */
enum class SqlFormatting { PRETTY, CONCISE }

/** Whether `CREATE TABLE` drops first or guards with `IF NOT EXISTS`: Weasel's `CreationStyle`. */
enum class CreationStyle { DROP_THEN_CREATE, CREATE_IF_NOT_EXISTS }

/** `SECURITY INVOKER` or `SECURITY DEFINER` for generated functions: Weasel's `SecurityRights`. */
enum class SecurityRights { INVOKER, DEFINER }

/** A foreign key's `ON DELETE` / `ON UPDATE` action: Weasel's `CascadeAction`. */
enum class CascadeAction { NO_ACTION, RESTRICT, CASCADE, SET_NULL, SET_DEFAULT }

/**
 * The rules DDL is written under: the DDL half of Weasel's `Migrator`. Applying changes, diffing and introspection
 * are issue #6.
 */
open class Migrator(
    @JvmField var formatting: SqlFormatting = SqlFormatting.PRETTY,
    @JvmField var tableCreation: CreationStyle = CreationStyle.CREATE_IF_NOT_EXISTS,
    @JvmField var upsertRights: SecurityRights = SecurityRights.INVOKER,
    @JvmField var role: String? = null,
    @JvmField var isTransactional: Boolean = true,
) {
    companion object {
        /** Template token for the object's schema: Weasel's `Migrator.SCHEMA`. */
        const val SCHEMA: String = "%SCHEMA%"

        /** Template token for the function's name: Weasel's `Migrator.FUNCTION`. */
        const val FUNCTION: String = "%FUNCTION%"

        /** Template token for the function's signature, `schema.name(types)`: Weasel's `Migrator.SIGNATURE`. */
        const val SIGNATURE: String = "%SIGNATURE%"
    }
}

/** Weasel's `PostgresqlMigrator`, for DDL. */
class PostgresqlMigrator @JvmOverloads constructor(
    formatting: SqlFormatting = SqlFormatting.PRETTY,
    tableCreation: CreationStyle = CreationStyle.CREATE_IF_NOT_EXISTS,
) : Migrator(formatting, tableCreation)
