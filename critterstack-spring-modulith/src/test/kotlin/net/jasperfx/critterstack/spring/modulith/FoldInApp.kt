package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.critterstack.spring.JoinedTransactions
import net.jasperfx.critterstack.spring.SpringStartedTransactions
import net.jasperfx.critterstack.spring.TransactionBoundSession
import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.Decider
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.NewEvent
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.WriteRetryRuleSet
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.weasel.schema.AutoCreate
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
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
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
    /** [PipelineStore]'s schema, with the decider's event registered: nothing appends it as an object first. */
    @Bean open fun store(dataSource: DataSource): DocumentStore = PipelineStore.builder(dataSource).autoCreate(AutoCreate.NONE)
        .events { it.addEventType(BurstCounted::class.java) }
        .projections { it.add(Orders(), ProjectionLifecycle.LIVE) }
        .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
        .buildStore()

    @Bean open fun serializer(store: DocumentStore): EventSerializer = StoreEventSerializer(store)

    @Bean open fun foldIn(serializer: EventSerializer, settings: JdbcRepositorySettings) = PublicationFoldIn(serializer, PublicationFoldIn.schemaOf(settings.schema))

    @Bean @Primary
    open fun foldingRepository(@Qualifier("jdbcEventPublicationRepository") modulith: EventPublicationRepository, foldIn: PublicationFoldIn): EventPublicationRepository = foldIn.wrap(modulith)

    @Bean open fun listeners(publisher: ApplicationEventPublisher, transactions: PlatformTransactionManager) = Listeners(publisher, transactions)
}

/** An event of the application's own. */
data class Noted(val stream: UUID, val note: String)

/** The event [Bursts] appends, as JSON. */
data class BurstCounted(val stream: UUID, val number: Int)

/** Events appended as objects. Nobody listens to [OrderChecked]. */
interface OrderEvent { val order: UUID }
data class OrderPlaced(override val order: UUID, val quantity: Int) : OrderEvent
data class OrderChecked(override val order: UUID) : OrderEvent

/** What a fetch for writing reads. */
class Order { @JvmField var id: UUID? = null; @JvmField var quantity: Int = 0 }
class Orders : SingleStreamProjection<Order, UUID, Any>() {
    override fun evolve(snapshot: Order?, id: UUID, event: EventEnvelope<out Any>): Order =
        (snapshot ?: Order()).also { it.quantity += (event.data() as? OrderPlaced)?.quantity ?: 0 }
}

/**
 * A module listener of the event with its metadata and one of the event alone, for each event; one of an event of the
 * application's own; and a synchronous one that publishes.
 */
open class Listeners(private val publisher: ApplicationEventPublisher, private val transactions: PlatformTransactionManager) {
    open val first = ConcurrentLinkedQueue<EventEnvelope<BurstCounted>>()
    open val second = ConcurrentLinkedQueue<BurstCounted>()
    open val envelopes = ConcurrentLinkedQueue<EventEnvelope<OrderPlaced>>()
    open val placed = ConcurrentLinkedQueue<OrderPlaced>()
    open val beforeCommit = ConcurrentLinkedQueue<OrderPlaced>()
    open val notes = ConcurrentLinkedQueue<Noted>()

    /** Streams whose events the first listener refuses. */
    open val refused: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Orders the synchronous listener refuses, inside the save. */
    open val vetoed: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Streams for which the synchronous listener publishes a [Noted] in a transaction of its own. */
    open val noted: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @ApplicationModuleListener
    open fun first(event: EventEnvelope<BurstCounted>) { check(event.streamId() !in refused) { "refused" }; first.add(event) }

    @ApplicationModuleListener
    open fun second(event: BurstCounted) { second.add(event) }

    @ApplicationModuleListener
    open fun noted(event: Noted) { notes.add(event) }

    @ApplicationModuleListener
    open fun placed(event: EventEnvelope<OrderPlaced>) { check(event.streamId() !in refused) { "refused" }; envelopes.add(event) }

    @ApplicationModuleListener
    open fun placed(event: OrderPlaced) { placed.add(event) }

    @EventListener
    open fun vetoing(event: OrderPlaced) { check(event.order !in vetoed) { "vetoed" } }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    open fun beforeCommit(event: OrderPlaced) { beforeCommit.add(event) }

    @EventListener
    open fun synchronously(event: BurstCounted) {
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
    override fun decide(command: Burst, state: Int): List<NewEvent> = List(command.count) { NewEvent("burst_counted", """{"stream":"${command.stream}","number":${state + it}}""") }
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

    val store: DocumentStore = context.getBean(DocumentStore::class.java)

    /** The options of sessions whose events are published, with the fold-in, or with Modulith's own inserts. */
    fun publishing(folded: Boolean = true): SessionOptions = SessionOptions.builder()
        .listener(PublishIncomingEventsBeforeCommit(context, if (folded) context.getBean(PublicationFoldIn::class.java) else null)).build()

    /** Mode C's session, as an application injects it. */
    val session: DocumentSession = TransactionBoundSession(store, publishing())

    /** Commands in [mode] B or C. In C each is one transaction of the caller's. */
    fun pipeline(mode: Char, folded: Boolean = true): CommandPipeline = CommandPipeline.builder(store).sessionOptions(publishing(folded))
        .transactionStrategy(if (mode == 'B') SpringStartedTransactions(context.getBean(PlatformTransactionManager::class.java), dataSource) else JoinedTransactions(dataSource))
        .build()

    /** [work] as its caller runs it in [mode]: in a transaction of the caller's in C. */
    fun <T : Any> call(mode: Char, work: () -> T): T = if (mode == 'B') work() else transactions.execute { work() }!!

    fun append(mode: Char, pipeline: CommandPipeline, stream: UUID, count: Int) = call(mode) { pipeline.handle(Bursts, Bursts.Burst(stream, count)) }

    /** [work] on the session of a command. */
    fun execute(mode: Char, pipeline: CommandPipeline = pipeline(mode), work: (DocumentSession) -> Unit) { call(mode) { pipeline.execute("", SessionHandler<String, String> { c, s -> work(s); c }) } }

    /** Another writer's burst, on a transaction of its own and with nobody told. */
    fun byAnother(stream: UUID) { CommandPipeline.builder(store).options(PipelineOptions.builder().allowAmbientTransaction(true).build()).build().handle(Bursts, Bursts.Burst(stream, 1)) }

    override fun close() = context.close()
}
