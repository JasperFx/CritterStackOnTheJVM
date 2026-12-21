package critterstack.storage.testing

import critterstack.storage.*
import critterstack.weasel.*
import java.sql.ResultSet

/** A handler that writes TWO statements (Include-style) and reads both. Test-only: it takes SQL written in a test. */
class TwoStatementHandler(val first: String, val second: String) : QueryHandler<Pair<Long, Long>> {
    private var a = 0L
    override val statementCount get() = 2
    override fun configureCommand(builder: CommandBuilder) {
        builder.appendTemplate(first) // sql-gate: SQL text written in a test
        builder.startNewCommand()
        builder.appendTemplate(second) // sql-gate: SQL text written in a test
    }
    override fun handle(rs: ResultSet, index: Int): Pair<Long, Long>? {
        rs.next()
        return if (index == 0) { a = rs.getLong(1); null } else a to rs.getLong(1)
    }
}
