package critterstack.weasel.tables.partitioning

import critterstack.weasel.CommandBuilder
import critterstack.weasel.SqlText
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.toTempCopyTable
import critterstack.weasel.tables.ForeignKey
import critterstack.weasel.tables.Table
import java.sql.ResultSet

/**
 * The issue #6 seam between the table delta and partitioning: the partition half of Weasel's `Table.FetchExisting`
 * and of `TableDelta`. `Table.configureQueryCommand` calls [configureQueryCommand], which appends exactly ONE
 * statement; `Table.createDelta` calls [read] for that one result set, puts the result on the actual table, then
 * calls [compare].
 *
 * Weasel reads the partitioning with two statements (the strategy and its columns, then every partition's bound);
 * here they are one `union all`, so the table's composite keeps one statement per concern. Values are parameters.
 */
object PartitionIntrospection {
    /**
     * Append one statement reading the table's partitioning. Rows of kind `c` are the partition columns in key order
     * with the strategy (`list`, `range`, `hash`); rows of kind `p` are the partitions with
     * `pg_get_expr(relpartbound)` (`FOR VALUES IN (…)`, `FOR VALUES FROM (…) TO (…)`, `FOR VALUES WITH (…)`,
     * `DEFAULT`). An expression partition key has no column row, so it reads as not partitioned, as in Weasel.
     */
    @JvmStatic
    fun configureQueryCommand(builder: CommandBuilder, table: Table) {
        val schema = table.identifier.schema.value
        val name = table.identifier.name.value
        builder.append("select 'c' as kind, a.attname::text as name, ")
            .append("case p.partstrat when 'l' then 'list' when 'h' then 'hash' when 'r' then 'range' end as detail, k.ord::int as position ")
            .append("from pg_partitioned_table p ")
            .append("join pg_class c on c.oid = p.partrelid ")
            .append("join pg_namespace n on n.oid = c.relnamespace ")
            .append("cross join lateral unnest(p.partattrs::int2[]) with ordinality as k(attnum, ord) ")
            .append("join pg_attribute a on a.attrelid = c.oid and a.attnum = k.attnum ")
            .append("where n.nspname = ").appendParameter(schema).append(" and c.relname = ").appendParameter(name)
            .append(" union all ")
            .append("select 'p', pt.relname::text, pg_get_expr(pt.relpartbound, pt.oid, true), 0 ")
            .append("from pg_class base_tb ")
            .append("join pg_namespace ns on ns.oid = base_tb.relnamespace ")
            .append("join pg_inherits i on i.inhparent = base_tb.oid ")
            .append("join pg_class pt on pt.oid = i.inhrelid ")
            .append("where ns.nspname = ").appendParameter(schema).append(" and base_tb.relname = ").appendParameter(name)
            .append(" order by 1, 4, 2")
    }

    /**
     * Read that statement's one result set into the actual table's partitioning, or null when it is not
     * partitioned: Weasel's `readPartitionsAsync` and the strategies' `ReadPartitionsAsync`.
     */
    @JvmStatic
    fun read(results: IntrospectionResults, table: Table): TablePartitioning? = results.next().use { read(it, table) }

    /** [read] over a result set already positioned before its first row. */
    @JvmStatic
    fun read(rs: ResultSet, table: Table): TablePartitioning? {
        val columns = ArrayList<String>()
        var strategy = "none"
        val partitions = ArrayList<Pair<String, String?>>()
        while (rs.next()) {
            if (rs.getString(1) == "c") {
                columns += rs.getString(2)
                strategy = rs.getString(3)
            } else {
                partitions += rs.getString(2) to rs.getString(3)
            }
        }
        return toPartitioning(table, strategy, columns, partitions)
    }

    /** The partitioning [strategy] over [columns] holding [partitions] (name and bound expression), or null. */
    internal fun toPartitioning(table: Table, strategy: String, columns: List<String>, partitions: List<Pair<String, String?>>): TablePartitioning? {
        if (columns.isEmpty()) return null
        val identifier = table.identifier
        return when (strategy) {
            "list" -> ListPartitioning(columns).also { list ->
                for ((name, expression) in partitions) {
                    val bound = expression ?: continue
                    // By the bound, not the name: a value partition may be named <table>_default (Marten's *DEFAULT* tenant)
                    if (bound.trim() == "DEFAULT") list.hasExistingDefault = true
                    else list.addReadPartition(ListPartition.parse(identifier, name, bound))
                }
            }
            "range" -> RangePartitioning(columns).also { range ->
                for ((name, expression) in partitions) {
                    val bound = expression ?: continue
                    // Weasel recognized the default by its name; the bound is what makes it the default
                    if (bound.trim() == "DEFAULT") range.hasExistingDefault = true
                    else range.addReadRange(RangePartition.parse(identifier, name, bound))
                }
            }
            "hash" -> HashPartitioning(columns).also { hash ->
                for ((name, expression) in partitions) {
                    val bound = expression ?: continue
                    hash.addReadPartition(HashPartition.parse(suffixName(identifier, name), bound))
                }
            }
            else -> null
        }
    }

    /**
     * Compare expected and actual partitioning: the partition half of Weasel's `TableDelta`. Partitioned on one
     * side only: REBUILD. Both: the expected strategy's [TablePartitioning.createDelta]. Neither: NONE.
     */
    @JvmStatic
    fun compare(expected: Table, actual: Table): PartitionComparison {
        val expectedPartitioning = expected.partitioning
        val actualPartitioning = actual.partitioning
        val comparison = when {
            expectedPartitioning == null -> if (actualPartitioning != null) PartitionComparison.rebuild() else PartitionComparison.NONE
            actualPartitioning == null -> PartitionComparison.rebuild()
            else -> expectedPartitioning.createDelta(expected, actualPartitioning)
        }
        return if (comparison.kind == PartitionComparison.Kind.REBUILD) PartitionComparison(PartitionComparison.Kind.REBUILD, emptyList(), actual) else comparison
    }
}

/**
 * The partition half of a table delta: Weasel's `PartitionDelta` with its `MissingPartitions`. NONE: nothing to do.
 * UPDATE (Weasel's `Additive`): [writeUpdate] creates the [missing] partitions in place. REBUILD: the partitioning
 * cannot change in place, and [writeUpdate] writes the whole rebuild (Weasel's `writePartitionRebuild`); the table
 * delta writes nothing else for the table then, as Weasel's returns straight after it.
 */
open class PartitionComparison @JvmOverloads constructor(
    val kind: Kind,
    /** The expected partitions the database lacks: what an UPDATE creates. */
    val missing: List<Partition> = emptyList(),
    /** The table as read back, for a REBUILD: the columns its data is copied out of. */
    val actual: Table? = null,
) {
    enum class Kind { NONE, UPDATE, REBUILD }

    /**
     * Foreign keys of OTHER tables that reference this one, with their tables: a rebuild drops the table with
     * CASCADE, which takes them with it, so it adds them back. Weasel's `TableDelta.ReferencingForeignKeys`, filled
     * by the table delta's post-processing across the migration.
     */
    val referencingForeignKeys: MutableList<Pair<Table, ForeignKey>> = ArrayList()

    /** [writeUpdate] with Weasel's default migrator rules. */
    open fun writeUpdate(writer: SqlText, table: Table) = writeUpdate(PostgresqlMigrator(), writer, table)

    /** The DDL for [kind] against [table], the expected table. */
    open fun writeUpdate(migrator: Migrator, writer: SqlText, table: Table) {
        when (kind) {
            Kind.NONE -> {}
            Kind.UPDATE -> for (partition in missing) {
                writer.appendLine()
                partition.writeCreateStatement(writer, table)
            }
            Kind.REBUILD -> writeRebuild(migrator, writer, table)
        }
    }

    /**
     * Weasel's `writePartitionRebuild` (weasel#871, weasel#882): lock the table, copy it aside, drop it, create it as
     * expected (indexes built in place: the table is empty, and a concurrent build cannot run in the transaction),
     * copy the rows back, drop the copy, and add back the foreign keys the drop cascaded to.
     *
     * `LOCK TABLE` needs a transaction block. When [writer] already runs in one ([SqlText.runsInOneTransaction]: a
     * migration command the migrator wrapped in `begin;` / `commit;`, or the `DO` block of a transactional script) the
     * rebuild opens none of its own (a nested `commit` would end that transaction early); otherwise it wraps itself in
     * `begin;` / `commit;` (Weasel's `RunsInOneTransaction` decision).
     *
     * Deviation: Weasel first added and altered the old table's columns so the copy had every expected column; here
     * the copy back selects the expected columns the old table has (by name), so nothing is changed on the old,
     * still-partitioned table at all, and a new column takes its default. The table delta writes no column changes
     * before a rebuild.
     */
    protected open fun writeRebuild(migrator: Migrator, writer: SqlText, table: Table) {
        val ownTransaction = !writer.runsInOneTransaction
        if (ownTransaction) writer.append("begin;").appendLine()

        writer.append("lock table ").appendIdentifier(table.identifier).append(" in access exclusive mode;").appendLine()

        val temp = table.identifier.toTempCopyTable()
        writer.append("create table ").appendIdentifier(temp).append(" as select * from ").appendIdentifier(table.identifier).append(";").appendLine()
        writer.append("drop table ").appendIdentifier(table.identifier).append(" cascade;").appendLine()

        table.writeCreateStatement(migrator, writer, null, false)
        writer.appendLine()

        val old = actual
        val columns = table.columns.filter { old == null || old.columns.isEmpty() || old.hasColumn(it.name) }
        val list = SqlText()
        columns.forEachIndexed { i, c ->
            if (i > 0) list.append(", ")
            list.appendIdentifier(c.identifier)
        }
        writer.append("insert into ").appendIdentifier(table.identifier).append("(").appendFragment(list.toString())
            .append(") select ").appendFragment(list.toString()).append(" from ").appendIdentifier(temp).append(";").appendLine()
        writer.append("drop table ").appendIdentifier(temp).append(" cascade;").appendLine()

        for ((owner, fk) in referencingForeignKeys) fk.writeAddStatement(owner, writer)

        if (ownTransaction) writer.append("commit;").appendLine()
    }

    /** Weasel writes no partition rollback: an added partition stays, a rebuild is not reversed. */
    open fun writeRollback(writer: SqlText, table: Table) {}

    override fun toString(): String = if (missing.isEmpty()) kind.name else "$kind: " + missing.joinToString(", ")

    companion object {
        @JvmField
        val NONE = PartitionComparison(Kind.NONE)

        /** A rebuild, the actual table not (yet) known. */
        @JvmStatic
        fun rebuild(): PartitionComparison = PartitionComparison(Kind.REBUILD)

        /** An UPDATE that adds [missing]. */
        @JvmStatic
        fun additive(missing: List<Partition>): PartitionComparison = PartitionComparison(Kind.UPDATE, missing)
    }
}
