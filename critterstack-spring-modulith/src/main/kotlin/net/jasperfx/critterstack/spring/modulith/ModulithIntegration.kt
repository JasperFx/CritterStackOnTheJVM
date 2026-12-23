package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.Identifier
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.NewEvent
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.springframework.context.ApplicationEventPublisher
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.modulith.events.core.TargetEventPublication
import java.sql.Timestamp
import java.util.UUID

/** The Spring application event published for each appended event. */
data class StreamEvent(val stream: UUID, val type: String, val json: String, val version: Long)

/**
 * Publishes appended events as Spring application events INSIDE the transaction (modes B and C), so Modulith's
 * registry writes its publication rows in the same commit. With [foldIn], the publication inserts are queued on the
 * command's session ([DocumentSession.queueOperation]) through [FoldingEventPublicationRepository], so they ride its
 * composite instead of being executed one by one.
 *
 * Only for modes B (`SpringStartedTransactions`) and C (`JoinedTransactions`). In mode A (owned) there is no Spring
 * transaction: Modulith writes the publication row on another, autocommitted connection before the append, and the
 * transactional listener never runs, so a re-run leaves phantom publications (spike 2 Q4). The sink does not check
 * this itself; the Spring Boot starter refuses mode A with a Modulith sink (#12).
 */
class SpringEventSink(private val publisher: ApplicationEventPublisher, private val foldIn: Boolean = false) : CommandPipeline.EventSink {
    override fun publish(stream: UUID, events: List<NewEvent>, firstVersion: Long, session: DocumentSession) {
        if (foldIn) CurrentSession.set(session)
        try {
            for (i in events.indices) publisher.publishEvent(StreamEvent(stream, events[i].type, events[i].json, firstVersion + i))
        } finally {
            if (foldIn) CurrentSession.remove()
        }
    }
}

/**
 * The session whose unit of work is being built on this thread, for the fold-in. A ThreadLocal, set and removed around
 * one synchronous publishEvent call: Modulith calls `create()` on the publishing thread. Not a pool (JEP 444's
 * concern), just a scope.
 */
object CurrentSession : ThreadLocal<DocumentSession?>()

/**
 * Folds Modulith's publication INSERT into the store's composite: when a command's session is publishing on this
 * thread, `create()` queues an operation on it instead of executing its own statement; otherwise it delegates.
 * Registered as the @Primary EventPublicationRepository (Modulith's JDBC bean is not @ConditionalOnMissingBean).
 */
class FoldingEventPublicationRepository(
    private val delegate: EventPublicationRepository,
    private val serializer: EventSerializer,
    private val table: Identifier = Identifier.of("event_publication"),
) : EventPublicationRepository by delegate {
    override fun create(publication: TargetEventPublication): TargetEventPublication {
        val session = CurrentSession.get() ?: return delegate.create(publication)
        session.queueOperation(InsertPublication(table, publication, serializer.serialize(publication.event).toString()))
        return publication
    }
}

/** Modulith 2.2's V2 insert, as one statement of the composite. */
class InsertPublication(private val table: Identifier, private val p: TargetEventPublication, private val serialized: String) : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(table)
            .append(" (id, event_type, listener_id, publication_date, serialized_event, status, completion_attempts, last_resubmission_date) values (")
            .appendParameter(p.identifier).append(", ").appendParameter(p.event.javaClass.name).append(", ")
            .appendParameter(p.targetIdentifier.value).append(", ")
        builder.bindObject(Timestamp.from(p.publicationDate)); builder.append("?, ")
        builder.appendParameter(serialized).append(", ").appendParameter(p.status.name).append(", 1, ")
        builder.bindObject(Timestamp.from(p.publicationDate)); builder.append("?)")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount != 1L) failures.add(IllegalStateException("publication insert affected ${result.updateCount} rows"))
    }
}
