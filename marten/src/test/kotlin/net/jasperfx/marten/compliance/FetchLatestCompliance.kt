package net.jasperfx.marten.compliance

import net.jasperfx.events.EventStream
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.compliance.fixture.ComplianceFetchLatestFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchLatestLiveFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchLatestLiveStringFixture
import net.jasperfx.marten.compliance.fixture.ComplianceFetchLatestStringFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.math.BigDecimal
import java.util.UUID

// ---- Fetch-latest events and aggregate ----

data class TabOpened(val customer: String)

data class DrinkOrdered(val price: BigDecimal) {
    constructor(price: Int) : this(BigDecimal(price))
}

data class TabClosed(val note: String? = null)

/** What the fetch-latest facts read off a tab, whichever identity keys it. */
interface ComplianceTabState {
    val customer: String
    val total: BigDecimal
    val closed: Boolean
}

/** Kept as an inline snapshot or registered nowhere, one per leaf of the suite. */
class ComplianceTab : ComplianceTabState {
    var id: UUID = UUID(0L, 0L)
    override var customer: String = ""
    override var total: BigDecimal = BigDecimal.ZERO
    override var closed: Boolean = false

    fun apply(e: DrinkOrdered) { total = total.add(e.price) }

    fun apply(@Suppress("UNUSED_PARAMETER") e: TabClosed) { closed = true }

    companion object {
        @JvmStatic
        fun create(e: TabOpened): ComplianceTab = ComplianceTab().also { it.customer = e.customer }
    }
}

/** [ComplianceTab] on a string-keyed store: the same folding, keyed by the stream's key. */
class StringComplianceTab : ComplianceTabState {
    var id: String = ""
    override var customer: String = ""
    override var total: BigDecimal = BigDecimal.ZERO
    override var closed: Boolean = false

    fun apply(e: DrinkOrdered) { total = total.add(e.price) }

    fun apply(@Suppress("UNUSED_PARAMETER") e: TabClosed) { closed = true }

    companion object {
        @JvmStatic
        fun create(e: TabOpened): StringComplianceTab = StringComplianceTab().also { it.customer = e.customer }
    }
}

/**
 * `fetchLatest` and `projectLatest` for one aggregate lifecycle and one stream identity: JasperFx.Events.ComplianceTests'
 * `Suites/FetchLatestCompliance.cs` (`FetchLatestComplianceBase`) at JasperFx 3.35.0. The answer does not depend on how
 * the aggregate is kept, so every fact runs inline and live, Guid-keyed and string-keyed; the asynchronous leaves
 * wait for the daemon.
 */
abstract class FetchLatestComplianceBase<F : StoreFixture, A : ComplianceTabState>(
    fixture: Class<F>,
    private val tabType: Class<A>,
) : EventStoreComplianceSuite<F>(fixture) {
    private val keyed: Boolean = tabType == StringComplianceTab::class.java

    private fun newStreamId(): Any = if (keyed) "tab-" + UUID.randomUUID() else UUID.randomUUID()

    private fun startStream(session: DocumentSession, streamId: Any, events: List<Any>) {
        if (keyed) session.events.startStream(tabType, streamId as String, events) else session.events.startStream(tabType, streamId as UUID, events)
    }

    private fun append(session: DocumentSession, streamId: Any, vararg events: Any) {
        if (keyed) session.events.append(streamId as String, *events) else session.events.append(streamId as UUID, *events)
    }

    private fun aTab(vararg extra: Any): Any {
        val streamId = newStreamId()
        openSession().use { session ->
            startStream(session, streamId, listOf<Any>(TabOpened("Ada")) + extra)
            session.saveChanges()
        }
        return streamId
    }

    private fun fetchForWriting(session: DocumentSession, streamId: Any): EventStream<A> =
        if (keyed) session.events.fetchForWriting(tabType, streamId as String) else session.events.fetchForWriting(tabType, streamId as UUID)

    private fun fetchLatest(session: DocumentSession, streamId: Any, style: FetchStyle = FetchStyle.DIRECT): A? = when (style) {
        FetchStyle.DIRECT ->
            if (keyed) session.events.fetchLatest(tabType, streamId as String) else session.events.fetchLatest(tabType, streamId as UUID)
        FetchStyle.BATCHED -> session.batched {
            if (keyed) it.fetchLatest(tabType, streamId as String) else it.fetchLatest(tabType, streamId as UUID)
        }
    }

    private fun projectLatest(session: DocumentSession, streamId: Any): A? =
        if (keyed) session.events.projectLatest(tabType, streamId as String) else session.events.projectLatest(tabType, streamId as UUID)

    private fun shouldBe(expected: Int, actual: BigDecimal) = assertEquals(0, BigDecimal(expected).compareTo(actual), "expected $expected but was $actual")

    @ParameterizedTest
    @EnumSource
    fun fetch_latest_returns_the_current_aggregate(style: FetchStyle) {
        val streamId = aTab(DrinkOrdered(4), DrinkOrdered(6))

        val session = openSession()
        val tab = shouldNotBeNull(fetchLatest(session, streamId, style))

        assertEquals("Ada", tab.customer)
        shouldBe(10, tab.total)
    }

    @ParameterizedTest
    @EnumSource
    fun fetch_latest_for_an_unknown_stream_is_null(style: FetchStyle) {
        val session = openSession()
        assertNull(fetchLatest(session, newStreamId(), style))
    }

    @ParameterizedTest
    @EnumSource
    fun fetch_latest_after_fetch_for_writing_and_save_is_not_stale(style: FetchStyle) {
        val streamId = aTab(DrinkOrdered(4))

        val session = openSession()

        val stream = fetchForWriting(session, streamId)
        shouldBe(4, shouldNotBeNull(stream.aggregate()).total)

        stream.appendOne(DrinkOrdered(6))
        session.saveChanges()

        val tab = shouldNotBeNull(fetchLatest(session, streamId, style))
        shouldBe(10, tab.total)
    }

    @ParameterizedTest
    @EnumSource
    fun fetch_latest_after_fetch_for_writing_a_new_stream_and_save_is_not_stale(style: FetchStyle) {
        val streamId = newStreamId()

        val session = openSession()

        val stream = fetchForWriting(session, streamId)
        assertNull(stream.aggregate())

        stream.appendMany(TabOpened("Ada"), DrinkOrdered(4), DrinkOrdered(6))
        session.saveChanges()

        val tab = shouldNotBeNull(fetchLatest(session, streamId, style))
        assertEquals("Ada", tab.customer)
        shouldBe(10, tab.total)
    }

    @Test
    fun fetch_latest_agrees_with_a_live_fold_of_the_same_stream() {
        val streamId = aTab(DrinkOrdered(4), DrinkOrdered(6))

        val session = openSession()
        val fetched = shouldNotBeNull(fetchLatest(session, streamId))
        val folded = shouldNotBeNull(
            if (keyed) session.events.aggregateStream(tabType, streamId as String) else session.events.aggregateStream(tabType, streamId as UUID),
        )

        assertEquals(0, fetched.total.compareTo(folded.total))
        assertEquals(fetched.customer, folded.customer)
    }

    @ParameterizedTest
    @EnumSource
    fun fetch_latest_reflects_a_later_append(style: FetchStyle) {
        val streamId = aTab(DrinkOrdered(4))

        openSession().use { writer ->
            append(writer, streamId, DrinkOrdered(6), TabClosed())
            writer.saveChanges()
        }

        val session = openSession()
        val tab = shouldNotBeNull(fetchLatest(session, streamId, style))
        shouldBe(10, tab.total)
        assertTrue(tab.closed)
    }

    @Test
    fun one_batch_answers_fetch_latest_for_several_streams() {
        val first = aTab(DrinkOrdered(4))
        val missing = newStreamId()
        val second = aTab(DrinkOrdered(6), TabClosed())

        val session = openSession()
        val batch = session.createBatchQuery()
        val firstTab = batch.events.fetchLatest(tabType, first)
        val missingTab = batch.events.fetchLatest(tabType, missing)
        val secondTab = batch.events.fetchLatest(tabType, second)
        batch.execute()

        shouldBe(4, firstTab.get()!!.total)
        assertNull(missingTab.get())
        assertTrue(secondTab.get()!!.closed)
        shouldBe(6, secondTab.get()!!.total)
    }

    @Test
    fun project_latest_agrees_with_fetch_latest() {
        val streamId = aTab(DrinkOrdered(4), DrinkOrdered(6))

        val session = openSession()
        val fetched = shouldNotBeNull(fetchLatest(session, streamId))
        val projected = shouldNotBeNull(projectLatest(session, streamId))

        assertEquals(0, fetched.total.compareTo(projected.total))
        assertEquals(fetched.closed, projected.closed)
    }

    @Test
    fun project_latest_includes_events_pending_in_the_session() {
        val streamId = newStreamId()

        val session = openSession()
        startStream(session, streamId, listOf(TabOpened("Ada"), DrinkOrdered(4), DrinkOrdered(6)))

        val tab = shouldNotBeNull(projectLatest(session, streamId))
        assertEquals("Ada", tab.customer)
        shouldBe(10, tab.total)
    }

    @Test
    fun project_latest_merges_committed_and_pending_events() {
        val streamId = aTab(DrinkOrdered(4))

        val session = openSession()
        append(session, streamId, DrinkOrdered(6), TabClosed())

        val tab = shouldNotBeNull(projectLatest(session, streamId))
        assertEquals("Ada", tab.customer)
        shouldBe(10, tab.total)
        assertTrue(tab.closed)

        // Still pending: the merge is a read-side fold, not an early commit.
        val other = openSession()
        val persisted = if (keyed) other.events.fetchStreamState(streamId as String) else other.events.fetchStreamState(streamId as UUID)
        assertEquals(2L, shouldNotBeNull(persisted).version())
    }

    @Test
    fun project_latest_with_no_pending_events_behaves_like_fetch_latest() {
        val streamId = aTab(DrinkOrdered(4), DrinkOrdered(6))

        val session = openSession()

        val fromProjectLatest = shouldNotBeNull(projectLatest(session, streamId))
        val fromFetchLatest = shouldNotBeNull(fetchLatest(session, streamId))

        assertEquals(fromFetchLatest.customer, fromProjectLatest.customer)
        assertEquals(0, fromFetchLatest.total.compareTo(fromProjectLatest.total))
        assertFalse(fromProjectLatest.closed)
        assertEquals(fromFetchLatest.closed, fromProjectLatest.closed)
    }

    @Test
    fun project_latest_for_an_unknown_stream_with_nothing_pending_is_null() {
        val session = openSession()
        assertNull(projectLatest(session, newStreamId()))
    }
}

/** Inline, Guid-keyed: the suite's original shape, in the schema `compliance_fetch_latest`. */
class FetchLatestCompliance :
    FetchLatestComplianceBase<ComplianceFetchLatestFixture, ComplianceTab>(ComplianceFetchLatestFixture::class.java, ComplianceTab::class.java)

/** Live, Guid-keyed, in `compliance_fetch_latest_live`. */
class LiveFetchLatestCompliance :
    FetchLatestComplianceBase<ComplianceFetchLatestLiveFixture, ComplianceTab>(ComplianceFetchLatestLiveFixture::class.java, ComplianceTab::class.java)

/** Inline, string-keyed, in `compliance_fetch_latest_string`. */
class StringKeyedFetchLatestCompliance : FetchLatestComplianceBase<ComplianceFetchLatestStringFixture, StringComplianceTab>(
    ComplianceFetchLatestStringFixture::class.java, StringComplianceTab::class.java)

/** Live, string-keyed, in `compliance_fetch_latest_live_string`. */
class StringKeyedLiveFetchLatestCompliance : FetchLatestComplianceBase<ComplianceFetchLatestLiveStringFixture, StringComplianceTab>(
    ComplianceFetchLatestLiveStringFixture::class.java, StringComplianceTab::class.java)
