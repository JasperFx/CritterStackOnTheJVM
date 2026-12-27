using System.Globalization;
using System.Text.Json.Nodes;
using JasperFx.Events;
using JasperFx.Events.Tags;
using Marten;
using Marten.Events;

namespace MartenInterop;

public static partial class Program
{
    /// <summary>
    /// Scripts of calls that append tagged events, read by tags and decide on boundaries (#51), through Marten:
    /// --in { "scripts": [ { "calls": [ call ] } ] }. Every call is answered with what it returned, as text both
    /// runtimes write alike, the exception's kind, and how many commands Marten sent for it. A call that throws does
    /// not end its script.
    ///
    /// A call is { "call", "session"?, "tenant"?, ... }. "session" names one of the script's sessions ("a" unless it
    /// says so): "open" makes it, of "tenant" or of none, and every other call that has a "tenant" goes through the
    /// session's <c>ForTenant(tenant)</c>. The calls:
    ///   open, close, save, eject
    ///   start | append: "stream", "events"          an event: { "kind", "who", "student"?, "course"?, "tags": [tag] }
    ///   query: "where", "tags"?   exists: "where"   aggregate: "where"   batch: "where" (the three, in one batch)
    ///   events: "where"? | "values"?, "tags"?       QueryEventsAsync with TagConditions or TagValues
    ///   fetch: "where"   decide: "events"           a boundary, and what is appended through the last one fetched
    ///   values: "type", "prefix"?, "after"?, "size"?, "of"? (a tenant)
    ///   delete: "stream", "of"?
    /// where "where" is a list of { "type", "value", "event"? } and a tag is { "type", "value" }.
    /// </summary>
    private static async Task<object> TagCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        var counter = new CountingSessionLogger();
        ((StoreOptions)store.Options).Logger(new OneCounter(counter));
        var scripts = new List<object>();
        foreach (var script in request["scripts"]!.AsArray())
        {
            scripts.Add(new { answers = await TagScript(store, counter, script!["calls"]!.AsArray()) });
        }

        return new { martenVersion = MartenVersion, scripts };
    }

    private static object TagOf(string type, string value) => type switch
    {
        "student" => new TagStudent(Guid.Parse(value)),
        "course" => new TagCourse(value),
        "term" => new TagTerm(int.Parse(value, CultureInfo.InvariantCulture)),
        "ledger" => new TagLedger(long.Parse(value, CultureInfo.InvariantCulture)),
        "room" => new TagRoom(short.Parse(value, CultureInfo.InvariantCulture)),
        "day" => new TagDay(DateOnly.ParseExact(value, "yyyy-MM-dd", CultureInfo.InvariantCulture)),
        _ => throw new ArgumentException($"No tag type '{type}'")
    };

    private static string TagText(EventTag tag) => tag.Value switch
    {
        TagStudent x => $"student:{x.Value}",
        TagCourse x => $"course:{x.Value}",
        TagTerm x => $"term:{x.Value.ToString(CultureInfo.InvariantCulture)}",
        TagLedger x => $"ledger:{x.Value.ToString(CultureInfo.InvariantCulture)}",
        TagRoom x => $"room:{x.Value.ToString(CultureInfo.InvariantCulture)}",
        TagDay x => $"day:{x.Value.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture)}",
        var other => $"{tag.TagType.Name}:{other}"
    };

    private static string TagsText(IEnumerable<EventTag>? tags) =>
        tags == null ? "unread" : "[" + string.Join(", ", tags.Select(TagText).OrderBy(x => x, StringComparer.Ordinal)) + "]";

    private static object SeatEvent(JsonNode e) => e["kind"]!.GetValue<string>() switch
    {
        "taken" => new SeatTaken(e["who"]!.GetValue<string>()),
        "dropped" => new SeatDropped(e["who"]!.GetValue<string>()),
        "moved" => new SeatMoved(e["who"]!.GetValue<string>(), new TagStudent(Guid.Parse(e["student"]!.GetValue<string>())), new TagCourse(e["course"]!.GetValue<string>())),
        "noted" => new SeatNoted(e["who"]!.GetValue<string>(), e["course"]!.GetValue<string>()),
        var other => throw new ArgumentException($"No event '{other}'")
    };

    private static Type? SeatEventType(JsonNode? kind) => kind?.GetValue<string>() switch
    {
        null => null,
        "taken" => typeof(SeatTaken),
        "dropped" => typeof(SeatDropped),
        "moved" => typeof(SeatMoved),
        "noted" => typeof(SeatNoted),
        var other => throw new ArgumentException($"No event '{other}'")
    };

    private static EventTagQuery TagWhere(JsonNode node) => EventTagQuery.FromConditions(node["where"]!.AsArray().Select(c =>
    {
        var tag = TagOf(c!["type"]!.GetValue<string>(), c["value"]!.GetValue<string>());
        return new EventTagQueryCondition(SeatEventType(c["event"]), tag.GetType(), tag);
    }));

    private static string SeatText(IEvent e) => $"{e.EventTypeName} {e.Data switch
    {
        SeatTaken x => x.Who, SeatDropped x => x.Who, SeatMoved x => x.Who, SeatNoted x => x.Who, _ => "?"
    }} of {e.TenantId} v{e.Version} tags {TagsText(e.Tags)}";

    private static string? RosterText(SeatRoster? x) => x == null ? null : $"taken {x.Taken}, dropped {x.Dropped}, moved {x.Moved}";

    private static async Task<List<object>> TagScript(DocumentStore store, CountingSessionLogger counter, JsonArray calls)
    {
        var keyed = store.Options.Events.StreamIdentity == StreamIdentity.AsString;
        var sessions = new Dictionary<string, IDocumentSession>();
        var boundaries = new Dictionary<string, IEventBoundary<SeatRoster>>();
        var answers = new List<object>();
        foreach (var node in calls)
        {
            var call = node!["call"]!.GetValue<string>();
            var name = node["session"]?.GetValue<string>() ?? "a";
            var tenant = node["tenant"]?.GetValue<string>();
            var stream = node["stream"]?.GetValue<string>();
            var result = new List<string?>();
            string? error = null;
            var before = counter.Commands;
            try
            {
                if (call == "open")
                {
                    if (sessions.Remove(name, out var old)) await old.DisposeAsync();
                    sessions[name] = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                }
                else if (call == "delete")
                {
                    var of = node["of"]?.GetValue<string>();
                    if (keyed) await store.Advanced.Clean.DeleteSingleEventStreamAsync(stream!, of);
                    else await store.Advanced.Clean.DeleteSingleEventStreamAsync(Guid.Parse(stream!), of);
                }
                else if (call == "values")
                {
                    var page = await ((IEventDatabase)store.Storage.Database).FetchTagValuesAsync(new TagValueQuery(node["type"]!.GetValue<string>())
                    {
                        TenantId = node["of"]?.GetValue<string>(),
                        Prefix = node["prefix"]?.GetValue<string>(),
                        After = node["after"]?.GetValue<string>(),
                        PageSize = node["size"]?.GetValue<int>() ?? 100
                    });
                    result.AddRange(page.Values.Select(v => $"{node["type"]}:{v.Value} on {v.EventCount}, seq {v.FirstSequence} to seq {v.LastSequence}"));
                    result.Add($"next {(page.NextAfter == null ? "none" : $"{node["type"]}:{page.NextAfter}")}");
                }
                else
                {
                    if (!sessions.TryGetValue(name, out var session)) session = sessions[name] = store.LightweightSession();
                    var scope = tenant == null ? null : session.ForTenant(tenant);
                    var events = scope == null ? session.Events : scope.Events;
                    object[] Data() => node["events"]!.AsArray().Select(n =>
                    {
                        var data = SeatEvent(n!);
                        var tags = n!["tags"]?.AsArray().Select(t => TagOf(t!["type"]!.GetValue<string>(), t["value"]!.GetValue<string>())).ToArray();
                        return tags == null ? data : events.BuildEvent(data).WithTag(tags);
                    }).ToArray();
                    switch (call)
                    {
                        case "close":
                            sessions.Remove(name);
                            await session.DisposeAsync();
                            break;
                        case "start":
                            if (keyed) events.StartStream(stream!, Data());
                            else events.StartStream(Guid.Parse(stream!), Data());
                            break;
                        case "append":
                            if (keyed) events.Append(stream!, Data());
                            else events.Append(Guid.Parse(stream!), Data());
                            break;
                        case "save":
                            await session.SaveChangesAsync();
                            break;
                        case "eject":
                            session.EjectAllPendingChanges();
                            break;
                        case "query":
                            result.AddRange((node["tags"]?.GetValue<bool>() == true
                                ? await events.QueryByTagsAsync(TagWhere(node), true)
                                : await events.QueryByTagsAsync(TagWhere(node))).Select(SeatText));
                            break;
                        case "exists":
                            result.Add(await events.EventsExistAsync(TagWhere(node)) ? "yes" : "no");
                            break;
                        case "aggregate":
                            result.Add(RosterText(await events.AggregateByTagsAsync<SeatRoster>(TagWhere(node))));
                            break;
                        case "batch":
                            var batch = scope == null ? session.CreateBatchQuery() : ((IQuerySession)scope).CreateBatchQuery();
                            var queried = batch.Events.QueryByTags(TagWhere(node));
                            var folded = batch.Events.AggregateByTags<SeatRoster>(TagWhere(node));
                            var found = batch.Events.EventsExist(TagWhere(node));
                            await batch.Execute();
                            result.AddRange((await queried).Select(SeatText));
                            result.Add(RosterText(await folded));
                            result.Add(await found ? "yes" : "no");
                            break;
                        case "events":
                            var query = new EventQuery { PageSize = 1000, IncludeTags = node["tags"]?.GetValue<bool>() ?? false };
                            if (node["where"] != null) query.TagConditions = EventTagQuerySpec.From(TagWhere(node));
                            foreach (var v in node["values"]?.AsArray() ?? []) query.TagValues[v!["type"]!.GetValue<string>()] = v["value"]!.GetValue<string>();
                            var paged = await ((IReadOnlyEventStore)events).QueryEventsAsync(query, CancellationToken.None);
                            result.Add($"total {paged.TotalCount}");
                            result.AddRange(paged.Events.Select(SeatText));
                            break;
                        case "fetch":
                            var boundary = await events.FetchForWritingByTags<SeatRoster>(TagWhere(node));
                            boundaries[name] = boundary;
                            result.Add(RosterText(boundary.Aggregate));
                            result.Add($"seq {boundary.LastSeenSequence}");
                            result.AddRange(boundary.Events.Select(SeatText));
                            break;
                        case "decide":
                            boundaries[name].AppendMany(Data());
                            break;
                        default:
                            throw new ArgumentException($"No call '{call}'");
                    }
                }
            }
            catch (DcbConcurrencyException e)
            {
                error = nameof(DcbConcurrencyException);
                result.Add($"after seq {e.LastSeenSequence}: {(e.ConflictingSequence == null ? "no event" : $"seq {e.ConflictingSequence}")} " +
                           $"{e.ConflictingEventType ?? "of no type"} {TagsText(e.ConflictingTags)}");
                result.Add(e.Message);
            }
            catch (Exception e)
            {
                error = e.GetType().Name;
                Console.Error.WriteLine($"{call}: {e.GetType().Name}: {e.Message}");
            }

            answers.Add(new { call, result, error, commands = counter.Commands - before });
        }

        foreach (var session in sessions.Values) await session.DisposeAsync();
        return answers;
    }
}
