package net.jasperfx.spikes.daemon

import net.jasperfx.events.daemon.DaemonSettings
import net.jasperfx.events.daemon.ProjectionLockIds
import net.jasperfx.events.daemon.highwater.HighWaterDetector
import net.jasperfx.events.daemon.highwater.HighWaterStatistics
import net.jasperfx.projections.ShardName
import net.jasperfx.weasel.Identifier
import java.net.URI
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/** What Marten 10.7.0 reads besides JasperFx's statistics: its internal `MartenHighWaterStatistics`. */
class MartenHighWaterStatistics : HighWaterStatistics() {
    /** `xmax` of the snapshot the statistics were read under. */
    var currentXmax: Long = 0

    /** The highest sequence number handed out; 0 for a sequence nothing has drawn from. */
    var allocatedHigh: Long = 0

    var persistedFence: Observation? = null
    var persistedStuckGap: Observation? = null

    /** A bookkeeping row of `mt_event_progression`: a sequence and the server time it was observed at. */
    data class Observation(val sequence: Long, val observedAt: Instant)
}

/** The counts of Marten's `GapLivenessProbe`. */
data class GapLiveness(
    val oldLockHolders: Long,
    val olderTransactions: Long,
    val olderWriteXids: Long,
    val quiescentIgnored: Long,
    val daemonLocksIgnored: Long,
) {
    val indicatesLiveReserver: Boolean get() = oldLockHolders > 0 || olderTransactions > 0 || olderWriteXids > 0
}

/**
 * Marten 10.7.0's `HighWaterDetector` for one database without tenant partitions, statement for statement
 * ([HighWaterSql]). Left out, because this spike does not need them: the probe for late events, the per-tenant marks
 * and an operator's advance.
 *
 * One thread uses a detector at a time: the agent's.
 */
class MartenHighWaterDetector(
    private val dataSource: DataSource,
    private val schema: Identifier,
    private val settings: DaemonSettings,
    private val shards: List<ShardName>,
    /** Marten's `EnableAdvancedAsyncTracking`, on by default there: a skip is recorded in `mt_high_water_skips`. */
    private val advancedTracking: Boolean = true,
    /** Marten's `SkipStaleGapsDespiteLiveTransactionsAfter`; null holds for as long as a reserver may be alive. */
    private val skipDespiteLiveTransactionsAfter: Duration? = null,
) : HighWaterDetector {
    private val sql = HighWaterSql(schema)

    /** One gap the mark is stuck under: Marten's `StuckGapObservation`. */
    private data class StuckGap(
        val mark: Long,
        val since: Instant,
        val xmax: Long,
        val reservedCeiling: Long,
        val allocationFence: Instant?,
        val durableSince: Instant?,
    )

    private var stuckGap: StuckGap? = null
    private val allocationHistory = ArrayDeque<MartenHighWaterStatistics.Observation>()

    /** What the last probe of a stale gap found, for tests and logs. */
    @Volatile var lastLiveness: GapLiveness? = null
        private set

    override fun databaseUri(): URI = URI.create("postgresql://spike")

    override fun detect(): HighWaterStatistics {
        val statistics = loadStatistics()
        statistics.currentMark(
            when {
                statistics.lastMark() == statistics.highestSequence() -> statistics.lastMark()
                statistics.highestSequence() == 0L -> 0L
                else -> walk(statistics.safeStartMark(), holdBeforeLeadingGap = true) ?: statistics.lastMark()
            },
        )
        persistMark(statistics, skipping = false)
        trackStuckGap(statistics)
        stuckGap?.let { persistStuckGap(it.mark) }
        return statistics
    }

    override fun detectInSafeZone(): HighWaterStatistics {
        val statistics = loadStatistics()
        if (statistics.lastMark() == statistics.highestSequence() || statistics.highestSequence() == 0L) {
            stuckGap = null
            statistics.currentMark(statistics.lastMark())
            return statistics
        }

        // committed progress with no gap in it is an advance like any other
        val held = walk(statistics.safeStartMark(), holdBeforeLeadingGap = true)
        if (held != null && held > statistics.lastMark()) {
            statistics.currentMark(held)
            stuckGap = null
            persistMark(statistics, skipping = false)
            return statistics
        }

        statistics.currentMark(statistics.lastMark())
        trackStuckGap(statistics)
        val observed = stuckGap ?: return statistics
        persistStuckGap(observed.mark)

        val age = Duration.between(observed.since, statistics.timestamp())
        if (age < settings.staleSequenceThreshold()) return statistics

        val liveness = probe(observed)
        lastLiveness = liveness
        var reason = "Proven"
        if (liveness.indicatesLiveReserver) {
            reason = "LiveTransaction"
            // the cap bounds the stall, so it counts from the first sighting any detector recorded
            val stuckAge = maxOf(age, observed.durableSince?.let { Duration.between(it, statistics.timestamp()) } ?: age)
            val cap = skipDespiteLiveTransactionsAfter
            if (cap == null || stuckAge < cap) return statistics
        }

        // the whole dead span at once, but never past what was reserved when the gap was first seen
        val committed = fetchCommittedHighWaterCeiling()
        val target = if (committed > statistics.lastMark()) minOf(committed, observed.reservedCeiling) else observed.reservedCeiling
        if (target <= statistics.lastMark()) return statistics

        statistics.safeStartMark(target).currentMark(target)
        stuckGap = null
        persistMark(statistics, skipping = true, reason)
        return statistics
    }

    override fun fetchCommittedHighWaterCeiling(): Long = query(sql.committedCeiling, {}) { it.getLong(1) } ?: 0L

    // ---- the statements ----

    private fun loadStatistics(): MartenHighWaterStatistics {
        val statistics = query(sql.statistics, {}) { rs ->
            val s = MartenHighWaterStatistics()
            s.highestSequence(rs.getLong(1)).timestamp(instant(rs, 2))
            s.currentXmax = rs.getLong(3)
            val mark = rs.getLong(4)
            if (!rs.wasNull()) s.lastMark(mark).safeStartMark(mark).lastUpdated(instant(rs, 5))
            s.allocatedHigh = rs.getLong(6)
            s.persistedFence = observation(rs, 7)
            s.persistedStuckGap = observation(rs, 9)
            s
        }!!
        recordAllocation(statistics)
        quietly { update(sql.persistAllocationFence) { it.setLong(1, statistics.lastMark()) } }
        return statistics
    }

    /** Marten's `GapDetector`: how far the committed events reach from [start] without a gap. */
    private fun walk(start: Long, holdBeforeLeadingGap: Boolean): Long? =
        query(sql.gapWalk, { ps -> for (i in 1..3) ps.setLong(i, start) }) { rs ->
            val firstAfter = nullableLong(rs, 1)
            val gapEdge = nullableLong(rs, 2)
            val max = nullableLong(rs, 3)
            Walk(if (holdBeforeLeadingGap && firstAfter != null && firstAfter > start + 1) start else gapEdge ?: max)
        }?.reached

    private class Walk(val reached: Long?)

    private fun probe(gap: StuckGap): GapLiveness = connection { conn ->
        conn.prepareStatement(sql.gapLiveness).use { ps ->
            val observedAt = gap.since.atOffset(ZoneOffset.UTC)
            // no fence: nothing is quiescent, which holds
            ps.setObject(1, gap.allocationFence?.atOffset(ZoneOffset.UTC) ?: OffsetDateTime.MIN)
            ps.setArray(2, conn.createArrayOf("bigint", daemonLockIds()))
            ps.setObject(3, observedAt)
            ps.setString(4, schema.value)
            ps.setObject(5, observedAt)
            ps.setLong(6, gap.xmax)
            ps.setObject(7, observedAt)
            ps.setObject(8, observedAt)
            ps.executeQuery().use { rs ->
                rs.next()
                GapLiveness(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5))
            }
        }
    }

    /** The locks this store's own daemons hold, whose idle transactions reserve no sequence number. */
    private fun daemonLockIds(): Array<Any> {
        val ids = LinkedHashSet<Long>()
        ids.add(settings.daemonLockId().toLong())
        for (shard in shards) ids.add(ProjectionLockIds.compute(schema.value, shard, settings.daemonLockId()).toLong())
        return ids.toTypedArray()
    }

    private fun persistMark(statistics: MartenHighWaterStatistics, skipping: Boolean, reason: String = "WallClock") {
        val mark = statistics.currentMark()
        if (!statistics.hasChanged()) {
            quietly { update(sql.refreshMark) {} }
            return
        }
        if (skipping && advancedTracking) {
            val actual = markWithSkip(mark, statistics.lastMark(), reason)
            statistics.currentMark(actual).includesSkipping(actual == mark)
        } else {
            query(sql.mark, { it.setLong(1, mark) }) { }
            statistics.includesSkipping(skipping)
        }
        if (statistics.lastUpdated() == null) statistics.lastUpdated(loadStatistics().lastUpdated())
    }

    private fun markWithSkip(ending: Long, starting: Long, reason: String): Long = connection { conn ->
        conn.autoCommit = false
        try {
            val actual = conn.prepareStatement(sql.markWithSkip).use { ps ->
                ps.setLong(1, ending)
                ps.setLong(2, starting)
                ps.executeQuery().use { it.next(); it.getLong(1) }
            }
            conn.prepareStatement(sql.explainSkip).use { ps ->
                ps.setString(1, reason)
                ps.setLong(2, starting)
                ps.setLong(3, starting)
                ps.setLong(4, ending)
                ps.setLong(5, ending)
                ps.setLong(6, ending)
                ps.setLong(7, starting)
                ps.executeUpdate()
            }
            conn.commit()
            actual
        } catch (e: SQLException) {
            try { conn.rollback() } catch (r: SQLException) { e.addSuppressed(r) }
            throw e
        } finally {
            if (!conn.isClosed) conn.autoCommit = true
        }
    }

    private fun persistStuckGap(mark: Long) = quietly { update(sql.persistStuckGap) { it.setLong(1, mark) } }

    // ---- what the detector remembers ----

    private fun trackStuckGap(statistics: MartenHighWaterStatistics) {
        val mark = statistics.currentMark()
        val resolved = mark >= statistics.highestSequence() || mark > statistics.lastMark()
        val pristine = mark == 0L && statistics.highestSequence() <= 1
        if (resolved || pristine) {
            stuckGap = null
            return
        }
        if (stuckGap?.mark == mark) return
        stuckGap = StuckGap(
            mark, statistics.timestamp(), statistics.currentXmax, statistics.highestSequence(),
            allocationFence(statistics, mark),
            statistics.persistedStuckGap?.takeIf { it.sequence == mark }?.observedAt,
        )
    }

    /** The last server time at which no number above [mark] had been handed out, as far as anyone saw. */
    private fun allocationFence(statistics: MartenHighWaterStatistics, mark: Long): Instant? {
        val remembered = allocationHistory.lastOrNull { it.sequence <= mark }?.observedAt
        val persisted = statistics.persistedFence?.takeIf { it.sequence <= mark }?.observedAt
        return listOfNotNull(remembered, persisted).maxOrNull()
    }

    private fun recordAllocation(statistics: MartenHighWaterStatistics) {
        val reading = MartenHighWaterStatistics.Observation(statistics.allocatedHigh, statistics.timestamp())
        val last = allocationHistory.lastOrNull()
        if (last != null) {
            if (reading.observedAt <= last.observedAt || reading.sequence < last.sequence) return
            if (reading.sequence == last.sequence) allocationHistory.removeLast()
        }
        allocationHistory.addLast(reading)
        if (allocationHistory.size > ALLOCATION_HISTORY_CAPACITY) allocationHistory.removeFirst()
    }

    // ---- JDBC ----

    private inline fun <R> connection(work: (Connection) -> R): R = dataSource.connection.use { conn ->
        if (!conn.autoCommit) conn.autoCommit = true
        work(conn)
    }

    private inline fun <R> query(text: String, bind: (PreparedStatement) -> Unit, read: (ResultSet) -> R): R? = connection { conn ->
        conn.prepareStatement(text).use { ps ->
            bind(ps)
            ps.executeQuery().use { rs -> if (rs.next()) read(rs) else null }
        }
    }

    private inline fun update(text: String, bind: (PreparedStatement) -> Unit) {
        connection { conn ->
            conn.prepareStatement(text).use { ps ->
                bind(ps)
                ps.executeUpdate()
            }
        }
    }

    /** A write of bookkeeping never fails a poll, as in Marten: without it the detector holds longer. */
    private inline fun quietly(write: () -> Unit) {
        try { write() } catch (e: SQLException) { log.log(System.Logger.Level.DEBUG, "high-water bookkeeping was not written", e) }
    }

    private fun instant(rs: ResultSet, column: Int): Instant = rs.getObject(column, OffsetDateTime::class.java).toInstant()

    private fun nullableLong(rs: ResultSet, column: Int): Long? = rs.getLong(column).takeUnless { rs.wasNull() }

    private fun observation(rs: ResultSet, first: Int): MartenHighWaterStatistics.Observation? {
        val sequence = nullableLong(rs, first) ?: return null
        val at = rs.getObject(first + 1, OffsetDateTime::class.java) ?: return null
        return MartenHighWaterStatistics.Observation(sequence, at.toInstant())
    }

    private companion object {
        const val ALLOCATION_HISTORY_CAPACITY = 128
        val log: System.Logger = System.getLogger("net.jasperfx.spikes.daemon")
    }
}
