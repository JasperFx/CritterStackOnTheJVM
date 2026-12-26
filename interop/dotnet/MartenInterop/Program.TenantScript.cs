using System.Text.Json.Nodes;
using JasperFx.Events;
using Marten;
using Marten.Events;

namespace MartenInterop;

public static partial class Program
{
    /// <summary>
    /// A list of calls over one stream id by sessions of several tenants (#49), each answered with what it returned
    /// and how many commands Marten sent for it: { "op": "tenant-script", "stream", "calls": [{ "call", "tenant"?,
    /// ... }] }. The JVM's TenantScriptInteropTests runs the same list through its own calls. A call that throws is
    /// answered with the exception's type, and the script goes on.
    ///
    /// The script starts in a session of the default tenant. "session" disposes it and goes on in a new one of
    /// "tenant" (none is the default tenant). Every other call that has a "tenant" goes through
    /// <c>session.ForTenant(tenant)</c>; one that has none is the session's own. "other" appends in a session of its
    /// own, of the tenant "as".
    /// </summary>
    private static Task<object> TenantScriptStep(DocumentStore store, bool keyed, string stream, JsonNode step) => keyed
        ? TenantScript<InteropKeyedTrip, InteropKeyedTripLog>(store, stream, null, step)
        : TenantScript<InteropTrip, InteropTripLog>(store, stream, Guid.Parse(stream), step);

    private static async Task<object> TenantScript<T, TLog>(DocumentStore store, string key, Guid? id, JsonNode step)
        where T : class where TLog : class
    {
        // Counted at the store: a session made by ForTenant, and those a save makes for the tenants of its inline
        // projections, give the connection they share the store's own logger again.
        var counter = new CountingSessionLogger();
        ((StoreOptions)store.Options).Logger(new OneCounter(counter));
        var session = store.LightweightSession();
        IEventStream<T>? handle = null;
        var answers = new List<object>();

        foreach (var node in step["calls"]!.AsArray())
        {
            var call = node!["call"]!.GetValue<string>();
            var tenant = node["tenant"]?.GetValue<string>();
            var expected = node["expected"]?.GetValue<int>();
            var data = TripEvents(node);
            var before = counter.Commands;
            var result = new List<JsonNode?>();
            string? error = null;

            void Events(IEnumerable<IEvent> found)
            {
                foreach (var e in found) result.Add(new JsonObject { ["version"] = e.Version, ["tenant"] = e.TenantId, ["type"] = e.EventTypeName });
            }

            void Handle(IEventStream<T> found)
            {
                handle = found;
                result.Add(new JsonObject { ["starting"] = found.StartingVersion ?? 0, ["current"] = found.CurrentVersion ?? 0 });
                result.Add(Shown(found.Aggregate));
            }

            try
            {
                if (call == "session")
                {
                    await session.DisposeAsync();
                    session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                    handle = null;
                    answers.Add(new { call, result, error, commands = 0 });
                    continue;
                }

                var scope = tenant == null ? null : session.ForTenant(tenant);
                var events = scope == null ? session.Events : scope.Events;
                switch (call)
                {
                    case "start":
                        if (id.HasValue) events.StartStream<T>(id.Value, data);
                        else events.StartStream<T>(key, data);
                        break;
                    case "append":
                        if (id.HasValue) events.Append(id.Value, data);
                        else events.Append(key, data);
                        break;
                    case "append-expected":
                        if (id.HasValue) events.Append(id.Value, expected!.Value, data);
                        else events.Append(key, expected!.Value, data);
                        break;
                    case "append-optimistic":
                        if (id.HasValue) await events.AppendOptimistic(id.Value, data);
                        else await events.AppendOptimistic(key, data);
                        break;
                    case "append-exclusive":
                        if (id.HasValue) await events.AppendExclusive(id.Value, data);
                        else await events.AppendExclusive(key, data);
                        break;
                    case "stream":
                        Events(id.HasValue ? await events.FetchStreamAsync(id.Value) : await events.FetchStreamAsync(key));
                        break;
                    case "state":
                        var state = id.HasValue ? await events.FetchStreamStateAsync(id.Value) : await events.FetchStreamStateAsync(key);
                        result.Add(state == null ? null : new JsonObject { ["version"] = state.Version, ["archived"] = state.IsArchived, ["type"] = state.AggregateType?.Name });
                        break;
                    case "query":
                        var found = await ((IReadOnlyEventStore)events).QueryEventsAsync(new EventQuery { StreamId = key, TenantId = node["named"]?.GetValue<string>(), PageSize = 100 }, CancellationToken.None);
                        result.Add(new JsonObject { ["total"] = found.TotalCount });
                        Events(found.Events);
                        break;
                    case "aggregate":
                        result.Add(Shown(id.HasValue ? await events.AggregateStreamAsync<TLog>(id.Value) : await events.AggregateStreamAsync<TLog>(key)));
                        break;
                    case "last-known":
                        result.Add(Shown(id.HasValue ? await events.AggregateStreamToLastKnownAsync<TLog>(id.Value) : await events.AggregateStreamToLastKnownAsync<TLog>(key)));
                        break;
                    case "load":
                        IQuerySession reader = scope == null ? session : (IQuerySession)scope;
                        result.Add(Shown(id.HasValue ? await reader.LoadAsync<T>(id.Value) : await reader.LoadAsync<T>(key)));
                        break;
                    case "fetch":
                        Handle(id.HasValue
                            ? expected.HasValue ? await events.FetchForWriting<T>(id.Value, expected.Value) : await events.FetchForWriting<T>(id.Value)
                            : expected.HasValue ? await events.FetchForWriting<T>(key, expected.Value) : await events.FetchForWriting<T>(key));
                        break;
                    case "fetch-exclusive":
                        Handle(id.HasValue ? await events.FetchForExclusiveWriting<T>(id.Value) : await events.FetchForExclusiveWriting<T>(key));
                        break;
                    case "fetch-log":
                        var log = id.HasValue ? await events.FetchForWriting<TLog>(id.Value) : await events.FetchForWriting<TLog>(key);
                        result.Add(new JsonObject { ["starting"] = log.StartingVersion ?? 0, ["current"] = log.CurrentVersion ?? 0 });
                        result.Add(Shown(log.Aggregate));
                        log.AppendMany(data);
                        break;
                    case "insert-stored": // an insert of a document that is stored, which fails the save behind its appends
                        await using (var reading = store.LightweightSession(tenant!))
                        {
                            var stored = id.HasValue ? await reading.LoadAsync<T>(id.Value) : await reading.LoadAsync<T>(key);
                            ((IDocumentOperations)scope!).Insert(stored!);
                        }
                        break;
                    case "handle":
                        handle!.AppendMany(data);
                        break;
                    case "always":
                        handle!.AlwaysEnforceConsistency = true;
                        break;
                    case "latest":
                        result.Add(Shown(id.HasValue ? await events.FetchLatest<T>(id.Value) : await events.FetchLatest<T>(key)));
                        break;
                    case "latest-log":
                        result.Add(Shown(id.HasValue ? await events.FetchLatest<TLog>(id.Value) : await events.FetchLatest<TLog>(key)));
                        break;
                    case "project":
                        result.Add(Shown(id.HasValue ? await events.ProjectLatest<TLog>(id.Value) : await events.ProjectLatest<TLog>(key)));
                        break;
                    case "project-for-commit":
                        result.Add(Shown(id.HasValue ? await events.ProjectLatestForCommit<T>(id.Value) : await events.ProjectLatestForCommit<T>(key)));
                        break;
                    case "write":
                        if (id.HasValue) await events.WriteToAggregate<T>(id.Value, s => { Handle(s); s.AppendMany(data); });
                        else await events.WriteToAggregate<T>(key, s => { Handle(s); s.AppendMany(data); });
                        break;
                    case "other":
                        await using (var other = node["as"] == null ? store.LightweightSession() : store.LightweightSession(node["as"]!.GetValue<string>()))
                        {
                            if (id.HasValue) other.Events.Append(id.Value, data);
                            else other.Events.Append(key, data);
                            await other.SaveChangesAsync();
                        }

                        break;
                    case "eject":
                        session.EjectAllPendingChanges();
                        break;
                    case "save":
                        await session.SaveChangesAsync();
                        break;
                    default:
                        throw new ArgumentException($"No call '{call}'");
                }
            }
            catch (Exception e)
            {
                error = e.GetType().Name;
            }

            answers.Add(new { call, result, error, commands = counter.Commands - before });
        }

        await session.DisposeAsync();
        return new { op = "tenant-script", stream = key, ok = true, answers };
    }

    /// <summary>One counter for every session of a store.</summary>
    private sealed class OneCounter(CountingSessionLogger counter): IMartenLogger
    {
        public IMartenSessionLogger StartSession(IQuerySession session) => counter;
        public void SchemaChange(string sql) { }
    }
}
