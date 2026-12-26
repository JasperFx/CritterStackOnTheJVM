using System.Text.Json;
using System.Text.Json.Nodes;
using JasperFx.Events;

namespace MartenInterop;

public static partial class Program
{
    private static readonly JsonSerializerOptions FlatEventJson = new(JsonSerializerDefaults.Web);

    /// <summary>
    /// Saves of a store with flat table projections (#50), one session per save, each reported and never thrown.
    /// --in: { "listObjects", "saves": [ [ { "stream", "event", "data" } ] ] }: "stream" is a Guid's text or a key by the store's
    /// stream identity, "event" a name of FlatTableShapes.Events and "data" its JSON. The answer has the requests each save made to the
    /// server beside its own batch (IQuerySession.RequestCount). The rows are read by the caller.
    /// "listObjects" has the store list its schema objects first: Marten builds a flat table's statements only while it
    /// does that, and with AutoCreate.None, which this console uses, nothing else asks for the objects.
    /// </summary>
    private static async Task<object> FlatTableCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        if (request["listObjects"]!.GetValue<bool>()) _ = store.Storage.AllObjects().ToList();
        var keyed = store.Options.Events.StreamIdentity == StreamIdentity.AsString;
        var saves = new List<object>();
        foreach (var save in request["saves"]!.AsArray())
        {
            await using var session = store.LightweightSession();
            foreach (var written in save!.AsArray())
            {
                var stream = written!["stream"]!.GetValue<string>();
                var data = written["data"].Deserialize(FlatTableShapes.Events[written["event"]!.GetValue<string>()], FlatEventJson)!;
                if (keyed) session.Events.Append(stream, data);
                else session.Events.Append(Guid.Parse(stream), data);
            }

            var before = session.RequestCount;
            try
            {
                await session.SaveChangesAsync();
                saves.Add(new { ok = true, requests = session.RequestCount - before });
            }
            catch (Exception e)
            {
                saves.Add(new { ok = false, error = e.GetType().FullName, sqlState = SqlStateOf(e), message = Short(e.Message) });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], saves };
    }
}
