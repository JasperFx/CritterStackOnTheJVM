package critterstack.weasel.tenancy

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.migrations.M6
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.postgresql.util.PSQLException
import javax.sql.DataSource

/**
 * Weasel.Core.Tests `master_table_tenancy` (weasel#567), on PostgreSQL instead of SQLite: a control table `tenants`
 * (`is_disabled int`, as Weasel's SQLite test dialect lays it out) in schema `m6_tenancy`. The synchronous-path tests
 * are in the ledger: the JVM has one blocking path.
 */
class master_table_tenancy {
    private val tenancies = ArrayList<TestTenancy>()

    @BeforeEach
    fun setUp() = M6.resetSchema(SCHEMA)

    @AfterEach
    fun tearDown() {
        tenancies.forEach { it.close() }
        M6.dropSchema(SCHEMA)
    }

    private fun tenancyFor(configure: (MasterTableTenancyOptions) -> Unit = {}): TestTenancy {
        val options = MasterTableTenancyOptions().apply {
            connectionString = M6.url()
            schemaName = SCHEMA
        }
        configure(options)
        return TestTenancy(options).also { tenancies += it }
    }

    private fun rows(): List<Triple<String, String, Boolean>> = Db.connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery(SqlText().append("select tenant_id, connection_string, is_disabled from ").appendIdentifier(TABLE).append(" order by tenant_id").toString()).use { rs ->
                buildList { while (rs.next()) add(Triple(rs.getString(1), rs.getString(2), rs.getLong(3) != 0L)) }
            }
        }
    }

    private fun controlTableExists() = M6.tableExists(SCHEMA, "tenants")

    private fun sql(text: String, vararg parameters: Any?) = Db.exec(text, *parameters)

    @Test
    fun neither_a_data_source_nor_a_connection_string_is_refused() {
        assertThrows<IllegalArgumentException> { TestTenancy(MasterTableTenancyOptions()) }
    }

    @Test
    fun a_supplied_data_source_is_not_disposed_by_the_tenancy() {
        val dataSource = M6.dataSource()
        val tenancy = TestTenancy(MasterTableTenancyOptions().apply { this.dataSource = dataSource; schemaName = SCHEMA })
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.close()
        assertFalse(dataSource.isClosed)
        dataSource.connection.use { assertTrue(it.isValid(1)) }
        dataSource.close()
    }

    @Test
    fun the_control_table_is_created_on_first_use() {
        assertFalse(controlTableExists())
        tenancyFor().buildDatabases()
        assertTrue(controlTableExists())
    }

    @Test
    fun provisioning_is_idempotent_across_instances() {
        tenancyFor().buildDatabases()
        tenancyFor().buildDatabases()
        assertTrue(controlTableExists())
    }

    @Test
    fun provisioning_runs_once_per_instance() {
        val tenancy = tenancyFor()
        tenancy.buildDatabases()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.allDisabled()
        assertEquals(1, tenancy.provisioningAttempts)
    }

    @Test
    fun auto_create_none_never_emits_ddl() {
        val tenancy = tenancyFor { it.autoCreate = AutoCreate.NONE }
        assertThrows<PSQLException> { tenancy.buildDatabases() }
        assertFalse(controlTableExists())
        assertEquals(0, tenancy.provisioningAttempts)
    }

    @Test
    fun adding_a_tenant_records_it_and_caches_it_eagerly() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        assertEquals(listOf(Triple("blue", "Data Source=blue.db", false)), rows())
        assertNotNull(tenancy.findCachedDatabase("blue"))
    }

    @Test
    fun adding_a_tenant_twice_is_an_upsert() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=one.db")
        tenancy.addDatabaseRecord("blue", "Data Source=two.db")
        assertEquals(listOf(Triple("blue", "Data Source=two.db", false)), rows())
        assertEquals("Data Source=two.db", tenancy.findCachedDatabase("blue")!!.connectionString)
    }

    @Test
    fun re_pointing_a_tenant_disposes_the_database_it_replaced() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=one.db")
        val first = tenancy.findCachedDatabase("blue")!!
        tenancy.addDatabaseRecord("blue", "Data Source=two.db")
        assertTrue(first.disposed)
        assertFalse(tenancy.findCachedDatabase("blue")!!.disposed)
    }

    @Test
    fun building_databases_is_idempotent() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        val built = tenancy.buildDatabases()
        val again = tenancy.buildDatabases()
        assertSame(built.single(), again.single())
    }

    @Test
    fun building_databases_rebuilds_a_tenant_whose_connection_string_changed() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=one.db")
        val first = tenancy.findCachedDatabase("blue")!!
        sql(SqlText().append("update ").appendIdentifier(TABLE).append(" set connection_string = ? where tenant_id = ?").toString(), "Data Source=two.db", "blue")
        tenancy.buildDatabases()
        assertEquals("Data Source=two.db", tenancy.findCachedDatabase("blue")!!.connectionString)
        assertTrue(first.disposed)
    }

    @Test
    fun an_unknown_tenant_resolves_to_nothing() {
        val tenancy = tenancyFor()
        tenancy.buildDatabases()
        assertNull(tenancy.tryFindDatabase("nobody"))
    }

    @Test
    fun a_tenant_is_resolved_from_the_control_table_when_it_is_not_cached() {
        tenancyFor().addDatabaseRecord("blue", "Data Source=blue.db")
        val database = tenancyFor().tryFindDatabase("blue")
        assertNotNull(database)
        assertEquals("Data Source=blue.db", database!!.connectionString)
    }

    @Test
    fun disabling_a_tenant_stops_it_resolving_and_evicts_it() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        val database = tenancy.findCachedDatabase("blue")!!
        tenancy.disableTenant("blue")
        assertNull(tenancy.findCachedDatabase("blue"))
        assertTrue(database.disposed)
        assertNull(tenancy.tryFindDatabase("blue"))
        assertEquals(listOf(Triple("blue", "Data Source=blue.db", true)), rows())
    }

    @Test
    fun a_disabled_tenant_is_excluded_from_the_build() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        tenancy.disableTenant("green")
        assertEquals(listOf("blue"), tenancy.buildDatabases().map { it.tenantId })
    }

    @Test
    fun enabling_a_tenant_makes_it_resolve_again() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.disableTenant("blue")
        tenancy.enableTenant("blue")
        assertNotNull(tenancy.tryFindDatabase("blue"))
        assertEquals(listOf(Triple("blue", "Data Source=blue.db", false)), rows())
    }

    @Test
    fun enabling_a_tenant_does_not_conjure_one_that_was_never_added() {
        val tenancy = tenancyFor()
        tenancy.buildDatabases()
        tenancy.enableTenant("nobody")
        assertNull(tenancy.findCachedDatabase("nobody"))
        assertTrue(rows().isEmpty())
    }

    @Test
    fun all_disabled_reports_the_disabled_tenants() {
        val tenancy = tenancyFor()
        for (t in listOf("blue", "green", "red")) tenancy.addDatabaseRecord(t, "Data Source=$t.db")
        tenancy.disableTenant("green")
        tenancy.disableTenant("red")
        assertEquals(listOf("green", "red"), tenancy.allDisabled().sorted())
    }

    @Test
    fun deleting_a_tenant_removes_its_record_and_evicts_it() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        val database = tenancy.findCachedDatabase("blue")!!
        tenancy.deleteDatabaseRecord("blue")
        assertTrue(rows().isEmpty())
        assertNull(tenancy.findCachedDatabase("blue"))
        assertTrue(database.disposed)
    }

    @Test
    fun clearing_removes_every_record_and_empties_the_cache() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        tenancy.clearAllDatabaseRecords()
        assertTrue(rows().isEmpty())
        assertTrue(tenancy.allDatabases().isEmpty())
    }

    @Test
    fun seed_databases_are_written_into_the_control_table() {
        val tenancy = tenancyFor { it.registerSeed("blue", "Data Source=blue.db").registerSeed("green", "Data Source=green.db") }
        assertEquals(listOf("blue", "green"), tenancy.buildDatabases().map { it.tenantId }.sorted())
        assertEquals(2, rows().size)
    }

    @Test
    fun seeding_happens_once() {
        val tenancy = tenancyFor { it.registerSeed("blue", "Data Source=blue.db") }
        tenancy.buildDatabases()
        tenancy.addDatabaseRecord("blue", "Data Source=corrected.db")
        tenancy.buildDatabases()
        assertEquals("Data Source=corrected.db", rows().single().second)
    }

    @Test
    fun the_application_name_reaches_the_tenant_database() {
        // A supplied data source, as Weasel's test does: the substituted rule would not make a JDBC URL of the master's
        M6.dataSource().use { master ->
            val tenancy = tenancyFor {
                it.applicationName = "reporting"
                it.addApplicationName = { value, name -> "$value;App=$name" }
                it.dataSource = master
            }
            tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
            assertEquals("Data Source=blue.db;App=reporting", tenancy.findCachedDatabase("blue")!!.connectionString)
            assertEquals("Data Source=blue.db", rows().single().second)
        }
    }

    @Test
    fun every_control_plane_call_goes_through_the_execute_seam() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.buildDatabases()
        tenancy.disableTenant("blue")
        tenancy.enableTenant("blue")
        tenancy.allDisabled()
        tenancy.lookupConnectionString("blue")
        tenancy.deleteDatabaseRecord("blue")
        tenancy.clearAllDatabaseRecords()
        assertTrue(tenancy.executions >= 9)
    }

    @Test
    fun tenant_ids_are_corrected_on_every_entry_point() {
        val tenancy = tenancyFor()
        tenancy.lowerCaseTenantIds = true
        tenancy.addDatabaseRecord("BLUE", "Data Source=blue.db")
        assertEquals("blue", rows().single().first)
        assertNotNull(tenancy.findCachedDatabase("Blue"))
        assertNotNull(tenancy.tryFindDatabase("bLuE"))
        tenancy.disableTenant("Blue")
        assertEquals(listOf("blue"), tenancy.allDisabled())
    }

    @Test
    fun disposal_disposes_every_cached_database() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        val databases = tenancy.allDatabases().toList()
        tenancy.close()
        assertTrue(databases.all { it.disposed })
    }

    @Test
    fun the_dynamic_source_finds_a_tenants_connection_string() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        assertEquals("Data Source=blue.db", tenancy.find("blue"))
        assertEquals(DatabaseCardinality.DYNAMIC_MULTIPLE, tenancy.cardinality)
    }

    @Test
    fun the_dynamic_source_refuses_an_unknown_or_disabled_tenant_the_same_way() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.disableTenant("blue")
        assertThrows<UnknownTenantIdException> { tenancy.find("blue") }
        assertThrows<UnknownTenantIdException> { tenancy.find("nobody") }
    }

    @Test
    fun the_dynamic_source_reports_tenant_ids_never_connection_strings() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db;Password=hunter2")
        assertEquals(listOf("blue"), tenancy.allActive())
        assertEquals("blue" to "blue", tenancy.allActiveByTenant().single())
    }

    @Test
    fun refreshing_drops_a_tenant_that_has_since_been_removed() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        sql(SqlText().append("delete from ").appendIdentifier(TABLE).append(" where tenant_id = ?").toString(), "green")
        tenancy.refresh()
        assertEquals(listOf("blue"), tenancy.allActive())
    }

    @Test
    fun the_dynamic_lifecycle_drives_the_same_runtime() {
        val source = tenancyFor()
        source.addTenant("blue", "Data Source=blue.db")
        assertEquals(listOf(Triple("blue", "Data Source=blue.db", false)), rows())
        source.disableTenant("blue")
        assertEquals(listOf("blue"), source.allDisabled())
        source.enableTenant("blue")
        assertTrue(source.allDisabled().isEmpty())
        source.removeTenant("blue")
        assertTrue(rows().isEmpty())
    }

    @Test
    fun auto_assignment_is_refused() {
        assertThrows<UnsupportedOperationException> { tenancyFor().addTenant("blue") }
    }

    @Test
    fun the_host_level_convenience_surface_is_wired_up() {
        val tenancy: MasterTableMultiTenancy = tenancyFor()
        assertTrue(tenancy.tryAddTenantDatabaseRecords("blue", "Data Source=blue.db"))
        assertEquals(1, rows().size)
        assertTrue(tenancy.clearAllDatabaseRecords())
        assertTrue(rows().isEmpty())
    }

    @Test
    fun building_databases_evicts_a_tenant_removed_by_another_node() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        val green = tenancy.findCachedDatabase("green")!!
        tenancyFor().deleteDatabaseRecord("green")
        assertSame(green, tenancy.findCachedDatabase("green"))

        assertEquals(listOf("blue"), tenancy.buildDatabases().map { it.tenantId })
        assertNull(tenancy.findCachedDatabase("green"))
        assertNull(tenancy.tryFindDatabase("green"))
        assertTrue(green.disposed)
    }

    @Test
    fun building_databases_evicts_a_tenant_disabled_by_another_node() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        val blue = tenancy.findCachedDatabase("blue")!!
        val green = tenancy.findCachedDatabase("green")!!
        tenancyFor().disableTenant("green")

        assertEquals(listOf("blue"), tenancy.buildDatabases().map { it.tenantId })
        assertNull(tenancy.findCachedDatabase("green"))
        assertTrue(green.disposed)
        assertSame(blue, tenancy.findCachedDatabase("blue"))
        assertFalse(blue.disposed)
    }

    @Test
    fun the_stale_tenant_hook_is_called_for_each_evicted_tenant_and_only_those() {
        val tenancy = tenancyFor()
        for (t in listOf("blue", "green", "red")) tenancy.addDatabaseRecord(t, "Data Source=$t.db")
        val green = tenancy.findCachedDatabase("green")!!
        val red = tenancy.findCachedDatabase("red")!!
        val other = tenancyFor()
        other.disableTenant("green")
        other.deleteDatabaseRecord("red")

        tenancy.buildDatabases()
        assertEquals(listOf("green" to green, "red" to red), tenancy.staleEvictions.sortedBy { it.first })

        tenancy.staleEvictions.clear()
        tenancy.buildDatabases()
        assertTrue(tenancy.staleEvictions.isEmpty())
    }

    @Test
    fun an_override_that_skips_the_base_eviction_keeps_the_tenant_cached() {
        val tenancy = tenancyFor()
        tenancy.keepStaleTenants = true
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        val green = tenancy.findCachedDatabase("green")!!
        tenancyFor().deleteDatabaseRecord("green")
        tenancy.buildDatabases()
        assertEquals(listOf("green"), tenancy.staleEvictions.map { it.first })
        assertSame(green, tenancy.findCachedDatabase("green"))
        assertFalse(green.disposed)
    }

    @Test
    fun a_tenant_re_added_while_the_table_is_being_read_is_not_evicted() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        val first = tenancy.findCachedDatabase("green")!!
        tenancyFor().deleteDatabaseRecord("green")

        tenancy.afterNextExecute = { tenancy.addDatabaseRecord("green", "Data Source=green.db") }
        tenancy.buildDatabases()

        val current = tenancy.findCachedDatabase("green")
        assertNotNull(current)
        assertNotSame(first, current)
        assertFalse(current!!.disposed)
        assertTrue(tenancy.staleEvictions.isEmpty())
    }

    @Test
    fun refreshing_keeps_a_live_tenants_database() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        val blue = tenancy.findCachedDatabase("blue")!!
        tenancy.refresh()
        assertSame(blue, tenancy.findCachedDatabase("blue"))
        assertFalse(blue.disposed)
    }

    @Test
    fun evicting_a_tenant_drops_the_cache_entry_and_leaves_the_record() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        val blue = tenancy.findCachedDatabase("blue")!!
        assertTrue(tenancy.evictForTest("blue"))
        assertFalse(tenancy.evictForTest("blue"))
        assertNull(tenancy.findCachedDatabase("blue"))
        assertTrue(blue.disposed)
        assertEquals(listOf(Triple("blue", "Data Source=blue.db", false)), rows())
        assertNotNull(tenancy.tryFindDatabase("blue"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_lookup_tells_unknown_disabled_and_enabled_apart(dialectRendersRowRead: Boolean) {
        val tenancy = tenancyFor()
        tenancy.dialectRendersRowRead = dialectRendersRowRead
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        tenancy.disableTenant("green")
        assertEquals(MasterTenantLookup(MasterTenantStatus.ENABLED, "Data Source=blue.db"), tenancy.lookupTenant("blue"))
        assertEquals(MasterTenantLookup(MasterTenantStatus.DISABLED, null), tenancy.lookupTenant("green"))
        assertEquals(MasterTenantLookup(MasterTenantStatus.UNKNOWN, null), tenancy.lookupTenant("nobody"))
    }

    @Test
    fun a_lookup_applies_the_tenant_id_correction() {
        val tenancy = tenancyFor()
        tenancy.lowerCaseTenantIds = true
        tenancy.dialectRendersRowRead = false
        tenancy.addDatabaseRecord("green", "Data Source=green.db")
        tenancy.disableTenant("green")
        assertEquals(MasterTenantStatus.DISABLED, tenancy.lookupTenant("GREEN").status)
    }

    @Test
    fun resolving_a_tenant_says_why_there_is_nothing_to_route_to() {
        val writer = tenancyFor()
        writer.addDatabaseRecord("blue", "Data Source=blue.db")
        writer.addDatabaseRecord("green", "Data Source=green.db")
        writer.disableTenant("green")

        val tenancy = tenancyFor()
        val blue = tenancy.resolveTenant("blue")
        assertEquals(MasterTenantStatus.ENABLED, blue.status)
        assertEquals("Data Source=blue.db", blue.database!!.connectionString)
        assertSame(blue.database, tenancy.findCachedDatabase("blue"))
        assertSame(blue.database, tenancy.resolveTenant("blue").database)
        assertEquals(MasterTenantResolution<TestDatabase>(MasterTenantStatus.DISABLED, null), tenancy.resolveTenant("green"))
        assertEquals(MasterTenantResolution<TestDatabase>(MasterTenantStatus.UNKNOWN, null), tenancy.resolveTenant("nobody"))
        assertEquals(listOf("blue"), tenancy.allTenantIds())
    }

    @Test
    fun the_refusal_hook_lets_a_store_refuse_a_disabled_tenant_as_disabled() {
        val tenancy = tenancyFor()
        tenancy.refuseDisabledAsDisabled = true
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.disableTenant("blue")
        assertThrows<DisabledTenantException> { tenancy.find("blue") }
        val unknown = assertThrows<UnknownTenantIdException> { tenancy.find("nobody") }
        assertFalse(unknown is DisabledTenantException)
        assertEquals(listOf("blue" to MasterTenantStatus.DISABLED, "nobody" to MasterTenantStatus.UNKNOWN), tenancy.refusals)
    }

    @Test
    fun the_default_refusal_is_still_unknown_for_a_disabled_tenant() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.disableTenant("blue")
        val refusal = assertThrows<UnknownTenantIdException> { tenancy.find("blue") }
        assertEquals(UnknownTenantIdException::class.java, refusal.javaClass)
    }

    /** Weasel's synchronous resolution; on the JVM [MasterTableTenancyBase.resolveTenant] is the one path. */
    @Test
    fun what_the_synchronous_path_caches_is_evicted_like_anything_else() {
        val tenancy = tenancyFor()
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.evictForTest("blue")
        val blue = tenancy.resolveTenant("blue")
        tenancyFor().disableTenant("blue")
        tenancy.buildDatabases()
        assertNull(tenancy.findCachedDatabase("blue"))
        assertTrue(blue.database!!.disposed)
        assertEquals(MasterTenantStatus.DISABLED, tenancy.resolveTenant("blue").status)
    }

    @Test
    fun the_synchronous_path_applies_the_tenant_id_correction() {
        val tenancy = tenancyFor()
        tenancy.lowerCaseTenantIds = true
        tenancy.addDatabaseRecord("blue", "Data Source=blue.db")
        tenancy.evictForTest("blue")
        assertEquals(MasterTenantStatus.ENABLED, tenancy.resolveTenant("BLUE").status)
        assertEquals(listOf("blue"), tenancy.allTenantIds())
    }

    @Test
    fun any_other_failure_of_the_read_is_thrown() {
        val tenancy = tenancyFor { it.autoCreate = AutoCreate.NONE }
        assertThrows<PSQLException> { tenancy.allDisabled() }
        assertThrows<PSQLException> { tenancy.resolveTenant("blue") }
    }

    class TestDatabase(val tenantId: String, val connectionString: String) : AutoCloseable {
        var disposed = false
            private set

        override fun close() {
            disposed = true
        }
    }

    /** Weasel's `SqliteTenantDialect`, on PostgreSQL: `tenants (tenant_id, connection_string, is_disabled int)`. */
    class TestTenantDialect : MasterTenantTableDialect {
        var createControlTableCalls = 0
        var rendersRowRead = true

        override fun qualifiedTableName(schemaName: String, tableName: String) = DbObjectName(schemaName, tableName)

        override fun createControlTable(schemaName: String, tableName: String, qualifiedTableName: DbObjectName): String {
            createControlTableCalls++
            return SqlText().append("create table if not exists ").appendIdentifier(qualifiedTableName)
                .append(" (tenant_id text not null primary key, connection_string text not null, is_disabled integer not null default 0)").toString()
        }

        override fun selectEnabledTenants(qualifiedTableName: DbObjectName) =
            SqlText().append("select tenant_id, connection_string from ").appendIdentifier(qualifiedTableName).append(" where is_disabled = 0").toString()

        override fun selectDisabledTenantIds(qualifiedTableName: DbObjectName) =
            SqlText().append("select tenant_id from ").appendIdentifier(qualifiedTableName).append(" where is_disabled = 1").toString()

        override fun selectConnectionString(qualifiedTableName: DbObjectName) =
            SqlText().append("select connection_string from ").appendIdentifier(qualifiedTableName).append(" where tenant_id = ? and is_disabled = 0").toString()

        override fun selectTenantRow(qualifiedTableName: DbObjectName): String? =
            if (rendersRowRead) SqlText().append("select connection_string, is_disabled from ").appendIdentifier(qualifiedTableName).append(" where tenant_id = ?").toString()
            else null

        override fun upsertTenant(qualifiedTableName: DbObjectName) =
            SqlText().append("insert into ").appendIdentifier(qualifiedTableName).append(" (tenant_id, connection_string, is_disabled) values (?, ?, 0) ")
                .append("on conflict (tenant_id) do update set connection_string = excluded.connection_string").toString()

        override fun deleteTenant(qualifiedTableName: DbObjectName) =
            SqlText().append("delete from ").appendIdentifier(qualifiedTableName).append(" where tenant_id = ?").toString()

        override fun deleteAllTenants(qualifiedTableName: DbObjectName) = SqlText().append("delete from ").appendIdentifier(qualifiedTableName).toString()

        override fun setTenantDisabled(qualifiedTableName: DbObjectName, disabled: Boolean) =
            if (disabled) SqlText().append("update ").appendIdentifier(qualifiedTableName).append(" set is_disabled = 1 where tenant_id = ?").toString()
            else SqlText().append("update ").appendIdentifier(qualifiedTableName).append(" set is_disabled = 0 where tenant_id = ?").toString()
    }

    class TestTenancy private constructor(options: MasterTableTenancyOptions, private val testDialect: TestTenantDialect) :
        MasterTableTenancyBase<TestDatabase>(options, "tenants", testDialect) {
        constructor(options: MasterTableTenancyOptions) : this(options, TestTenantDialect())

        var executions = 0
            private set
        val provisioningAttempts: Int get() = testDialect.createControlTableCalls
        var lowerCaseTenantIds = false
        var dialectRendersRowRead: Boolean
            get() = testDialect.rendersRowRead
            set(value) { testDialect.rendersRowRead = value }
        val staleEvictions = ArrayList<Pair<String, TestDatabase>>()
        var keepStaleTenants = false
        var refuseDisabledAsDisabled = false
        val refusals = ArrayList<Pair<String, MasterTenantStatus>>()
        var afterNextExecute: (() -> Unit)? = null

        fun evictForTest(tenantId: String): Boolean = evictTenant(tenantId)

        override fun buildDataSource(connectionString: String): DataSource = M6.dataSourceFor(connectionString)

        override fun buildDatabase(tenantId: String, connectionString: String) = TestDatabase(tenantId, connectionString)

        override fun correctTenantId(tenantId: String) = if (lowerCaseTenantIds) tenantId.lowercase() else tenantId

        override fun evictStaleTenant(tenantId: String, database: TestDatabase) {
            staleEvictions += tenantId to database
            if (!keepStaleTenants) super.evictStaleTenant(tenantId, database)
        }

        override fun createTenantRefusal(tenantId: String, status: MasterTenantStatus): UnknownTenantIdException {
            refusals += tenantId to status
            return if (refuseDisabledAsDisabled && status == MasterTenantStatus.DISABLED) DisabledTenantException(tenantId)
            else super.createTenantRefusal(tenantId, status)
        }

        override fun <T> execute(operation: () -> T): T {
            executions++
            val result = super.execute(operation)
            val after = afterNextExecute
            if (after != null) {
                afterNextExecute = null
                after()
            }
            return result
        }
    }

    companion object {
        const val SCHEMA = "m6_tenancy"
        val TABLE = DbObjectName(SCHEMA, "tenants")

    }
}
