package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.weasel.testing.Db
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.modulith.events.jdbc.JdbcRepositorySettings
import org.springframework.scheduling.annotation.EnableAsync
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

@SpringBootApplication
@EnableAsync
open class SpikeApp {
    @Bean open fun recorder() = Recorder()

    @Bean open fun joined(ds: DataSource, jdbc: JdbcTemplate) = JoinedService(ds, jdbc)

    /** Modulith's own serializer does not know the event with its metadata, which the recorder listens to. */
    @Bean open fun serializer(ds: DataSource): EventSerializer = StoreEventSerializer(PipelineStore.over(ds))

    /** The fold-in by hand, as an application without the starter has it. */
    @Bean
    @ConditionalOnProperty("spike.fold-in", havingValue = "true")
    open fun foldIn(serializer: EventSerializer, settings: JdbcRepositorySettings) = PublicationFoldIn(serializer, PublicationFoldIn.schemaOf(settings.schema))

    @Bean
    @Primary
    @ConditionalOnProperty("spike.fold-in", havingValue = "true")
    open fun foldingRepository(@Qualifier("jdbcEventPublicationRepository") modulith: EventPublicationRepository, foldIn: PublicationFoldIn): EventPublicationRepository =
        foldIn.wrap(modulith)
}

/** The Modulith listener: @Async, REQUIRES_NEW, after commit. */
open class Recorder {
    open val received = ConcurrentLinkedQueue<EventEnvelope<*>>()
    @ApplicationModuleListener
    open fun on(e: EventEnvelope<*>) { received.add(e) }
    open fun count(stream: UUID): Int = received.count { it.streamId() == stream }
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
        )
        props.putAll(extra)
        val ctx = SpringApplicationBuilder(SpikeApp::class.java).web(WebApplicationType.NONE).properties(props).run()
        // PipelineStore.reset() does not touch Modulith's table; earlier classes leave deliberate incomplete rows behind.
        if (extra["spring.modulith.events.jdbc.schema-initialization.enabled"] != false) Db.exec("truncate event_publication")
        return ctx
    }
}

/** A pipeline whose appended events are published in [ctx], with the publications folded in where there is a [foldIn]. */
fun publishingPipeline(ctx: ApplicationContext, options: PipelineOptions = PipelineOptions.DEFAULTS, foldIn: PublicationFoldIn? = null): CommandPipeline =
    PipelineStore.pipeline(ctx.getBean(DataSource::class.java), options, listOf(PublishIncomingEventsBeforeCommit(ctx, foldIn)))
