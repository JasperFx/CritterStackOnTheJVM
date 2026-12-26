package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.critterstack.spring.JoinedTransactions
import net.jasperfx.critterstack.spring.SpringStartedTransactions
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.Decider
import net.jasperfx.marten.NewEvent
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.testing.Db
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.context.event.EventListener
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.modulith.events.jdbc.JdbcRepositorySettings
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/**
 * #13: an application with Modulith's JDBC registry, the fold-in and the store's serializer, without the starter. It
 * is no `@Configuration`, so that [SpikeApp], which scans this package, does not find it.
 */
@EnableAutoConfiguration
open class FoldInApp {
    @Bean open fun serializer(dataSource: DataSource): EventSerializer = StoreEventSerializer(PipelineStore.pipeline(dataSource).store.serializer)

    @Bean open fun foldIn(serializer: EventSerializer, settings: JdbcRepositorySettings) = PublicationFoldIn(serializer, PublicationFoldIn.schemaOf(settings.schema))

    @Bean @Primary
    open fun foldingRepository(@Qualifier("jdbcEventPublicationRepository") modulith: EventPublicationRepository, foldIn: PublicationFoldIn): EventPublicationRepository = foldIn.wrap(modulith)

    @Bean open fun listeners(publisher: ApplicationEventPublisher, transactions: PlatformTransactionManager) = Listeners(publisher, transactions)
}

/** An event of the application's own. */
data class Noted(val stream: UUID, val note: String)

/** Two module listeners of the store's events, one of the application's own, and a synchronous one that publishes. */
open class Listeners(private val publisher: ApplicationEventPublisher, private val transactions: PlatformTransactionManager) {
    open val first = ConcurrentLinkedQueue<StreamEvent>()
    open val second = ConcurrentLinkedQueue<StreamEvent>()
    open val notes = ConcurrentLinkedQueue<Noted>()

    /** Streams whose events the first listener refuses. */
    open val refused: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Streams for which the synchronous listener publishes a [Noted] in a transaction of its own. */
    open val noted: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @ApplicationModuleListener
    open fun first(event: StreamEvent) { check(event.stream !in refused) { "refused" }; first.add(event) }

    @ApplicationModuleListener
    open fun second(event: StreamEvent) { second.add(event) }

    @ApplicationModuleListener
    open fun noted(event: Noted) { notes.add(event) }

    @EventListener
    open fun synchronously(event: StreamEvent) {
        if (event.stream !in noted) return
        val own = TransactionTemplate(transactions).also { it.propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
        own.executeWithoutResult { publisher.publishEvent(Noted(event.stream, "in a transaction of its own")) }
    }
}

/** Appends [Bursts.Burst.count] events to a stream. */
object Bursts : Decider<Bursts.Burst, Int> {
    data class Burst(val stream: UUID, val count: Int)

    override fun streamId(command: Burst) = command.stream
    override fun initial() = 0
    override fun evolve(state: Int, type: String, json: String) = state + 1
    override fun decide(command: Burst, state: Int): List<NewEvent> = List(command.count) { NewEvent("burst", """{"number":${state + it}}""") }
    override fun snapshot(state: Int): String = """{"events":$state}"""
    override fun fromSnapshot(json: String): Int = json.filter { it.isDigit() }.toInt()
}

/** One running application, its pipelines in modes B and C, and Modulith's table. */
class FoldInApplication(schema: String, vararg properties: Pair<String, Any>) : AutoCloseable {
    val context: ConfigurableApplicationContext = SpringApplicationBuilder(FoldInApp::class.java).web(WebApplicationType.NONE).properties(
        mapOf<String, Any>(
            "spring.datasource.url" to Db.url(false), "spring.datasource.username" to "postgres", "spring.datasource.password" to "postgres",
            "spring.datasource.hikari.maximum-pool-size" to 6,
            "spring.datasource.hikari.data-source-properties.options" to "-c idle_in_transaction_session_timeout=60s",
            "spring.modulith.events.jdbc.schema" to schema,
            "spring.main.banner-mode" to "off", "spring.threads.virtual.enabled" to true, "logging.level.root" to "ERROR",
        ) + properties).run()

    val dataSource: DataSource = context.getBean(DataSource::class.java)
    val listeners: Listeners = context.getBean(Listeners::class.java)
    val transactions = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java))

    /** Commands in [mode] B or C, with the fold-in, or with Modulith's own inserts. In C each is one transaction of the caller's. */
    fun pipeline(mode: Char, folded: Boolean = true): CommandPipeline = PipelineStore.pipeline(dataSource).also {
        it.eventSink = SpringEventSink(context, if (folded) context.getBean(PublicationFoldIn::class.java) else null)
        it.transactions = if (mode == 'B') SpringStartedTransactions(context.getBean(PlatformTransactionManager::class.java), dataSource) else JoinedTransactions(dataSource)
    }

    fun append(mode: Char, pipeline: CommandPipeline, stream: UUID, count: Int) =
        if (mode == 'B') pipeline.handle(Bursts, Bursts.Burst(stream, count)) else transactions.execute { pipeline.handle(Bursts, Bursts.Burst(stream, count)) }!!

    override fun close() = context.close()
}
