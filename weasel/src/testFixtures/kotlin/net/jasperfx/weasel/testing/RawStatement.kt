package net.jasperfx.weasel.testing

import net.jasperfx.weasel.*
import org.postgresql.util.ServerErrorMessage

/**
 * SQL written in a test, for tests that need a statement to fail in a particular way. Values go in as `?` parameters
 * ([parameters], bound in order with setObject), never into the text (issue #1). Test-only: the library has no
 * operation that takes arbitrary SQL.
 */
class RawStatement(val sql: String, private val expectRows: Boolean = false, val tag: String? = null, val parameters: List<Any?> = emptyList()) : StorageOperation {
    constructor(sql: String, vararg parameters: Any?) : this(sql, false, null, parameters.toList())

    @JvmField var lastUpdateCount = Long.MIN_VALUE
    @JvmField var rowsSeen = -1
    override val returnsRows get() = expectRows
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(sql) // sql-gate: SQL text written in a test; its values bind as parameters
        for (p in parameters) if (p == null) builder.bindNull(java.sql.Types.OTHER) else builder.bindObject(p)
    }
    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        lastUpdateCount = result.updateCount
        val rs = result.resultSet
        if (rs != null) { var n = 0; while (rs.next()) n++; rowsSeen = n }
    }
    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = tag != null && (sem.table == tag || sem.constraint == tag)
    override fun toString() = "RawStatement($sql)"
}
