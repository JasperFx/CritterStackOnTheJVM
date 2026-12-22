package net.jasperfx.critterstack.spring

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.weasel.testing.Db
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import javax.sql.DataSource

/**
 * The plain Spring Framework context the module's tests run in: no Spring Boot, as for a user of critterstack-spring
 * without the starter. It reproduces what spike 2's Spring Boot context auto-configured, so the results compare: a
 * Hikari DataSource with the same settings, Boot's `JdbcTransactionManager`, a `JdbcTemplate`, and class-based
 * @Transactional proxies.
 */
@Configuration
@EnableTransactionManagement(proxyTargetClass = true)
open class SpringTestConfig {
    @Bean open fun transactionManager(ds: DataSource) = JdbcTransactionManager(ds)
    @Bean open fun jdbcTemplate(ds: DataSource) = JdbcTemplate(ds)
    @Bean open fun joined(ds: DataSource, jdbc: JdbcTemplate) = JoinedService(ds, jdbc)
}

/** Builds plain Spring contexts with per-test pool settings (pool size, proxy, PostgreSQL options). */
object SpringCtx {
    fun start(proxied: Boolean = true, maxPool: Int = 8, connectionTimeoutMs: Long = 2000,
              pgOptions: String = "-c lock_timeout=300"): ConfigurableApplicationContext {
        // What spike 2 set as spring.datasource.* and spring.datasource.hikari.*.
        val cfg = HikariConfig().apply {
            jdbcUrl = Db.url(proxied)
            driverClassName = "org.postgresql.Driver"
            username = "postgres"
            password = "postgres"
            maximumPoolSize = maxPool
            minimumIdle = 0
            connectionTimeout = connectionTimeoutMs
            initializationFailTimeout = -1
            addDataSourceProperty("binaryTransferEnable", "UUID_ARRAY")
            addDataSourceProperty("socketTimeout", "2")
            addDataSourceProperty("options", pgOptions)
        }
        val ctx = AnnotationConfigApplicationContext()
        ctx.registerBean(DataSource::class.java, java.util.function.Supplier<DataSource> { HikariDataSource(cfg) },
            org.springframework.beans.factory.config.BeanDefinitionCustomizer { it.destroyMethodName = "close" })
        ctx.register(SpringTestConfig::class.java)
        ctx.refresh()
        return ctx
    }
}
