using System.Text.Json;
using System.Text.Json.Nodes;
using JasperFx.Events;
using Marten;
using Marten.Services;
using Npgsql;

namespace MartenInterop;

public static partial class Program
{
    /// <summary>
    /// A list of calls in one session (#48), each answered with what it returned and how many commands Marten sent
    /// for it: { "op": "script", "stream", "aggregate": "trip" | "log", "calls": [{ "call", ... }] }. The JVM's
    /// FetchScriptInteropTests runs the same list through its own calls. A call that throws is answered with the
    /// exception's type, and the script goes on.
    ///
    /// The calls: "fetch" ("expected"?, "exclusive"?, "always"?), "batch" (a fetch for writing, "expected"?, and the
    /// latest in one batched query), "many" (the stream and "second", with no other), "append" ("events", on the last
    /// handle; "handle" picks another of "many"), "append-plain", "append-expected" ("expected"), "start", "latest",
    /// "project", "project-for-commit", "write" ("expected"?, "exclusive"?), "forward", "eject", "save", and "other",
    /// which appends "events" in a session of its own, and "session", which disposes the session and goes on in a new
    /// one of the same store.
    /// </summary>
    private static Task<object> ScriptStep(DocumentStore store, bool keyed, string stream, JsonNode step) =>
        (step["aggregate"]!.GetValue<string>(), keyed) switch
        {
            ("trip", false) => Script<InteropTrip>(store, stream, Guid.Parse(stream), step),
            ("log", false) => Script<InteropTripLog>(store, stream, Guid.Parse(stream), step),
            ("trip", true) => Script<InteropKeyedTrip>(store, stream, null, step),
            ("log", true) => Script<InteropKeyedTripLog>(store, stream, null, step),
            var other => throw new ArgumentException($"No aggregate '{other.Item1}' for a script")
        };

    private static async Task<object> Script<T>(DocumentStore store, string key, Guid? id, JsonNode step) where T : class
    {
        var counter = new CountingSessionLogger();
        var session = store.LightweightSession();
        session.Logger = counter;
        var events = session.Events;
        IReadOnlyList<IEventStream<T>> handles = [];
        var answers = new List<object>();

        foreach (var node in step["calls"]!.AsArray())
        {
            var call = node!["call"]!.GetValue<string>();
            var expected = node["expected"]?.GetValue<int>();
            var exclusive = node["exclusive"]?.GetValue<bool>() ?? false;
            var data = TripEvents(node);
            var before = counter.Commands;
            object? handle = null;
            var aggregate = new List<JsonNode?>();
            string? error = null;
            try
            {
                switch (call)
                {
                    case "fetch":
                        handles =
                        [
                            id.HasValue
                                ? exclusive ? await events.FetchForExclusiveWriting<T>(id.Value)
                                : expected.HasValue ? await events.FetchForWriting<T>(id.Value, expected.Value)
                                : await events.FetchForWriting<T>(id.Value)
                                : exclusive ? await events.FetchForExclusiveWriting<T>(key)
                                : expected.HasValue ? await events.FetchForWriting<T>(key, expected.Value)
                                : await events.FetchForWriting<T>(key)
                        ];
                        if (node["always"]?.GetValue<bool>() ?? false) handles[0].AlwaysEnforceConsistency = true;
                        handle = Versions(handles);
                        aggregate.AddRange(handles.Select(x => Shown(x.Aggregate)));
                        break;
                    case "batch":
                        var batch = session.CreateBatchQuery();
                        var writing = id.HasValue
                            ? expected.HasValue ? batch.Events.FetchForWriting<T>(id.Value, expected.Value) : batch.Events.FetchForWriting<T>(id.Value)
                            : expected.HasValue ? batch.Events.FetchForWriting<T>(key, expected.Value) : batch.Events.FetchForWriting<T>(key);
                        var latest = id.HasValue ? batch.Events.FetchLatest<T>(id.Value) : batch.Events.FetchLatest<T>(key);
                        await batch.Execute();
                        handles = [await writing];
                        handle = Versions(handles);
                        aggregate.Add(Shown(handles[0].Aggregate));
                        aggregate.Add(Shown(await latest));
                        break;
                    case "many":
                        var second = node["second"]!.GetValue<string>();
                        handles = id.HasValue
                            ? await events.FetchManyForWriting<T>([id.Value, Guid.Parse(second)])
                            : await events.FetchManyForWriting<T>([key, second]);
                        handle = Versions(handles);
                        aggregate.AddRange(handles.Select(x => Shown(x.Aggregate)));
                        break;
                    case "append":
                        handles[node["handle"]?.GetValue<int>() ?? 0].AppendMany(data);
                        handle = Versions(handles);
                        break;
                    case "append-plain":
                        if (id.HasValue) events.Append(id.Value, data);
                        else events.Append(key, data);
                        break;
                    case "append-expected":
                        if (id.HasValue) events.Append(id.Value, expected!.Value, data);
                        else events.Append(key, expected!.Value, data);
                        break;
                    case "start":
                        if (id.HasValue) events.StartStream<T>(id.Value, data);
                        else events.StartStream<T>(key, data);
                        break;
                    case "latest":
                        aggregate.Add(Shown(id.HasValue ? await events.FetchLatest<T>(id.Value) : await events.FetchLatest<T>(key)));
                        break;
                    case "project":
                        aggregate.Add(Shown(id.HasValue ? await events.ProjectLatest<T>(id.Value) : await events.ProjectLatest<T>(key)));
                        break;
                    case "project-for-commit":
                        aggregate.Add(Shown(id.HasValue ? await events.ProjectLatestForCommit<T>(id.Value) : await events.ProjectLatestForCommit<T>(key)));
                        break;
                    case "write":
                        void Write(IEventStream<T> stream)
                        {
                            handle = Versions([stream]);
                            aggregate.Add(Shown(stream.Aggregate));
                            stream.AppendMany(data);
                        }

                        if (id.HasValue)
                        {
                            if (exclusive) await events.WriteExclusivelyToAggregate<T>(id.Value, Write);
                            else if (expected.HasValue) await events.WriteToAggregate<T>(id.Value, expected.Value, Write);
                            else await events.WriteToAggregate<T>(id.Value, Write);
                        }
                        else if (exclusive) await events.WriteExclusivelyToAggregate<T>(key, Write);
                        else if (expected.HasValue) await events.WriteToAggregate<T>(key, expected.Value, Write);
                        else await events.WriteToAggregate<T>(key, Write);
                        break;
                    case "forward":
                        foreach (var one in handles) one.TryFastForwardVersion();
                        handle = Versions(handles);
                        break;
                    case "eject":
                        session.EjectAllPendingChanges();
                        break;
                    case "save":
                        await session.SaveChangesAsync();
                        break;
                    case "session":
                        await session.DisposeAsync();
                        session = store.LightweightSession();
                        session.Logger = counter;
                        events = session.Events;
                        handles = [];
                        break;
                    case "other":
                        await using (var other = store.LightweightSession())
                        {
                            if (id.HasValue) other.Events.Append(id.Value, data);
                            else other.Events.Append(key, data);
                            await other.SaveChangesAsync();
                        }

                        break;
                    default:
                        throw new ArgumentException($"No call '{call}'");
                }
            }
            catch (Exception e)
            {
                error = e.GetType().Name;
            }

            answers.Add(new { call, versions = handle, aggregates = aggregate, error, commands = counter.Commands - before });
        }

        await session.DisposeAsync();
        return new { op = "script", stream = key, ok = true, answers };
    }

    private static void CacheScriptAggregates(StoreOptions options)
    {
        options.Events.CacheAggregatesForWriting<InteropTrip>();
        options.Events.CacheAggregatesForWriting<InteropTripLog>();
        options.Events.CacheAggregatesForWriting<InteropKeyedTrip>();
        options.Events.CacheAggregatesForWriting<InteropKeyedTripLog>();
    }

    private static long[] Versions<T>(IReadOnlyList<IEventStream<T>> handles) where T : notnull =>
        handles.SelectMany(x => new[] { x.StartingVersion ?? 0, x.CurrentVersion ?? 0 }).ToArray();

    // as it is now: a handle's aggregate can be changed by a later call
    private static JsonNode? Shown<T>(T? aggregate) where T : class =>
        aggregate == null ? null : JsonSerializer.SerializeToNode(aggregate, Report);

    private sealed class CountingSessionLogger: IMartenSessionLogger
    {
        public int Commands { get; private set; }

        public void OnBeforeExecute(NpgsqlCommand command) => Commands++;
        public void OnBeforeExecute(NpgsqlBatch batch) => Commands++;
        public void LogSuccess(NpgsqlCommand command) { }
        public void LogFailure(NpgsqlCommand command, Exception ex) { }
        public void LogSuccess(NpgsqlBatch batch) { }
        public void LogFailure(NpgsqlBatch batch, Exception ex) { }
        public void LogFailure(Exception ex, string message) { }
        public void RecordSavedChanges(IDocumentSession session, IChangeSet commit) { }
    }
}
