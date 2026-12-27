package net.jasperfx.interop

import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.TestDataSource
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

    /**
     * Duplicated fields (#42): one duplicated field for each kind of member a column can hold, on a plain table, a
     * conjoined table, a hierarchy and a type duplicated by annotations alone. The documents and their fields are in
     * `DuplicatedFixtures.kt`, the twins of `DuplicatedFixtures.cs`.
     */
    const val DUPLICATED = "duplicated"
    /** [DUPLICATED] with enums stored as their names, in the documents and in the columns. */
    const val DUPLICATED_STRING_ENUMS = "duplicated-string-enums"
    /**
     * [DUPLICATED] with the two settings of duplicated fields changed: enums as integers in the documents and as
     * names in the columns, and a `DateTime` column that keeps its time zone.
     */
    const val DUPLICATED_OTHER_SETTINGS = "duplicated-other-settings"
    /** [DUPLICATED] with enums as names in the documents and as integers in the columns. */
    const val DUPLICATED_INTEGERS_UNDER_STRING_ENUMS = "duplicated-integers-under-string-enums"

    /**
     * [DUPLICATED_OTHER_SETTINGS] with a duplicated field on `CreatedOn`, a time with no zone, in a
     * `timestamp with time zone` column. A shape of the .NET harness only, and no parity shape: the JVM refuses the
     * configuration when the store is built, and the harness measures what Marten does with such a write.
     */
    const val DUPLICATED_LOCAL_TIME_WITH_ZONE = "duplicated-local-time-with-zone"

    /**
     * Foreign keys (#42): a key of each kind, on single-tenanted and conjoined types, on a hierarchy and to a table no
     * store owns. The documents and their keys are in `ForeignKeyFixtures.kt`, the twins of `ForeignKeyFixtures.cs`.
     */
    const val FOREIGN_KEYS = "foreign-keys"

    /**
     * A foreign key to a sub-class of a hierarchy. A shape of the console only, and no parity shape: the JVM refuses
     * the configuration, and the harness records what Marten builds for it.
     */
    const val FOREIGN_KEY_TO_SUB_CLASS = "foreign-key-to-sub-class"

    /**
     * One member made a foreign key twice (#42), through the mapping twice and by the annotation and the mapping. Both
     * runtimes build the one constraint. They are not parity shapes: Marten's own check of a table with such a key
     * throws, whichever runtime created it (`ForeignKeyInteropTests`).
     */
    const val FOREIGN_KEY_DECLARED_TWICE = "foreign-key-declared-twice"
    const val FOREIGN_KEY_ATTRIBUTE_AND_REGISTRY = "foreign-key-attribute-and-registry"

    /** The two shapes of one member made a foreign key twice. */
    val foreignKeyDeclaredTwice: List<String> = listOf(FOREIGN_KEY_DECLARED_TWICE, FOREIGN_KEY_ATTRIBUTE_AND_REGISTRY)

    /**
     * Four more shapes of the console and of the JVM store, and no parity shapes (#42): the tables of
     * [FOREIGN_KEY_DECLARED_TWICE] before the key is declared; one member made a key twice with other settings the
     * second time; a key to a table no store owns on the id member; a single-tenanted type with a key to a conjoined
     * one. The harness records what Marten does with each, beside what the JVM does.
     */
    const val FOREIGN_KEY_NOT_YET_DECLARED = "foreign-key-not-yet-declared"
    const val FOREIGN_KEY_DECLARED_TWICE_DIFFERENTLY = "foreign-key-declared-twice-differently"
    const val FOREIGN_KEY_OUTSIDE_ON_ID = "foreign-key-outside-on-id"
    const val FOREIGN_KEY_SINGLE_TO_CONJOINED = "foreign-key-single-to-conjoined"

    /** The four foreign key shapes that are measured and are no parity shapes. */
    val foreignKeyProbes: List<String> =
        listOf(FOREIGN_KEY_NOT_YET_DECLARED, FOREIGN_KEY_DECLARED_TWICE_DIFFERENTLY, FOREIGN_KEY_OUTSIDE_ON_ID, FOREIGN_KEY_SINGLE_TO_CONJOINED)

    /**
     * Search indexes (#42): full-text indexes over the document and over members, weighted full-text indexes and ngram
     * indexes, from the mapping and by annotation. The documents and their indexes are in `SearchFixtures.kt`, the
     * twins of `SearchFixtures.cs`.
     */
    const val SEARCH_INDEXES = "search-indexes"
    /** [SEARCH_INDEXES] under the unaccent setting: every ngram index takes the accents off, and the store has the extension. */
    const val SEARCH_INDEXES_UNACCENT = "search-indexes-unaccent"

    /**
     * A weighted full-text index over a duplicated `varchar` column. A shape of the console and of the JVM store, and no
     * parity shape: both runtimes build the same index and both read it as changed at every migration.
     */
    const val SEARCH_WEIGHTED_ON_VARCHAR_COLUMN = "search-weighted-on-varchar-column"

    /**
     * A full-text index and an ngram index given one name by their callbacks. A shape of the console and of the JVM
     * store, and no parity shape: the JVM refuses it, and the harness records what Marten does with it.
     */
    const val SEARCH_TWO_INDEXES_OF_ONE_NAME = "search-two-indexes-of-one-name"

    /**
     * The first event slice (#8): Guid streams with the inline snapshots of the event slice fixtures, the same with
     * string-keyed streams, and both with no snapshot, where every aggregate is live. Camel-cased JSON on the .NET
     * side, which is the JVM store's default names.
     */
    const val EVENT_SLICE = "event-slice"
    const val EVENT_SLICE_STRING = "event-slice-string"
    const val EVENT_SLICE_LIVE = "event-slice-live"
    const val EVENT_SLICE_LIVE_STRING = "event-slice-live-string"

    /** #46: the aggregates of AggregationEdgeFixtures.cs, live and inline. */
    const val AGGREGATION_EDGES = "aggregation-edges"

    /** The two search index shapes. */
    val search: List<String> = listOf(SEARCH_INDEXES, SEARCH_INDEXES_UNACCENT)

    /** The four duplicated-field shapes. */
    val duplicated: List<String> = listOf(DUPLICATED, DUPLICATED_STRING_ENUMS, DUPLICATED_OTHER_SETTINGS, DUPLICATED_INTEGERS_UNDER_STRING_ENUMS)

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
            INDEXES, INDEXES_STRING_ENUMS) + duplicated + FOREIGN_KEYS + search + EVENT_SLICE_LIVE + EVENT_SLICE_LIVE_STRING +
            EVENT_SLICE + EVENT_SLICE_STRING + EventOptionShapes.INDEXES + AGGREGATION_EDGES + AggregationInteropShapes.names +
            ProjectionInteropShapes.names + FlatTableShapes.names + EventOptionShapes.TENANTS + TagShapes.names + RefusedSaveShapes.names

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
    fun optionsFor(
        shape: String, schema: String, dataSource: DataSource = defaultDataSource, duplicatedOwnerNotNull: Boolean = true,
        configure: (StoreOptions.Builder) -> Unit = {},
    ): StoreOptions =
        StoreOptions.builder(dataSource)
            .databaseSchemaName(schema)
            .also { options ->
                serializationFor(shape, options)
                if (shape in InteropShapes.duplicated) {
                    DuplicatedShapes.configure(options, duplicatedOwnerNotNull, localTimes = shape != InteropShapes.DUPLICATED_OTHER_SETTINGS)
                } else if (shape == InteropShapes.DUPLICATED_LOCAL_TIME_WITH_ZONE) {
                    DuplicatedShapes.configure(options, duplicatedOwnerNotNull)
                }
                when (shape) {
                    InteropShapes.NUMERIC_IDS -> options.registerDocumentType(InteropCounter::class.java)
                        .registerDocumentType(InteropTally::class.java)
                        .registerDocumentType(InteropBill::class.java)
                    InteropShapes.NUMERIC_IDS_OUTSIDE_THE_SCHEMA -> options.registerDocumentType(InteropStub::class.java)
                        .registerDocumentType(InteropParcel::class.java)
                    // #42: the index documents, as IndexShapes.Configure in IndexFixtures.cs
                    InteropShapes.INDEXES -> IndexShapes.configure(options)
                    InteropShapes.INDEXES_STRING_ENUMS -> IndexShapes.configure(options)
                    // #42: the foreign key documents, as ForeignKeyShapes.Configure in ForeignKeyFixtures.cs
                    InteropShapes.FOREIGN_KEYS -> ForeignKeyShapes.configure(options)
                    InteropShapes.FOREIGN_KEY_DECLARED_TWICE -> ForeignKeyShapes.configureKeyDeclaredTwice(options)
                    InteropShapes.FOREIGN_KEY_ATTRIBUTE_AND_REGISTRY -> ForeignKeyShapes.configureKeyByAttributeAndRegistry(options)
                    InteropShapes.FOREIGN_KEY_NOT_YET_DECLARED -> ForeignKeyShapes.configureKeyNotYetDeclared(options)
                    InteropShapes.FOREIGN_KEY_DECLARED_TWICE_DIFFERENTLY -> ForeignKeyShapes.configureKeyDeclaredTwiceDifferently(options)
                    InteropShapes.FOREIGN_KEY_OUTSIDE_ON_ID -> ForeignKeyShapes.configureOutsideKeyOnTheId(options)
                    InteropShapes.FOREIGN_KEY_SINGLE_TO_CONJOINED -> ForeignKeyShapes.configureSingleTenantedToConjoined(options)
                    // #42: the search index documents, as SearchShapes.Configure in SearchFixtures.cs
                    InteropShapes.SEARCH_INDEXES -> SearchShapes.configure(options)
                    InteropShapes.SEARCH_INDEXES_UNACCENT -> SearchShapes.configure(options.useNGramSearchWithUnaccent(true))
                    InteropShapes.SEARCH_WEIGHTED_ON_VARCHAR_COLUMN -> SearchShapes.configureWeightedOnVarcharColumn(options)
                    InteropShapes.SEARCH_TWO_INDEXES_OF_ONE_NAME -> SearchShapes.configureTwoIndexesOfOneName(options)
                    // #8: the events of EventSliceFixtures.cs with every aggregate live, as EventSliceShapes.ConfigureLive
                    InteropShapes.EVENT_SLICE_LIVE -> EventSliceShapes.configureLive(options, keyed = false)
                    InteropShapes.EVENT_SLICE_LIVE_STRING -> EventSliceShapes.configureLive(options, keyed = true)
                    // #8: the same with the inline snapshots, as EventSliceShapes.Configure and ConfigureKeyed
                    InteropShapes.EVENT_SLICE -> EventSliceShapes.configure(options, keyed = false)
                    InteropShapes.EVENT_SLICE_STRING -> EventSliceShapes.configure(options, keyed = true)
                    // #46: the aggregates of AggregationEdgeFixtures.cs, as AggregationEdgeShapes.Configure
                    InteropShapes.AGGREGATION_EDGES -> AggregationEdgeShapes.configure(options)
                    // #46: the aggregates both runtimes fold over one another's streams, as AggregationInteropShapes in the console
                    in AggregationInteropShapes.names -> AggregationInteropShapes.configure(shape, options)
                    // #50: inline projections beyond a single stream, as ProjectionInteropShapes in the console
                    in ProjectionInteropShapes.names -> ProjectionInteropShapes.configure(shape, options)
                    // #51: tag types and their tables, as TagShapes in the console
                    in TagShapes.names -> TagShapes.configure(shape, options)
                    // #54: refused saves, as RefusedSaveShapes in the console
                    in RefusedSaveShapes.names -> RefusedSaveShapes.configure(shape, options)
                    // #50: inline flat tables, as FlatTableShapes in the console
                    in FlatTableShapes.names -> FlatTableShapes.configure(shape, options)
                    // #43: event metadata in each combination, the indexes on the event tables, the event type names
                    in EventOptionShapes.names -> EventOptionShapes.configure(shape, options)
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
                    InteropShapes.INDEXES, InteropShapes.INDEXES_STRING_ENUMS, in InteropShapes.duplicated,
                    InteropShapes.DUPLICATED_LOCAL_TIME_WITH_ZONE, InteropShapes.FOREIGN_KEYS, in InteropShapes.search,
                    InteropShapes.SEARCH_WEIGHTED_ON_VARCHAR_COLUMN, InteropShapes.SEARCH_TWO_INDEXES_OF_ONE_NAME, in InteropShapes.foreignKeyDeclaredTwice, in InteropShapes.foreignKeyProbes,
                    // set where the shape's documents are, above: the event types, and the stream identity of the keyed shape
                    InteropShapes.EVENT_SLICE_LIVE, InteropShapes.EVENT_SLICE_LIVE_STRING,
                    InteropShapes.EVENT_SLICE, InteropShapes.EVENT_SLICE_STRING, InteropShapes.AGGREGATION_EDGES, in AggregationInteropShapes.names,
                    in ProjectionInteropShapes.names, in FlatTableShapes.names, in TagShapes.names, in RefusedSaveShapes.names,
                    in EventOptionShapes.names -> {}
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
            // a test's own settings beside the shape's: a clock, an observer, whether the store creates schema
            .also(configure)
            .build()

    /**
     * The serializer's settings and the duplicated fields' own for [shape], as its .NET shape sets them: the enum
     * storage of the serializer, of the duplicated fields, and whether a duplicated `DateTime` drops its time zone.
     */
    fun serializationFor(shape: String, options: StoreOptions.Builder) {
        when (shape) {
            InteropShapes.INDEXES_STRING_ENUMS, InteropShapes.DUPLICATED_STRING_ENUMS -> options.serialization { it.enumStorage(EnumStorage.AS_STRING) }
            InteropShapes.DUPLICATED_OTHER_SETTINGS, InteropShapes.DUPLICATED_LOCAL_TIME_WITH_ZONE ->
                options.duplicatedFieldEnumStorage(EnumStorage.AS_STRING).duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false)
            InteropShapes.DUPLICATED_INTEGERS_UNDER_STRING_ENUMS ->
                options.serialization { it.enumStorage(EnumStorage.AS_STRING) }.duplicatedFieldEnumStorage(EnumStorage.AS_INTEGER)
        }
    }

    fun storeFor(shape: String, schema: String, dataSource: DataSource = defaultDataSource, configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        DocumentStore.forOptions(optionsFor(shape, schema, dataSource, configure = configure))

    fun objectsFor(shape: String, schema: String): List<SchemaObject> {
        val objects = storeFor(shape, schema).storage.allObjects()
        // what the store's own migration does before it reads or writes a table (weasel's post-processing, Weasel's
        // `applyPostProcessingIfAny`): a foreign key is widened to the whole primary key of the table it references
        for (o in objects) if (o is Table) o.postProcess(objects)
        return objects
    }
}
