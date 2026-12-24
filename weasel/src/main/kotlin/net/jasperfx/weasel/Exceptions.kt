package net.jasperfx.weasel

import java.sql.SQLException

/** Marten's `MartenCommandException`: the catch-all wrap of a driver failure, carrying the failing SQL. */
class CommandException(
    message: String,
    cause: Throwable?,
    /** The composite, or the attributed statement when known (#5914 / statement 23). */
    val sql: String? = null,
    /** 0-based index of the statement that raised the error, -1 when it could not be attributed. */
    val statementIndex: Int = -1,
) : RuntimeException(message, cause)

/** Domain failures an operation adds to the failure list instead of throwing (baseline §2.4). */
open class DomainException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
/**
 * A write was refused by an optimistic concurrency check: JasperFx's `ConcurrencyException`. [documentType] and [id]
 * are set when a document's version or revision guard raised it. The message names the type and the id, and never a
 * version, a revision or any other bound value.
 */
class ConcurrencyException(message: String, val documentType: Class<*>?, val id: Any?) : DomainException(message) {
    constructor(message: String) : this(message, null, null)

    /** JasperFx's message: `Optimistic concurrency check failed for <type> #<id>`. */
    constructor(documentType: Class<*>, id: Any) : this("Optimistic concurrency check failed for ${documentType.name} #$id", documentType, id)
}
/**
 * An insert of an id that is already stored: JasperFx's `DocumentAlreadyExistsException`. [documentType] and [id] are
 * set when a document session raised it.
 */
class DocumentAlreadyExistsException(message: String, cause: Throwable?, val documentType: Class<*>?, val id: Any?) :
    DomainException(message, cause) {
    constructor(message: String, cause: Throwable?) : this(message, cause, null, null)

    /** JasperFx's message: `Document already exists <type>: <id>`. */
    constructor(documentType: Class<*>, id: Any) : this("Document already exists ${documentType.name}: $id", null, documentType, id)
}
class EventStreamUnexpectedMaxEventIdException(message: String, cause: Throwable?) : DomainException(message, cause)
class ConcurrentUpdateException(message: String, cause: Throwable?) : DomainException(message, cause)

/** More than one domain failure in a unit of work: Marten's `AggregateException`. Never empty in practice. */
class AggregateFailureException(val failures: List<Throwable>) :
    RuntimeException("${failures.size} failures in one unit of work: ${failures.joinToString { it.message ?: it.javaClass.simpleName }}") {
    init { failures.forEach { addSuppressed(it) } }
}

/** #5578/#5583: a session-held transaction already failed; later commands report the first cause, not 25P02. */
class SessionTransactionUnusableException(cause: Throwable) :
    RuntimeException("The session's transaction already failed and cannot be used: ${cause.message}", cause)

/** A wrap of an exception that is NOT a driver exception (e.g. a postprocess bug); retryable like Marten's wrap. */
internal fun SQLException.isServerError(): Boolean =
    this is org.postgresql.util.PSQLException && this.serverErrorMessage != null
