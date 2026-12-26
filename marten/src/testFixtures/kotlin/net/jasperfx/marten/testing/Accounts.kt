package net.jasperfx.marten.testing

import net.jasperfx.weasel.testing.*
import net.jasperfx.weasel.*

import net.jasperfx.marten.*
import java.util.UUID

/** A tiny bank-account decider for the command pipeline's tests (spike 2's). Amounts are unique per command so lost or doubled updates show up. */
object Accounts : Decider<Accounts.Command, Accounts.State> {
    sealed interface Command { val stream: UUID }
    data class Open(override val stream: UUID) : Command
    data class Deposit(override val stream: UUID, val amount: Long) : Command
    data class Withdraw(override val stream: UUID, val amount: Long) : Command

    /** The classes of the events, for whoever is told of them: the decider itself reads and writes JSON. */
    class Opened
    data class Deposited(val amount: Long)
    data class Withdrawn(val amount: Long)
    @JvmField val EVENT_TYPES: List<Class<*>> = listOf(Opened::class.java, Deposited::class.java, Withdrawn::class.java)

    data class State(val opened: Boolean = false, val balance: Long = 0, val events: Int = 0)

    class InsufficientFunds(msg: String) : DomainException(msg)
    class NotOpen(msg: String) : DomainException(msg)

    private val amount = Regex(""""amount":\s*(-?\d+)""")

    override fun streamId(command: Command) = command.stream
    override fun initial() = State()

    override fun evolve(state: State, type: String, json: String): State = when (type) {
        "opened" -> state.copy(opened = true, events = state.events + 1)
        "deposited" -> state.copy(balance = state.balance + amountOf(json), events = state.events + 1)
        "withdrawn" -> state.copy(balance = state.balance - amountOf(json), events = state.events + 1)
        else -> state
    }

    fun amountOf(json: String) = amount.find(json)!!.groupValues[1].toLong()

    override fun decide(command: Command, state: State): List<NewEvent> = when (command) {
        is Open -> if (state.opened) emptyList() else listOf(NewEvent("opened", "{}"))
        is Deposit -> {
            if (!state.opened) throw NotOpen("account ${command.stream} is not open")
            listOf(NewEvent("deposited", """{"amount":${command.amount}}"""))
        }
        is Withdraw -> {
            if (state.balance < command.amount) throw InsufficientFunds("balance ${state.balance} < ${command.amount}")
            listOf(NewEvent("withdrawn", """{"amount":${command.amount}}"""))
        }
    }

    override fun snapshot(state: State) = """{"balance":${state.balance},"events":${state.events}}"""

    private val balance = Regex(""""balance":\s*(-?\d+)""")
    private val eventCount = Regex(""""events":\s*(\d+)""")
    override fun fromSnapshot(json: String) =
        State(opened = true, balance = balance.find(json)!!.groupValues[1].toLong(), events = eventCount.find(json)!!.groupValues[1].toInt())

    /** What the database says about a stream in [PipelineStore]'s schema: event count, sum of deposits, stream version, snapshot balance. */
    data class Persisted(val events: Long, val depositSum: Long, val version: Long, val snapshotBalance: Long?, val distinctAmounts: Long)

    fun persisted(stream: UUID): Persisted = Db.connect().use { c ->
        fun <T> query(sql: String, read: (java.sql.ResultSet) -> T): T =
            c.prepareStatement(sql).use { ps -> ps.setObject(1, stream); ps.executeQuery().use(read) }
        val (events, sum, distinct) = query("select count(*), coalesce(sum((data->>'amount')::bigint) filter (where type = 'deposited'), 0), count(distinct data->>'amount') filter (where type = 'deposited') from command_pipeline.mt_events where stream_id = ?") { rs ->
            rs.next(); Triple(rs.getLong(1), rs.getLong(2), rs.getLong(3))
        }
        val version = query("select coalesce((select version from command_pipeline.mt_streams where id = ?), 0)") { rs -> rs.next(); rs.getLong(1) }
        val snap = query("select (data->>'balance')::bigint from command_pipeline.mt_doc_target where id = ?") { rs -> if (rs.next()) rs.getLong(1) else null }
        Persisted(events, sum, version, snap, distinct)
    }
}
