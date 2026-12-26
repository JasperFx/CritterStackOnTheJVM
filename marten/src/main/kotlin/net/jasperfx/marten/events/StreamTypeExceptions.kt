package net.jasperfx.marten.events

import net.jasperfx.events.NonExistentStreamException

/**
 * A stream was started with no stream type in a store that asks for one
 * (`events.useMandatoryStreamTypeDeclaration`): Marten's `StreamTypeMissingException`, raised at the call.
 */
class StreamTypeMissingException : RuntimeException(
    "A stream type declaration is required when starting a new event stream because of the " +
        "useMandatoryStreamTypeDeclaration setting. Use one of the startStream calls that take the aggregate type " +
        "(startStream(aggregateType, id, events), startNewStream(aggregateType, events)).",
)

/**
 * A plain append that names no stream type would have started its stream, in a store that asks every new stream
 * for one (`events.useMandatoryStreamTypeDeclaration`): Marten's `MandatoryStreamTypeAppendException` (marten#6325),
 * raised by the save. It is a [NonExistentStreamException], so one catch sees both, with a message that says what
 * happened and does not name `appendOptimistic` or `appendExclusive`, neither of which was called.
 */
class MandatoryStreamTypeAppendException internal constructor(id: Any) : NonExistentStreamException(
    "Event stream '$id' does not exist, and this append would start it without a stream type. " +
        "useMandatoryStreamTypeDeclaration requires every new stream to declare its stream type: start it with " +
        "startStream(aggregateType, id, events), or set the aggregate type on the append " +
        "(StreamAction.aggregateType(type)) before saving.",
    id,
)

/**
 * A stream changed after `projectLatestForCommit` said what the save would write for it, so the save would write
 * something else: Marten's `InvalidStreamOperationException`, raised by the save, which writes nothing.
 */
class InvalidStreamOperationException internal constructor(message: String) : RuntimeException(message)
