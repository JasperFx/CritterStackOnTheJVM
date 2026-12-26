package net.jasperfx.weasel.testing

import net.jasperfx.weasel.Identifier
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * The lanes of a suite that Gradle runs in several test JVMs (`-PtestLanes`, issue #25). Each JVM has a database of its
 * own, `<named>_lane_1`, `<named>_lane_2` and so on: made new when the JVM claims it, and left in place afterwards, so a
 * failure can be looked at.
 *
 * A claim is an advisory lock held by a connection that stays open as long as the JVM. So no two JVMs share a lane,
 * whatever Gradle build or checkout started them, and a JVM that dies gives its lane back.
 */
object Lanes {
    /** Whether this JVM is one of several that run a suite side by side. */
    val running: Boolean = (System.getProperty("spike.lanes")?.toIntOrNull() ?: 1) > 1

    private lateinit var claim: Connection

    /** [shared], or in a lane a directory of the lane's own under it: two JVMs must not write one file. */
    fun directory(shared: File): File = if (running) File(shared, Db.database) else shared

    internal fun claim(named: String, port: Int): String {
        claim = DriverManager.getConnection("jdbc:postgresql://localhost:$port/postgres", "postgres", "postgres")
        val database = generateSequence(1) { it + 1 }.map { "${named}_lane_$it" }.first(::locked)
        val name = Identifier.of(database).sql
        claim.createStatement().use {
            it.execute("drop database if exists $name with (force)") // sql-gate: an Identifier's quoted form
            it.execute("create database $name") // sql-gate: an Identifier's quoted form
        }
        return database
    }

    private fun locked(database: String): Boolean = claim.prepareStatement("select pg_try_advisory_lock(hashtext(?))").use { ps ->
        ps.setString(1, database)
        ps.executeQuery().use { rs -> rs.next(); rs.getBoolean(1) }
    }
}
