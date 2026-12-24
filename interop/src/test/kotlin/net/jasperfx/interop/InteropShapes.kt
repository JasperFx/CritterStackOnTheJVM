package net.jasperfx.interop

import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.schema.SchemaObject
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
    /** Numeric ids through HiLo (#38): an int id, a long id with settings of its own and a strong-typed int id. */
    const val NUMERIC_IDS = "numeric-ids"
    /**
     * Numeric ids Marten's schema leaves `mt_hilo` out for (#38): a read-only int id and a strong-typed long id, with
     * no plain numeric id beside them. Not a parity shape: the JVM store defines two objects .NET does not.
     */
    const val NUMERIC_IDS_OUTSIDE_THE_SCHEMA = "numeric-ids-outside-the-schema"

    /**
     * Indexes (#42): one index for each kind of member the JVM can index, on a plain table, two conjoined tables (one
     * starting its indexes by tenant id), a hierarchy and two types indexed by annotations alone. The documents and
     * their indexes are in `IndexFixtures.kt`, the twins of `IndexFixtures.cs`.
     */
    const val INDEXES = "indexes"
    /** [INDEXES] with enums stored as their names, which changes how an enum member is indexed. */
    const val INDEXES_STRING_ENUMS = "indexes-string-enums"

    /** Marten 10's default-on event features, each turned off on its own: shape name to the option it turns off. */
    val defaultOnFeaturesOff: Map<String, String> = linkedMapOf(
        "no-bigint-events" to "Events.EnableBigIntEvents",
        "no-advanced-async-tracking" to "Events.EnableAdvancedAsyncTracking",
        "no-extended-progression-tracking" to "Events.EnableExtendedProgressionTracking",
        "no-event-skipping" to "Events.EnableEventSkippingInProjectionsOrSubscriptions",
        "no-inline-side-effects" to "Events.EnableSideEffectsOnInlineProjections",
    )

    /** The shapes the schema parity checks run on. */
    val parity: List<String> =
        listOf(DEFAULT, METADATA, STRING_STREAMS, CONJOINED, STRING_STREAMS_CONJOINED, STRING_CONJOINED_METADATA, EVENT_INDEXES, NUMERIC_IDS,
            INDEXES, INDEXES_STRING_ENUMS)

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
     * The store's options for [shape] in [schema]. The .NET shapes all register the fixture documents
     * (`Shapes.Baseline`), so they are registered here with the same mappings (#34): `InteropUser` with the defaults,
     * `InteropLedger` with numeric revisions, `InteropNote` with conjoined tenancy and a string id,
     * `InteropTenantLedger` with both, and (#36) `InteropCoupon` with its strong-typed id and `InteropDailyTotal`
     * with its day id, on the defaults. #37 adds eight more: a Guid version and an `int` revision in a member, soft
     * delete with its index, the tracking metadata with the headers column, a hierarchy of three sub-classes (one
     * nested), soft delete under conjoined tenancy, a table with no informational column, and `InteropEverything`,
     * one table with every feature that adds a column. #39 adds `InteropPatched`, the document the patch
     * operations run on, with the default mapping. The numeric ids of #38 are not among them: two shapes of
     * their own register them, as in `Shapes.cs`, so that every other shape is a store with no `mt_hilo`.
     */
    fun optionsFor(shape: String, schema: String, dataSource: DataSource = defaultDataSource): StoreOptions =
        StoreOptions.builder(dataSource)
            .databaseSchemaName(schema)
            .also { options ->
                when (shape) {
                    InteropShapes.NUMERIC_IDS -> options.registerDocumentType(InteropCounter::class.java)
                        .registerDocumentType(InteropTally::class.java)
                        .registerDocumentType(InteropBill::class.java)
                    InteropShapes.NUMERIC_IDS_OUTSIDE_THE_SCHEMA -> options.registerDocumentType(InteropStub::class.java)
                        .registerDocumentType(InteropParcel::class.java)
                    // #42: the index documents, as IndexShapes.Configure in IndexFixtures.cs
                    InteropShapes.INDEXES -> IndexShapes.configure(options)
                    InteropShapes.INDEXES_STRING_ENUMS -> {
                        options.serialization { it.enumStorage(EnumStorage.AS_STRING) }
                        IndexShapes.configure(options)
                    }
                }
            }
            .registerDocumentType(InteropUser::class.java)
            .document(InteropLedger::class.java) { it.useNumericRevisions(true) }
            .document(InteropNote::class.java) { it.multiTenanted() }
            .document(InteropTenantLedger::class.java) { it.multiTenanted().useNumericRevisions(true) }
            .registerDocumentType(InteropCoupon::class.java)
            .registerDocumentType(InteropDailyTotal::class.java)
            // #37, as Shapes.Baseline: the version and the revision come from the annotated members
            .registerDocumentType(InteropContract::class.java)
            .registerDocumentType(InteropMeter::class.java)
            .document(InteropArchive::class.java) { it.softDeletedWithIndex() }
            .document(InteropAudit::class.java) { it.metadata { m -> m.headers().enabled(true) } }
            .document(InteropVehicle::class.java) {
                it.addSubClass(InteropTruck::class.java).addSubClass(InteropBus::class.java).addSubClass(InteropDepot.Trailer::class.java)
            }
            .document(InteropTenantArchive::class.java) { it.multiTenanted().softDeleted() }
            .document(InteropBare::class.java) { it.metadata { m -> m.disableInformationalFields() } }
            // #39: the document the patch operations run on
            .registerDocumentType(InteropPatched::class.java)
            .document(InteropEverything::class.java) {
                it.multiTenanted().softDeletedWithIndex().useNumericRevisions(true).addSubClass(InteropEverythingChild::class.java)
                    .metadata { m ->
                        m.createdAt().enabled(true)
                        m.correlationId().enabled(true)
                        m.causationId().enabled(true)
                        m.lastModifiedBy().enabled(true)
                        m.headers().enabled(true)
                    }
            }
            .events { events ->
                when (shape) {
                    InteropShapes.DEFAULT, InteropShapes.NUMERIC_IDS, InteropShapes.NUMERIC_IDS_OUTSIDE_THE_SCHEMA,
                    InteropShapes.INDEXES, InteropShapes.INDEXES_STRING_ENUMS -> {}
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
}
