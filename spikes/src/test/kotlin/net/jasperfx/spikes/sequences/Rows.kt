package net.jasperfx.spikes.sequences

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Db

/** What a save left in one schema's event tables, read with plain JDBC. */
internal class Rows(private val schema: String) {
    fun name(relation: String) = DbObjectName(Identifier.of(schema), Identifier.of(relation))

    private fun longs(before: String, relation: String, after: String, vararg values: Any?): List<Long> = Db.connect().use { c ->
        val sql = SqlText().appendFragment(before).append(" from ").appendIdentifier(name(relation)).append(' ').appendFragment(after)
        c.prepareStatement(sql.toString()).use { ps ->
            values.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
        }
    }

    /** The last number anybody drew. */
    fun lastValue(): Long = longs("select last_value", "mt_events_sequence", "").single()

    fun tombstones(): List<Long> = longs("select seq_id", "mt_events", "where type = ? order by seq_id", "tombstone")
    fun live(): List<Long> = longs("select seq_id", "mt_events", "where type <> ? order by seq_id", "tombstone")

    /** The numbers up to the last one drawn that no row holds. */
    fun gaps(): List<Long> = longs("select seq_id", "mt_events", "").toHashSet().let { held -> (1..lastValue()).filterNot(held::contains) }

    fun exec(sql: SqlText) = Db.connect().use { c -> c.createStatement().use { it.execute(sql.toString()) }; Unit }
}
