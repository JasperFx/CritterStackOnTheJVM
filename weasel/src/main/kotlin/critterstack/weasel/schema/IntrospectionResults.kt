package critterstack.weasel.schema

import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * The result sets of one batched introspection command, read in order: the JVM side of Weasel's `DbDataReader` +
 * `NextResult`. Each object reads exactly the result sets its [SchemaObject.configureQueryCommand] appended, in the
 * order it appended them. Update counts between result sets are skipped.
 */
class IntrospectionResults internal constructor(private val statement: PreparedStatement) {
    private var started = false

    /** The next result set. The previous one is closed. */
    fun next(): ResultSet {
        var hasResultSet = if (!started) { started = true; statement.execute() } else statement.moreResults
        while (!hasResultSet && statement.updateCount != -1) hasResultSet = statement.moreResults
        check(hasResultSet) { "The introspection command returned fewer result sets than its objects read" }
        return statement.resultSet
    }
}
