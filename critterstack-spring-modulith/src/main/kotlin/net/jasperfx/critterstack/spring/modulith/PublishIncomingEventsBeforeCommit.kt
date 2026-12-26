package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.events.Event
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.PayloadApplicationEvent
import org.springframework.core.ResolvableType
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * Publishes the events a session appends as Spring application events, just before the save that stores them, so that
 * Spring Modulith's publications are in the same transaction. Wolverine.Marten's listener of the same name: it walks
 * the pending events of the session and publishes each one.
 *
 * Each event is published twice, as Wolverine routes it to handlers of `IEvent<T>` and of `T`:
 *
 * - the event with its metadata, for a listener of `EventEnvelope<OrderPlaced>` (the JVM's `IEvent<T>`);
 * - its data, for a listener of `OrderPlaced`.
 *
 * Modulith keeps a publication for each transactional listener that takes one of the two, and for nothing else. With a
 * [PublicationFoldIn] those inserts ride the save's composite; without one Modulith sends each in a round trip of its
 * own.
 *
 * The event is the very object the save writes: a listener told after the commit reads its version and its sequence.
 * One told sooner reads the version only when it is known before the save: for a start, an append that names its version
 * and a fetch for writing. Otherwise it is 0 there, which in JasperFx stands for "not yet known" and is no version.
 *
 * **Add it to the sessions whose saves belong to a Spring transaction, and not to the store**: the `sessionOptions` of
 * a `CommandPipeline` in the modes B (`SpringStartedTransactions`) and C (`JoinedTransactions`), and those of a
 * `TransactionBoundSession`. The Spring Boot starter does. A save outside a Spring transaction is refused, because
 * Modulith would then write its publications by themselves, before the events and whatever became of them (spike 2 Q4).
 */
class PublishIncomingEventsBeforeCommit @JvmOverloads constructor(
    private val publisher: ApplicationEventPublisher,
    private val foldIn: PublicationFoldIn? = null,
) : DocumentSessionListener {
    override fun beforeSaveChanges(session: DocumentSession) {
        val events = session.pendingChanges.events()
        if (events.isEmpty()) return
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "The events of this session cannot be published: its save is not part of a Spring transaction, so their publications would be stored " +
                "whatever became of the events. Run the command pipeline in one of the Spring transaction modes, or use the transaction-bound DocumentSession."
        }
        for (event in events) {
            val data: Any = event.data()
            // the type argument is erased: without it a listener of EventEnvelope<OrderPlaced> would not be found
            val type = ResolvableType.forClassWithGenerics(Event::class.java, data.javaClass)
            publish(event, PayloadApplicationEvent(this, event, type), session)
            publish(data, data, session)
        }
    }

    private fun publish(payload: Any, event: Any, session: DocumentSession) {
        if (foldIn == null) publisher.publishEvent(event) else foldIn.publish(payload, event, session, publisher)
    }
}
