using JasperFx.Events;
using JasperFx.Events.Projections;
using Marten;
using Marten.Events.Aggregation;
using Marten.Schema;
using Weasel.Core;

namespace MartenInterop;

// What Marten's aggregation does where no shared compliance fact says (#46): which conventional method an event
// reaches when several could take it, and what a delete does to a live aggregate, to the last known aggregate and
// to an inline snapshot. The JVM side mirrors each type under the same simple name
// (interop/src/test/kotlin/.../AggregationEdgeFixtures.kt). Every aggregate counts what was called on it, so an
// answer says which methods ran.

public record EdgeA;

public record EdgeB;

public record EdgeC;

public class EdgeBase;

public class EdgeDerived: EdgeBase;

public interface IEdgeMarker;

public class EdgeMarked: IEdgeMarker;

public class EdgeDerivedMarked: EdgeBase, IEdgeMarker;

/// <summary>An event with a Create and no Apply of its own, arriving when the aggregate exists.</summary>
public class EdgeCreateOnly
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int Bumps { get; set; }

    public static EdgeCreateOnly Create(EdgeA e) => new() { Created = 1 };

    public void Apply(EdgeB e) => Bumps++;
}

/// <summary>Create takes the derived event, Apply its base.</summary>
public class EdgeBaseApply
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int BaseApplied { get; set; }

    public static EdgeBaseApply Create(EdgeDerived e) => new() { Created = 1 };

    public void Apply(EdgeBase e) => BaseApplied++;
}

/// <summary>Create takes the base event, Apply the derived one.</summary>
public class EdgeBaseCreate
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int DerivedApplied { get; set; }

    public static EdgeBaseCreate Create(EdgeBase e) => new() { Created = 1 };

    public void Apply(EdgeDerived e) => DerivedApplied++;
}

/// <summary>Apply for a base class and for the class derived from it.</summary>
public class EdgeBaseAndDerived
{
    public Guid Id { get; set; }
    public int BaseApplied { get; set; }
    public int DerivedApplied { get; set; }

    public void Apply(EdgeBase e) => BaseApplied++;

    public void Apply(EdgeDerived e) => DerivedApplied++;
}

/// <summary>Apply for an interface, declared ahead of the Apply for a class; an event can be both.</summary>
public class EdgeInterfaceFirst
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }

    public void Apply(IEdgeMarker e) => MarkerApplied++;

    public void Apply(EdgeBase e) => BaseApplied++;
}

/// <summary>The same two, the class first.</summary>
public class EdgeClassFirst
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }

    public void Apply(EdgeBase e) => BaseApplied++;

    public void Apply(IEdgeMarker e) => MarkerApplied++;
}

/// <summary>A self-aggregating type that ends on an event by a conventional ShouldDelete. Aggregated live.</summary>
public class EdgeEndsLive
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeEndsLive Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

/// <summary>The same as an inline snapshot.</summary>
public class EdgeEndsInline
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeEndsInline Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

/// <summary>The same as an inline snapshot whose document type is soft-deleted.</summary>
[SoftDeleted]
public class EdgeEndsSoftly
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }

    public static EdgeEndsSoftly Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e) => Bumps++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeDeletedLive
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }
}

/// <summary>A projection that ends on an event by DeleteEvent in its constructor. Registered Live.</summary>
public partial class EdgeDeletedLiveProjection: SingleStreamProjection<EdgeDeletedLive, Guid>
{
    public EdgeDeletedLiveProjection()
    {
        DeleteEvent<EdgeC>();
    }

    public EdgeDeletedLive Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e, EdgeDeletedLive doc) => doc.Bumps++;
}

public class EdgeDeletedInline
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }
}

/// <summary>The same, registered Inline.</summary>
public partial class EdgeDeletedInlineProjection: SingleStreamProjection<EdgeDeletedInline, Guid>
{
    public EdgeDeletedInlineProjection()
    {
        DeleteEvent<EdgeC>();
    }

    public EdgeDeletedInline Create(EdgeA e) => new() { Starts = 1 };

    public void Apply(EdgeB e, EdgeDeletedInline doc) => doc.Bumps++;
}

public class EdgeEvolvedInline
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }
}

/// <summary>An explicit Evolve that answers null on the ending event: what a JVM projection writes. Inline.</summary>
public class EdgeEvolvedInlineProjection: SingleStreamProjection<EdgeEvolvedInline, Guid>
{
    public override EdgeEvolvedInline? Evolve(EdgeEvolvedInline? snapshot, Guid id, IEvent e)
    {
        switch (e.Data)
        {
            case EdgeA:
                snapshot ??= new EdgeEvolvedInline();
                snapshot.Starts++;
                return snapshot;
            case EdgeB:
                if (snapshot != null) snapshot.Bumps++;
                return snapshot;
            case EdgeC:
                return null;
            default:
                return snapshot;
        }
    }
}

public class EdgeEvolvedLive
{
    public Guid Id { get; set; }
    public int Version { get; set; }
    public int Starts { get; set; }
    public int Bumps { get; set; }
}

/// <summary>The same explicit Evolve, registered Live.</summary>
public class EdgeEvolvedLiveProjection: SingleStreamProjection<EdgeEvolvedLive, Guid>
{
    public override EdgeEvolvedLive? Evolve(EdgeEvolvedLive? snapshot, Guid id, IEvent e)
    {
        switch (e.Data)
        {
            case EdgeA:
                snapshot ??= new EdgeEvolvedLive();
                snapshot.Starts++;
                return snapshot;
            case EdgeB:
                if (snapshot != null) snapshot.Bumps++;
                return snapshot;
            case EdgeC:
                return null;
            default:
                return snapshot;
        }
    }
}

// The dispatch aggregates again, on each of the other paths Marten's source generator has: a self-aggregating type
// with a ShouldDelete, a projection class, a projection class with a ShouldDelete and one with DeleteEvent.

/// <summary>Create takes the derived event, Apply its base, on a self-aggregating type that also has a ShouldDelete.</summary>
public class EdgeBaseApplyEnding
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int BaseApplied { get; set; }

    public static EdgeBaseApplyEnding Create(EdgeDerived e) => new() { Created = 1 };

    public void Apply(EdgeBase e) => BaseApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeBaseApplyProjected
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Create takes the derived event, Apply its base, on a projection class.</summary>
public partial class EdgeBaseApplyProjectedProjection: SingleStreamProjection<EdgeBaseApplyProjected, Guid>
{
    public EdgeBaseApplyProjected Create(EdgeDerived e) => new() { Created = 1 };

    public void Apply(EdgeBase e, EdgeBaseApplyProjected doc) => doc.BaseApplied++;
}

public class EdgeBaseApplyProjectedEnding
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Create takes the derived event, Apply its base, on a projection class that also has a ShouldDelete.</summary>
public partial class EdgeBaseApplyProjectedEndingProjection: SingleStreamProjection<EdgeBaseApplyProjectedEnding, Guid>
{
    public EdgeBaseApplyProjectedEnding Create(EdgeDerived e) => new() { Created = 1 };

    public void Apply(EdgeBase e, EdgeBaseApplyProjectedEnding doc) => doc.BaseApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeBaseApplyProjectedDeleting
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Create takes the derived event, Apply its base, on a projection class that deletes on an event.</summary>
public partial class EdgeBaseApplyProjectedDeletingProjection: SingleStreamProjection<EdgeBaseApplyProjectedDeleting, Guid>
{
    public EdgeBaseApplyProjectedDeletingProjection()
    {
        DeleteEvent<EdgeC>();
    }

    public EdgeBaseApplyProjectedDeleting Create(EdgeDerived e) => new() { Created = 1 };

    public void Apply(EdgeBase e, EdgeBaseApplyProjectedDeleting doc) => doc.BaseApplied++;
}

/// <summary>Create takes the base event, Apply the derived one, on a self-aggregating type that also has a ShouldDelete.</summary>
public class EdgeBaseCreateEnding
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int DerivedApplied { get; set; }

    public static EdgeBaseCreateEnding Create(EdgeBase e) => new() { Created = 1 };

    public void Apply(EdgeDerived e) => DerivedApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeBaseCreateProjected
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int DerivedApplied { get; set; }
}

/// <summary>Create takes the base event, Apply the derived one, on a projection class.</summary>
public partial class EdgeBaseCreateProjectedProjection: SingleStreamProjection<EdgeBaseCreateProjected, Guid>
{
    public EdgeBaseCreateProjected Create(EdgeBase e) => new() { Created = 1 };

    public void Apply(EdgeDerived e, EdgeBaseCreateProjected doc) => doc.DerivedApplied++;
}

public class EdgeBaseCreateProjectedEnding
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int DerivedApplied { get; set; }
}

/// <summary>Create takes the base event, Apply the derived one, on a projection class that also has a ShouldDelete.</summary>
public partial class EdgeBaseCreateProjectedEndingProjection: SingleStreamProjection<EdgeBaseCreateProjectedEnding, Guid>
{
    public EdgeBaseCreateProjectedEnding Create(EdgeBase e) => new() { Created = 1 };

    public void Apply(EdgeDerived e, EdgeBaseCreateProjectedEnding doc) => doc.DerivedApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeBaseCreateProjectedDeleting
{
    public Guid Id { get; set; }
    public int Created { get; set; }
    public int DerivedApplied { get; set; }
}

/// <summary>Create takes the base event, Apply the derived one, on a projection class that deletes on an event.</summary>
public partial class EdgeBaseCreateProjectedDeletingProjection: SingleStreamProjection<EdgeBaseCreateProjectedDeleting, Guid>
{
    public EdgeBaseCreateProjectedDeletingProjection()
    {
        DeleteEvent<EdgeC>();
    }

    public EdgeBaseCreateProjectedDeleting Create(EdgeBase e) => new() { Created = 1 };

    public void Apply(EdgeDerived e, EdgeBaseCreateProjectedDeleting doc) => doc.DerivedApplied++;
}

/// <summary>Apply for an interface, declared ahead of the Apply for a class, on a self-aggregating type that also has a ShouldDelete.</summary>
public class EdgeInterfaceFirstEnding
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }

    public void Apply(IEdgeMarker e) => MarkerApplied++;

    public void Apply(EdgeBase e) => BaseApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeInterfaceFirstProjected
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Apply for an interface, declared ahead of the Apply for a class, on a projection class.</summary>
public partial class EdgeInterfaceFirstProjectedProjection: SingleStreamProjection<EdgeInterfaceFirstProjected, Guid>
{
    public void Apply(IEdgeMarker e, EdgeInterfaceFirstProjected doc) => doc.MarkerApplied++;

    public void Apply(EdgeBase e, EdgeInterfaceFirstProjected doc) => doc.BaseApplied++;
}

public class EdgeInterfaceFirstProjectedEnding
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Apply for an interface, declared ahead of the Apply for a class, on a projection class that also has a ShouldDelete.</summary>
public partial class EdgeInterfaceFirstProjectedEndingProjection: SingleStreamProjection<EdgeInterfaceFirstProjectedEnding, Guid>
{
    public void Apply(IEdgeMarker e, EdgeInterfaceFirstProjectedEnding doc) => doc.MarkerApplied++;

    public void Apply(EdgeBase e, EdgeInterfaceFirstProjectedEnding doc) => doc.BaseApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeInterfaceFirstProjectedDeleting
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Apply for an interface, declared ahead of the Apply for a class, on a projection class that deletes on an event.</summary>
public partial class EdgeInterfaceFirstProjectedDeletingProjection: SingleStreamProjection<EdgeInterfaceFirstProjectedDeleting, Guid>
{
    public EdgeInterfaceFirstProjectedDeletingProjection()
    {
        DeleteEvent<EdgeC>();
    }

    public void Apply(IEdgeMarker e, EdgeInterfaceFirstProjectedDeleting doc) => doc.MarkerApplied++;

    public void Apply(EdgeBase e, EdgeInterfaceFirstProjectedDeleting doc) => doc.BaseApplied++;
}

/// <summary>Apply for a class, declared ahead of the Apply for an interface, on a self-aggregating type that also has a ShouldDelete.</summary>
public class EdgeClassFirstEnding
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }

    public void Apply(EdgeBase e) => BaseApplied++;

    public void Apply(IEdgeMarker e) => MarkerApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeClassFirstProjected
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Apply for a class, declared ahead of the Apply for an interface, on a projection class.</summary>
public partial class EdgeClassFirstProjectedProjection: SingleStreamProjection<EdgeClassFirstProjected, Guid>
{
    public void Apply(EdgeBase e, EdgeClassFirstProjected doc) => doc.BaseApplied++;

    public void Apply(IEdgeMarker e, EdgeClassFirstProjected doc) => doc.MarkerApplied++;
}

public class EdgeClassFirstProjectedEnding
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Apply for a class, declared ahead of the Apply for an interface, on a projection class that also has a ShouldDelete.</summary>
public partial class EdgeClassFirstProjectedEndingProjection: SingleStreamProjection<EdgeClassFirstProjectedEnding, Guid>
{
    public void Apply(EdgeBase e, EdgeClassFirstProjectedEnding doc) => doc.BaseApplied++;

    public void Apply(IEdgeMarker e, EdgeClassFirstProjectedEnding doc) => doc.MarkerApplied++;

    public bool ShouldDelete(EdgeC e) => true;
}

public class EdgeClassFirstProjectedDeleting
{
    public Guid Id { get; set; }
    public int MarkerApplied { get; set; }
    public int BaseApplied { get; set; }
}

/// <summary>Apply for a class, declared ahead of the Apply for an interface, on a projection class that deletes on an event.</summary>
public partial class EdgeClassFirstProjectedDeletingProjection: SingleStreamProjection<EdgeClassFirstProjectedDeleting, Guid>
{
    public EdgeClassFirstProjectedDeletingProjection()
    {
        DeleteEvent<EdgeC>();
    }

    public void Apply(EdgeBase e, EdgeClassFirstProjectedDeleting doc) => doc.BaseApplied++;

    public void Apply(IEdgeMarker e, EdgeClassFirstProjectedDeleting doc) => doc.MarkerApplied++;
}

public static class AggregationEdgeShapes
{
    public static void Configure(StoreOptions options)
    {
        options.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
        options.Events.AddEventType<EdgeA>();
        options.Events.AddEventType<EdgeB>();
        options.Events.AddEventType<EdgeC>();
        options.Events.AddEventType<EdgeBase>();
        options.Events.AddEventType<EdgeDerived>();
        options.Events.AddEventType<EdgeMarked>();
        options.Events.AddEventType<EdgeDerivedMarked>();
        options.Projections.Snapshot<EdgeEndsInline>(SnapshotLifecycle.Inline);
        options.Projections.Snapshot<EdgeEndsSoftly>(SnapshotLifecycle.Inline);
        options.Projections.Add(new EdgeDeletedLiveProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeDeletedInlineProjection(), ProjectionLifecycle.Inline);
        options.Projections.Add(new EdgeEvolvedInlineProjection(), ProjectionLifecycle.Inline);
        options.Projections.Add(new EdgeEvolvedLiveProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeBaseApplyProjectedProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeBaseApplyProjectedEndingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeBaseApplyProjectedDeletingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeBaseCreateProjectedProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeBaseCreateProjectedEndingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeBaseCreateProjectedDeletingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeInterfaceFirstProjectedProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeInterfaceFirstProjectedEndingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeInterfaceFirstProjectedDeletingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeClassFirstProjectedProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeClassFirstProjectedEndingProjection(), ProjectionLifecycle.Live);
        options.Projections.Add(new EdgeClassFirstProjectedDeletingProjection(), ProjectionLifecycle.Live);
    }
}
