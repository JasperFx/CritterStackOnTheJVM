package net.jasperfx.critterstack.spring

import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.marten.testing.Accounts
import net.jasperfx.weasel.testing.Db
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

@SpringBootApplication
@EnableAsync
open class SpikeApp {
    @Bean open fun recorder() = Recorder()

    @Bean open fun joined(ds: DataSource, jdbc: JdbcTemplate) = JoinedService(ds, jdbc)

    /**
     * Modulith's JacksonEventSerializer uses `ObjectProvider<JsonMapper>.getIfAvailable(() -> defaultMapper())`: with
     * no JsonMapper bean it builds a NEW mapper for every event. This bean is the fix, toggled to measure the cost.
     */
    @Bean
    @ConditionalOnProperty("spike.json-mapper-bean", havingValue = "true")
    open fun jsonMapper(): tools.jackson.databind.json.JsonMapper = tools.jackson.databind.json.JsonMapper.builder().build()

    @Bean
    @Primary
    @ConditionalOnProperty("spike.fold-in", havingValue = "true")
    open fun foldingRepository(@Qualifier("jdbcEventPublicationRepository") delegate: EventPublicationRepository, serializer: EventSerializer) =
        FoldingEventPublicationRepository(delegate, serializer)
}

/** The Modulith listener: @Async, REQUIRES_NEW, after commit. */
open class Recorder {
    open val received = ConcurrentLinkedQueue<StreamEvent>()
    @ApplicationModuleListener
    open fun on(e: StreamEvent) { received.add(e) }
}

/** Mode C entry points: the caller's @Transactional, with a pipeline that joins it. */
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

/** Builds Spring Boot contexts with per-test properties (pool size, proxy, fold-in). */
object SpringCtx {
    fun start(proxied: Boolean = true, maxPool: Int = 8, connectionTimeoutMs: Long = 2000, foldIn: Boolean = false,
              extra: Map<String, Any> = emptyMap()): ConfigurableApplicationContext {
        val props = mutableMapOf<String, Any>(
            "spring.datasource.url" to Db.url(proxied),
            "spring.datasource.username" to "postgres",
            "spring.datasource.password" to "postgres",
            "spring.datasource.hikari.maximum-pool-size" to maxPool,
            "spring.datasource.hikari.minimum-idle" to 0,
            "spring.datasource.hikari.connection-timeout" to connectionTimeoutMs,
            "spring.datasource.hikari.initialization-fail-timeout" to -1,
            "spring.datasource.hikari.data-source-properties.binaryTransferEnable" to "UUID_ARRAY",
            "spring.datasource.hikari.data-source-properties.socketTimeout" to "2",
            "spring.datasource.hikari.data-source-properties.options" to "-c lock_timeout=300",
            "spring.modulith.events.jdbc.schema-initialization.enabled" to true,
            "spring.modulith.events.republish-outstanding-events-on-restart" to false,
            "spring.main.banner-mode" to "off",
            "spring.threads.virtual.enabled" to true,
            "logging.level.root" to "WARN",
            "spike.fold-in" to foldIn,
            "spike.json-mapper-bean" to false,
        )
        props.putAll(extra)
        val ctx = SpringApplicationBuilder(SpikeApp::class.java).web(WebApplicationType.NONE).properties(props).run()
        // Db.resetSchema() does not touch Modulith's table; earlier classes leave deliberate incomplete rows behind.
        if (extra["spring.modulith.events.jdbc.schema-initialization.enabled"] != false) Db.exec("truncate event_publication")
        return ctx
    }
}

fun pipelineFor(ds: DataSource, options: PipelineOptions = PipelineOptions.DEFAULTS) = CommandPipeline(ds, options)
