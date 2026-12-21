package critterstack.weasel.tenancy

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.migrations.M6
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.findDelta
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/** Weasel.Postgresql.Tests `MultiTenancy/postgresql_master_tenant_table_dialect`: Marten's `mt_tenant_databases`. */
class postgresql_master_tenant_table_dialect {
    private val schemaName = "m6_tenant_table_dialect"
    private val tenancies = ArrayList<TestTenancy>()

    @BeforeEach
    fun setUp() = M6.dropSchema(schemaName)

    @AfterEach
    fun tearDown() {
        tenancies.forEach { it.close() }
        M6.dropSchema(schemaName)
    }

    private fun tenancyFor(): TestTenancy =
        TestTenancy(MasterTableTenancyOptions().apply { connectionString = M6.url(); schemaName = this@postgresql_master_tenant_table_dialect.schemaName })
            .also { tenancies += it }

    private fun rows(): List<Triple<String, String, Boolean>> = Db.connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery(SqlText().append("select tenant_id, connection_string, disabled from ").appendIdentifier(DbObjectName(schemaName, "mt_tenant_databases"))
                .append(" order by tenant_id").toString()).use { rs ->
                buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getBoolean(3))) }
            }
        }
    }

    @Test
    fun the_whole_tenant_lifecycle_runs_against_a_provisioned_table() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("red", "Host=red")
        tenancy.addDatabaseRecord("blue", "Host=blue")
        assertEquals(listOf("blue", "red"), tenancy.buildDatabases().map { it.tenantId }.sorted())
        assertTrue(tenancy.lookupConnectionString("red")!!.startsWith("Host=red"))

        tenancy.disableTenant("red")
        assertEquals(listOf("red"), tenancy.allDisabled())
        assertNull(tenancy.lookupConnectionString("red"))
        assertNull(tenancy.tryFindDatabase("red"))

        tenancy.enableTenant("red")
        assertTrue(tenancy.allDisabled().isEmpty())
        assertTrue(tenancy.tryFindDatabase("red")!!.connectionString.startsWith("Host=red"))

        tenancy.deleteDatabaseRecord("blue")
        assertEquals(listOf("red"), rows().map { it.first })

        tenancy.clearAllDatabaseRecords()
        assertTrue(rows().isEmpty())
    }

    @Test
    fun re_adding_a_disabled_tenant_updates_its_connection_but_leaves_it_disabled() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("red", "Host=old")
        tenancy.disableTenant("red")
        tenancy.addDatabaseRecord("red", "Host=new")
        assertEquals(listOf(Triple("red", "Host=new", true)), rows())
    }

    @Disabled("needs the table delta port")
    @Test
    fun the_rendered_table_is_the_one_weasels_migration_pipeline_would_build() {
        tenancyFor().addDatabaseRecord("red", "Host=red")
        val delta = Db.connect().use {
            PostgresqlMasterTenantTableDialect.buildControlTable(schemaName, PostgresqlMasterTenantTableDialect.DEFAULT_TABLE_NAME).findDelta(it)
        }
        assertEquals(SchemaPatchDifference.NONE, delta.difference)
    }

    @Test
    fun a_table_marten_already_migrated_is_read_and_written_as_it_stands() {
        M6.resetSchema(schemaName)
        Db.exec(PostgresqlMasterTenantTableDialect.buildControlTable(schemaName, PostgresqlMasterTenantTableDialect.DEFAULT_TABLE_NAME).toCreateSql())
        Db.exec(SqlText().append("insert into ").appendIdentifier(DbObjectName(schemaName, "mt_tenant_databases"))
            .append(" (tenant_id, connection_string) values (?, ?)").toString(), "green", "Host=green")

        val tenancy = tenancyFor()
        assertEquals("green", tenancy.buildDatabases().single().tenantId)
        tenancy.addDatabaseRecord("red", "Host=red")
        assertEquals(listOf(Triple("green", "Host=green", false), Triple("red", "Host=red", false)), rows())
    }

    @Test
    fun disabled_is_told_apart_from_unknown_in_one_read() {
        assertNotNull(PostgresqlMasterTenantTableDialect.INSTANCE.selectTenantRow(DbObjectName("public", "mt_tenant_databases")))
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("red", "Host=red")
        tenancy.addDatabaseRecord("blue", "Host=blue")
        tenancy.disableTenant("blue")

        val red = tenancy.lookupTenant("red")
        assertEquals(MasterTenantStatus.ENABLED, red.status)
        assertTrue(red.connectionString!!.startsWith("Host=red"))
        assertEquals(MasterTenantLookup(MasterTenantStatus.DISABLED, null), tenancy.lookupTenant("blue"))
        assertEquals(MasterTenantLookup(MasterTenantStatus.UNKNOWN, null), tenancy.lookupTenant("nobody"))
    }

    @Test
    fun a_refresh_evicts_a_tenant_another_node_disabled_or_removed() {
        val tenancy = tenancyFor()
        for (t in listOf("red", "blue", "green")) tenancy.addDatabaseRecord(t, "Host=$t")
        val otherNode = tenancyFor()
        otherNode.disableTenant("blue")
        otherNode.deleteDatabaseRecord("green")

        assertEquals(listOf("red"), tenancy.buildDatabases().map { it.tenantId })
        assertNull(tenancy.findCachedDatabase("blue"))
        assertNull(tenancy.findCachedDatabase("green"))
    }

    /** Weasel's synchronous resolution (weasel#838); on the JVM `resolveTenant` is the one path. */
    @Test
    fun a_tenant_resolves_synchronously_against_the_server() {
        val writer = tenancyFor()
        writer.addDatabaseRecord("red", "Host=red")
        writer.addDatabaseRecord("blue", "Host=blue")
        writer.disableTenant("blue")

        val tenancy = tenancyFor()
        tenancy.allDisabled()

        val red = tenancy.resolveTenant("red")
        assertEquals(MasterTenantStatus.ENABLED, red.status)
        assertTrue(red.database!!.connectionString.startsWith("Host=red"))
        assertSame(red.database, tenancy.findCachedDatabase("red"))
        assertEquals(MasterTenantResolution<TestDatabase>(MasterTenantStatus.DISABLED, null), tenancy.resolveTenant("blue"))
        assertEquals(MasterTenantResolution<TestDatabase>(MasterTenantStatus.UNKNOWN, null), tenancy.resolveTenant("nobody"))
    }

    @Test
    fun the_qualified_name_quotes_what_needs_quoting() {
        val dialect = PostgresqlMasterTenantTableDialect.INSTANCE
        assertEquals("tenants.mt_tenant_databases", dialect.qualifiedTableName("tenants", "mt_tenant_databases").sql)
        assertEquals("\"Tenants\".mt_tenant_databases", dialect.qualifiedTableName("Tenants", "mt_tenant_databases").sql)
    }

    /** The control table's DDL creates the schema and Marten's layout. Not in Weasel's class. */
    @Test
    fun the_control_table_is_marten_shaped() {
        tenancyFor().buildDatabases()
        assertTrue(M6.columnExists(schemaName, "mt_tenant_databases", "tenant_id"))
        assertTrue(M6.columnExists(schemaName, "mt_tenant_databases", "connection_string"))
        assertTrue(M6.columnExists(schemaName, "mt_tenant_databases", "disabled"))
    }

    data class TestDatabase(val tenantId: String, val connectionString: String)

    private class TestTenancy(options: MasterTableTenancyOptions) :
        MasterTableTenancyBase<TestDatabase>(options, PostgresqlMasterTenantTableDialect.DEFAULT_TABLE_NAME, PostgresqlMasterTenantTableDialect.INSTANCE) {
        override fun buildDataSource(connectionString: String): DataSource = M6.dataSourceFor(connectionString)
        override fun buildDatabase(tenantId: String, connectionString: String) = TestDatabase(tenantId, connectionString)
    }
}
