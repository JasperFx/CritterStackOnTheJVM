using JasperFx.Events;
using JasperFx.MultiTenancy;
using Marten;
using Weasel.Core;

namespace MartenInterop;

/// <summary>
/// A named <see cref="StoreOptions"/> shape. The JVM tests ask for a shape by name, so the name is the contract:
/// never change what a name means, add a new one.
/// </summary>
public sealed record Shape(string Name, string Description, Action<StoreOptions> Configure);

public static class Shapes
{
    /// <summary>
    /// EXTENSION POINT (issue #24): a later node adds its feature's shape here, and the matching rows to the JVM
    /// side's <c>InteropShapes</c>. Every shape starts from <see cref="Baseline"/>.
    /// </summary>
    public static readonly IReadOnlyList<Shape> All =
    [
        new("default",
            "Marten 10's defaults: QuickWithServerTimestamps, bigint events, Guid stream ids, single tenancy, no optional metadata.",
            _ => { }),

        // The append modes. The JVM store runs QuickWithServerTimestamps only (owner's decision); these two exist to
        // measure what a .NET store in another mode leaves in the schema.
        new("rich", "Events.AppendMode = Rich.", o => o.Events.AppendMode = EventAppendMode.Rich),
        new("quick", "Events.AppendMode = Quick (client timestamps are not sent, the server's now() is used).",
            o => o.Events.AppendMode = EventAppendMode.Quick),

        // Marten 10's default-on event features, each turned OFF on its own, to pin which ones change the schema.
        new("no-bigint-events", "Events.EnableBigIntEvents = false.", o => o.Events.EnableBigIntEvents = false),
        new("no-advanced-async-tracking", "Events.EnableAdvancedAsyncTracking = false.",
            o => o.Events.EnableAdvancedAsyncTracking = false),
        new("no-extended-progression-tracking", "Events.EnableExtendedProgressionTracking = false.",
            o => o.Events.EnableExtendedProgressionTracking = false),
        new("no-event-skipping", "Events.EnableEventSkippingInProjectionsOrSubscriptions = false.",
            o => o.Events.EnableEventSkippingInProjectionsOrSubscriptions = false),
        new("no-inline-side-effects", "Events.EnableSideEffectsOnInlineProjections = false.",
            o => o.Events.EnableSideEffectsOnInlineProjections = false),

        // Optional event metadata, opt-in in Marten 10: adds columns to mt_events and parameters to the append function.
        new("metadata", "Events.MetadataConfig.EnableAll(): correlation id, causation id, headers, user name.",
            o => o.Events.MetadataConfig.EnableAll()),

        // String stream ids. Today it is the schema diff's control (a setting that changes tables); the fixtures
        // are Guid-keyed, so do not write fixtures in this shape until a later node gives it string-keyed ones.
        new("string-streams", "Events.StreamIdentity = AsString.", o => o.Events.StreamIdentity = StreamIdentity.AsString),

        // Conjoined tenancy for events (#32): tenant_id leads the key of mt_streams, and the stream functions take a
        // tenant. The fixture document stays single-tenanted. No fixtures are written in these shapes yet.
        new("conjoined", "Events.TenancyStyle = Conjoined.", o => o.Events.TenancyStyle = TenancyStyle.Conjoined),
        new("string-streams-conjoined", "Events.StreamIdentity = AsString and Events.TenancyStyle = Conjoined.", o =>
        {
            o.Events.StreamIdentity = StreamIdentity.AsString;
            o.Events.TenancyStyle = TenancyStyle.Conjoined;
        }),
        new("string-conjoined-metadata",
            "Events.StreamIdentity = AsString, Events.TenancyStyle = Conjoined and Events.MetadataConfig.EnableAll().", o =>
            {
                o.Events.StreamIdentity = StreamIdentity.AsString;
                o.Events.TenancyStyle = TenancyStyle.Conjoined;
                o.Events.MetadataConfig.EnableAll();
            }),

        // The two optional indexes on mt_events (#32).
        new("event-indexes", "Events.EnableUniqueIndexOnEventId and Events.EnableEventTypeIndex.", o =>
        {
            o.Events.EnableUniqueIndexOnEventId = true;
            o.Events.EnableEventTypeIndex = true;
        }),

        // The serializer settings a .NET store shares JSON with a JVM store under (#31), each with the member-type
        // matrix registered. The JVM store's default names are the JVM's own (taskId), which is what Casing.CamelCase
        // stores here; no JVM setting stores Casing.Default's names (TaskId), so no shape has them. These are not
        // schema-parity shapes: the matrix document's table is mapped by the JVM stores of MemberTypeRoundTripTests only.
        new("json-camel", "UseSystemTextJsonForSerialization(casing: Casing.CamelCase), with the member-type matrix.", o =>
        {
            o.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
            MemberTypes(o);
        }),
        new("json-camel-string-enums",
            "UseSystemTextJsonForSerialization(EnumStorage.AsString, Casing.CamelCase), with the member-type matrix.", o =>
            {
                o.UseSystemTextJsonForSerialization(EnumStorage.AsString, Casing.CamelCase);
                MemberTypes(o);
            }),
        new("json-snake-string-enums",
            "UseSystemTextJsonForSerialization(EnumStorage.AsString, Casing.SnakeCase), with the member-type matrix.", o =>
            {
                o.UseSystemTextJsonForSerialization(EnumStorage.AsString, Casing.SnakeCase);
                MemberTypes(o);
            }),

        // Numeric ids through HiLo (#38): an int id on the default settings, a long id in blocks of five under a
        // sequence name of its own (the attribute on the class), and a strong-typed int id. These are the only shapes
        // with a numeric id, so every other shape is a store with no mt_hilo.
        new("numeric-ids", "InteropCounter (int id), InteropTally (long id, [HiloSequence]) and InteropBill (a strong-typed int id).", o =>
        {
            o.RegisterDocumentType<InteropCounter>();
            o.RegisterDocumentType<InteropTally>();
            o.RegisterDocumentType<InteropBill>();
        }),
        // Numeric ids whose id strategy Marten does not count as numeric: a read-only int id (NoOpIdGeneration) and
        // a strong-typed long id (ValueTypeIdGeneration). Marten's schema for this shape has no mt_hilo.
        new("numeric-ids-outside-the-schema", "InteropStub (an int id with no setter) and InteropParcel (a strong-typed long id), and no plain numeric id.", o =>
        {
            o.RegisterDocumentType<InteropStub>();
            o.RegisterDocumentType<InteropParcel>();
        }),

        // Indexes (#42): one index for each kind of member the JVM can index, on a plain table, on two conjoined
        // tables (one with StartIndexesByTenantId), on a hierarchy and on two types indexed by attributes alone.
        // Twice, because an enum member is indexed as its integer or as its name by the store's enum storage.
        new("indexes", "The index documents of IndexFixtures.cs, with enums stored as integers.", IndexShapes.Configure),
        new("indexes-string-enums", "The index documents of IndexFixtures.cs under UseSystemTextJsonForSerialization(EnumStorage.AsString).", o =>
        {
            o.UseSystemTextJsonForSerialization(EnumStorage.AsString);
            IndexShapes.Configure(o);
        }),

        // Duplicated fields (#42): one duplicated field for each kind of member a column can hold, on a plain table, a
        // conjoined table, a hierarchy and a type duplicated by attributes alone. Four times, for the two enum
        // storages of the serializer and the two of the duplicated fields, and once with DateTime columns that keep
        // their time zone.
        new("duplicated", "The duplicated-field documents of DuplicatedFixtures.cs, with enums stored as integers.", DuplicatedShapes.Configure),
        new("duplicated-string-enums", "The duplicated-field documents under UseSystemTextJsonForSerialization(EnumStorage.AsString).", o =>
        {
            o.UseSystemTextJsonForSerialization(EnumStorage.AsString);
            DuplicatedShapes.Configure(o);
        }),
        new("duplicated-other-settings",
            "The duplicated-field documents with enums stored as integers, Advanced.DuplicatedFieldEnumStorage = AsString and Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false.", o =>
        {
            o.Advanced.DuplicatedFieldEnumStorage = EnumStorage.AsString;
            o.Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false;
            DuplicatedShapes.Configure(o, localTimes: false);
        }),
        // Not a parity shape: the JVM refuses this configuration when the store is built. It is here so that the
        // harness can measure what Marten does with a DateTime of Kind Unspecified in a timestamp with time zone column.
        new("duplicated-local-time-with-zone",
            "duplicated-other-settings with a duplicated field on CreatedOn, a DateTime with no zone, in a timestamp with time zone column.", o =>
        {
            o.Advanced.DuplicatedFieldEnumStorage = EnumStorage.AsString;
            o.Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime = false;
            DuplicatedShapes.Configure(o);
        }),
        new("duplicated-integers-under-string-enums",
            "The duplicated-field documents under UseSystemTextJsonForSerialization(EnumStorage.AsString) with Advanced.DuplicatedFieldEnumStorage = AsInteger.", o =>
        {
            o.UseSystemTextJsonForSerialization(EnumStorage.AsString);
            o.Advanced.DuplicatedFieldEnumStorage = EnumStorage.AsInteger;
            DuplicatedShapes.Configure(o);
        }),

        // Foreign keys (#42): a key of each kind, on single-tenanted and conjoined types, on a hierarchy and to a
        // table no store owns (interop_external.customers, which the JVM tests create before either runtime's schema).
        new("foreign-keys", "The foreign key documents of ForeignKeyFixtures.cs.", ForeignKeyShapes.Configure),
        // Not a parity shape: the JVM refuses this configuration when the store is built. It is here so that the
        // harness can record what Marten builds for a key to a sub-class, and what a write with the key set does.
        new("foreign-key-to-sub-class", "A hierarchy, and a document with a foreign key to a sub-class of it.", ForeignKeyShapes.ConfigureKeyToSubClass),
        // Not parity shapes either: three more declarations the JVM refuses when the store is built, and one whose
        // tables it cannot put together. The harness records what Marten does with each (probe-schema, then writes).
        new("foreign-key-declared-twice", "One member made a foreign key twice through the registry.", ForeignKeyShapes.ConfigureKeyDeclaredTwice),
        new("foreign-key-declared-twice-differently", "One member made a foreign key twice, the second time with a cascading delete.", ForeignKeyShapes.ConfigureKeyDeclaredTwiceDifferently),
        new("foreign-key-not-yet-declared", "The documents of foreign-key-declared-twice with no key: the tables before the key is added.", ForeignKeyShapes.ConfigureKeyNotYetDeclared),
        new("foreign-key-attribute-and-registry", "One member made a foreign key by [ForeignKey] and again through the registry.", ForeignKeyShapes.ConfigureKeyByAttributeAndRegistry),
        new("foreign-key-outside-on-id", "A foreign key to a table no store owns, on the id member.", ForeignKeyShapes.ConfigureOutsideKeyOnTheId),
        new("foreign-key-single-to-conjoined", "A single-tenanted document with a foreign key to a conjoined one.", ForeignKeyShapes.ConfigureSingleTenantedToConjoined),

        // Search indexes (#42): full-text indexes over the document and over members, weighted full-text indexes and
        // ngram indexes, from the mapping and by attribute. Twice, because the unaccent setting is the second argument
        // of mt_grams_vector in every ngram index, and adds the unaccent extension to the store's schema objects.
        new("search-indexes", "The search index documents of SearchFixtures.cs.", SearchShapes.Configure),
        new("search-indexes-unaccent", "The search index documents under Advanced.UseNGramSearchWithUnaccent.", o =>
        {
            o.Advanced.UseNGramSearchWithUnaccent = true;
            SearchShapes.Configure(o);
        }),
        // Not a parity shape: an index both runtimes read as changed at every migration. The harness records it.
        new("search-two-indexes-of-one-name", "A full-text index and an ngram index given one name by their callbacks.", SearchShapes.ConfigureTwoIndexesOfOneName),
        new("search-weighted-on-varchar-column", "A weighted full-text index over a duplicated varchar column.", SearchShapes.ConfigureWeightedOnVarcharColumn),

        // The first event slice (#8): streams either runtime starts, appends to, fetches for writing and aggregates,
        // with inline single-stream snapshots stored as documents. Camel-cased JSON, the JVM store's default names.
        new("event-slice", "Guid streams with the inline snapshots of EventSliceFixtures.cs.", EventSliceShapes.Configure),
        new("event-slice-string", "String-keyed streams with the inline snapshots of EventSliceFixtures.cs.", EventSliceShapes.ConfigureKeyed),
        new("event-slice-live", "Guid streams with the events of EventSliceFixtures.cs and no snapshot: every aggregate is live.", EventSliceShapes.ConfigureLive),
        new("event-slice-live-string", "String-keyed streams with the events of EventSliceFixtures.cs and no snapshot.", o =>
        {
            EventSliceShapes.ConfigureLive(o);
            o.Events.StreamIdentity = StreamIdentity.AsString;
        }),

        // What an aggregation does where several methods could take an event, and what a delete does (#46)
        new("aggregation-edges", "Guid streams with the aggregates of AggregationEdgeFixtures.cs, live and inline.", AggregationEdgeShapes.Configure),
        // #46: the aggregates both runtimes fold and store over one another's streams, for both stream identities
        // and both append modes.
        new("aggregation-interop", "Guid streams with a live aggregate, an inline snapshot and one whose id wraps the stream's.",
            AggregationInteropShapes.Guids),
        new("aggregation-interop-quick", "aggregation-interop with Events.AppendMode = Quick.",
            o => { AggregationInteropShapes.Guids(o); o.Events.AppendMode = EventAppendMode.Quick; }),
        new("aggregation-interop-string", "The same for string-keyed streams.",
            AggregationInteropShapes.Keys),
        new("aggregation-interop-string-quick", "aggregation-interop-string with Events.AppendMode = Quick.",
            o => { AggregationInteropShapes.Keys(o); o.Events.AppendMode = EventAppendMode.Quick; }),
        new("aggregation-interop-discovered-tags", "aggregation-interop with Events.AutoDiscoverTagTypes left on, Marten's default.",
            AggregationInteropShapes.GuidsWithDiscoveredTags),

        // #50: inline projections beyond a single stream, for both stream identities, and two projections the
        // harness records what Marten does with, in a shape of the console only: one that appends events, which the
        // JVM refuses, and a multi-stream projection with conventional methods, which the JVM has not.
        new("projections-interop", "Guid streams with the inline multi-stream and event projections of ProjectionInteropFixtures.cs.",
            ProjectionInteropShapes.Guids),
        new("projections-interop-string", "The same for string-keyed streams.",
            o => { ProjectionInteropShapes.Guids(o); o.Events.StreamIdentity = StreamIdentity.AsString; }),
        new("projections-interop-probes", "Guid streams with an inline event projection that starts a stream and a conventional multi-stream projection.",
            ProjectionInteropShapes.Probes),

        // #50: inline flat table projections, for both stream identities and with enums held as names, and two
        // projections the harness records what Marten does with, in shapes of their own.
        new("flat-tables", "Guid streams with the inline flat table projections of FlatTableFixtures.cs.", FlatTableShapes.Guids),
        new("flat-tables-string", "The same for string-keyed streams.", FlatTableShapes.Keys),
        new("flat-tables-enum-names", "flat-tables with DuplicatedFieldEnumStorage.AsString.", FlatTableShapes.EnumNames),
        new("flat-tables-same-names", "A flat table written by two event types of one simple name.", FlatTableShapes.SameNames),
        new("flat-tables-mixed-case", "A flat table with upper-case letters in its name.", FlatTableShapes.MixedCase),

        // Event metadata in each combination, the indexes on the event tables and the event type names (#43)
        .. EventOptionShapes.All(),
    ];

    /// <summary>The member-type matrix's event and document (#31), registered by the serializer shapes only.</summary>
    private static void MemberTypes(StoreOptions options)
    {
        options.Events.AddEventType<MemberTypesRecorded>();
        options.RegisterDocumentType<MemberTypesDocument>();
    }

    public static Shape Find(string name) =>
        All.FirstOrDefault(s => s.Name == name)
        ?? throw new ArgumentException($"Unknown shape '{name}'. Known shapes: {string.Join(", ", All.Select(s => s.Name))}");

    /// <summary>What every shape shares: the fixture event types and the fixture document.</summary>
    public static void Baseline(StoreOptions options)
    {
        options.Events.AddEventType<TaskStarted>();
        options.Events.AddEventType<TaskNoted>();
        options.Events.AddEventType<TaskCompleted>();
        options.Events.AddEventType<HTTPRequestLogged>();
        options.Events.AddEventType<Shipment.Dispatched>();
        options.RegisterDocumentType<InteropUser>();
        // #34: numeric revisions, conjoined tenancy, and both at once
        options.Schema.For<InteropLedger>().UseNumericRevisions(true);
        options.Schema.For<InteropNote>().MultiTenanted();
        options.Schema.For<InteropTenantLedger>().MultiTenanted().UseNumericRevisions(true);
        // #36: a strong-typed id and a day id, with the default mapping
        options.RegisterDocumentType<InteropCoupon>();
        options.RegisterDocumentType<InteropDailyTotal>();
        // #37: a Guid version and an int revision in a member (Marten's policies read IVersioned and IRevisioned),
        // soft delete with its index, the tracking metadata with the headers column, a hierarchy, soft delete under
        // conjoined tenancy, a table with no informational column, and one table with every feature that adds a column
        options.RegisterDocumentType<InteropContract>();
        options.RegisterDocumentType<InteropMeter>();
        options.Schema.For<InteropArchive>().SoftDeletedWithIndex();
        options.Schema.For<InteropAudit>().Metadata(m => m.Headers.Enabled = true);
        options.Schema.For<InteropVehicle>().AddSubClass<InteropTruck>().AddSubClass<InteropBus>().AddSubClass<InteropDepot.Trailer>();
        options.Schema.For<InteropTenantArchive>().MultiTenanted().SoftDeleted();
        options.Schema.For<InteropBare>().Metadata(m => m.DisableInformationalFields());
        // #39: the document the patch operations run on, with the default mapping
        options.RegisterDocumentType<InteropPatched>();
        options.Schema.For<InteropEverything>().MultiTenanted().SoftDeletedWithIndex().UseNumericRevisions(true)
            .AddSubClass<InteropEverythingChild>()
            .Metadata(m =>
            {
                m.CreatedAt.Enabled = true;
                m.CorrelationId.Enabled = true;
                m.CausationId.Enabled = true;
                m.LastModifiedBy.Enabled = true;
                m.Headers.Enabled = true;
            });
    }
}
