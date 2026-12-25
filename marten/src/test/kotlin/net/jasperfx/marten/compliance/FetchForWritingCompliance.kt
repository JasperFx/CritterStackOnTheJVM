package net.jasperfx.marten.compliance

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventStream
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.compliance.fixture.ComplianceFetchWritingFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchWritingQuickFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchWritingLiveFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchWritingLiveStringFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchWritingStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

// ---- Fetch-for-writing events and aggregate ----

data class AccountOpened(val owner: String)

data class MoneyDeposited(val amount: BigDecimal) {
    constructor(amount: Int) : this(BigDecimal(amount))
}

data class MoneyWithdrawn(val amount: BigDecimal) {
    constructor(amount: Int) : this(BigDecimal(amount))
}

/** What the fetch-for-writing facts read off an account, whichever identity keys it: C#'s `IComplianceAccount`. */
interface ComplianceAccountState {
    val owner: String
    val balance: BigDecimal
}

/**
 * A deliberately plain self-aggregating type. The point of this suite is the write handle and its concurrency
 * semantics, not the aggregation conventions.
 */
class ComplianceAccount : ComplianceAccountState {
    var id: UUID = UUID(0L, 0L)
    override var owner: String = ""
    override var balance: BigDecimal = BigDecimal.ZERO

    fun apply(e: MoneyDeposited) { balance = balance.add(e.amount) }

    fun apply(e: MoneyWithdrawn) { balance = balance.subtract(e.amount) }

    companion object {
        @JvmStatic
        fun create(e: AccountOpened): ComplianceAccount = ComplianceAccount().also { it.owner = e.owner }
    }
}

/** [ComplianceAccount] on a string-keyed store: the same folding, keyed by the stream's key. */
class StringComplianceAccount : ComplianceAccountState {
    var id: String = ""
    override var owner: String = ""
    override var balance: BigDecimal = BigDecimal.ZERO

    fun apply(e: MoneyDeposited) { balance = balance.add(e.amount) }

    fun apply(e: MoneyWithdrawn) { balance = balance.subtract(e.amount) }

    companion object {
        @JvmStatic
        fun create(e: AccountOpened): StringComplianceAccount = StringComplianceAccount().also { it.owner = e.owner }
    }
}

/**
 * The write handle contract, `fetchForWriting` and `fetchForExclusiveWriting`, plus the concurrency failures they
 * share, for one aggregate lifecycle and one stream identity. JasperFx.Events.ComplianceTests'
 * `Suites/FetchForWritingCompliance.cs` (`FetchForWritingComplianceBase`) at JasperFx 3.35.0.
 *
 * The matrix (jasperfx#1466) is four leaves here: inline and live, Guid-keyed and string-keyed. The asynchronous
 * leaves wait for the daemon. Each fetch fact is C#'s `Direct` row; the `Batched` row waits for the batched fetch.
 * The facts on `fetchManyForWriting`, `writeToAggregate` and the version-checked and exclusive appends are their
 * own nodes'.
 *
 * The concurrency assertions wrap the whole fetch-append-save sequence and assert the shared
 * [ConcurrencyException] rather than the exact derived type or the call that throws, as in C#.
 *
 * Where C# reads the stream's state (`FetchStreamState`), these read the version of the stream's last event, with
 * `fetchStream`: the stream state is the reads node's.
 */
abstract class FetchForWritingComplianceBase<F : StoreFixture, A : ComplianceAccountState>(
    fixture: Class<F>,
    private val accountType: Class<A>,
    /** How this leaf registers the account: as an inline snapshot, or not at all (live). */
    private val inline: Boolean,
) : EventStoreComplianceSuite<F>(fixture) {
    private val keyed: Boolean = accountType == StringComplianceAccount::class.java

    private fun newStreamId(): Any = if (keyed) "account-" + UUID.randomUUID() else UUID.randomUUID()

    private fun anOpenAccount(vararg events: Any): Any {
        val streamId = newStreamId()
        openSession().use { session ->
            val all = ArrayList<Any>()
            all.add(AccountOpened("Hilda"))
            all.addAll(events)
            if (keyed) session.events.startStream(accountType, streamId as String, all) else session.events.startStream(accountType, streamId as UUID, all)
            session.saveChanges()
        }
        return streamId
    }

    private fun fetchForWriting(session: DocumentSession, streamId: Any): EventStream<A> =
        if (keyed) session.events.fetchForWriting(accountType, streamId as String) else session.events.fetchForWriting(accountType, streamId as UUID)

    private fun fetchForWriting(session: DocumentSession, streamId: Any, expectedVersion: Long): EventStream<A> =
        if (keyed) session.events.fetchForWriting(accountType, streamId as String, expectedVersion)
        else session.events.fetchForWriting(accountType, streamId as UUID, expectedVersion)

    private fun fetchForExclusiveWriting(session: DocumentSession, streamId: Any): EventStream<A> =
        if (keyed) session.events.fetchForExclusiveWriting(accountType, streamId as String)
        else session.events.fetchForExclusiveWriting(accountType, streamId as UUID)

    private fun append(session: DocumentSession, streamId: Any, vararg events: Any) {
        if (keyed) session.events.append(streamId as String, *events) else session.events.append(streamId as UUID, *events)
    }

    private fun identityOf(stream: EventStream<A>): Any? = if (keyed) stream.key() else stream.id()

    /** The stream's version: C# reads `FetchStreamState`. */
    private fun streamVersion(session: QuerySession, streamId: Any): Long {
        val events = if (keyed) session.events.fetchStream(streamId as String) else session.events.fetchStream(streamId as UUID)
        return if (events.isEmpty()) 0L else events[events.size - 1].version()
    }

    private fun committedAccount(session: QuerySession, streamId: Any): A? =
        if (inline) session.load(accountType, streamId)
        else if (keyed) session.events.aggregateStream(accountType, streamId as String)
        else session.events.aggregateStream(accountType, streamId as UUID)

    private fun shouldBe(expected: Int, actual: BigDecimal) = assertEquals(0, BigDecimal(expected).compareTo(actual), "expected $expected but was $actual")

    @Test
    fun fetch_for_writing_a_stream_that_does_not_exist_yet() {
        val streamId = newStreamId()

        val session = openSession()
        val stream = fetchForWriting(session, streamId)

        assertNull(stream.aggregate())
        assertEquals(streamId, identityOf(stream))

        // Zero, not null.
        assertEquals(0L, stream.startingVersion())
        assertEquals(0L, stream.currentVersion())

        stream.appendOne(AccountOpened("Hilda"))
        session.saveChanges()

        val account = shouldNotBeNull(committedAccount(session, streamId))
        assertEquals("Hilda", account.owner)
    }

    @Test
    fun fetch_for_writing_an_existing_stream_returns_current_state_and_version() {
        val streamId = anOpenAccount(MoneyDeposited(100), MoneyDeposited(50))

        val session = openSession()
        val stream = fetchForWriting(session, streamId)

        val aggregate = shouldNotBeNull(stream.aggregate())
        shouldBe(150, aggregate.balance)
        assertEquals(3L, stream.startingVersion())
        assertEquals(3L, stream.currentVersion())
    }

    @Test
    fun appending_to_the_handle_advances_current_version_but_not_starting_version() {
        val streamId = anOpenAccount(MoneyDeposited(100))

        val session = openSession()
        val stream = fetchForWriting(session, streamId)

        stream.appendOne(MoneyDeposited(25))
        stream.appendMany(MoneyWithdrawn(5), MoneyWithdrawn(10))

        assertEquals(2L, stream.startingVersion())
        assertEquals(5L, stream.currentVersion())
        assertEquals(3, stream.events().size)

        session.saveChanges()

        assertEquals(5L, streamVersion(session, streamId))
    }

    @Test
    fun fetch_for_writing_with_a_matching_expected_version_commits() {
        val streamId = anOpenAccount(MoneyDeposited(100))

        val session = openSession()
        val stream = fetchForWriting(session, streamId, 2)

        val aggregate = shouldNotBeNull(stream.aggregate())
        shouldBe(100, aggregate.balance)

        stream.appendOne(MoneyDeposited(1))
        session.saveChanges()

        val account = shouldNotBeNull(committedAccount(session, streamId))
        shouldBe(101, account.balance)
    }

    @Test
    fun fetch_for_writing_with_a_stale_expected_version_fails() {
        val streamId = anOpenAccount(MoneyDeposited(100), MoneyDeposited(50))

        assertThrows(ConcurrencyException::class.java) {
            openSession().use { session ->
                // The stream is at version 3, so 2 is a stale read. Whether the store rejects this at fetch time
                // or at commit time is deliberately not pinned.
                val stream = fetchForWriting(session, streamId, 2)
                stream.appendOne(MoneyDeposited(1))
                session.saveChanges()
            }
        }
    }

    @Test
    fun starting_a_stream_a_write_handle_already_created_collides() {
        val streamId = newStreamId()

        val session = openSession()
        val stream = fetchForWriting(session, streamId)
        stream.appendOne(AccountOpened("Hilda"))
        stream.appendMany(MoneyDeposited(100), MoneyWithdrawn(30))
        session.saveChanges()

        assertThrows(ExistingStreamIdCollisionException::class.java) {
            openSession().use { second ->
                if (keyed) second.events.startStream(accountType, streamId as String, AccountOpened("Gunnar"))
                else second.events.startStream(accountType, streamId as UUID, AccountOpened("Gunnar"))
                second.saveChanges()
            }
        }

        val reader = openSession()
        val account = shouldNotBeNull(committedAccount(reader, streamId))
        assertEquals("Hilda", account.owner)
        shouldBe(70, account.balance)
    }

    @Test
    fun fetching_a_new_stream_for_writing_twice_in_one_session_writes_one_stream() {
        val streamId = newStreamId()

        openSession().use { session ->
            val first = fetchForWriting(session, streamId)
            val second = fetchForWriting(session, streamId)
            assertEquals(0L, second.currentVersion())

            first.appendOne(AccountOpened("Hilda"))
            append(session, streamId, MoneyDeposited(10))
            second.appendOne(MoneyDeposited(5))
            session.saveChanges()
        }

        val reader = openSession()
        assertEquals(3L, streamVersion(reader, streamId))

        val account = shouldNotBeNull(committedAccount(reader, streamId))
        assertEquals("Hilda", account.owner)
        shouldBe(15, account.balance)
    }

    @Test
    fun two_writers_racing_on_the_same_starting_version_lose_the_second_write() {
        val streamId = anOpenAccount(MoneyDeposited(100))

        val first = openSession()
        val second = openSession()

        val firstStream = fetchForWriting(first, streamId, 2)
        val secondStream = fetchForWriting(second, streamId, 2)

        firstStream.appendOne(MoneyDeposited(10))
        first.saveChanges()

        secondStream.appendOne(MoneyDeposited(20))
        assertThrows(ConcurrencyException::class.java) { second.saveChanges() }

        // The winner's write stands, the loser's does not.
        val reader = openSession()
        val account = shouldNotBeNull(committedAccount(reader, streamId))
        shouldBe(110, account.balance)
    }

    @Test
    fun a_write_committed_behind_a_handle_fails_its_save() {
        val streamId = anOpenAccount(MoneyDeposited(100))

        val session = openSession()
        val stream = fetchForWriting(session, streamId)
        stream.appendOne(MoneyWithdrawn(40))

        openSession().use { other ->
            append(other, streamId, MoneyDeposited(1))
            other.saveChanges()
        }

        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }

        val reader = openSession()
        shouldBe(101, committedAccount(reader, streamId)!!.balance)
    }

    @Test
    fun fetch_for_exclusive_writing_returns_the_same_state_and_commits() {
        val streamId = anOpenAccount(MoneyDeposited(100))

        val session = openSession()
        val stream = fetchForExclusiveWriting(session, streamId)

        val aggregate = shouldNotBeNull(stream.aggregate())
        shouldBe(100, aggregate.balance)
        assertEquals(2L, stream.startingVersion())

        stream.appendOne(MoneyDeposited(5))
        session.saveChanges()

        val account = shouldNotBeNull(committedAccount(session, streamId))
        shouldBe(105, account.balance)
    }
}

/** Inline, Guid-keyed: the suite's original shape, in the schema `compliance_fetch_writing`. */
class FetchForWritingCompliance : FetchForWritingComplianceBase<ComplianceFetchWritingFixture, ComplianceAccount>(
    ComplianceFetchWritingFixture::class.java, ComplianceAccount::class.java, inline = true)

/** Inline, string-keyed, in `compliance_fetch_writing_string`. */
class StringKeyedFetchForWritingCompliance : FetchForWritingComplianceBase<ComplianceFetchWritingStringFixture, StringComplianceAccount>(
    ComplianceFetchWritingStringFixture::class.java, StringComplianceAccount::class.java, inline = true)

/** Live, Guid-keyed, in `compliance_fetch_writing_live`. */
class LiveFetchForWritingCompliance : FetchForWritingComplianceBase<ComplianceFetchWritingLiveFixture, ComplianceAccount>(
    ComplianceFetchWritingLiveFixture::class.java, ComplianceAccount::class.java, inline = false)

/** Live, string-keyed, in `compliance_fetch_writing_live_string`. */
class StringKeyedLiveFetchForWritingCompliance : FetchForWritingComplianceBase<ComplianceFetchWritingLiveStringFixture, StringComplianceAccount>(
    ComplianceFetchWritingLiveStringFixture::class.java, StringComplianceAccount::class.java, inline = false)

/**
 * Inline and Guid-keyed, a second time under the `Quick` append mode: C#'s
 * `quick_append_fetch_for_writing_compliance` (the `AppendModeAxis`, jasperfx#1467), in
 * `compliance_fetch_writing_quick`.
 */
class QuickAppendFetchForWritingCompliance : FetchForWritingComplianceBase<ComplianceFetchWritingQuickFixture, ComplianceAccount>(
    ComplianceFetchWritingQuickFixture::class.java, ComplianceAccount::class.java, inline = true)
