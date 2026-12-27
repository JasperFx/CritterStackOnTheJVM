package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Lanes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * The rule that names a test lane's database (#25): a lane only ever drops `<database>_lane_<n>`, and only while it holds
 * that name's advisory lock. A connection here stands for a test JVM: a JVM's lane is the lock its connection holds.
 */
class LaneDatabaseTests {
    private val named = "${Db.database}_rule"
    private val first = "${named}_lane_1"
    private val second = "${named}_lane_2"

    /** Names a looser rule would reach: another number, a prefix, a pattern's `_`, another case, the database itself. */
    private val neighbours = listOf(named, "${named}_lane", "${named}_lane_", "${named}_lane_01", "${named}_lane_1_copy",
        "${named}_lane_10", "${named}xlanex1", "${named}_LANE_1", "x${named}_lane_1")

    /** As long as a name can be: PostgreSQL would cut `<this>_lane_1` back to this very name. */
    private val longest = named.padEnd(Identifier.MAX_BYTES, 'x')

    private val connections = ArrayList<Connection>()
    private val admin by lazy { jvm() }

    @BeforeEach
    fun removeWhatAStoppedRunLeft() = dropAll()

    @AfterEach
    fun cleanUp() {
        dropAll()
        connections.forEach { it.close() }
    }

    @Test
    fun a_lane_is_the_name_of_the_database_and_the_first_number_nobody_holds() {
        val one = jvm()
        assertEquals(first, Lanes.claim(named, one))
        assertEquals(second, Lanes.claim(named, jvm()))

        one.createStatement().use { it.execute("select pg_advisory_unlock_all()") }
        assertEquals(first, Lanes.claim(named, jvm()))
    }

    @Test
    fun a_claim_makes_its_own_database_new_and_leaves_every_other_one_alone() {
        (neighbours + first + second).forEach(::create)
        val before = oids()

        assertEquals(first, Lanes.claim(named, jvm()))

        val after = oids()
        assertNotEquals(before[first], after[first])
        assertEquals(before - first, after - first)
    }

    @Test
    fun a_lane_somebody_holds_is_not_dropped() {
        assertEquals(first, Lanes.claim(named, jvm()))
        val before = oids()

        DriverManager.getConnection("jdbc:postgresql://localhost:${Db.directPort}/$first", Db.props()).use { inUse ->
            assertEquals(second, Lanes.claim(named, jvm()))
            assertTrue(inUse.isValid(5), "the claim of another lane ended a connection to the first one")
        }
        assertEquals(before[first], oids()[first])
    }

    @Test
    fun a_name_postgresql_would_cut_back_to_another_databases_is_refused() {
        create(longest)
        val before = oids()

        assertThrows(IllegalArgumentException::class.java) { Lanes.claim(longest, jvm()) }

        assertEquals(before, oids())
    }

    private fun jvm(): Connection = Lanes.connect(Db.directPort).also { connections += it }

    private fun create(database: String) =
        admin.createStatement().use { it.execute("create database " + Identifier.of(database).sql) } // sql-gate: an Identifier's quoted form

    private fun dropAll() = admin.createStatement().use {
        for (database in neighbours + first + second + longest)
            it.execute("drop database if exists " + Identifier.of(database).sql + " with (force)") // sql-gate: an Identifier's quoted form
    }

    /** The databases of these tests by name. A database that was dropped and made again has another oid. */
    private fun oids(): Map<String, Long> = admin.prepareStatement("select datname, oid from pg_database where strpos(datname, ?) > 0").use { ps ->
        ps.setString(1, named)
        ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
    }
}
