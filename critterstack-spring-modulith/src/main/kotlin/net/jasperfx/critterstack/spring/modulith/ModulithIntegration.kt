package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.NewEvent
import org.springframework.context.ApplicationEventPublisher
import java.util.UUID

/** The Spring application event published for each appended event. */
data class StreamEvent(val stream: UUID, val type: String, val json: String, val version: Long)

/**
 * Publishes appended events as Spring application events INSIDE the transaction (modes B and C), so Modulith's
 * registry writes its publication rows in the same commit. With a [PublicationFoldIn] those inserts ride the
 * command's composite; without one Modulith sends them itself, one round trip for each event.
 *
 * Only for modes B (`SpringStartedTransactions`) and C (`JoinedTransactions`). In mode A (owned) there is no Spring
 * transaction: Modulith writes the publication row on another, autocommitted connection before the append, and the
 * transactional listener never runs, so a re-run leaves phantom publications (spike 2 Q4). The sink does not check
 * this itself; the Spring Boot starter refuses mode A with a Modulith sink (#12).
 */
class SpringEventSink @JvmOverloads constructor(
    private val publisher: ApplicationEventPublisher,
    private val foldIn: PublicationFoldIn? = null,
) : CommandPipeline.EventSink {
    override fun publish(stream: UUID, events: List<NewEvent>, firstVersion: Long, session: DocumentSession) {
        for (i in events.indices) {
            val event = StreamEvent(stream, events[i].type, events[i].json, firstVersion + i)
            if (foldIn == null) publisher.publishEvent(event) else foldIn.publish(event, session, publisher)
        }
    }
}
