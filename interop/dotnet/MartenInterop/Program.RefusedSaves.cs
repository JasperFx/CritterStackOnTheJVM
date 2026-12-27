using System.Text.Json.Nodes;
using JasperFx.Events;
using Marten;

namespace MartenInterop;

public static partial class Program
{
    /// <summary>
    /// Saves the server refuses in a statement behind their append (#54), on the shapes of RefusedSaveFixtures.cs:
    /// --in { "saves": [ { "kind", "stream", "stored", "title", "student", "course", "other" } ] }. For each, one save
    /// stores a tagged event on "stream", one event on "stored" and a document titled "title"; the next one appends two
    /// tagged events to "stream", the second tagged "other" alone, and behind them, by "kind":
    ///   version        an append to "stored" at a version it is not at
    ///   start          a start of "stored"
    ///   unique-index   a second document titled "title"
    ///   foreign-key    a document whose owner is not stored
    ///   sql            queued SQL that divides by zero
    /// The answer holds the exception's kind and SQLSTATE, and the sequences the session's events have after the failure.
    /// </summary>
    private static async Task<object> RefusedSaves(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        var keyed = store.Options.Events.StreamIdentity == StreamIdentity.AsString;
        var saves = new List<object>();
        foreach (var node in request["saves"]!.AsArray())
        {
            string Text(string name) => node![name]!.GetValue<string>();
            var student = new TagStudent(Guid.Parse(Text("student")));
            var course = new TagCourse(Text("course"));
            await using (var session = store.LightweightSession())
            {
                var first = session.Events.BuildEvent(new SeatTaken("ann")).WithTag(student, course);
                if (keyed) { session.Events.StartStream(Text("stream"), first); session.Events.StartStream(Text("stored"), new SeatTaken("bob")); }
                else { session.Events.StartStream(Guid.Parse(Text("stream")), first); session.Events.StartStream(Guid.Parse(Text("stored")), new SeatTaken("bob")); }
                session.Store(new RefusedNote { Title = Text("title") });
                await session.SaveChangesAsync();
            }

            await using var refused = store.LightweightSession();
            object[] events =
            [
                refused.Events.BuildEvent(new SeatDropped("ann")).WithTag(student, course),
                refused.Events.BuildEvent(new SeatTaken("cal")).WithTag(new TagCourse(Text("other")))
            ];
            var action = keyed ? refused.Events.Append(Text("stream"), events) : refused.Events.Append(Guid.Parse(Text("stream")), events);
            switch (Text("kind"))
            {
                case "version":
                    if (keyed) refused.Events.Append(Text("stored"), 9, new SeatDropped("bob"));
                    else refused.Events.Append(Guid.Parse(Text("stored")), 9, new SeatDropped("bob"));
                    break;
                case "start":
                    if (keyed) refused.Events.StartStream(Text("stored"), new SeatDropped("bob"));
                    else refused.Events.StartStream(Guid.Parse(Text("stored")), new SeatDropped("bob"));
                    break;
                case "unique-index":
                    refused.Store(new RefusedNote { Title = Text("title") });
                    break;
                case "foreign-key":
                    refused.Store(new RefusedNote { Title = Text("title") + "/orphan", OwnerId = Guid.NewGuid() });
                    break;
                case "sql":
                    refused.QueueSqlCommand("select 1 / 0");
                    break;
                default:
                    throw new ArgumentException($"No kind '{Text("kind")}'");
            }

            Exception? failure = null;
            try
            {
                await refused.SaveChangesAsync();
            }
            catch (Exception e)
            {
                failure = e;
            }

            saves.Add(new
            {
                kind = Text("kind"),
                error = failure?.GetType().Name,
                sqlState = failure == null ? null : SqlStateOf(failure),
                sequences = action.Events.Select(e => e.Sequence)
            });
        }

        return new { martenVersion = MartenVersion, saves, tombstonesAwaited = await PendingTombstones(store) };
    }
}
