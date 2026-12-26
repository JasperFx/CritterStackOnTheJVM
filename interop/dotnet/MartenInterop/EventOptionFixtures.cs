using JasperFx.Events;
using JasperFx.Events.Projections;
using JasperFx.MultiTenancy;
using Marten;
using Marten.Events;

namespace MartenInterop;

// Event metadata, event type names and the indexes on the event tables (#43). The JVM side mirrors each type under
// the same simple name, nested ones under the same outer class
// (interop/src/test/kotlin/.../EventOptionFixtures.kt).

/// <summary>Two events nested in a class: the smarter naming style names them after it.</summary>
public static class CargoEvents
{
    public record Loaded(int Crates);

    public record Unloaded(int Crates);
}

/// <summary>Mapped to a name of its own in the mapped shape.</summary>
public record CargoWeighed(int Kilograms);

/// <summary>Mapped to its classic name with a suffix.</summary>
public record CargoSealed(string Seal);

/// <summary>Mapped to a name given with a suffix.</summary>
public record CargoInspected(bool Passed);

/// <summary>Mapped to its classic name with a schema version.</summary>
public record CargoCleared(string Port);

/// <summary>Mapped to a name given with a schema version.</summary>
public record CargoReleased(string To);

public static class EventOptionShapes
{
    /// <summary>An index no store defines, made by the harness on mt_events.</summary>
    public const string OutsideIndex = "idx_mt_events_outside_headers";

    /// <summary>
    /// The shapes of this file. The metadata shapes are one for each of the sixteen combinations of the four
    /// settings, for each stream identity: bit 1 is the correlation id, 2 the causation id, 4 the headers and 8 the
    /// user name.
    /// </summary>
    public static IEnumerable<Shape> All()
    {
        foreach (var keyed in new[] { false, true })
        {
            for (var bits = 0; bits < 16; bits++)
            {
                var (k, b) = (keyed, bits);
                yield return new Shape($"event-metadata-{(keyed ? "string" : "guid")}-{bits}",
                    $"{(keyed ? "String-keyed" : "Guid")} streams with the events of EventSliceFixtures.cs and the event metadata of the bits {bits} (1 correlation id, 2 causation id, 4 headers, 8 user name).",
                    o => ConfigureMetadata(o, k, b));
            }
        }

        // #43, the Quick append mode and the exclusive lock on concurrent appends, for both stream identities
        foreach (var keyed in new[] { false, true })
        {
            var k = keyed;
            var identity = keyed ? "string" : "guid";
            yield return new Shape($"event-quick-{identity}",
                $"{(keyed ? "String-keyed" : "Guid")} streams with the events of EventSliceFixtures.cs and Events.AppendMode = Quick.", o =>
                {
                    ConfigureMetadata(o, k, 0);
                    o.Events.AppendMode = EventAppendMode.Quick;
                });
            yield return new Shape($"event-quick-metadata-{identity}",
                $"{(keyed ? "String-keyed" : "Guid")} streams with Events.AppendMode = Quick and all four metadata settings.", o =>
                {
                    ConfigureMetadata(o, k, 15);
                    o.Events.AppendMode = EventAppendMode.Quick;
                });
            yield return new Shape($"event-exclusive-lock-{identity}",
                $"{(keyed ? "String-keyed" : "Guid")} streams with Events.UseExclusiveLockOnConcurrentAppends, under the default append mode.", o =>
                {
                    ConfigureMetadata(o, k, 0);
                    o.Events.UseExclusiveLockOnConcurrentAppends = true;
                });
            // #44, the reads under conjoined tenancy
            yield return new Shape($"event-conjoined-{identity}",
                $"{(keyed ? "String-keyed" : "Guid")} streams with the events of EventSliceFixtures.cs and Events.TenancyStyle = Conjoined.", o =>
                {
                    ConfigureMetadata(o, k, 0);
                    o.Events.TenancyStyle = TenancyStyle.Conjoined;
                });
            // #49, conjoined events with inline snapshots of both runtimes, under both append modes
            foreach (var mode in new[] { EventAppendMode.QuickWithServerTimestamps, EventAppendMode.Quick })
            {
                var m = mode;
                yield return new Shape($"event-tenants-{(mode == EventAppendMode.Quick ? "quick-" : "")}{identity}",
                    $"{(keyed ? "String-keyed" : "Guid")} streams of several tenants with an inline snapshot, Events.TenancyStyle = Conjoined and Events.AppendMode = {mode}.", o =>
                    {
                        ConfigureMetadata(o, k, 0);
                        o.Events.TenancyStyle = TenancyStyle.Conjoined;
                        o.Events.AppendMode = m;
                        if (k) o.Projections.Snapshot<InteropKeyedTrip>(SnapshotLifecycle.Inline).MultiTenanted();
                        else o.Projections.Snapshot<InteropTrip>(SnapshotLifecycle.Inline).MultiTenanted();
                    });
            }
            yield return new Shape($"event-quick-exclusive-lock-{identity}",
                $"{(keyed ? "String-keyed" : "Guid")} streams with Events.AppendMode = Quick and Events.UseExclusiveLockOnConcurrentAppends.", o =>
                {
                    ConfigureMetadata(o, k, 0);
                    o.Events.AppendMode = EventAppendMode.Quick;
                    o.Events.UseExclusiveLockOnConcurrentAppends = true;
                });
        }

        yield return new Shape("event-slice-live-indexes",
            "The events of EventSliceFixtures.cs with Events.EnableUniqueIndexOnEventId and Events.EnableEventTypeIndex.", o =>
            {
                EventSliceShapes.ConfigureLive(o);
                o.Events.EnableUniqueIndexOnEventId = true;
                o.Events.EnableEventTypeIndex = true;
            });
        yield return new Shape("event-ignored-index",
            $"The events of EventSliceFixtures.cs with Events.IgnoreIndex(\"{OutsideIndex}\").", o =>
            {
                EventSliceShapes.ConfigureLive(o);
                o.Events.IgnoreIndex(OutsideIndex);
            });

        yield return new Shape("event-names-mapped",
            "The classic naming style, with the cargo events mapped: a name given, a suffix and a schema version, each over the type's own name and over a name given.",
            o =>
            {
                Cargo(o);
                o.Events.MapEventType<CargoWeighed>("cargo_on_scale");
                o.Events.MapEventTypeWithNameSuffix<CargoSealed>("legacy");
                o.Events.MapEventTypeWithNameSuffix<CargoInspected>("inspection", "eu");
                o.Events.MapEventTypeWithSchemaVersion<CargoCleared>(2);
                o.Events.MapEventTypeWithSchemaVersion<CargoReleased>("release", 3);
            });
        yield return new Shape("event-names-smarter",
            "Events.EventNamingStyle = SmarterTypeName, with the cargo events, one of them added before the style is set.", o =>
            {
                // Marten names a type where it is added: this one keeps its classic name
                o.Events.AddEventType<CargoEvents.Unloaded>();
                o.Events.EventNamingStyle = EventNamingStyle.SmarterTypeName;
                Cargo(o);
            });
        yield return new Shape("event-names-full", "Events.EventNamingStyle = FullTypeName, with the cargo events.", o =>
        {
            o.Events.EventNamingStyle = EventNamingStyle.FullTypeName;
            Cargo(o);
        });
    }

    private static void ConfigureMetadata(StoreOptions options, bool keyed, int bits)
    {
        EventSliceShapes.ConfigureLive(options);
        if (keyed) options.Events.StreamIdentity = StreamIdentity.AsString;
        options.Events.MetadataConfig.CorrelationIdEnabled = (bits & 1) != 0;
        options.Events.MetadataConfig.CausationIdEnabled = (bits & 2) != 0;
        options.Events.MetadataConfig.HeadersEnabled = (bits & 4) != 0;
        options.Events.MetadataConfig.UserNameEnabled = (bits & 8) != 0;
    }

    /// <summary>The trip events and the cargo events, registered after the naming style is set.</summary>
    private static void Cargo(StoreOptions options)
    {
        EventSliceShapes.ConfigureLive(options);
        options.Events.AddEventType<CargoEvents.Loaded>();
        options.Events.AddEventType<CargoEvents.Unloaded>();
        options.Events.AddEventType<CargoWeighed>();
        options.Events.AddEventType<CargoSealed>();
        options.Events.AddEventType<CargoInspected>();
        options.Events.AddEventType<CargoCleared>();
        options.Events.AddEventType<CargoReleased>();
    }
}
