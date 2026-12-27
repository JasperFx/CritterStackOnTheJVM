package net.jasperfx.marten.events

import net.jasperfx.events.StreamAction
import net.jasperfx.weasel.AnswerKeeper
import net.jasperfx.weasel.OperationPage
import net.jasperfx.weasel.StorageOperation

/**
 * Which round trips keep the answers they had been given when the server refuses them (#54), so that the sequence
 * numbers the save drew are known and get their tombstones ([TombstoneWriter]).
 *
 * **The rule: a page takes the handler when a statement stands behind its first one that draws sequence numbers.**
 * Those are the calls of the append function ([AppendEvents]) and, for a start under the `Quick` mode, the insert of
 * each event ([InsertEvent]).
 *
 * - Nothing behind it: a refusal can only be that statement's own, and there is no answer to lose. This is the save
 *   that appends to one stream and writes nothing else, and it is sent as it always was.
 * - Something behind it, another append included: when that is refused, the driver drops the answers in front of it.
 * - A later page never matters. The answers of a page are read before the next one is sent, so whatever happens on
 *   the second page, the numbers of the first are known already.
 *
 * One per store, because what it learns of the connections and the driver holds for the store.
 */
internal class SequenceAnswers : AnswerKeeper() {
    override fun wants(page: OperationPage): Boolean {
        for (k in 0 until page.operationCount) {
            if (keeps(page.operation(k))) return page.lastStatementOf(k) < page.statementCount - 1
        }
        return false
    }

    override fun keeps(operation: StorageOperation): Boolean = operation is AppendEvents || operation is InsertEvent
}

/**
 * The attempts of one save that the retry rules replaced (#54), with the sequence numbers each had drawn.
 *
 * An attempt that is replaced was rolled back and its numbers were not, and the attempt after it draws new ones. When
 * the save succeeds in the end, those numbers stay unfilled, as in Marten, and the store's observer is told. When it
 * fails for good, each event has the last number it is known to have drawn filled, and the observer is told of the rest.
 */
internal class ReplacedAttempts(private val tombstones: TombstoneWriter) {
    private class Attempt(val sequences: LongArray, val unread: Int, val sqlState: String?)

    private val attempts = ArrayList<Attempt>(1)

    /**
     * An attempt at writing [streams] failed with [failure] and another one is about to start. The events forget their
     * numbers, so that one the next attempt does not learn is not taken for a number it drew.
     */
    fun replaced(streams: List<StreamAction>, failure: Throwable) {
        val unread = tombstones.unreadBy(streams, failure)
        val sequences = LongArray(streams.sumOf { it.events().size })
        var i = 0
        for (stream in streams) for (event in stream.events()) {
            sequences[i++] = event.sequence()
            event.sequence(0L)
        }
        attempts.add(Attempt(sequences, unread, tombstones.sqlStateOf(failure)))
    }

    /** The save succeeded: every number of the replaced attempts stays unfilled. */
    fun saved() = tell()

    /** The save failed for good: an event the last attempt told no number takes the last one it is known to have drawn. */
    fun restore(streams: List<StreamAction>) {
        var i = 0
        for (stream in streams) for (event in stream.events()) {
            if (event.sequence() == 0L) attempts.asReversed().firstOrNull { it.sequences[i] != 0L }?.let {
                event.sequence(it.sequences[i])
                it.sequences[i] = 0L
            }
            i++
        }
    }

    /** Tell the observer, once for each attempt, how many of its numbers nothing fills. */
    fun tell() {
        for (attempt in attempts) tombstones.tellUnfilled(attempt.sequences.count { it != 0L } + attempt.unread, attempt.sqlState)
        attempts.clear()
    }
}
