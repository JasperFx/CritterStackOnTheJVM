using JasperFx.Events;
using JasperFx.Events.Projections;
using Marten;
using Marten.Events.Aggregation;
using JasperFx;
using Weasel.Core;

namespace MartenInterop;

// The first event slice (#8): streams started, appended to, fetched for writing and aggregated by either runtime,
// with inline single-stream snapshots stored as documents. The JVM side mirrors each type under the same simple
// name (interop/src/test/kotlin/.../EventSliceFixtures.kt). The shapes store camel-cased JSON, which is what the JVM
// store writes by default, so neither side needs an annotation on a member.

public record TripStarted(string Rider, int Seats);

public record TripLeg(int Kilometres);

public record TripEnded(bool Paid);

/// <summary>An inline snapshot of a self-aggregating type whose version member is an int found by its name.</summary>
public class InteropTrip
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public string Rider { get; set; } = "";
    public int Legs { get; set; }
    public int Kilometres { get; set; }
    public bool Ended { get; set; }

    public static InteropTrip Create(TripStarted e) => new() { Rider = e.Rider };

    public void Apply(TripLeg e)
    {
        Legs++;
        Kilometres += e.Kilometres;
    }

    public void Apply(TripEnded e) => Ended = true;
}

/// <summary>An inline snapshot written by a projection with an explicit Evolve, whose version member is a long.</summary>
public class InteropTripTotal
{
    public Guid Id { get; set; }
    public long Version { get; set; }
    public int Kilometres { get; set; }
}

public class InteropTripTotalProjection: SingleStreamProjection<InteropTripTotal, Guid>
{
    public override InteropTripTotal? Evolve(InteropTripTotal? snapshot, Guid id, IEvent e)
    {
        switch (e.Data)
        {
            case TripStarted:
                return snapshot ?? new InteropTripTotal { Id = id };
            case TripLeg leg:
                snapshot ??= new InteropTripTotal { Id = id };
                snapshot.Kilometres += leg.Kilometres;
                return snapshot;
            default:
                return snapshot;
        }
    }
}

/// <summary>An inline snapshot that says it is revisioned: Marten's IRevisioned, an int revision.</summary>
public class InteropTripMeter: IRevisioned
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Legs { get; set; }

    public void Apply(TripLeg e) => Legs++;
}

/// <summary>An inline snapshot with no version member at all.</summary>
public class InteropTripFlag
{
    public Guid Id { get; set; }
    public bool Ended { get; set; }

    public void Apply(TripEnded e) => Ended = true;
}

/// <summary>Never registered: aggregated live, by AggregateStreamAsync and by the Live fetch plan.</summary>
public class InteropTripLog
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Events { get; set; }
    public string Rider { get; set; } = "";

    public void Apply(TripStarted e)
    {
        Events++;
        Rider = e.Rider;
    }

    public void Apply(TripLeg e) => Events++;

    public void Apply(TripEnded e) => Events++;
}

// The same on a store whose streams are keyed by a string.

public class InteropKeyedTrip
{
    public string Id { get; set; } = "";
    public int Version { get; set; }
    public string Rider { get; set; } = "";
    public int Legs { get; set; }
    public int Kilometres { get; set; }
    public bool Ended { get; set; }

    public static InteropKeyedTrip Create(TripStarted e) => new() { Rider = e.Rider };

    public void Apply(TripLeg e)
    {
        Legs++;
        Kilometres += e.Kilometres;
    }

    public void Apply(TripEnded e) => Ended = true;
}

public class InteropKeyedTripTotal
{
    public string Id { get; set; } = "";
    public long Version { get; set; }
    public int Kilometres { get; set; }
}

public class InteropKeyedTripTotalProjection: SingleStreamProjection<InteropKeyedTripTotal, string>
{
    public override InteropKeyedTripTotal? Evolve(InteropKeyedTripTotal? snapshot, string id, IEvent e)
    {
        switch (e.Data)
        {
            case TripStarted:
                return snapshot ?? new InteropKeyedTripTotal { Id = id };
            case TripLeg leg:
                snapshot ??= new InteropKeyedTripTotal { Id = id };
                snapshot.Kilometres += leg.Kilometres;
                return snapshot;
            default:
                return snapshot;
        }
    }
}

public class InteropKeyedTripLog
{
    public string Id { get; set; } = "";
    public int Version { get; set; }
    public int Events { get; set; }
    public string Rider { get; set; } = "";

    public void Apply(TripStarted e)
    {
        Events++;
        Rider = e.Rider;
    }

    public void Apply(TripLeg e) => Events++;

    public void Apply(TripEnded e) => Events++;
}

/// <summary>An event no shape registers and the JVM has no class for: Marten registers it at its first append.</summary>
public record TripRefunded(int Kilometres);

public static class EventSliceShapes
{
    private static void Events(StoreOptions options)
    {
        options.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
        options.Events.AddEventType<TripStarted>();
        options.Events.AddEventType<TripLeg>();
        options.Events.AddEventType<TripEnded>();
    }

    /// <summary>Guid stream ids: four inline snapshots, and a type nobody registers for live aggregation.</summary>
    public static void Configure(StoreOptions options)
    {
        Events(options);
        options.Projections.Snapshot<InteropTrip>(SnapshotLifecycle.Inline);
        options.Projections.Add(new InteropTripTotalProjection(), ProjectionLifecycle.Inline);
        options.Projections.Snapshot<InteropTripMeter>(SnapshotLifecycle.Inline);
        options.Projections.Snapshot<InteropTripFlag>(SnapshotLifecycle.Inline);
    }

    /// <summary>String stream keys: two inline snapshots, and a type nobody registers for live aggregation.</summary>
    public static void ConfigureKeyed(StoreOptions options)
    {
        Events(options);
        options.Events.StreamIdentity = StreamIdentity.AsString;
        options.Projections.Snapshot<InteropKeyedTrip>(SnapshotLifecycle.Inline);
        options.Projections.Add(new InteropKeyedTripTotalProjection(), ProjectionLifecycle.Inline);
    }

    /// <summary>The events alone: every aggregate is live.</summary>
    public static void ConfigureLive(StoreOptions options) => Events(options);
}
