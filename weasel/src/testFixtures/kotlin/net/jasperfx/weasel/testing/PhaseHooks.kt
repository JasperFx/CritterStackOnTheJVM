package net.jasperfx.weasel.testing

import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.Phase
import net.jasperfx.weasel.StoreObserver
import java.sql.Connection
import javax.sql.DataSource

/**
 * Test-only adapters for the fault-injection hooks that #10 promoted to [StoreObserver]. The observer deliberately gets
 * no connection (primitive and enum arguments only), so a test that must act on the attempt's connection (find its
 * backend pid, kill it, commit it) wraps the DataSource in a [PhaseTap], which remembers the connection it handed out.
 */
object PhaseHooks {
    /** An observer that only reports phases. */
    @JvmStatic
    fun phases(hook: (Phase, Int) -> Unit): StoreObserver = object : StoreObserver {
        override fun phaseStarted(phase: Phase, attempt: Int) = hook(phase, attempt)
    }

    /** An observer that only reports failed attempts. */
    @JvmStatic
    fun attemptsFailed(hook: (Int, Throwable, Outcome) -> Unit): StoreObserver = object : StoreObserver {
        override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) = hook(attempt, failure, outcome)
    }
}

/**
 * The old `phaseHook(phase, attempt, connection)` shape: a DataSource that remembers the connection it last handed out,
 * and the observer that passes it to [hook] (null at [Phase.Acquire], before there is one). Single-threaded tests only.
 */
class PhaseTap(private val inner: DataSource, private val hook: (Phase, Int, Connection?) -> Unit) : DataSource by inner, StoreObserver {
    @Volatile var current: Connection? = null; private set

    override fun getConnection(): Connection = inner.connection.also { current = it }
    override fun getConnection(username: String?, password: String?): Connection = inner.getConnection(username, password).also { current = it }

    override fun phaseStarted(phase: Phase, attempt: Int) = hook(phase, attempt, if (phase == Phase.Acquire) null else current)
}
