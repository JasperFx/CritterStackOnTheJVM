package critterstack.weasel.migrations

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** Weasel.Postgresql.Tests `generating_database_descriptor`: from the data source's JDBC URL. */
class generating_database_descriptor {
    private fun describe(url: String): DatabaseDescriptor = M6.dataSourceFor(url).use { TestDatabaseWithTables("Foo", it).describe() }

    private fun assertNothingSensitive(descriptor: DatabaseDescriptor) {
        assertFalse(descriptor.properties.any { it.name.contains("password", ignoreCase = true) })
        assertFalse(descriptor.properties.any { it.name.contains("certificate", ignoreCase = true) })
    }

    @Test
    fun can_generate_the_descriptor() {
        val descriptor = describe(M6.url())
        assertEquals("localhost", descriptor.serverName)
        assertNothingSensitive(descriptor)
    }

    @Test
    fun can_generate_the_descriptor_multihost() {
        val descriptor = describe("jdbc:postgresql://localhost:5432,localhost:5444/marten_testing?user=postgres&password=postgres&sslmode=disable&sslcertificate=x")
        assertEquals("localhost", descriptor.serverName)
        assertEquals("marten_testing", descriptor.databaseName)
        assertNothingSensitive(descriptor)
    }

    @Test
    fun can_generate_the_descriptor_multihost_portlessdomains() {
        val descriptor = describe("jdbc:postgresql://my-db-host.com,my-db-host-ro.com/marten_testing?password=postgres&sslmode=disable")
        assertEquals("my-db-host.com", descriptor.serverName)
        assertNothingSensitive(descriptor)
    }
}
