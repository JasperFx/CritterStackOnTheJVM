package net.jasperfx.marten.testing

import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.WriteRetryRuleSet
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.WriteRetryRules
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import javax.sql.DataSource

/**
 * The store the spike-era tests run on (#33): a store with every default, so in the schema `public`, plus the two
 * document tables those tests write (`mt_doc_target`, `mt_doc_user`) as schema objects of the store. It replaces
 * `spike-schema.sql` for every test of the Marten-shaped operations and the command pipeline: the events go through
 * the store's own `mt_streams`, `mt_events` and `mt_quick_append_events`.
 *
 * It is the one set of store tests that works in `public`: these tests' own SQL names their tables without a schema.
 */
object SpikeStore {
    const val SCHEMA: String = "public"

    /** `public.mt_doc_target`. */
    @JvmField val TARGET: DbObjectName = DbObjectName(SCHEMA, "mt_doc_target")

    /** `public.mt_doc_user`. */
    @JvmField val USER: DbObjectName = DbObjectName(SCHEMA, "mt_doc_user")

    /** [name] in `public`. */
    @JvmStatic fun table(name: String): DbObjectName = DbObjectName(SCHEMA, name)

    /** A builder with the settings of the spike tests' store over [dataSource]. */
    @JvmStatic
    fun builder(dataSource: DataSource): StoreOptions.Builder = StoreOptions.builder(dataSource)
        .addSchemaObject(target())
        .addSchemaObject(user())

    /** `mt_doc_target`: the inline snapshot of the spike deciders, and the plain upsert's table. */
    private fun target(): Table {
        val table = Table(TARGET)
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("data", "jsonb").notNull()
        table.addColumn("mt_version", "uuid").notNull()
        table.addColumn("mt_last_modified", "timestamp with time zone").defaultValueByExpression("now()")
        return table
    }

    /** `mt_doc_user`: a unique user name and a check on the age, for the tests of failing statements. */
    private fun user(): Table {
        val table = Table(USER)
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("data", "jsonb").notNull()
        table.addColumn("mt_version", "uuid").notNull()
        table.addColumn("mt_last_modified", "timestamp with time zone").defaultValueByExpression("now()")
        table.addColumn("user_name", "varchar")
        table.addColumn("age", "integer")
        table.primaryKeyName = "mt_doc_user_pkey"
        table.addCheckConstraint("mt_doc_user_age_check", "age is null or age >= 0")
        table.indexes.add(IndexDefinition("mt_doc_user_user_name_key").also { it.isUnique = true; it.columns = listOf("user_name") })
        return table
    }

    /** The store that creates and resets the schema, on connections of its own that set the session timeout. */
    private val owner: DocumentStore by lazy { builder(TestDataSource()).buildStore() }

    /** The store's options: what the event operations name their tables and function from. */
    @JvmStatic val options: StoreOptions get() = owner.options

    /**
     * Drop every `mt_` object in `public`, whatever made it (this store, or `spike-schema.sql` in the database
     * layer's own test run), and create the store's objects again. What `Db.resetSchema()` was to these tests.
     */
    @JvmStatic
    fun reset() {
        owner.advanced.clean.completelyRemoveAll()
        owner.storage.applyAllConfiguredChangesToDatabase()
    }

    private val stores: MutableMap<DataSource, DocumentStore> = Collections.synchronizedMap(IdentityHashMap())

    /**
     * A store over [dataSource] on the schema [reset] made, one per data source. It never changes the schema
     * (`AutoCreate.NONE`), and it takes Marten's own retry rules so that its startup check does not ask the test's
     * pool for a session timeout; the pipelines below set their rules themselves.
     */
    @JvmStatic
    fun over(dataSource: DataSource): DocumentStore = stores.computeIfAbsent(dataSource) { ds ->
        builder(ds).autoCreate(AutoCreate.NONE)
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }
            .buildStore()
    }

    /**
     * A pipeline builder over [dataSource] with what these tests have always had: the default retry rules
     * ([WriteRetryRules.Default]) and no statement timeout, since several of them wait on a lock on purpose.
     */
    @JvmStatic
    fun pipelineBuilder(dataSource: DataSource): CommandPipeline.Builder = CommandPipeline.builder(over(dataSource))
        .options(PipelineOptions.DEFAULTS)
        .rules(WriteRetryRules.Default)
        .sessionOptions(NO_TIMEOUT)

    @JvmStatic
    @JvmOverloads
    fun pipeline(dataSource: DataSource, options: PipelineOptions = PipelineOptions.DEFAULTS): CommandPipeline =
        pipelineBuilder(dataSource).options(options).build()

    private val NO_TIMEOUT: SessionOptions = SessionOptions.builder().timeout(Duration.ZERO).build()
}
