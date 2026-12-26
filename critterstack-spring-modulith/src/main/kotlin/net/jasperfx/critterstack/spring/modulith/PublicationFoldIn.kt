package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.marten.DocumentSession
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.springframework.context.ApplicationEventPublisher
import org.springframework.modulith.events.core.EventPublicationRepository
import org.springframework.modulith.events.core.EventSerializer
import org.springframework.modulith.events.core.TargetEventPublication
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Timestamp

/**
 * Folds Modulith's publication INSERT into the store's composite (spike 2 Q5, #13): a save that publishes events
 * costs the round trips of the save alone, whatever the number of events and listeners.
 *
 * Two objects share one instance. [PublishIncomingEventsBeforeCommit] publishes through it, so that it knows which event is being
 * published on which session, and the application's `EventPublicationRepository` is the one [wrap] returns. When
 * Modulith stores a publication of that very event, the insert is queued on the session
 * ([DocumentSession.queueOperation]) instead of being sent. Every other publication goes to Modulith's repository:
 * one of the application's own events, one made with no unit of work on the thread, and one a synchronous listener
 * makes while it is told of the store's event, whose transaction may be another one (`REQUIRES_NEW`).
 *
 * For Modulith's JDBC repository on the store's `DataSource`, with the table structure Modulith calls V2 (not
 * `spring.modulith.events.jdbc.use-legacy-structure`). The Spring Boot starter checks both.
 *
 * It relies on Modulith storing a publication on the publishing thread, before `publishEvent` returns.
 */
class PublicationFoldIn @JvmOverloads constructor(
    private val serializer: EventSerializer,
    /** The schema of `event_publication`, or null for the first one on the connection's search path. See [schemaOf]. */
    private val schema: Identifier? = null,
) {
    /** One event being published. [serialized] is kept: each listener has a publication of the same event. */
    private class Publishing(val event: Any, val session: DocumentSession, val outer: Publishing?) {
        var serialized: String? = null
    }

    /** What this thread is publishing: a scope around one synchronous call, not a pool. */
    private val publishing = ThreadLocal<Publishing?>()

    /** Publishes [event], whose payload is [payload], with the publications Modulith stores of the payload on [session]. */
    internal fun publish(payload: Any, event: Any, session: DocumentSession, publisher: ApplicationEventPublisher) {
        val outer = publishing.get()
        publishing.set(Publishing(payload, session, outer))
        try {
            publisher.publishEvent(event)
        } finally {
            if (outer == null) publishing.remove() else publishing.set(outer)
        }
    }

    private fun create(publication: TargetEventPublication): Boolean {
        val current = publishing.get() ?: return false
        if (current.event !== publication.event) return false
        val serialized = current.serialized ?: serializer.serialize(publication.event).toString().also { current.serialized = it }
        current.session.queueOperation(InsertPublication(schema, publication, serialized))
        return true
    }

    /**
     * [repository] with the fold-in in front of `create`. Every other method is Modulith's, default methods and those
     * of a later Modulith included, which is why this is a proxy: Kotlin's `by` does not forward a default method.
     */
    fun wrap(repository: EventPublicationRepository): EventPublicationRepository =
        Proxy.newProxyInstance(EventPublicationRepository::class.java.classLoader, arrayOf(EventPublicationRepository::class.java)) { proxy, method, args ->
            when {
                method == CREATE -> { val publication = args[0] as TargetEventPublication; if (create(publication)) publication else repository.create(publication) }
                method.declaringClass == Any::class.java -> when (method.name) {
                    "equals" -> proxy === args[0]
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> "PublicationFoldIn($repository)"
                }
                else -> try { method.invoke(repository, *(args ?: NO_ARGUMENTS)) } catch (e: InvocationTargetException) { throw e.targetException }
            }
        } as EventPublicationRepository

    companion object {
        private val CREATE: Method = EventPublicationRepository::class.java.getMethod("create", TargetEventPublication::class.java)
        private val NO_ARGUMENTS: Array<Any?> = arrayOfNulls(0)
        private val UNQUOTED = Regex("[A-Za-z_][A-Za-z0-9_$]*")
        private val QUOTED = Regex("\"(?:[^\"]|\"\")+\"")

        /**
         * The schema that [configured], the value of `spring.modulith.events.jdbc.schema`, is to PostgreSQL. Modulith
         * writes the text into its statements as it is, so a plain name is folded to lower case and a name in double
         * quotes is taken as it is written. Null for a schema that is not set or is empty. Throws
         * [IllegalArgumentException] for a text that is not one name.
         */
        @JvmStatic
        fun schemaOf(configured: String?): Identifier? = when {
            configured.isNullOrEmpty() -> null
            UNQUOTED.matches(configured) -> Identifier.of(configured.lowercase(java.util.Locale.ROOT))
            QUOTED.matches(configured) -> Identifier.of(configured.substring(1, configured.length - 1).replace("\"\"", "\""))
            else -> throw IllegalArgumentException("Not the name of a schema: $configured")
        }
    }
}

/** Modulith 2.2's insert of a publication (its JDBC repository's V2 structure), as one statement of the composite. */
internal class InsertPublication(private val schema: Identifier?, private val publication: TargetEventPublication, private val serialized: String) : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) {
        val published = Timestamp.from(publication.publicationDate)
        builder.append("insert into ")
        if (schema != null) builder.appendIdentifier(schema).append(".")
        builder.append("event_publication (id, event_type, listener_id, publication_date, serialized_event, status, completion_attempts, last_resubmission_date) values (")
            .appendParameter(publication.identifier).append(", ").appendParameter(publication.event.javaClass.name).append(", ")
            .appendParameter(publication.targetIdentifier.value).append(", ")
        builder.bindObject(published); builder.append("?, ")
        builder.appendParameter(serialized).append(", ").appendParameter(publication.status.name).append(", 1, ")
        builder.bindObject(published); builder.append("?)")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        if (result.updateCount != 1L) failures.add(IllegalStateException("The insert of an event publication affected ${result.updateCount} rows"))
    }
}
