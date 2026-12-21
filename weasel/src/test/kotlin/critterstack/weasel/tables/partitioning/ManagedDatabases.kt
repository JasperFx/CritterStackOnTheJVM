package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import java.sql.Connection

/**
 * The databases of Weasel's managed-partition tests, as [PartitionedDatabase]s. Weasel's `PostgresqlDatabase` applies
 * its configuration through the table delta; until the table delta port lands here, [applyAllConfiguredChanges]
 * loads the registry (as Weasel's database initializers do) and runs each table's create DDL. Every statement of it
 * is `CREATE … IF NOT EXISTS`, so on tables that exist it adds exactly the partitions they lack: what the partition
 * half of a migration does for a managed table. [fetchExistingTables] reads the partitioning back through the #6 seam.
 */
internal open class TestPartitionedDatabase(private val objects: () -> List<SchemaObject>) : PartitionedDatabase {
    override fun openConnection(): Connection = Db.connect()

    override fun allObjects(): List<SchemaObject> = objects()

    val tables: List<Table> get() = allObjects().filterIsInstance<Table>()

    protected open fun initialize() {}

    fun applyAllConfiguredChanges() {
        initialize()
        for (schema in tables.map { it.identifier.schema }.distinct()) {
            Db.exec(SqlText().append("create schema if not exists ").appendIdentifier(schema).toString())
        }
        for (table in tables) Db.exec(table.toCreateSql(PostgresqlMigrator()))
    }

    /** Each table as the database holds it, its partitioning read back. */
    fun fetchExistingTables(): List<Table> = tables.map { PartitionTesting.existing(it) }
}

/** Weasel's `ManagedListDatabase` with its `People` feature: teams and players, list-partitioned by color. */
internal class ManagedListDatabase(private val schema: String, private val ignorePartitionsInMigration: Boolean = false) :
    TestPartitionedDatabase({ emptyList() }) {
    val partitions = ManagedListPartitions("Partitions", DbObjectName(schema, "partitions"))

    private fun managed(name: String) = Table(DbObjectName(schema, name)).apply {
        addColumn("name", "varchar").asPrimaryKey()
        addColumn("color", "varchar").asPrimaryKey().notNull()
        partitionByList("color").usePartitionManager(partitions)
        this.ignorePartitionsInMigration = this@ManagedListDatabase.ignorePartitionsInMigration
    }

    val teams = managed("teams")
    val players = managed("players")

    override fun allObjects(): List<SchemaObject> = listOf(teams, players)

    override fun initialize() = partitions.initialize(this)
}

/** Weasel's `ForeignKeyDatabase`: the given tables, each list-partitioned by tenant_id through one manager. */
internal class ForeignKeyDatabase(schema: String, private val managedTables: List<Table>) : TestPartitionedDatabase({ emptyList() }) {
    val partitions = ManagedListPartitions("Partitions", DbObjectName(schema, "partitions"))

    init {
        for (table in managedTables) table.partitionByList("tenant_id").usePartitionManager(partitions)
    }

    override fun allObjects(): List<SchemaObject> = managedTables

    override fun initialize() = partitions.initialize(this)
}

/** Weasel's `ManagedRangeDatabase` with its `Events` feature. */
internal class ManagedRangeDatabase(schema: String, now: java.time.OffsetDateTime, policy: RollingWindowPolicy = RollingWindowPolicy.monthly(1, 2)) :
    TestPartitionedDatabase({ emptyList() }) {
    val clock = managed_range_partitions.TestClock(now)
    val partitions = ManagedRangePartitions(policy, clock)

    val events = Table(DbObjectName(schema, "events")).apply {
        addColumn("id", "uuid").asPrimaryKey()
        // PostgreSQL requires the partition key in every unique constraint of a partitioned table
        addColumn("occurred_at", "timestamp with time zone").asPrimaryKey().notNull()
        addColumn("name", "varchar")
        partitionByRange("occurred_at").usePartitionManager(partitions)
    }

    override fun allObjects(): List<SchemaObject> = listOf(events)
}

/** Catalog reads the managed-partition tests share. */
internal object ManagedCatalog {
    fun tableExists(schema: String, name: String) = PartitionTesting.tableExists(schema, name)

    /** The values a partition's bound covers, sorted. */
    fun partitionValues(schema: String, name: String): List<String> {
        val bound = Db.connect().use { c ->
            c.prepareStatement("select pg_get_expr(c.relpartbound, c.oid) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?").use { ps ->
                ps.setString(1, schema)
                ps.setString(2, name)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        } ?: return emptyList()
        return PartitionValue.parenthesizedLiterals(bound).first.map { (PartitionValue.fromSqlLiteral(it) as PartitionValue.Text).value }.sorted()
    }

    /** A column of every row, in order. */
    fun column(table: DbObjectName, column: String, orderBy: String): List<String> = Db.connect().use { c ->
        val sql = SqlText().append("select ").appendIdentifier(Identifier.of(column)).append(" from ").appendIdentifier(table)
            .append(" order by ").appendIdentifier(Identifier.of(orderBy)).toString()
        c.prepareStatement(sql).use { ps -> ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
    }

    /** The registry rows, value to suffix. */
    fun registry(registry: DbObjectName): Map<String, String> = Db.connect().use { c ->
        val sql = SqlText().append("select partition_value, partition_suffix from ").appendIdentifier(registry).toString()
        c.prepareStatement(sql).use { ps -> ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) } } }
    }
}
