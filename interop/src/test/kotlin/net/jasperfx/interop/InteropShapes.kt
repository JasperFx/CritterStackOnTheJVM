package net.jasperfx.interop

import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.tables.Table
import javax.sql.DataSource

/**
 * The named `StoreOptions` shapes of the .NET console (interop/dotnet/MartenInterop/Shapes.cs). A name is the
 * contract between the two sides: never change what one means, add a new one, there and here.
 *
 * EXTENSION POINT (issue #24): a later node adds its feature's shape to Shapes.cs and its name here, then lists it in
 * [parity] so the schema checks cover it.
 *
 * The serializer settings' shapes (#31: `json-camel`, `json-camel-string-enums`, `json-snake-string-enums`) are named
 * in marten's test fixtures, `MemberTypeShapes`, with the JVM settings each is paired with, because `:marten:test`
 * checks them too.
 */
object InteropShapes {
    /** Marten 10's defaults, which are the JVM store's fixed settings. */
    const val DEFAULT = "default"
    const val RICH = "rich"
    const val QUICK = "quick"
    const val METADATA = "metadata"
    /** Stream ids as strings. */
    const val STRING_STREAMS = "string-streams"
    /** Conjoined tenancy for events (#32). */
    const val CONJOINED = "conjoined"
    const val STRING_STREAMS_CONJOINED = "string-streams-conjoined"
    /** String stream ids, conjoined tenancy and every optional metadata column at once. */
    const val STRING_CONJOINED_METADATA = "string-conjoined-metadata"
    /** The unique index on the event id and the index on the event type. */
    const val EVENT_INDEXES = "event-indexes"

    /** Marten 10's default-on event features, each turned off on its own: shape name to the option it turns off. */
    val defaultOnFeaturesOff: Map<String, String> = linkedMapOf(
        "no-bigint-events" to "Events.EnableBigIntEvents",
        "no-advanced-async-tracking" to "Events.EnableAdvancedAsyncTracking",
        "no-extended-progression-tracking" to "Events.EnableExtendedProgressionTracking",
        "no-event-skipping" to "Events.EnableEventSkippingInProjectionsOrSubscriptions",
        "no-inline-side-effects" to "Events.EnableSideEffectsOnInlineProjections",
    )

    /** The shapes the schema parity checks run on. */
    val parity: List<String> = listOf(DEFAULT, METADATA, STRING_STREAMS, CONJOINED, STRING_STREAMS_CONJOINED, STRING_CONJOINED_METADATA, EVENT_INDEXES)

    /** The schema a shape lives in. Every harness schema starts with `interop_`, and the harness owns them all. */
    fun schemaFor(shape: String, suffix: String = ""): String = "interop_" + shape.replace('-', '_') + suffix
}

/**
 * The JVM store's own schema objects for a shape (#32), addressed in [schema]: what `DocumentStore.storage.allObjects()`
 * returns for the options that correspond to the shape. The schema parity checks compare them with what .NET Marten
 * creates, both ways.
 *
 * EXTENSION POINT (issue #24): a later node that adds a store setting maps its shape in [optionsFor].
 */
object JvmStoreSchema {
    /** One new connection each time, with the session timeout the store's startup check asks for. */
    private val defaultDataSource: DataSource = TestDataSource()

    /**
     * The store's options for [shape] in [schema]. The .NET shapes all register the fixture document `InteropUser`,
     * so its table is registered here as one of the application's own objects (the store has no document storage yet):
     * it rides the same path as `Storage.ExtendedSchemaObjects` in Marten.
     */
    fun optionsFor(shape: String, schema: String, dataSource: DataSource = defaultDataSource): StoreOptions =
        StoreOptions.builder(dataSource)
            .databaseSchemaName(schema)
            .addSchemaObject(interopUserTable(schema))
            .events { events ->
                when (shape) {
                    InteropShapes.DEFAULT -> {}
                    InteropShapes.METADATA -> events.enableAllMetadata()
                    InteropShapes.STRING_STREAMS -> events.streamIdentity(StreamIdentity.AS_STRING)
                    InteropShapes.CONJOINED -> events.tenancyStyle(TenancyStyle.CONJOINED)
                    InteropShapes.STRING_STREAMS_CONJOINED -> events.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED)
                    InteropShapes.STRING_CONJOINED_METADATA ->
                        events.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED).enableAllMetadata()
                    InteropShapes.EVENT_INDEXES -> events.enableUniqueIndexOnEventId(true).enableEventTypeIndex(true)
                    else -> throw IllegalArgumentException("The JVM store has no settings for the shape '" + shape + "'")
                }
            }
            .build()

    fun storeFor(shape: String, schema: String, dataSource: DataSource = defaultDataSource): DocumentStore =
        DocumentStore.forOptions(optionsFor(shape, schema, dataSource))

    fun objectsFor(shape: String, schema: String): List<SchemaObject> = storeFor(shape, schema).storage.allObjects()

    /** `mt_doc_interopuser` as Marten lays out a document with a Guid id and the default metadata. */
    private fun interopUserTable(schema: String): Table {
        val table = Table(DbObjectName(Identifier.of(schema), Identifier.of("mt_doc_interopuser")))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("data", "jsonb").notNull()
        table.addColumn("mt_last_modified", "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        table.addColumn("mt_version", "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        table.addColumn("mt_dotnet_type", "varchar").allowNulls()
        return table
    }
}
