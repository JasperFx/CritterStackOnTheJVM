package net.jasperfx.critterstack.spring

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Id
import jakarta.persistence.PostUpdate
import jakarta.persistence.PreUpdate
import jakarta.persistence.Table
import jakarta.persistence.Version
import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.weasel.testing.Db
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.orm.jpa.EntityManagerFactoryUtils
import org.springframework.orm.jpa.EntityManagerHolder
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import javax.sql.DataSource

/** The application's own JPA entity, on the store's database: a unique [code] and an optimistic [version]. */
@Entity
@Table(name = "app_entry", schema = "spring_jpa")
open class AppEntry(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "stream_id") open var streamId: UUID = UUID(0, 0),
    @field:Column(name = "code") open var code: String = "",
    @field:Column(name = "touched") open var touched: Int = 0,
    @field:Version open var version: Int = 0,
) {
    /** Hibernate calls this inside the flush, before it sends the row's UPDATE. */
    @PreUpdate open fun beforeUpdate() { beforeUpdate.getAndSet(null)?.run() }

    /** Hibernate calls this inside the flush, after the row's UPDATE was answered: the last point before COMMIT. */
    @PostUpdate open fun afterUpdate() { afterUpdate.getAndSet(null)?.run() }

    companion object {
        /** Fault hooks, each fired once by the next flushed UPDATE. */
        val beforeUpdate = AtomicReference<Runnable?>()
        val afterUpdate = AtomicReference<Runnable?>()

        fun createTable() = Db.exec(
            "create schema if not exists spring_jpa; drop table if exists spring_jpa.app_entry; " +
                "create table spring_jpa.app_entry (id uuid primary key, stream_id uuid not null, code text not null unique, " +
                "touched integer not null, version integer not null)")
    }
}

/**
 * The remedy the findings measure: the transaction is flushed before it is committed. Mode B calls `commit` while it is
 * still in its Execute phase, so this is what one `status.flush()` of its own, right before `txManager.commit(status)`,
 * would do. Spring's `TransactionStatus.flush()` reaches the EntityManager without a JPA dependency.
 */
class FlushThenCommit(private val manager: JpaTransactionManager) : PlatformTransactionManager by manager {
    override fun commit(status: TransactionStatus) {
        status.flush()
        manager.commit(status)
    }
}

/**
 * What Spring Boot 4.2.1 builds for a JPA application (`JpaBaseConfiguration`, `HibernateJpaConfiguration`), on plain
 * Spring Framework: a `JpaTransactionManager` that finds its EntityManagerFactory, DataSource and dialect itself,
 * Hibernate through `HibernateJpaVendorAdapter`, Boot's naming strategy, and `provider_disables_autocommit` when the
 * pool hands out connections with auto-commit off.
 */
@Configuration
@EnableTransactionManagement(proxyTargetClass = true)
open class JpaTestConfig {
    @Bean open fun entityManagerFactory(ds: DataSource): LocalContainerEntityManagerFactoryBean {
        val factory = LocalContainerEntityManagerFactoryBean()
        factory.dataSource = ds
        factory.jpaVendorAdapter = HibernateJpaVendorAdapter()
        factory.setManagedTypes(PersistenceManagedTypes.of(AppEntry::class.java.name))
        factory.jpaPropertyMap["hibernate.hbm2ddl.auto"] = "none"
        factory.jpaPropertyMap["hibernate.physical_naming_strategy"] = "org.hibernate.boot.model.naming.PhysicalNamingStrategySnakeCaseImpl"
        if (!(ds as HikariDataSource).isAutoCommit) factory.jpaPropertyMap["hibernate.connection.provider_disables_autocommit"] = "true"
        return factory
    }

    @Bean open fun transactionManager() = JpaTransactionManager()
    @Bean open fun jdbcTemplate(ds: DataSource) = JdbcTemplate(ds)
    @Bean open fun joined(ds: DataSource, jdbc: JdbcTemplate) = JoinedService(ds, jdbc)
}

/** [SpringCtx]'s contexts with JPA: the same pool settings, `JpaTransactionManager` instead of `JdbcTransactionManager`. */
object JpaCtx {
    fun start(maxPool: Int = 8, connectionTimeoutMs: Long = 2000, poolAutoCommit: Boolean = true, flushFirst: Boolean = false): ConfigurableApplicationContext {
        val cfg = HikariConfig().apply {
            jdbcUrl = Db.url(proxied = true)
            driverClassName = "org.postgresql.Driver"
            username = "postgres"
            password = "postgres"
            maximumPoolSize = maxPool
            minimumIdle = 0
            connectionTimeout = connectionTimeoutMs
            initializationFailTimeout = -1
            isAutoCommit = poolAutoCommit
            addDataSourceProperty("binaryTransferEnable", "UUID_ARRAY")
            addDataSourceProperty("socketTimeout", "2")
            addDataSourceProperty("options", "-c lock_timeout=300")
        }
        val ctx = AnnotationConfigApplicationContext()
        ctx.registerBean(DataSource::class.java, Supplier<DataSource> { HikariDataSource(cfg) }, BeanDefinitionCustomizer { it.destroyMethodName = "close" })
        ctx.register(JpaTestConfig::class.java)
        if (flushFirst) ctx.registerBean(FlushThenCommit::class.java, Supplier { FlushThenCommit(ctx.getBean(JpaTransactionManager::class.java)) },
            BeanDefinitionCustomizer { it.isPrimary = true })
        ctx.refresh()
        return ctx
    }

    /**
     * [work] with one EntityManager bound to the thread around it, as `OpenEntityManagerInViewInterceptor` binds one for
     * a web request (`spring.jpa.open-in-view`, on by default in a Spring Boot web application).
     */
    fun <R> withOpenEntityManager(ctx: ApplicationContext, work: () -> R): R {
        val factory = ctx.getBean(EntityManagerFactory::class.java)
        val em = factory.createEntityManager()
        TransactionSynchronizationManager.bindResource(factory, EntityManagerHolder(em))
        try {
            return work()
        } finally {
            TransactionSynchronizationManager.unbindResource(factory)
            EntityManagerFactoryUtils.closeEntityManager(em)
        }
    }

    /** What `@PersistenceContext` injects: the transaction's own EntityManager behind a shared proxy. */
    fun entityManager(ctx: ApplicationContext): EntityManager =
        SharedEntityManagerCreator.createSharedEntityManager(ctx.getBean(EntityManagerFactory::class.java))
}
