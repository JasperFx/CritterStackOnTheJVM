package critterstack.weasel.migrations

import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The opt-in apply short-circuit ([Migrator.useSchemaFingerprinting]): Weasel's `SchemaFingerprint`. A SHA-256 over the
 * configured objects' create DDL (sorted by name) is stamped into `{defaultSchemaName}.weasel_schema_fingerprints` after
 * a successful full apply; a later apply that finds its own fingerprint stamped returns at once. Rows are keyed by
 * fingerprint, so co-located databases each keep their own (weasel#439), and the table is capped at 25 rows.
 */
internal object SchemaFingerprint {
    const val TABLE_NAME = "weasel_schema_fingerprints"

    /** The single-row table before weasel#439, dropped on the first record. */
    private const val LEGACY_TABLE_NAME = "weasel_schema_fingerprint"

    private const val MAX_STAMPS = 25

    fun computeFingerprint(migrator: Migrator, objects: List<SchemaObject>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (schemaObject in objects.sortedBy { it.identifier.qualifiedName }) {
            val ddl = SqlText()
            schemaObject.writeCreateStatement(migrator, ddl)
            digest.update(schemaObject.identifier.qualifiedName.toByteArray(StandardCharsets.UTF_8))
            digest.update('\n'.code.toByte())
            digest.update(ddl.toString().toByteArray(StandardCharsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02X".format(it) }
    }

    /** Is this exact configuration stamped? A missing table reads as no. */
    fun hasStamp(conn: Connection, migrator: Migrator, fingerprint: String): Boolean = try {
        val sql = SqlText().append("select fingerprint from ").appendIdentifier(migrator.fingerprintTableName(TABLE_NAME))
            .append(" where fingerprint = ?").toString()
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, fingerprint)
            ps.executeQuery().use { it.next() }
        }
    } catch (_: SQLException) {
        false
    }

    /** Stamp [fingerprint], after a successful full apply. */
    fun record(conn: Connection, migrator: Migrator, fingerprint: String) {
        val table = migrator.fingerprintTableName(TABLE_NAME)
        quietly(conn, SqlText().append("create table ").appendIdentifier(table)
            .append(" (fingerprint varchar(128) not null primary key, applied_at varchar(64) not null)").toString())
        quietly(conn, SqlText().append("drop table ").appendIdentifier(migrator.fingerprintTableName(LEGACY_TABLE_NAME)).toString())

        conn.prepareStatement(SqlText().append("delete from ").appendIdentifier(table).append(" where fingerprint = ?").toString()).use { ps ->
            ps.setString(1, fingerprint)
            ps.executeUpdate()
        }
        conn.prepareStatement(SqlText().append("insert into ").appendIdentifier(table).append(" (fingerprint, applied_at) values (?, ?)").toString()).use { ps ->
            ps.setString(1, fingerprint)
            ps.setString(2, TIMESTAMP.format(Instant.now()))
            ps.executeUpdate()
        }

        try {
            val timestamps = conn.createStatement().use { st ->
                st.executeQuery(SqlText().append("select applied_at from ").appendIdentifier(table).append(" order by applied_at desc").toString()).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
            if (timestamps.size > MAX_STAMPS) {
                conn.prepareStatement(SqlText().append("delete from ").appendIdentifier(table).append(" where applied_at < ?").toString()).use { ps ->
                    ps.setString(1, timestamps[MAX_STAMPS - 1])
                    ps.executeUpdate()
                }
            }
        } catch (_: SQLException) {
            // Housekeeping only: an uncapped table still works.
        }
    }

    private fun quietly(conn: Connection, sql: String) {
        try {
            conn.createStatement().use { it.execute(sql) } // sql-gate: built from an Identifier by SqlText
        } catch (_: SQLException) {
            // Already there, or not ours to drop.
        }
    }

    /** Fixed-width UTC, so the text sorts as the time does (.NET's round-trip "O" format, to the 100 ns). */
    private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'+00:00'").withZone(ZoneOffset.UTC)
}
