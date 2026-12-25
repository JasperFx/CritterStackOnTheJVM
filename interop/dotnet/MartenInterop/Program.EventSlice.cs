using System.Diagnostics;
using System.Text.Json;
using System.Text.Json.Nodes;
using JasperFx;
using JasperFx.Events;
using Marten;
using Marten.Events;
using Npgsql;

namespace MartenInterop;

public static partial class Program
{
    /// <summary>
    /// The event calls of the first event slice (#8) through Marten, one session per step, each reported and never
    /// thrown. --in: { "steps": [ step ] }, where a step is one of
    ///   { "op": "start", "stream", "aggregate": "trip" | "total" | "meter" | "flag" | "log" | "none", "events": [event] }
    ///   { "op": "append", "stream", "events": [event] }
    ///   { "op": "fetch", "stream", "aggregate", "expected"?, "exclusive"?, "fetched"?, "waitForVersion"?, "holdMs"?, "events": [event] }
    ///   { "op": "append-then-fail", "stream", "events": [event] }
    ///   { "op": "read", "stream", "snapshots": ["trip", ...] }
    /// and an event is { "kind": "started" | "leg" | "ended" | "refunded", "rider"?, "seats"?, "km"?, "paid"? };
    /// "refunded" is an event type no shape registers and the JVM has no class for. An "append-then-fail" appends
    /// and, in the same session, inserts a document whose id is stored, so the save fails behind its append
    /// (the Guid shape with the inline snapshots only: the document is an InteropTripFlag). A stream is a Guid
    /// or a key, by the shape's stream identity. A fetch with "waitForVersion" holds its handle until another writer
    /// has moved the stream to that version, and then appends and saves; "fetched" names a stream the step starts once it
    /// holds its handle, which is how the other writer knows that the fetch is behind it; "holdMs" keeps the handle that
    /// long before the step appends and saves. The request's own "tombstones": "unawaited" ends the process as
    /// an application would, with no wait for the tombstones of its failed saves.
    /// </summary>
    private static async Task<object> EventCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var unawaited = request["tombstones"]?.GetValue<string>() == "unawaited";
        var stepsDone = false;
        if (unawaited)
        {
            // What a lost tombstone write ends with: Marten logs it to a logger this console cannot give it, so
            // every exception thrown in the process is written to the call's log, with where the call was.
            AppDomain.CurrentDomain.FirstChanceException += (_, thrown) =>
            {
                try
                {
                    var message = thrown.Exception.Message.ReplaceLineEndings(" ");
                    Console.Error.WriteLine(
                        $"thrown {(stepsDone ? "after" : "during")} the steps: {thrown.Exception.GetType().FullName}: {(message.Length > 200 ? message[..200] : message)}");
                }
                catch
                {
                    // a log line is not worth a failure
                }
            };
        }

        await using var store = OpenStore(o);
        var keyed = store.Options.Events.StreamIdentity == StreamIdentity.AsString;

        var steps = new List<object>();
        foreach (var step in request["steps"]!.AsArray())
        {
            var op = step!["op"]!.GetValue<string>();
            var stream = step["stream"]!.GetValue<string>();
            try
            {
                steps.Add(op switch
                {
                    "start" => await StartStep(store, keyed, stream, step),
                    "append" => await AppendStep(store, keyed, stream, step),
                    "append-then-fail" => await AppendThenFailStep(store, stream, step),
                    "fetch" => await FetchStep(store, keyed, stream, step),
                    "read" => await ReadStep(store, keyed, stream, step),
                    _ => throw new ArgumentException($"Unknown event step '{op}'")
                });
            }
            catch (Exception e)
            {
                steps.Add(new
                {
                    op,
                    stream,
                    ok = false,
                    error = e.GetType().FullName,
                    sqlState = SqlStateOf(e),
                    message = e.Message.Length > 400 ? e.Message[..400] : e.Message
                });
            }
        }

        // Marten 10.7.0 writes a failed save's tombstones off that save's path (marten#5688), and
        // DocumentStore.DisposeAsync disposes the store's data source before the event graph waits for those
        // writes. A process that ends right after a failed save can so end without them. The wait is made here,
        // ahead of the disposal, unless the request asks for what Marten does left to itself.
        var tombstonesAwaited = !unawaited && await PendingTombstones(store);
        stepsDone = true;

        return new
        {
            martenVersion = MartenVersion,
            shape = o["shape"],
            schema = o["schema"],
            tombstonesAwaited,
            appendMode = store.Options.Events.AppendMode.ToString(),
            steps
        };
    }

    private static object[] TripEvents(JsonNode step) =>
        (step["events"]?.AsArray() ?? []).Select(n => (object)(n!["kind"]!.GetValue<string>() switch
        {
            "started" => new TripStarted(n["rider"]?.GetValue<string>() ?? "ann", n["seats"]?.GetValue<int>() ?? 1),
            "leg" => new TripLeg(n["km"]?.GetValue<int>() ?? 1),
            "ended" => new TripEnded(n["paid"]?.GetValue<bool>() ?? true),
            "refunded" => new TripRefunded(n["km"]?.GetValue<int>() ?? 1),
            var other => throw new ArgumentException($"Unknown event kind '{other}'")
        })).ToArray();

    private static Type? TripAggregate(string name, bool keyed) => (name, keyed) switch
    {
        ("none", _) => null,
        ("trip", false) => typeof(InteropTrip),
        ("total", false) => typeof(InteropTripTotal),
        ("meter", false) => typeof(InteropTripMeter),
        ("flag", false) => typeof(InteropTripFlag),
        ("log", false) => typeof(InteropTripLog),
        ("trip", true) => typeof(InteropKeyedTrip),
        ("total", true) => typeof(InteropKeyedTripTotal),
        ("log", true) => typeof(InteropKeyedTripLog),
        _ => throw new ArgumentException($"No aggregate '{name}' for a {(keyed ? "string-keyed" : "Guid-keyed")} store")
    };

    private static object[] Stamped(IEnumerable<IEvent> events) => events.Select(e => (object)new
    {
        id = e.Id,
        version = e.Version,
        sequence = e.Sequence,
        eventTypeName = e.EventTypeName,
        dotNetTypeName = e.DotNetTypeName,
        timestamp = e.Timestamp,
        tenantId = e.TenantId
    }).ToArray();

    private static async Task<object> StartStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        var aggregate = TripAggregate(step["aggregate"]?.GetValue<string>() ?? "none", keyed);
        var events = TripEvents(step);
        await using var session = store.LightweightSession();
        StreamAction action;
        if (keyed) action = aggregate == null ? session.Events.StartStream(stream, events) : session.Events.StartStream(aggregate, stream, events);
        else action = aggregate == null ? session.Events.StartStream(Guid.Parse(stream), events) : session.Events.StartStream(aggregate, Guid.Parse(stream), events);
        await session.SaveChangesAsync();
        return new { op = "start", stream, ok = true, events = Stamped(action.Events) };
    }

    private static async Task<object> AppendStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        var events = TripEvents(step);
        await using var session = store.LightweightSession();
        var action = keyed ? session.Events.Append(stream, events) : session.Events.Append(Guid.Parse(stream), events);
        await session.SaveChangesAsync();
        return new { op = "append", stream, ok = true, events = Stamped(action.Events) };
    }

    /// <summary>
    /// What Marten does with an inline snapshot type before any event was appended, in a schema it creates as it
    /// goes: the schema is dropped, a store with AutoCreate.All loads a snapshot by id and then stores one, and the
    /// answer says after each which of the snapshot's table and <c>mt_streams</c> exist, and how the save ended.
    /// </summary>
    private static async Task<object> SnapshotBeforeEvents(Dictionary<string, string> o)
    {
        var schema = o["schema"];
        await using (var conn = new NpgsqlConnection(ConnectionString(o)))
        {
            await conn.OpenAsync();
            // The schema name is the harness's own (interop_*), quoted as an identifier.
            await using var drop = new NpgsqlCommand($"drop schema if exists {Quote(schema)} cascade", conn);
            await drop.ExecuteNonQueryAsync();
        }

        async Task<string[]> Tables()
        {
            await using var conn = new NpgsqlConnection(ConnectionString(o));
            await conn.OpenAsync();
            await using var command = new NpgsqlCommand(
                "select table_name from information_schema.tables where table_schema = @schema and table_name in ('mt_streams', 'mt_events', 'mt_doc_interoptrip') order by table_name", conn);
            command.Parameters.AddWithValue("schema", schema);
            var names = new List<string>();
            await using var reader = await command.ExecuteReaderAsync();
            while (await reader.ReadAsync()) names.Add(reader.GetString(0));
            return names.ToArray();
        }

        static object Failure(Exception e) => new
        {
            ok = false,
            error = e.GetType().FullName,
            sqlState = SqlStateOf(e),
            message = e.Message.Length > 400 ? e.Message[..400] : e.Message
        };

        await using var store = OpenStore(o, AutoCreate.All);
        var id = Guid.NewGuid();

        object load;
        try
        {
            await using var session = store.QuerySession();
            var found = await session.LoadAsync<InteropTrip>(id);
            load = new { ok = true, found = found != null };
        }
        catch (Exception e)
        {
            load = Failure(e);
        }

        var afterLoad = await Tables();

        object save;
        try
        {
            await using var session = store.LightweightSession();
            session.Store(new InteropTrip { Id = id, Rider = "ann" });
            await session.SaveChangesAsync();
            save = new { ok = true };
        }
        catch (Exception e)
        {
            save = Failure(e);
        }

        var afterStore = await Tables();
        long? revision = null;
        if (afterStore.Contains("mt_doc_interoptrip"))
        {
            await using var conn = new NpgsqlConnection(ConnectionString(o));
            await conn.OpenAsync();
            await using var command = new NpgsqlCommand($"select mt_version from {Quote(schema)}.mt_doc_interoptrip where id = @id", conn);
            command.Parameters.AddWithValue("id", id);
            revision = await command.ExecuteScalarAsync() is { } value and not DBNull ? Convert.ToInt64(value) : null;
        }

        return new
        {
            martenVersion = MartenVersion,
            shape = o["shape"],
            schema,
            autoCreate = "All",
            load,
            tablesAfterLoad = afterLoad,
            save,
            tablesAfterStore = afterStore,
            revision
        };
    }

    /// <summary>
    /// Waits for the first attempt of every tombstone write the store has queued: Marten's own
    /// <c>EventGraph.WaitForPendingTombstonesAsync</c>, which is internal ("for tests, and for store disposal").
    /// False when this Marten has no such method.
    /// </summary>
    private static async Task<bool> PendingTombstones(DocumentStore store)
    {
        var wait = store.Events.GetType().GetMethod("WaitForPendingTombstonesAsync",
            System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
        if (wait?.Invoke(store.Events, null) is not Task pending) return false;
        await pending;
        return true;
    }

    /// <summary>
    /// A save whose append is followed, in the same batch, by an operation that fails: an insert of a document whose
    /// id is stored. The step reports the events as the session holds them after the failure, with the sequences
    /// Marten copied onto them from the function's answer.
    /// </summary>
    private static async Task<object> AppendThenFailStep(DocumentStore store, string stream, JsonNode step)
    {
        var taken = Guid.NewGuid();
        await using (var first = store.LightweightSession())
        {
            first.Store(new InteropTripFlag { Id = taken });
            await first.SaveChangesAsync();
        }

        var events = TripEvents(step);
        await using var session = store.LightweightSession();
        var action = session.Events.Append(Guid.Parse(stream), events);
        session.Insert(new InteropTripFlag { Id = taken });
        try
        {
            await session.SaveChangesAsync();
        }
        catch (Exception e)
        {
            return new
            {
                op = "append-then-fail",
                stream,
                ok = false,
                error = e.GetType().FullName,
                sqlState = SqlStateOf(e),
                message = e.Message.Length > 400 ? e.Message[..400] : e.Message,
                events = Stamped(action.Events)
            };
        }

        return new { op = "append-then-fail", stream, ok = true, events = Stamped(action.Events) };
    }

    private static Task<object> FetchStep(DocumentStore store, bool keyed, string stream, JsonNode step) =>
        (step["aggregate"]!.GetValue<string>(), keyed) switch
        {
            ("trip", false) => Fetch<InteropTrip>(store, keyed, stream, step),
            ("total", false) => Fetch<InteropTripTotal>(store, keyed, stream, step),
            ("meter", false) => Fetch<InteropTripMeter>(store, keyed, stream, step),
            ("flag", false) => Fetch<InteropTripFlag>(store, keyed, stream, step),
            ("log", false) => Fetch<InteropTripLog>(store, keyed, stream, step),
            ("trip", true) => Fetch<InteropKeyedTrip>(store, keyed, stream, step),
            ("total", true) => Fetch<InteropKeyedTripTotal>(store, keyed, stream, step),
            ("log", true) => Fetch<InteropKeyedTripLog>(store, keyed, stream, step),
            var other => throw new ArgumentException($"No aggregate '{other.Item1}' to fetch for writing")
        };

    private static async Task<object> Fetch<T>(DocumentStore store, bool keyed, string stream, JsonNode step) where T : class
    {
        var expected = step["expected"]?.GetValue<long>();
        var exclusive = step["exclusive"]?.GetValue<bool>() ?? false;
        await using var session = store.LightweightSession();

        IEventStream<T> handle;
        if (keyed)
        {
            handle = exclusive ? await session.Events.FetchForExclusiveWriting<T>(stream)
                : expected.HasValue ? await session.Events.FetchForWriting<T>(stream, expected.Value)
                : await session.Events.FetchForWriting<T>(stream);
        }
        else
        {
            var id = Guid.Parse(stream);
            handle = exclusive ? await session.Events.FetchForExclusiveWriting<T>(id)
                : expected.HasValue ? await session.Events.FetchForWriting<T>(id, expected.Value)
                : await session.Events.FetchForWriting<T>(id);
        }

        var startingVersion = handle.StartingVersion;
        var aggregate = handle.Aggregate == null ? null : JsonSerializer.SerializeToNode(handle.Aggregate, Report);

        var fetched = step["fetched"]?.GetValue<string>();
        if (fetched != null)
        {
            // The signal: a stream of its own, started in a session of its own, once this handle is held.
            await using var signal = store.LightweightSession();
            if (keyed) signal.Events.StartStream(fetched, new TripLeg(0));
            else signal.Events.StartStream(Guid.Parse(fetched), new TripLeg(0));
            await signal.SaveChangesAsync();
        }

        var waitFor = step["waitForVersion"]?.GetValue<long>();
        if (waitFor.HasValue)
        {
            // Another writer moves the stream while this handle is held: the save below then loses.
            var clock = Stopwatch.StartNew();
            while (true)
            {
                await using var other = store.QuerySession();
                var state = keyed ? await other.Events.FetchStreamStateAsync(stream) : await other.Events.FetchStreamStateAsync(Guid.Parse(stream));
                if (state != null && state.Version >= waitFor.Value) break;
                if (clock.Elapsed > TimeSpan.FromSeconds(30)) throw new TimeoutException($"The stream never reached version {waitFor.Value}");
                await Task.Delay(50);
            }
        }

        var hold = step["holdMs"]?.GetValue<int>();
        if (hold.HasValue) await Task.Delay(hold.Value);

        var events = TripEvents(step);
        if (events.Length > 0) handle.AppendMany(events);
        var currentVersion = handle.CurrentVersion;
        await session.SaveChangesAsync();
        return new { op = "fetch", stream, ok = true, startingVersion, currentVersion, aggregate, events = Stamped(handle.Events) };
    }

    private static async Task<object> ReadStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        await using var session = store.QuerySession();
        var state = keyed ? await session.Events.FetchStreamStateAsync(stream) : await session.Events.FetchStreamStateAsync(Guid.Parse(stream));
        var events = keyed ? await session.Events.FetchStreamAsync(stream) : await session.Events.FetchStreamAsync(Guid.Parse(stream));
        object? log = keyed
            ? await session.Events.AggregateStreamAsync<InteropKeyedTripLog>(stream)
            : await session.Events.AggregateStreamAsync<InteropTripLog>(Guid.Parse(stream));

        var snapshots = new Dictionary<string, object?>();
        foreach (var node in step["snapshots"]?.AsArray() ?? [])
        {
            var name = node!.GetValue<string>();
            try
            {
                snapshots[name] = (name, keyed) switch
                {
                    ("trip", false) => await Snapshot<InteropTrip>(session, Guid.Parse(stream)),
                    ("total", false) => await Snapshot<InteropTripTotal>(session, Guid.Parse(stream)),
                    ("meter", false) => await Snapshot<InteropTripMeter>(session, Guid.Parse(stream)),
                    ("flag", false) => await Snapshot<InteropTripFlag>(session, Guid.Parse(stream)),
                    ("trip", true) => await Snapshot<InteropKeyedTrip>(session, stream),
                    ("total", true) => await Snapshot<InteropKeyedTripTotal>(session, stream),
                    _ => throw new ArgumentException($"No snapshot '{name}'")
                };
            }
            catch (Exception e)
            {
                snapshots[name] = new { error = e.GetType().FullName, message = e.Message.Length > 400 ? e.Message[..400] : e.Message };
            }
        }

        return new
        {
            op = "read",
            stream,
            ok = true,
            version = state?.Version,
            aggregateType = state?.AggregateType?.Name,
            events = events.Select(e => new
            {
                id = e.Id,
                version = e.Version,
                sequence = e.Sequence,
                eventTypeName = e.EventTypeName,
                dotNetTypeName = e.DotNetTypeName,
                clrType = e.EventType.FullName,
                timestamp = e.Timestamp,
                tenantId = e.TenantId,
                data = JsonSerializer.SerializeToNode(e.Data, e.Data.GetType(), Report)
            }).ToArray(),
            log,
            snapshots
        };
    }

    private static async Task<object> Snapshot<T>(IQuerySession session, object id) where T : class
    {
        var document = id is Guid guid ? await session.LoadAsync<T>(guid) : await session.LoadAsync<T>((string)id);
        var metadata = document == null ? null : await session.MetadataForAsync(document);
        return new { found = document != null, document, revision = metadata?.CurrentRevision };
    }
}
