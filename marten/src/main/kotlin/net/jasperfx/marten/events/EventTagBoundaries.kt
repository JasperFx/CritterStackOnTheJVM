package net.jasperfx.marten.events

import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventTag
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import java.sql.ResultSet
import java.util.TreeMap

/**
 * One call of `fetchForWritingByTags`: what it asked for and how far it read. Marten's `DcbBoundaryRead`, with the
 * query of its `DcbTagVersionEntry`.
 */
internal class BoundaryRead(
    @JvmField val conditions: TagConditions,
    @JvmField val tenantId: String,
    /** The names of the events the aggregate reads, or null when it reads every event. */
    @JvmField val eventTypeNames: Array<String?>?,
) {
    @JvmField var lastSeenSequence: Long = 0L
    @JvmField var eventCount: Int = 0

    fun read(events: List<Event<*>>) {
        eventCount = events.size
        lastSeenSequence = if (events.isEmpty()) 0L else events[events.size - 1].sequence()
    }
}

/** A row of `mt_dcb_tag_version` as a boundary found it; [version] is 0 when there was none. */
internal class CapturedTagVersion(@JvmField val key: TagVersionKey, @JvmField val version: Long, @JvmField val boundary: BoundaryRead)

/**
 * The boundaries a session has read by their tags and not appended to yet: Marten's `DocumentSessionBase.Dcb.cs`.
 *
 * The condition is on an append. A save that writes no event checks nothing, and it ends the unit of work the
 * boundary was read for, so nothing is carried over to the next one. One save checks every boundary the session read,
 * each row once.
 */
internal class PendingBoundaries {
    // What a fetch found since the last save, and what the save under way (or refused, and still pending) checks
    private val captured = ArrayList<CapturedTagVersion>()
    private val asserted = ArrayList<CapturedTagVersion>()

    fun capture(rows: List<CapturedTagVersion>) { captured.addAll(rows) }

    /**
     * The rows this save checks. They stay with the save's events while those are pending: a refused save that is tried
     * again is refused again, and never written unchecked.
     */
    fun assertAll(): List<CapturedTagVersion> {
        asserted.addAll(captured)
        captured.clear()
        return asserted
    }

    /** The pending events were given up, and the check of a refused save with them. What was read since still counts. */
    fun ejected() { asserted.clear() }

    /** The unit of work is over. */
    fun clear() { captured.clear(); asserted.clear() }
}

/**
 * The version of every tag a boundary asks for, as it is now: the first of the fetch's two statements, ahead of the
 * events (marten#5300). At read committed each statement sees what was committed when it started. A version read
 * first can only be older than the events, and the save is then refused although nothing was missed; the other way
 * round a fresh version would vouch for events that were read before it, and a conflict would be lost.
 *
 * No row is written or locked here: two sessions that read one boundary must not wait for each other.
 */
internal class CaptureTagVersions(private val tags: EventTagStorage, private val boundary: BoundaryRead) : QueryHandler<List<CapturedTagVersion>> {
    private val keys: List<TagVersionKey> =
        boundary.conditions.conditions.map { it.versionKey(tags.scope, boundary.tenantId) }.distinct()

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select v.tag_table, v.tag_value, v.version from ").appendIdentifier(tags.versionsTable).append(" v where v.tenant_id = ")
            .appendParameter(boundary.tenantId).append(" and (v.tag_table, v.tag_value) in (select k.tag_table, k.tag_value from unnest(")
            .appendParameter(Array<String?>(keys.size) { keys[it].tagTable }).append("::varchar[], ")
            .appendParameter(Array<String?>(keys.size) { keys[it].value }).append("::text[]) as k(tag_table, tag_value))")
    }

    override fun handle(rs: ResultSet, index: Int): List<CapturedTagVersion> {
        val found = HashMap<TagVersionKey, Long>()
        while (rs.next()) found[TagVersionKey(rs.getString(1), rs.getString(2), boundary.tenantId)] = rs.getLong(3)
        return keys.map { CapturedTagVersion(it, found[it] ?: 0L, boundary) }
    }
}

/** The events of a boundary, by sequence: those of [EventsByTags] that its aggregate reads. */
internal class BoundaryEvents(private val storage: EventStorage, private val boundary: BoundaryRead) : QueryHandler<List<Event<*>>> {
    override fun configureCommand(builder: CommandBuilder) {
        storage.appendEventColumns(builder.append("select "))
        builder.append(" from ").appendIdentifier(storage.eventsTable).append(" as d where ")
        storage.appendBoundaryEvents(builder, boundary).append(" order by d.seq_id")
    }

    override fun handle(rs: ResultSet, index: Int): List<Event<*>> {
        val events = ArrayList<Event<*>>()
        while (rs.next()) events.add(storage.readEvent(rs))
        return events
    }
}

/**
 * Everything one save does to `mt_dcb_tag_version`: Marten's `DcbTagVersionAssertion` and `DcbTagVersionBumpOperation`.
 *
 * - A tag value an event of the save carries gets a **new version**, from `mt_dcb_tag_version_sequence`, so no row ever
 *   holds the same value twice.
 * - A row a boundary read is **checked**: it must still hold the version the boundary found. The statement is an update
 *   that names that version, so it locks the row, waits for a save that holds it, and then compares with what that
 *   save committed. A boundary that found no row may create it, at 0 when the save does not move it: a version that
 *   says nothing was appended, so another boundary that found none still agrees with it.
 * - Checking moves nothing: two boundaries over one tag conflict only when one of them appended an event the other
 *   reads (marten#5887).
 *
 * **The rows are taken in one sorted pass,** those checked and those moved together ([TagVersionKey.compareTo]). Two
 * passes would let a save that checks row c and moves row w deadlock with one that checks w and moves c. The rows
 * that are only moved go in one statement for each run of them between two checked rows, where Marten sends one for each.
 *
 * A boundary that read events under a tag with no row also has them counted again: they were stored before the
 * table was, or before the store recorded event types, and no row would tell of their deletion (marten#6035).
 */
internal class WriteTagVersions(private val tags: EventTagStorage, moved: Collection<TagVersionKey>, captured: List<CapturedTagVersion>) :
    StorageOperation, EventOperation {

    private class Row(@JvmField val key: TagVersionKey) {
        @JvmField var moved = false
        @JvmField var boundary: BoundaryRead? = null
        @JvmField var version = 0L
    }

    /** One statement each: a checked row, or a run of rows that are only moved. */
    private val statements = ArrayList<List<Row>>()

    /** The boundaries to count again, after the rows. */
    private val counted: List<BoundaryRead>

    init {
        val rows = TreeMap<TagVersionKey, Row>()
        for (entry in captured) {
            val row = rows.getOrPut(entry.key) { Row(entry.key) }
            if (row.boundary == null) {
                row.boundary = entry.boundary
                row.version = entry.version
            } else if (row.version != entry.version) {
                // It moved between two reads of one session: the older of them is stale already, whatever it holds now
                row.version = NEVER_MATCHES
            }
        }
        for (key in moved) rows.getOrPut(key) { Row(key) }.moved = true
        var run: ArrayList<Row>? = null
        for (row in rows.values) {
            if (row.boundary != null) {
                statements.add(listOf(row))
                run = null
            } else {
                (run ?: ArrayList<Row>().also { run = it; statements.add(it) }).add(row)
            }
        }
        counted = captured.filter { it.version == 0L && it.boundary.eventCount > 0 }.map { it.boundary }.distinct()
    }

    // What the last attempt lost: the first boundary, and every row that moved
    private var lost: BoundaryRead? = null
    private val lostRows = HashSet<TagVersionKey>()

    override fun configureCommand(builder: CommandBuilder) {
        for (i in statements.indices) {
            if (i > 0) builder.startNewCommand()
            val rows = statements[i]
            if (rows[0].boundary == null) appendMoves(builder, rows) else appendCheck(builder, rows[0])
        }
        for (boundary in counted) {
            builder.startNewCommand()
            builder.append("select count(*) from ").appendIdentifier(tags.storage.eventsTable).append(" as d where ")
            tags.storage.appendBoundaryEvents(builder, boundary).append(" and d.seq_id <= ").appendParameter(boundary.lastSeenSequence)
        }
    }

    private fun appendMoves(builder: CommandBuilder, rows: List<Row>) {
        builder.append("insert into ").appendIdentifier(tags.versionsTable).append(" as v (tag_table, tag_value, tenant_id, version) select k.tag_table, k.tag_value, k.tenant_id, ")
        appendNextVersion(builder).append(" from unnest(")
            .appendParameter(Array<String?>(rows.size) { rows[it].key.tagTable }).append("::varchar[], ")
            .appendParameter(Array<String?>(rows.size) { rows[it].key.value }).append("::text[], ")
            .appendParameter(Array<String?>(rows.size) { rows[it].key.tenantId })
            .append("::varchar[]) with ordinality as k(tag_table, tag_value, tenant_id, position) order by k.position " +
                "on conflict (tag_table, tag_value, tenant_id) do update set version = excluded.version")
    }

    private fun appendCheck(builder: CommandBuilder, row: Row) {
        val key = row.key
        if (row.version != 0L) {
            // Only the row that was read will do. One that is gone was deleted with its stream, and is not made again
            builder.append("update ").appendIdentifier(tags.versionsTable).append(" as v set version = ")
            if (row.moved) appendNextVersion(builder) else builder.append("v.version")
            builder.append(" where v.tag_table = ").appendParameter(key.tagTable).append(" and v.tag_value = ").appendParameter(key.value)
                .append(" and v.tenant_id = ").appendParameter(key.tenantId).append(" and v.version = ").appendParameter(row.version)
            return
        }
        builder.append("insert into ").appendIdentifier(tags.versionsTable).append(" as v (tag_table, tag_value, tenant_id, version) values (")
            .appendParameter(key.tagTable).append(", ").appendParameter(key.value).append(", ").appendParameter(key.tenantId).append(", ")
        if (row.moved) appendNextVersion(builder) else builder.append("0")
        builder.append(") on conflict (tag_table, tag_value, tenant_id) do update set version = ")
        if (row.moved) builder.append("excluded.version") else builder.append("v.version")
        builder.append(" where v.version = 0")
    }

    private fun appendNextVersion(builder: CommandBuilder): CommandBuilder =
        builder.append("nextval(").appendEscapedLiteral(tags.versionSequence.sql).append("::regclass)")

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
        val index = result.localIndex
        if (index == 0) {
            lost = null
            lostRows.clear()
        }
        if (index < statements.size) {
            val row = statements[index][0]
            if (row.boundary != null && result.updateCount == 0L) {
                // the first one names the exception, and it goes on to find every tag that moved
                if (lost == null) lost = row.boundary
                lostRows.add(row.key)
            }
            if (index == statements.size - 1) lost?.let { failures.add(refusal(it)) }
            return
        }
        val boundary = counted[index - statements.size]
        val rs = result.resultSet
        // Fewer, not another number: an event that appeared has moved its tag's version
        val remaining = if (rs != null && rs.next()) rs.getLong(1) else 0L
        if (remaining < boundary.eventCount && failures.none { it is DcbConcurrencyException }) failures.add(refusal(boundary))
    }

    private fun refusal(boundary: BoundaryRead) = DcbConcurrencyException(boundary.conditions.query, boundary.lastSeenSequence)

    /** Which tags the refused boundary lost, for the read that finds the event that moved them; null when no row was lost. */
    fun conflict(): BoundaryConflict? {
        val boundary = lost ?: return null
        return BoundaryConflict(tags, boundary, boundary.conditions.moved(tags.scope, boundary.tenantId, lostRows))
    }

    override fun toString(): String = "Check and move the versions of ${statements.sumOf { it.size }} tag values"

    private companion object {
        /** No row holds it: versions come from a sequence, and are 0 until an event moves them. */
        const val NEVER_MATCHES = -1L
    }
}

/**
 * Where a refused boundary moved: Marten's `DescribeConflictAsync`. The read runs once the save's transaction is over,
 * and finds the first event past the boundary that carries one of the tags that moved. An event marked as skipped
 * moved its tags too, so it counts here (marten#6314).
 */
internal class BoundaryConflict(private val tags: EventTagStorage, private val boundary: BoundaryRead, private val moved: TagConditions?) :
    QueryHandler<Unit> {
    private var sequence: Long? = null
    private var eventTypeName: String? = null

    /** Whether there is anything to look for. */
    val isKnown: Boolean get() = moved != null

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select d.seq_id, d.type from ").appendIdentifier(tags.storage.eventsTable).append(" as d where ")
        moved!!.appendTo(builder, "d", boundary.tenantId)
        if (tags.storage.conjoined) builder.append(" and d.tenant_id = ").appendParameter(boundary.tenantId)
        builder.append(" and d.is_archived = FALSE and d.seq_id > ").appendParameter(boundary.lastSeenSequence).append(" order by d.seq_id limit 1")
    }

    override fun handle(rs: ResultSet, index: Int) {
        if (!rs.next()) return
        sequence = rs.getLong(1)
        eventTypeName = rs.getString(2)
    }

    /** The exception with what was found. */
    fun describe(): DcbConcurrencyException =
        DcbConcurrencyException(boundary.conditions.query, boundary.lastSeenSequence, sequence, moved!!.tags(), eventTypeName)
}
