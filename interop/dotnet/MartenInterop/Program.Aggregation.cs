using System.Text.Json;
using System.Text.Json.Nodes;
using JasperFx.Events;
using Marten;
using Npgsql;

namespace MartenInterop;

public static partial class Program
{
    /// <summary>
    /// Aggregations of the shapes "aggregation-edges" and "aggregation-interop…" through Marten (#46), each reported
    /// and never thrown.
    /// --in: { "scenarios": [ { "name", "aggregate", "stream"?, "started"?, "bounds"?, "saves": [ [event kind] ] } ] }.
    /// Each scenario is one stream: a new one, or the one "stream" names (a Guid's text or a key, by the store's
    /// stream identity), which is taken as stored unless "started" is false. One session per element of "saves":
    /// the first starts a stream that is not stored, the others append; no save only reads. An event kind is "a",
    /// "b", "c", "base", "derived", "marked" or "derivedMarked". The answer has, per scenario: for an inline
    /// aggregate the document's row after each save (mt_version, mt_deleted where the table has it, the data), and
    /// at the end AggregateStreamAsync&lt;T&gt;, AggregateStreamToLastKnownAsync&lt;T&gt;, AggregateStreamAsync&lt;T&gt;
    /// up to each version of the stream and the snapshot as loaded by its id. With "bounds": the aggregate from
    /// each version, up to the timestamp of each event (which are in the answer), and the last known aggregate at
    /// each version and each of those timestamps.
    /// </summary>
    private static async Task<object> AggregationCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        var scenarios = new List<object>();
        foreach (var scenario in request["scenarios"]!.AsArray())
        {
            var name = scenario!["name"]!.GetValue<string>();
            var aggregate = scenario["aggregate"]!.GetValue<string>();
            try
            {
                scenarios.Add(aggregate switch
                {
                    "createOnly" => await AggregationScenario<EdgeCreateOnly>(o, store, scenario, null),
                    "baseApply" => await AggregationScenario<EdgeBaseApply>(o, store, scenario, null),
                    "baseCreate" => await AggregationScenario<EdgeBaseCreate>(o, store, scenario, null),
                    "baseAndDerived" => await AggregationScenario<EdgeBaseAndDerived>(o, store, scenario, null),
                    "interfaceFirst" => await AggregationScenario<EdgeInterfaceFirst>(o, store, scenario, null),
                    "classFirst" => await AggregationScenario<EdgeClassFirst>(o, store, scenario, null),
                    "endsLive" => await AggregationScenario<EdgeEndsLive>(o, store, scenario, null),
                    "endsInline" => await AggregationScenario<EdgeEndsInline>(o, store, scenario, "mt_doc_edgeendsinline"),
                    "endsSoftly" => await AggregationScenario<EdgeEndsSoftly>(o, store, scenario, "mt_doc_edgeendssoftly"),
                    "deletedLive" => await AggregationScenario<EdgeDeletedLive>(o, store, scenario, null),
                    "deletedInline" => await AggregationScenario<EdgeDeletedInline>(o, store, scenario, "mt_doc_edgedeletedinline"),
                    "evolvedInline" => await AggregationScenario<EdgeEvolvedInline>(o, store, scenario, "mt_doc_edgeevolvedinline"),
                    "evolvedLive" => await AggregationScenario<EdgeEvolvedLive>(o, store, scenario, null),
                    "baseApplyEnding" => await AggregationScenario<EdgeBaseApplyEnding>(o, store, scenario, null),
                    "baseApplyProjected" => await AggregationScenario<EdgeBaseApplyProjected>(o, store, scenario, null),
                    "baseApplyProjectedEnding" => await AggregationScenario<EdgeBaseApplyProjectedEnding>(o, store, scenario, null),
                    "baseApplyProjectedDeleting" => await AggregationScenario<EdgeBaseApplyProjectedDeleting>(o, store, scenario, null),
                    "baseCreateEnding" => await AggregationScenario<EdgeBaseCreateEnding>(o, store, scenario, null),
                    "baseCreateProjected" => await AggregationScenario<EdgeBaseCreateProjected>(o, store, scenario, null),
                    "baseCreateProjectedEnding" => await AggregationScenario<EdgeBaseCreateProjectedEnding>(o, store, scenario, null),
                    "baseCreateProjectedDeleting" => await AggregationScenario<EdgeBaseCreateProjectedDeleting>(o, store, scenario, null),
                    "interfaceFirstEnding" => await AggregationScenario<EdgeInterfaceFirstEnding>(o, store, scenario, null),
                    "interfaceFirstProjected" => await AggregationScenario<EdgeInterfaceFirstProjected>(o, store, scenario, null),
                    "interfaceFirstProjectedEnding" => await AggregationScenario<EdgeInterfaceFirstProjectedEnding>(o, store, scenario, null),
                    "interfaceFirstProjectedDeleting" => await AggregationScenario<EdgeInterfaceFirstProjectedDeleting>(o, store, scenario, null),
                    "classFirstEnding" => await AggregationScenario<EdgeClassFirstEnding>(o, store, scenario, null),
                    "classFirstProjected" => await AggregationScenario<EdgeClassFirstProjected>(o, store, scenario, null),
                    "classFirstProjectedEnding" => await AggregationScenario<EdgeClassFirstProjectedEnding>(o, store, scenario, null),
                    "classFirstProjectedDeleting" => await AggregationScenario<EdgeClassFirstProjectedDeleting>(o, store, scenario, null),
                    "typedInline" => await AggregationScenario<EdgeTypedInline>(o, store, scenario, "mt_doc_edgetypedinline", s => new EdgeTypedId(Guid.Parse(s))),
                    "keyedLive" => await AggregationScenario<EdgeKeyedLive>(o, store, scenario, null),
                    "keyedInline" => await AggregationScenario<EdgeKeyedInline>(o, store, scenario, "mt_doc_edgekeyedinline"),
                    "keyedTypedInline" => await AggregationScenario<EdgeKeyedTypedInline>(o, store, scenario, "mt_doc_edgekeyedtypedinline", s => new EdgeKeyedTypedId(s)),
                    _ => throw new ArgumentException($"No aggregate '{aggregate}'")
                });
            }
            catch (Exception e)
            {
                scenarios.Add(new { name, aggregate, ok = false, error = e.GetType().FullName, message = Short(e.Message) });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], scenarios };
    }

    private static string Short(string message) => message.Length > 400 ? message[..400] : message;

    private static object EdgeEvent(string kind) => kind switch
    {
        "a" => new EdgeA(),
        "b" => new EdgeB(),
        "c" => new EdgeC(),
        "base" => new EdgeBase(),
        "derived" => new EdgeDerived(),
        "marked" => new EdgeMarked(),
        "derivedMarked" => new EdgeDerivedMarked(),
        _ => throw new ArgumentException($"No event kind '{kind}'")
    };

    private static async Task<object> AggregationScenario<T>(Dictionary<string, string> o, DocumentStore store, JsonNode scenario, string? table,
        Func<string, object>? idOf = null)
        where T : class
    {
        var name = scenario["name"]!.GetValue<string>();
        var keyed = store.Options.Events.StreamIdentity == StreamIdentity.AsString;
        var given = scenario["stream"]?.GetValue<string>();
        var stream = given ?? Guid.NewGuid().ToString();
        var started = scenario["started"]?.GetValue<bool>() ?? given != null;
        var rows = new List<object?>();
        var saves = new List<object>();

        foreach (var save in scenario["saves"]!.AsArray())
        {
            var events = save!.AsArray().Select(k => EdgeEvent(k!.GetValue<string>())).ToArray();
            try
            {
                await using var session = store.LightweightSession();
                if (started)
                {
                    if (keyed) session.Events.Append(stream, events);
                    else session.Events.Append(Guid.Parse(stream), events);
                }
                else if (keyed) session.Events.StartStream<T>(stream, events);
                else session.Events.StartStream<T>(Guid.Parse(stream), events);

                await session.SaveChangesAsync();
                started = true;
                saves.Add(new { ok = true });
            }
            catch (Exception e)
            {
                saves.Add(new { ok = false, error = e.GetType().FullName, sqlState = SqlStateOf(e), message = Short(e.Message) });
            }

            rows.Add(table == null ? null : await AggregateRow(o, table, keyed ? stream : Guid.Parse(stream)));
        }

        await using var query = store.QuerySession();
        var state = keyed ? await query.Events.FetchStreamStateAsync(stream) : await query.Events.FetchStreamStateAsync(Guid.Parse(stream));
        var version = state?.Version ?? 0;

        Task<T?> aggregate(long upTo = 0, DateTimeOffset? timestamp = null, long fromVersion = 0) => keyed
            ? query.Events.AggregateStreamAsync<T>(stream, upTo, timestamp, null, fromVersion)
            : query.Events.AggregateStreamAsync<T>(Guid.Parse(stream), upTo, timestamp, null, fromVersion);

        Task<T?> toLastKnown(long upTo = 0, DateTimeOffset? timestamp = null) => keyed
            ? query.Events.AggregateStreamToLastKnownAsync<T>(stream, upTo, timestamp)
            : query.Events.AggregateStreamToLastKnownAsync<T>(Guid.Parse(stream), upTo, timestamp);

        var live = await Attempt(() => aggregate());
        var lastKnown = await Attempt(() => toLastKnown());
        var atVersions = new List<object>();
        for (var v = 1L; v <= version; v++)
        {
            var upTo = v;
            atVersions.Add(await Attempt(() => aggregate(upTo)));
        }

        // With "bounds": the other bounds too, the timestamps being those of the stream's own events.
        List<object>? fromVersions = null, atTimestamps = null, lastKnownAtVersions = null, lastKnownAtTimestamps = null;
        List<string>? timestamps = null;
        if (scenario["bounds"]?.GetValue<bool>() == true)
        {
            var events = keyed ? await query.Events.FetchStreamAsync(stream) : await query.Events.FetchStreamAsync(Guid.Parse(stream));
            timestamps = events.Select(e => e.Timestamp.ToUniversalTime().ToString("O")).ToList();
            fromVersions = new List<object>();
            lastKnownAtVersions = new List<object>();
            for (var v = 1L; v <= version; v++)
            {
                var at = v;
                fromVersions.Add(await Attempt(() => aggregate(fromVersion: at)));
                lastKnownAtVersions.Add(await Attempt(() => toLastKnown(at)));
            }

            atTimestamps = new List<object>();
            lastKnownAtTimestamps = new List<object>();
            foreach (var e in events)
            {
                var at = e.Timestamp;
                atTimestamps.Add(await Attempt(() => aggregate(timestamp: at)));
                lastKnownAtTimestamps.Add(await Attempt(() => toLastKnown(timestamp: at)));
            }
        }

        var id = idOf?.Invoke(stream) ?? (keyed ? stream : Guid.Parse(stream));
        object? loaded = table == null ? null : await Attempt(() => query.LoadAsync<T>(id));

        return new
        {
            name, aggregate = scenario["aggregate"]!.GetValue<string>(), ok = true, stream, version, saves, rows, live, lastKnown, atVersions,
            timestamps, fromVersions, atTimestamps, lastKnownAtVersions, lastKnownAtTimestamps, loaded
        };
    }

    private static async Task<object> Attempt<T>(Func<Task<T?>> read) where T : class
    {
        try
        {
            var value = await read();
            return new { ok = true, value = value == null ? null : JsonSerializer.SerializeToNode(value, value.GetType(), Report) };
        }
        catch (Exception e)
        {
            return new { ok = false, error = e.GetType().FullName, message = Short(e.Message) };
        }
    }

    /// <summary>The snapshot's row as it is stored: null when there is none.</summary>
    private static async Task<object?> AggregateRow(Dictionary<string, string> o, string table, object id)
    {
        await using var conn = new NpgsqlConnection(ConnectionString(o));
        await conn.OpenAsync();
        // The schema and the table are the harness's own names, quoted as identifiers; the id is a parameter.
        var deletedColumn = table == "mt_doc_edgeendssoftly" ? "mt_deleted" : "false";
        await using var command = new NpgsqlCommand(
            $"select mt_version, {deletedColumn}, data::text from {Quote(o["schema"])}.{Quote(table)} where id = @id", conn);
        command.Parameters.AddWithValue("id", id);
        await using var reader = await command.ExecuteReaderAsync();
        if (!await reader.ReadAsync()) return null;
        return new
        {
            mtVersion = reader.IsDBNull(0) ? (long?)null : Convert.ToInt64(reader.GetValue(0)),
            deleted = reader.GetBoolean(1),
            data = JsonNode.Parse(reader.GetString(2))
        };
    }
}
