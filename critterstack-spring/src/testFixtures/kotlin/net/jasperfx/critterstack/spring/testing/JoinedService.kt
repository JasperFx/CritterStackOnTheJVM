package net.jasperfx.critterstack.spring.testing

import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.testing.Accounts
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import javax.sql.DataSource

/**
 * Mode C entry points: the caller's @Transactional, with a pipeline that joins it. Registered as a bean in both test
 * contexts: the plain Spring Framework one (critterstack-spring) and the Spring Boot one (critterstack-spring-modulith).
 */
open class JoinedService(private val ds: DataSource, open val jdbc: JdbcTemplate) {
    /** Set by tests. Open: the bean is a CGLIB proxy, and a final accessor would read the proxy's own field. */
    open var pipeline: CommandPipeline? = null

    @Transactional
    open fun deposit(stream: UUID, amount: Long) = pipeline!!.handle(Accounts, Accounts.Deposit(stream, amount))

    @Transactional(isolation = Isolation.SERIALIZABLE)
    open fun depositSerializable(stream: UUID, amount: Long) = pipeline!!.handle(Accounts, Accounts.Deposit(stream, amount))

    @Transactional(readOnly = true)
    open fun depositReadOnly(stream: UUID, amount: Long) = pipeline!!.handle(Accounts, Accounts.Deposit(stream, amount))

    /** Runs arbitrary work in one @Transactional(REQUIRED) scope. */
    @Transactional
    open fun <T> inTransaction(block: () -> T): T = block()

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    open fun <T> requiresNew(block: () -> T): T = block()

    @Transactional(propagation = Propagation.NESTED)
    open fun <T> nested(block: () -> T): T = block()
}
