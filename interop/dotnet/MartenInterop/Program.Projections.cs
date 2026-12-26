using System.Text.Json.Nodes;
using JasperFx.Events;
using Marten;
using Npgsql;

namespace MartenInterop;

public static partial class Program
{
    private static readonly string[] ProjectionTables =
        ["mt_doc_projshelf", "mt_doc_projtrail", "mt_doc_projearlytrail", "mt_doc_projvisitor", "mt_doc_projconventionalshelf"];

    /// <summary>
    /// Saves of a store whose projections span streams (#50), one session per save, each reported and never thrown.
    /// --in: { "prefix", "saves": [ { "streams": [ { "stream", "start", "events": [ [kind, argument...] ] } ] } ] }.
    /// "stream" is a Guid's text or a key, by the store's stream identity. An event is ["stocked", shelf, count],
    /// ["spread", "shelf shelf", count], ["cleared", shelf], ["moved", journey, "1 2 3"], ["arrived", visitor],
    /// ["greeted", visitor] or ["left", visitor]. The answer has, per save: the requests the save made to the server (IQuerySession.RequestCount),
    /// and afterwards every row of the projections' tables whose id starts with the prefix (id, mt_version, data as
    /// the server prints it); and at the end the events stored, by their type names.
    /// </summary>
    private static async Task<object> ProjectionCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var prefix = request["prefix"]!.GetValue<string>();
        await using var store = OpenStore(o);
        var keyed = store.Options.Events.StreamIdentity == StreamIdentity.AsString;
        var enrichments = ProjShelfProjection.Enrichments;
        var saves = new List<object>();
        foreach (var save in request["saves"]!.AsArray())
        {
            await using var session = store.LightweightSession();
            foreach (var stream in save!["streams"]!.AsArray())
            {
                var name = stream!["stream"]!.GetValue<string>();
                var events = stream["events"]!.AsArray().Select(e => ProjectionEvent(e!.AsArray())).ToArray();
                var start = stream["start"]!.GetValue<bool>();
                if (keyed && start) session.Events.StartStream(name, events);
                else if (keyed) session.Events.Append(name, events);
                else if (start) session.Events.StartStream(Guid.Parse(name), events);
                else session.Events.Append(Guid.Parse(name), events);
            }

            var before = session.RequestCount;
            try
            {
                await session.SaveChangesAsync();
                saves.Add(new { ok = true, requests = session.RequestCount - before, rows = await ProjectionRows(o, prefix) });
            }
            catch (Exception e)
            {
                saves.Add(new { ok = false, error = e.GetType().FullName, sqlState = SqlStateOf(e), message = Short(e.Message), rows = await ProjectionRows(o, prefix) });
            }
        }

        await using var query = store.QuerySession();
        var stored = await query.Events.QueryAllRawEvents().OrderBy(x => x.Sequence).ToListAsync();
        return new
        {
            martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], saves,
            enrichments = ProjShelfProjection.Enrichments - enrichments,
            events = stored.Select(e => e.EventTypeName).ToList()
        };
    }

    private static object ProjectionEvent(JsonArray e)
    {
        var name = e[1]!.GetValue<string>();
        return e[0]!.GetValue<string>() switch
        {
            "stocked" => new ProjStocked(name, e[2]!.GetValue<int>()),
            "spread" => new ProjSpread(name.Split(' '), e[2]!.GetValue<int>()),
            "cleared" => new ProjCleared(name),
            "moved" => new ProjTravelled(name, e[2]!.GetValue<string>().Split(' ').Select(s => new ProjMove(name, int.Parse(s))).ToArray()),
            "arrived" => new ProjArrived(name),
            "greeted" => new ProjGreeted { Visitor = name },
            "left" => new ProjLeft(name),
            var kind => throw new ArgumentException($"No event kind '{kind}'")
        };
    }

    private static async Task<List<object>> ProjectionRows(Dictionary<string, string> o, string prefix)
    {
        var rows = new List<object>();
        await using var conn = new NpgsqlConnection(ConnectionString(o));
        await conn.OpenAsync();
        foreach (var table in ProjectionTables)
        {
            // The schema and the table are the harness's own names, quoted as identifiers; the prefix is a parameter.
            var name = $"{Quote(o["schema"])}.{Quote(table)}";
            await using var exists = new NpgsqlCommand("select to_regclass(@name) is not null", conn);
            exists.Parameters.AddWithValue("name", name);
            if (!(bool)(await exists.ExecuteScalarAsync())!) continue;
            await using var command = new NpgsqlCommand($"select id, mt_version::text, data::text from {name} where starts_with(id, @prefix) order by id", conn);
            command.Parameters.AddWithValue("prefix", prefix);
            await using var reader = await command.ExecuteReaderAsync();
            while (await reader.ReadAsync())
            {
                rows.Add(new { table, id = reader.GetString(0), version = reader.IsDBNull(1) ? null : reader.GetString(1), data = reader.GetString(2) });
            }
        }

        return rows;
    }
}
