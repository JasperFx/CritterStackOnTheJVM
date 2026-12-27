package net.jasperfx.weasel.testing

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * [source]'s connections behind a wrapper that hides the driver's: `unwrap` finds nothing, as with some monitoring
 * proxies. weasel's `AnswerKeeper` (#54) cannot keep the answers of a refused round trip on one.
 */
class OpaqueConnections(private val source: DataSource) : DataSource by source {
    override fun getConnection(): Connection {
        val target = source.connection
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "isWrapperFor" -> false
                "unwrap" -> throw SQLException("not a wrapper")
                else -> try { method.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
            }
        } as Connection
    }
}
