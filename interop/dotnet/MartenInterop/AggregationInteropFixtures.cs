using JasperFx.Events;
using JasperFx.Events.Projections;
using Marten;
using Weasel.Core;

namespace MartenInterop;

// The aggregates both runtimes fold and store over one another's streams (#46): the events are EdgeA, EdgeB and
// EdgeC of AggregationEdgeFixtures.cs, and each aggregate starts on an A, counts the Bs and ends on a C. For Guid
// streams the live one is EdgeEndsLive and the inline one EdgeEndsInline, of that file.

/// <summary>An aggregate's id of the application's own type, around the stream's Guid.</summary>
public record struct EdgeTypedId(Guid Value);

/// <summary>An inline snapshot whose id wraps the stream's id.</summary>
public class EdgeTypedInline
{
    public EdgeTypedId Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeTypedInline Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

/// <summary>EdgeEndsLive for a store whose streams are named by a string.</summary>
public class EdgeKeyedLive
{
    public string Id { get; set; } = "";
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeKeyedLive Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

/// <summary>EdgeEndsInline for a store whose streams are named by a string.</summary>
public class EdgeKeyedInline
{
    public string Id { get; set; } = "";
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeKeyedInline Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

/// <summary>An aggregate's id of the application's own type, around the stream's key.</summary>
public record struct EdgeKeyedTypedId(string Value);

/// <summary>An inline snapshot whose id wraps the stream's key.</summary>
public class EdgeKeyedTypedInline
{
    public EdgeKeyedTypedId Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeKeyedTypedInline Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

public static class AggregationInteropShapes
{
    public static void Guids(StoreOptions options)
    {
        Events(options);
        options.Projections.Snapshot<EdgeEndsInline>(SnapshotLifecycle.Inline);
        options.Projections.Snapshot<EdgeTypedInline>(SnapshotLifecycle.Inline);
    }

    public static void Keys(StoreOptions options)
    {
        Events(options);
        options.Events.StreamIdentity = StreamIdentity.AsString;
        options.Projections.Snapshot<EdgeKeyedInline>(SnapshotLifecycle.Inline);
        options.Projections.Snapshot<EdgeKeyedTypedInline>(SnapshotLifecycle.Inline);
    }

    private static void Events(StoreOptions options)
    {
        options.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
        options.Events.AddEventType<EdgeA>();
        options.Events.AddEventType<EdgeB>();
        options.Events.AddEventType<EdgeC>();

        // Marten registers the strong-typed id of an aggregate as a DCB tag type unless told not to: a tag table,
        // two DCB objects and a parameter of mt_quick_append_events. The JVM store has no tags until its DCB node,
        // so a .NET store that shares a schema with one turns the discovery off (interop/README.md, finding 16).
        options.Events.AutoDiscoverTagTypes = false;
    }

    /// <summary>
    /// <see cref="Guids"/> as Marten configures it with nothing said: the id of EdgeTypedInline is a tag type. For
    /// the test that records what that adds to the schema.
    /// </summary>
    public static void GuidsWithDiscoveredTags(StoreOptions options)
    {
        Guids(options);
        options.Events.AutoDiscoverTagTypes = true;
    }
}
