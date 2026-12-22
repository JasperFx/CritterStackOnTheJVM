package net.jasperfx.weasel.schema

/**
 * A migration statement refused for want of privilege (weasel#598): Weasel's `InsufficientDatabasePrivilegeException`.
 * Names the role, the database and the statement, keeps the driver's exception as the cause, and states both
 * remedies.
 */
class InsufficientDatabasePrivilegeException(
    val role: String?,
    val database: String?,
    val statement: String?,
    cause: Throwable,
) : RuntimeException(toMessage(role, database, statement, cause.message ?: cause.toString()), cause) {

    companion object {
        @JvmStatic
        fun toMessage(role: String?, database: String?, statement: String?, providerMessage: String): String {
            val who = if (role.isNullOrEmpty()) "The connection's role" else "The role '$role'"
            val where = if (database.isNullOrEmpty()) "" else " in database '$database'"
            val sb = StringBuilder()
            sb.append(who).append(" does not have permission to apply this schema change").append(where)
                .append(". The database said: ").append(providerMessage)
            if (!statement.isNullOrEmpty()) sb.append(System.lineSeparator()).append("Statement:").append(System.lineSeparator()).append(statement)
            sb.append(System.lineSeparator())
                .append("Either grant the role the privileges it needs (CREATE on the schema, or ownership of the objects ")
                .append("being altered), or pre-provision the schema by running the output of db-patch as a privileged ")
                .append("user and running this application with AutoCreate.None.")
            return sb.toString()
        }
    }
}
