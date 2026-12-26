using JasperFx.Events;
using JasperFx.Events.Grouping;
using JasperFx.Events.Projections;
using Marten;
using Marten.Events.Projections;
using Weasel.Core;

namespace MartenInterop;

// Inline projections beyond a single stream (#50): the events and the documents of a multi-stream projection, of two
// that fan an event out, and of an event projection. Every document is keyed by a string the events carry, so the
// documents of two runs of the same saves compare whatever the streams are named.

public record ProjStocked(string Shelf, int Count);

public record ProjSpread(string[] Shelves, int Count);

public record ProjCleared(string Shelf);

public record ProjMove(string Journey, int Step);

public record ProjTravelled(string Journey, ProjMove[] Moves);

public record ProjArrived(string Visitor);

public record ProjLeft(string Visitor);

/// <summary>An event whose data the event projection's enrichment changes before the projection reads it.</summary>
public class ProjGreeted
{
    public string Visitor { get; set; } = "";
    public string? Greeting { get; set; }
}

/// <summary>A multi-stream document: every shelf over every stream.</summary>
public class ProjShelf
{
    public string Id { get; set; } = "";
    public int Version { get; set; }
    public int Items { get; set; }
    public int Deliveries { get; set; }
}

public partial class ProjShelfProjection: MultiStreamProjection<ProjShelf, string>
{
    /// <summary>How often Marten asked for the enrichment of this projection's events, for the test that records it.</summary>
    public static int Enrichments;

    public ProjShelfProjection()
    {
        Identity<ProjStocked>(x => x.Shelf);
        Identities<ProjSpread>(x => x.Shelves);
        Identity<ProjCleared>(x => x.Shelf);
        DeleteEvent<ProjCleared>();
    }

    public override Task EnrichEventsAsync(SliceGroup<ProjShelf, string> group, IQuerySession querySession, CancellationToken cancellation)
    {
        Interlocked.Increment(ref Enrichments);
        return Task.CompletedTask;
    }

    // Explicit, as a multi-stream projection on the JVM is. With conventional methods Marten gives another answer for a
    // delete event with events behind it in one save: ProjConventionalShelfProjection, below.
    public override ProjShelf? Evolve(ProjShelf? snapshot, string id, IEvent e)
    {
        var shelf = snapshot ?? new ProjShelf();
        switch (e.Data)
        {
            case ProjStocked stocked: shelf.Items += stocked.Count; break;
            case ProjSpread spread: shelf.Items += spread.Count; break;
        }

        shelf.Deliveries++;
        return shelf;
    }
}

/// <summary>The rules of ProjShelfProjection with conventional methods, for the test that records what differs.</summary>
public class ProjConventionalShelf
{
    public string Id { get; set; } = "";
    public int Items { get; set; }
}

public partial class ProjConventionalShelfProjection: MultiStreamProjection<ProjConventionalShelf, string>
{
    public ProjConventionalShelfProjection()
    {
        Identity<ProjStocked>(x => x.Shelf);
        Identity<ProjCleared>(x => x.Shelf);
        DeleteEvent<ProjCleared>();
    }

    public void Apply(ProjStocked e, ProjConventionalShelf shelf) => shelf.Items += e.Count;
}

/// <summary>The children of one event, fanned out after the grouping, in the order they were applied.</summary>
public class ProjTrail
{
    public string Id { get; set; } = "";
    public List<int> Steps { get; set; } = new();
}

public partial class ProjTrailProjection: MultiStreamProjection<ProjTrail, string>
{
    public ProjTrailProjection()
    {
        Identity<ProjTravelled>(x => x.Journey);
        FanOut<ProjTravelled, ProjMove>(x => x.Moves);
    }

    public void Apply(ProjMove e, ProjTrail trail) => trail.Steps.Add(e.Step);
}

/// <summary>The same, fanned out before the grouping: each child finds its document by a rule of its own.</summary>
public class ProjEarlyTrail
{
    public string Id { get; set; } = "";
    public List<int> Steps { get; set; } = new();
}

public partial class ProjEarlyTrailProjection: MultiStreamProjection<ProjEarlyTrail, string>
{
    public ProjEarlyTrailProjection()
    {
        Identity<ProjMove>(x => x.Journey);
        FanOut<ProjTravelled, ProjMove>(x => x.Moves, FanoutMode.BeforeGrouping);
    }

    public void Apply(ProjMove e, ProjEarlyTrail trail) => trail.Steps.Add(e.Step);
}

/// <summary>What an event projection writes: a document per visitor.</summary>
public class ProjVisitor
{
    public string Id { get; set; } = "";
    public string EventType { get; set; } = "";
    public string? Greeting { get; set; }
}

public partial class ProjVisitorProjection: EventProjection
{
    // A method that stores through the operations says nothing of what it stores: without this, Marten makes no table
    // for the document when the store's schema is applied.
    public ProjVisitorProjection() => RegisterPublishedType(typeof(ProjVisitor));

    public void Project(IEvent<ProjArrived> e, IDocumentOperations ops) =>
        ops.Store(new ProjVisitor { Id = e.Data.Visitor, EventType = e.EventTypeName });

    public void Project(ProjLeft e, IDocumentOperations ops) => ops.Delete<ProjVisitor>(e.Visitor);

    public void Project(IEvent<ProjGreeted> e, IDocumentOperations ops) =>
        ops.Store(new ProjVisitor { Id = e.Data.Visitor, EventType = e.EventTypeName, Greeting = e.Data.Greeting });

    public override Task EnrichEventsAsync(IQuerySession querySession, IReadOnlyList<IEvent> events, CancellationToken cancellation)
    {
        foreach (var e in events.Select(x => x.Data).OfType<ProjGreeted>()) e.Greeting = "enriched";
        return Task.CompletedTask;
    }
}

/// <summary>An inline event projection that starts a stream of its own, for the test that records what Marten does.</summary>
public partial class ProjAppendingProjection: EventProjection
{
    public ProjAppendingProjection() => RegisterPublishedType(typeof(ProjVisitor));

    public void Project(ProjArrived e, IDocumentOperations ops)
    {
        ops.Store(new ProjVisitor { Id = e.Visitor, EventType = "appending" });
        if (ops.DocumentStore.Options.Events.StreamIdentity == StreamIdentity.AsString) ops.Events.StartStream(Guid.NewGuid().ToString(), new ProjLeft(e.Visitor));
        else ops.Events.StartStream(Guid.NewGuid(), new ProjLeft(e.Visitor));
    }
}

public static class ProjectionInteropShapes
{
    public static void Guids(StoreOptions options)
    {
        Events(options);
        options.Projections.Add(new ProjShelfProjection(), ProjectionLifecycle.Inline);
        options.Projections.Add(new ProjTrailProjection(), ProjectionLifecycle.Inline);
        options.Projections.Add(new ProjEarlyTrailProjection(), ProjectionLifecycle.Inline);
        options.Projections.Add(new ProjVisitorProjection(), ProjectionLifecycle.Inline);
    }

    public static void Probes(StoreOptions options)
    {
        Events(options);
        options.Projections.Add(new ProjConventionalShelfProjection(), ProjectionLifecycle.Inline);
        options.Projections.Add(new ProjAppendingProjection(), ProjectionLifecycle.Inline);
    }

    private static void Events(StoreOptions options)
    {
        options.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
        options.Events.AddEventType<ProjStocked>();
        options.Events.AddEventType<ProjSpread>();
        options.Events.AddEventType<ProjCleared>();
        options.Events.AddEventType<ProjTravelled>();
        options.Events.AddEventType<ProjArrived>();
        options.Events.AddEventType<ProjLeft>();
        options.Events.AddEventType<ProjGreeted>();
    }
}
