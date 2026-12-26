package net.jasperfx.marten.testing

import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.WriteRetryRuleSet
import net.jasperfx.marten.test.StoreFixture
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
 * The store the tests of the command pipeline and of the executor run on: a store with the default settings in the
 * schema `command_pipeline`, built by `marten-test`'s [StoreFixture], plus the two tables those tests write beside
 * the events (`mt_doc_target`, `mt_doc_user`) as schema objects of the store. The events go through the store's own
 * `mt_streams`, `mt_events` and `mt_quick_append_events`; the pipeline writes a decider's snapshot to `mt_doc_target`.
 *
 * It replaced the spike's store in `public` (#43). The tests' own SQL names its tables with the schema, written out:
 * `command_pipeline.mt_events`.
 */
object PipelineStore {
    const val SCHEMA: String = "command_pipeline"

    /** `command_pipeline.mt_doc_target`. */
    @JvmField val TARGET: DbObjectName = DbObjectName(SCHEMA, "mt_doc_target")

    /** `command_pipeline.mt_doc_user`. */
    @JvmField val USER: DbObjectName = DbObjectName(SCHEMA, "mt_doc_user")

    /** [name] in the store's schema. */
    @JvmStatic fun table(name: String): DbObjectName = DbObjectName(SCHEMA, name)

    /** A builder with the settings of these tests' store over [dataSource]. */
    @JvmStatic
    fun builder(dataSource: DataSource): StoreOptions.Builder = configure(StoreOptions.builder(dataSource).databaseSchemaName(SCHEMA))

    private fun configure(options: StoreOptions.Builder): StoreOptions.Builder = options.addSchemaObject(target()).addSchemaObject(user()).events { it.addEventTypes(Accounts.EVENT_TYPES) }

    /** `mt_doc_target`: the snapshot of the pipeline's deciders, and the plain upsert's table. */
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

    /** The fixture whose store creates and resets the schema, on the test database's own connections. */
    private val fixture: StoreFixture = object : StoreFixture(SCHEMA) {
        override fun configure(options: StoreOptions.Builder) { PipelineStore.configure(options) }
    }

    /** The store that owns the schema: for a test that reads through the store's own statements. */
    @JvmStatic val owner: DocumentStore get() = fixture.store

    /** The store's options. */
    @JvmStatic val options: StoreOptions get() = owner.options

    /** Drop every object of the store in its schema, the two tables included, and create them again. */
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

    /** The same with [listeners] on the pipeline's sessions, where an outbox joins the save. */
    @JvmStatic
    fun pipeline(dataSource: DataSource, options: PipelineOptions, listeners: List<DocumentSessionListener>): CommandPipeline =
        pipelineBuilder(dataSource).options(options)
            .sessionOptions(NO_TIMEOUT.toBuilder().also { listeners.forEach(it::listener) }.build()).build()

    private val NO_TIMEOUT: SessionOptions = SessionOptions.builder().timeout(Duration.ZERO).build()
}
