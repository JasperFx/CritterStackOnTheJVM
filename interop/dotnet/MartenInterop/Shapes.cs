using JasperFx.Events;
using Marten;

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
    ];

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
    }
}
