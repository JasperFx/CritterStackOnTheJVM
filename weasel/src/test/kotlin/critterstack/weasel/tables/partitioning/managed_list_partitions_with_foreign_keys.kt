package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.ForeignKey
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException

/**
 * Weasel's Tables/partitioning/managed_list_partitions_with_foreign_keys.cs (weasel#890, #891, #895, #896): dropping,
 * narrowing and re-adding managed partitions when the managed tables have foreign keys between them. Every test.
 * Schema `ip6_managed_list_fks`, reset per test.
 */
class managed_list_partitions_with_foreign_keys {
    private val schema = "ip6_managed_list_fks"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun tenantTable(name: String) = Table(DbObjectName(schema, name)).apply {
        addColumn("tenant_id", "varchar").asPrimaryKey().notNull()
        addColumn("id", "integer").asPrimaryKey()
    }

    private fun addForeignKey(table: Table, column: String, referenced: Table) {
        table.addColumn(column, "integer")
        table.foreignKeys.add(ForeignKey("fk_${table.identifier.name.value}_$column").apply {
            columnNames = listOf("tenant_id", column)
            linkedNames = listOf("tenant_id", "id")
            linkedTable = referenced.identifier
        })
    }

    /** The tables registered referenced-first, the order a feature yields them in: the order that used to break the drop. */
    private fun theDatabase(vararg tables: Table) = theDatabase(mapOf("red" to "red", "blue" to "blue"), *tables)

    private fun theDatabase(values: Map<String, String>, vararg tables: Table): ForeignKeyDatabase {
        val database = ForeignKeyDatabase(schema, tables.toList())
        database.partitions.resetValues(database, values)
        database.applyAllConfiguredChanges()
        return database
    }

    private fun partitionValues(name: String) = ManagedCatalog.partitionValues(schema, name)
    private fun tableExists(name: String) = ManagedCatalog.tableExists(schema, name)
    private fun tenantsIn(table: String): List<String> = Db.connect().use { c ->
        c.prepareStatement("select tenant_id from ip6_managed_list_fks.$table order by tenant_id, id") // sql-gate: a fixed table name of this test
            .use { ps -> ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
    }
    private fun registry() = ManagedCatalog.registry(DbObjectName(schema, "partitions"))
    private fun execute(sql: String) = Db.exec(sql)

    private fun foreignKeyCount(): Long =
        Db.scalarLong("select count(*) from pg_constraint where contype = 'f' and connamespace = to_regnamespace(?) and conparentid = 0", schema)

    @Test
    fun dropping_a_partition_drops_the_referencing_and_the_referenced_partition() {
        val customers = tenantTable("customers")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(customers, orders)

        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('red', 1), ('blue', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('red', 10, 1), ('red', 11, 1), ('blue', 10, 1)")

        database.partitions.dropPartitionFromAllTables(database, listOf("red"))

        assertFalse(tableExists("orders_red"))
        assertFalse(tableExists("customers_red"))

        assertEquals(listOf("blue"), tenantsIn("orders"))
        assertEquals(listOf("blue"), tenantsIn("customers"))

        assertTrue(tableExists("orders_blue"))
        assertTrue(tableExists("customers_blue"))
    }

    @Test
    fun dropping_by_value_drops_the_referencing_and_the_referenced_partition() {
        val customers = tenantTable("customers")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(customers, orders)

        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('red', 1), ('blue', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('red', 10, 1), ('blue', 10, 1)")

        database.partitions.dropPartitionFromAllTablesForValue(database, "red")

        assertFalse(tableExists("orders_red"))
        assertFalse(tableExists("customers_red"))

        assertEquals(listOf("blue"), tenantsIn("orders"))
        assertEquals(listOf("blue"), tenantsIn("customers"))
    }

    @Test
    fun dropping_a_partition_of_a_self_referencing_table() {
        val nodes = tenantTable("nodes")
        addForeignKey(nodes, "parent_id", nodes)

        val customers = tenantTable("customers")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(nodes, customers, orders)

        // A small tree per tenant: 1 <- 2 <- 3
        execute("insert into ip6_managed_list_fks.nodes (tenant_id, id, parent_id) values ('red', 1, null), ('red', 2, 1), ('red', 3, 2), ('blue', 1, null), ('blue', 2, 1)")
        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('red', 1), ('blue', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('red', 10, 1), ('blue', 10, 1)")

        database.partitions.dropPartitionFromAllTables(database, listOf("red"))

        assertFalse(tableExists("nodes_red"))
        assertFalse(tableExists("orders_red"))
        assertFalse(tableExists("customers_red"))

        assertEquals(listOf("blue", "blue"), tenantsIn("nodes"))
        assertEquals(listOf("blue"), tenantsIn("orders"))
        assertEquals(listOf("blue"), tenantsIn("customers"))
    }

    @Test
    fun dropping_a_partition_of_a_self_referencing_table_keeps_the_foreign_key() {
        // weasel#895
        val nodes = tenantTable("nodes")
        addForeignKey(nodes, "parent_id", nodes)

        val database = theDatabase(nodes)

        execute("insert into ip6_managed_list_fks.nodes (tenant_id, id, parent_id) values ('red', 1, null), ('red', 2, 1), ('red', 3, 2), ('blue', 1, null), ('blue', 2, 1)")

        val foreignKeys = foreignKeyCount()

        database.partitions.dropPartitionFromAllTablesForValue(database, "red")

        assertFalse(tableExists("nodes_red"))
        assertEquals(listOf("blue", "blue"), tenantsIn("nodes"))

        assertEquals(foreignKeys, foreignKeyCount())

        // Still enforced on the surviving partition
        assertThrows<SQLException> { execute("insert into ip6_managed_list_fks.nodes (tenant_id, id, parent_id) values ('blue', 3, 99)") }
    }

    @Test
    fun removing_one_value_from_a_shared_partition_of_a_referenced_table() {
        // weasel#891: the referenced table's partition keeps its bound; the referencing one is narrowed
        val customers = tenantTable("customers")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(mapOf("a" to "small", "b" to "small"), customers, orders)

        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('a', 1), ('b', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('a', 10, 1), ('b', 10, 1)")

        database.partitions.dropPartitionFromAllTablesForValue(database, "a")

        assertEquals(listOf("b"), tenantsIn("orders"))
        assertEquals(listOf("b"), tenantsIn("customers"))

        assertEquals(listOf("b"), partitionValues("orders_small"))
        assertEquals(listOf("a", "b"), partitionValues("customers_small"))

        assertEquals(setOf("b"), database.partitions.values.keys)
        database.partitions.forceReload()
        database.partitions.initialize(database)
        assertEquals(setOf("b"), database.partitions.values.keys)

        // The survivor still works
        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('b', 2)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('b', 11, 2)")

        // The departed value can come back into the same bucket
        database.partitions.addPartitionToAllTables(database, mapOf("a" to "small"))
        assertEquals(listOf("a", "b"), partitionValues("orders_small"))
        assertEquals(listOf("a", "b"), partitionValues("customers_small"))
        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('a', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('a', 10, 1)")

        // and the partition goes with its last member
        database.partitions.dropPartitionFromAllTablesForValue(database, "a")
        database.partitions.dropPartitionFromAllTablesForValue(database, "b")

        assertFalse(tableExists("orders_small"))
        assertFalse(tableExists("customers_small"))
        assertTrue(database.partitions.values.isEmpty())
    }

    /** weasel#896: customers (referenced) and orders share bucket "small" between "a" and "b", and "a" has just left it. */
    private fun aValueThatLeftASharedBucketOfAReferencedTable(): ForeignKeyDatabase {
        val customers = tenantTable("customers")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(mapOf("a" to "small", "b" to "small"), customers, orders)

        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('a', 1), ('b', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('a', 10, 1), ('b', 10, 1)")

        database.partitions.dropPartitionFromAllTablesForValue(database, "a")

        assertEquals(listOf("a", "b"), partitionValues("customers_small"))
        assertEquals(listOf("b"), partitionValues("orders_small"))

        return database
    }

    private fun theValueIsBackInTheSharedBucket(database: ForeignKeyDatabase) {
        assertFalse(tableExists("customers_a"))
        assertFalse(tableExists("orders_a"))

        assertEquals(listOf("a", "b"), partitionValues("customers_small"))
        assertEquals(listOf("a", "b"), partitionValues("orders_small"))

        // The registry and the in-memory map agree with the tables
        assertEquals(mapOf("a" to "small", "b" to "small"), registry())
        assertEquals("small", database.partitions.values["a"])
        assertEquals("small", database.partitions.partitions().single().suffix)

        database.partitions.forceReload()
        database.partitions.initialize(database)
        assertEquals("small", database.partitions.values["a"])

        // and the value works again on both tables
        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('a', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('a', 10, 1)")
        assertEquals(listOf("a", "b"), tenantsIn("orders"))
    }

    @Test
    fun re_adding_a_value_under_a_different_suffix_goes_back_into_the_bucket_that_still_covers_it() {
        val database = aValueThatLeftASharedBucketOfAReferencedTable()

        val statuses = database.partitions.addPartitionToAllTables(database, mapOf("a" to "a"))

        assertTrue(statuses.all { it.status == PartitionMigrationStatus.COMPLETE })
        theValueIsBackInTheSharedBucket(database)
    }

    @Test
    fun re_adding_a_single_value_under_a_different_suffix_goes_back_into_the_bucket_that_still_covers_it() {
        val database = aValueThatLeftASharedBucketOfAReferencedTable()

        database.partitions.addPartitionToAllTables(database, "a", "a")

        theValueIsBackInTheSharedBucket(database)
    }

    @Test
    fun resetting_values_keeps_a_covered_value_in_its_bucket() {
        val database = aValueThatLeftASharedBucketOfAReferencedTable()

        database.partitions.resetValues(database, mapOf("a" to "a", "b" to "small"))

        assertEquals(mapOf("a" to "small", "b" to "small"), registry())
        assertEquals("small", database.partitions.values["a"])
    }

    @Test
    fun a_value_never_in_a_bucket_still_gets_its_own_partition() {
        val database = aValueThatLeftASharedBucketOfAReferencedTable()

        val statuses = database.partitions.addPartitionToAllTables(database, mapOf("c" to "c"))

        assertTrue(statuses.all { it.status == PartitionMigrationStatus.COMPLETE })

        assertEquals(listOf("c"), partitionValues("customers_c"))
        assertEquals(listOf("c"), partitionValues("orders_c"))
        assertEquals(listOf("a", "b"), partitionValues("customers_small"))
        assertEquals(listOf("b"), partitionValues("orders_small"))

        assertEquals(mapOf("b" to "small", "c" to "c"), registry())
        assertEquals("c", database.partitions.values["c"])
    }

    @Test
    fun re_adding_is_refused_when_a_referenced_table_would_have_to_widen_its_bucket() {
        // The referenced table's bucket no longer covers "a" while the referencing table's still does
        val customers = tenantTable("customers")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(mapOf("a" to "small", "b" to "small"), customers, orders)

        execute("alter table ip6_managed_list_fks.customers detach partition ip6_managed_list_fks.customers_small; alter table ip6_managed_list_fks.customers attach partition ip6_managed_list_fks.customers_small for values in ('b')")
        execute("delete from ip6_managed_list_fks.partitions where partition_value = 'a'")
        database.partitions.forceReload()

        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('b', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('b', 10, 1)")

        // Weasel's InvalidOperationException
        val ex = assertThrows<IllegalStateException> { database.partitions.addPartitionToAllTables(database, mapOf("a" to "a")) }

        assertTrue(ex.message!!.contains("'a'"))
        assertTrue(ex.message!!.contains("orders_small"))
        assertTrue(ex.message!!.contains("customers_small"))

        // Nothing was changed
        assertFalse(tableExists("customers_a"))
        assertFalse(tableExists("orders_a"))
        assertEquals(listOf("b"), partitionValues("customers_small"))
        assertEquals(listOf("a", "b"), partitionValues("orders_small"))
        assertEquals(mapOf("b" to "small"), registry())
        assertEquals(setOf("b"), database.partitions.values.keys)
    }

    @Test
    fun removing_one_value_from_a_shared_partition_of_a_self_referencing_table() {
        val nodes = tenantTable("nodes")
        addForeignKey(nodes, "parent_id", nodes)
        val audit = tenantTable("audit")

        val database = theDatabase(mapOf("a" to "small", "b" to "small"), nodes, audit)

        execute("insert into ip6_managed_list_fks.nodes (tenant_id, id, parent_id) values ('a', 1, null), ('a', 2, 1), ('b', 1, null), ('b', 2, 1)")
        execute("insert into ip6_managed_list_fks.audit (tenant_id, id) values ('a', 1), ('b', 1)")

        database.partitions.dropPartitionFromAllTablesForValue(database, "a")

        assertEquals(listOf("b", "b"), tenantsIn("nodes"))
        assertEquals(listOf("b"), tenantsIn("audit"))

        assertEquals(listOf("a", "b"), partitionValues("nodes_small"))

        // A table nothing references is still narrowed
        assertEquals(listOf("b"), partitionValues("audit_small"))
    }

    @Test
    fun dropping_a_partition_of_a_table_with_no_foreign_keys_alongside() {
        val customers = tenantTable("customers")
        val audit = tenantTable("audit")
        val orders = tenantTable("orders")
        addForeignKey(orders, "customer_id", customers)

        val database = theDatabase(customers, audit, orders)

        execute("insert into ip6_managed_list_fks.customers (tenant_id, id) values ('red', 1), ('blue', 1)")
        execute("insert into ip6_managed_list_fks.audit (tenant_id, id) values ('red', 1), ('red', 2), ('blue', 1)")
        execute("insert into ip6_managed_list_fks.orders (tenant_id, id, customer_id) values ('red', 10, 1), ('blue', 10, 1)")

        database.partitions.dropPartitionFromAllTables(database, listOf("red"))

        assertFalse(tableExists("audit_red"))
        assertFalse(tableExists("orders_red"))
        assertFalse(tableExists("customers_red"))

        assertEquals(listOf("blue"), tenantsIn("audit"))
        assertEquals(listOf("blue"), tenantsIn("orders"))
        assertEquals(listOf("blue"), tenantsIn("customers"))
    }
}
