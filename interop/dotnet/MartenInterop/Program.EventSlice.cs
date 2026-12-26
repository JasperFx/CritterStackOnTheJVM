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
    ///   { "op": "script", "stream", "aggregate", "calls": [call] } (Program.FetchScript.cs)
    ///   { "op": "tenant-script", "stream", "calls": [call] } (Program.TenantScript.cs)
    ///   { "op": "append-then-fail", "stream", "events": [event] }
    ///   { "op": "start-then-fail", "stream", "then": "sql" | "start", "second"?, "events": [event] }
    ///   { "op": "read", "stream", "snapshots": ["trip", ...] }
    ///   { "op": "reads", "stream", "bounds": [{ "version"?, "timestamp"?, "fromVersion"? }], "load": [event id], "loadLegs": [event id] }
    /// and an event is { "kind": "started" | "leg" | "ended" | "refunded", "rider"?, "seats"?, "km"?, "paid"? };
    /// "refunded" is an event type no shape registers and the JVM has no class for. The cargo events of
    /// EventOptionFixtures.cs (#43) are "loaded", "unloaded", "weighed", "sealed", "inspected", "cleared" and
    /// "released", each with a "value". A start or a plain append takes the session's metadata as "correlationId",
    /// "causationId", "userName" and "headers" (an object), and an event its own as "own": { "id"?, "timestamp"?,
    /// "correlationId"?, "causationId"?, "userName"?, "headers"? }, set on the wrapped event the call returns. A
    /// read with "log": false folds no aggregate. An "append-then-fail" appends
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

        // the aggregate write cache (#48), for every aggregate a script fetches
        if (request["cache"]?.GetValue<bool>() ?? false) o["cache"] = "true";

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
                    "append-then-refused-sql" => await AppendThenRefusedSqlStep(store, keyed, stream, step),
                    "start-then-fail" => await StartThenFailStep(store, keyed, stream, step),
                    "fetch" => await FetchStep(store, keyed, stream, step),
                    "script" => await ScriptStep(store, keyed, stream, step),
                    "tenant-script" => await TenantScriptStep(store, keyed, stream, step),
                    "read" => await ReadStep(store, keyed, stream, step),
                    "reads" => await ReadsStep(store, keyed, stream, step),
                    "query" => await QueryStep(store, stream, step),
                    "archive" => await ArchiveStep(store, keyed, stream),
                    "append-refused-then-save" => await AppendRefusedThenSaveStep(store, keyed, stream, step),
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
            "loaded" => new CargoEvents.Loaded(n["value"]!.GetValue<int>()),
            "unloaded" => new CargoEvents.Unloaded(n["value"]!.GetValue<int>()),
            "weighed" => new CargoWeighed(n["value"]!.GetValue<int>()),
            "sealed" => new CargoSealed(n["value"]!.GetValue<string>()),
            "inspected" => new CargoInspected(n["value"]!.GetValue<bool>()),
            "cleared" => new CargoCleared(n["value"]!.GetValue<string>()),
            "released" => new CargoReleased(n["value"]!.GetValue<string>()),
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
        tenantId = e.TenantId,
        correlationId = e.CorrelationId,
        causationId = e.CausationId,
        userName = e.UserName,
        headers = e.Headers
    }).ToArray();

    /// <summary>A JSON value as the object an application would hand over: a text, a whole number, a number, a boolean.</summary>
    private static object HeaderValue(JsonNode node) => node.GetValueKind() switch
    {
        JsonValueKind.String => node.GetValue<string>(),
        JsonValueKind.True => true,
        JsonValueKind.False => false,
        JsonValueKind.Number => node.AsValue().TryGetValue<int>(out var whole) ? whole : node.GetValue<double>(),
        var other => throw new ArgumentException($"A header value of kind {other}")
    };

    /// <summary>The step's metadata on the session: what Marten then puts on every event of the save.</summary>
    private static void SessionMetadata(IDocumentSession session, JsonNode step)
    {
        if (step["correlationId"] != null) session.CorrelationId = step["correlationId"]!.GetValue<string>();
        if (step["causationId"] != null) session.CausationId = step["causationId"]!.GetValue<string>();
        if (step["userName"] != null) session.LastModifiedBy = step["userName"]!.GetValue<string>();
        foreach (var header in step["headers"]?.AsObject() ?? [])
        {
            session.SetHeader(header.Key, HeaderValue(header.Value!));
        }
    }

    /// <summary>Each event's own values ("own"), set on the wrapped events of the action the call returned.</summary>
    private static void OwnMetadata(StreamAction action, JsonNode step)
    {
        var nodes = step["events"]?.AsArray() ?? [];
        for (var i = 0; i < nodes.Count; i++)
        {
            var own = nodes[i]!["own"];
            if (own == null) continue;
            var e = action.Events[i];
            if (own["id"] != null) e.Id = Guid.Parse(own["id"]!.GetValue<string>());
            if (own["timestamp"] != null) e.Timestamp = DateTimeOffset.Parse(own["timestamp"]!.GetValue<string>(), System.Globalization.CultureInfo.InvariantCulture);
            if (own["correlationId"] != null) e.CorrelationId = own["correlationId"]!.GetValue<string>();
            if (own["causationId"] != null) e.CausationId = own["causationId"]!.GetValue<string>();
            if (own["userName"] != null) e.UserName = own["userName"]!.GetValue<string>();
            foreach (var header in own["headers"]?.AsObject() ?? [])
            {
                e.SetHeader(header.Key, HeaderValue(header.Value!));
            }
        }
    }

    /// <summary>A lightweight session of the step's "tenant", or of the default tenant when it names none (#44).</summary>
    private static IDocumentSession WritingSession(DocumentStore store, JsonNode step) =>
        step["tenant"]?.GetValue<string>() is { } tenant ? store.LightweightSession(tenant) : store.LightweightSession();

    /// <summary>A query session of the step's "tenant", or of the default tenant when it names none (#44).</summary>
    private static IQuerySession ReadingSession(DocumentStore store, JsonNode step) =>
        step["tenant"]?.GetValue<string>() is { } tenant ? store.QuerySession(tenant) : store.QuerySession();

    private static async Task<object> StartStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        var aggregate = TripAggregate(step["aggregate"]?.GetValue<string>() ?? "none", keyed);
        var events = TripEvents(step);
        await using var session = WritingSession(store, step);
        SessionMetadata(session, step);
        StreamAction action;
        if (keyed) action = aggregate == null ? session.Events.StartStream(stream, events) : session.Events.StartStream(aggregate, stream, events);
        else action = aggregate == null ? session.Events.StartStream(Guid.Parse(stream), events) : session.Events.StartStream(aggregate, Guid.Parse(stream), events);
        OwnMetadata(action, step);
        await session.SaveChangesAsync();
        return new { op = "start", stream, ok = true, events = Stamped(action.Events) };
    }

    /// <summary>Marten's <c>ArchiveStream</c>: the stream and its events are marked archived, in one save.</summary>
    private static async Task<object> ArchiveStep(DocumentStore store, bool keyed, string stream)
    {
        await using var session = store.LightweightSession();
        if (keyed) session.Events.ArchiveStream(stream);
        else session.Events.ArchiveStream(Guid.Parse(stream));
        await session.SaveChangesAsync();
        return new { op = "archive", stream, ok = true };
    }

    /// <summary>
    /// What a refused <c>Append(stream, expected, events)</c> leaves behind (#43): in one session, an optional plain
    /// append first (<c>first</c>, a trip leg of that many km), then the append that names <c>expected</c>, whose
    /// exception is caught and answered, then what the session holds, then <c>SaveChangesAsync</c>.
    /// </summary>
    private static async Task<object> AppendRefusedThenSaveStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        await using var session = store.LightweightSession();
        var first = step["first"]?.GetValue<int>();
        if (first.HasValue)
        {
            if (keyed) session.Events.Append(stream, new TripLeg(first.Value));
            else session.Events.Append(Guid.Parse(stream), new TripLeg(first.Value));
        }

        var expected = step["expected"]!.GetValue<long>();
        var events = TripEvents(step);
        string? callError = null;
        string? callMessage = null;
        try
        {
            if (keyed) session.Events.Append(stream, expected, events);
            else session.Events.Append(Guid.Parse(stream), expected, events);
        }
        catch (Exception e)
        {
            callError = e.GetType().FullName;
            callMessage = e.Message.Length > 400 ? e.Message[..400] : e.Message;
        }

        var pending = session.PendingChanges.Streams()
            .Select(a => new { events = a.Events.Count, expectedVersionOnServer = a.ExpectedVersionOnServer })
            .ToArray();
        await session.SaveChangesAsync();
        return new { op = "append-refused-then-save", stream, ok = true, callError, callMessage, pending };
    }

    /// <summary>
    /// An append. <c>mode</c> picks Marten's call: <c>plain</c> (the default) is <c>Append</c>, <c>expecting</c>
    /// is <c>Append(stream, expected, events)</c>, <c>optimistic</c> is <c>AppendOptimistic</c> and
    /// <c>exclusive</c> is <c>AppendExclusive</c>. As for a fetch, <c>fetched</c> names a stream this step starts
    /// once the call has returned (the signal that the version is read, or the lock is held),
    /// <c>waitForVersion</c> waits for another writer to move the stream, and <c>holdMs</c> waits before the save.
    /// <c>timeout</c> is the session's command timeout in seconds.
    /// </summary>
    private static async Task<object> AppendStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        var events = TripEvents(step);
        var mode = step["mode"]?.GetValue<string>() ?? "plain";
        var timeout = step["timeout"]?.GetValue<int>();
        await using var session = timeout.HasValue
            ? store.LightweightSession(new Marten.Services.SessionOptions { Timeout = timeout.Value })
            : WritingSession(store, step);

        StreamAction? action = null;
        switch (mode)
        {
            case "plain":
                SessionMetadata(session, step);
                action = keyed ? session.Events.Append(stream, events) : session.Events.Append(Guid.Parse(stream), events);
                OwnMetadata(action, step);
                break;
            case "expecting":
                var expected = step["expected"]!.GetValue<long>();
                action = keyed ? session.Events.Append(stream, expected, events) : session.Events.Append(Guid.Parse(stream), expected, events);
                break;
            case "optimistic":
                if (keyed) await session.Events.AppendOptimistic(stream, events);
                else await session.Events.AppendOptimistic(Guid.Parse(stream), events);
                break;
            case "exclusive":
                if (keyed) await session.Events.AppendExclusive(stream, events);
                else await session.Events.AppendExclusive(Guid.Parse(stream), events);
                break;
            default:
                throw new ArgumentException($"Unknown append mode '{mode}'");
        }

        var fetched = step["fetched"]?.GetValue<string>();
        if (fetched != null)
        {
            // The signal: a stream of its own, started in a session of its own, once the call above has returned.
            await using var signal = store.LightweightSession();
            if (keyed) signal.Events.StartStream(fetched, new TripLeg(0));
            else signal.Events.StartStream(Guid.Parse(fetched), new TripLeg(0));
            await signal.SaveChangesAsync();
        }

        var waitFor = step["waitForVersion"]?.GetValue<long>();
        if (waitFor.HasValue)
        {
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

        action ??= session.PendingChanges.Streams().Single();
        var expectedOnServer = action.ExpectedVersionOnServer;
        await session.SaveChangesAsync();
        return new { op = "append", stream, ok = true, mode, expectedVersionOnServer = expectedOnServer, events = Stamped(action.Events) };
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
    /// Which of a session's metadata values reach the events of a save: the ones the session had when the events were
    /// appended, and the ones a listener sets in <c>BeforeSaveChangesAsync</c>. One stream is started in a session
    /// whose values are set before the append; a second in a session whose listener sets them when the save begins.
    /// Answers with the metadata columns of each stream's event. For a shape that keeps every metadata column.
    /// </summary>
    private static async Task<object> ListenerMetadata(Dictionary<string, string> o)
    {
        var schema = o["schema"];
        await using var store = OpenStore(o);

        async Task<object> Row(Guid stream)
        {
            await using var conn = new NpgsqlConnection(ConnectionString(o));
            await conn.OpenAsync();
            await using var command = new NpgsqlCommand(
                $"select correlation_id, causation_id, user_name, headers::text from {Quote(schema)}.mt_events where stream_id = @id", conn);
            command.Parameters.AddWithValue("id", stream);
            await using var reader = await command.ExecuteReaderAsync();
            if (!await reader.ReadAsync()) return new { found = false };
            return new
            {
                found = true,
                correlationId = reader.IsDBNull(0) ? null : reader.GetString(0),
                causationId = reader.IsDBNull(1) ? null : reader.GetString(1),
                userName = reader.IsDBNull(2) ? null : reader.GetString(2),
                headers = reader.IsDBNull(3) ? null : reader.GetString(3)
            };
        }

        var before = Guid.NewGuid();
        await using (var session = store.LightweightSession())
        {
            session.CorrelationId = "trace-1";
            session.CausationId = "span-9";
            session.LastModifiedBy = "pat";
            session.SetHeader("region", "eu");
            session.Events.StartStream(before, new TripStarted("ann", 3));
            await session.SaveChangesAsync();
        }

        var listened = Guid.NewGuid();
        var listener = new MetadataAtTheSave();
        await using (var session = store.LightweightSession(new Marten.Services.SessionOptions { Listeners = { listener } }))
        {
            session.CorrelationId = "trace-1";
            session.Events.StartStream(listened, new TripStarted("bob", 2));
            await session.SaveChangesAsync();
        }

        // What a before-save listener adds to the save: an event appended to a stream of the save, a stream it
        // starts, and a document it stores. Read after the save, and again after a second save of the same session.
        async Task<object> Added(Guid same, Guid other, Guid document)
        {
            await using var conn = new NpgsqlConnection(ConnectionString(o));
            await conn.OpenAsync();
            async Task<long?> Scalar(string sql, Guid id)
            {
                await using var command = new NpgsqlCommand(sql, conn);
                command.Parameters.AddWithValue("id", id);
                return await command.ExecuteScalarAsync() is { } value and not DBNull ? Convert.ToInt64(value) : null;
            }

            var rows = new List<object>();
            await using (var command = new NpgsqlCommand(
                $"select version, seq_id, type, mt_dotnet_type, tenant_id, timestamp::text, correlation_id, causation_id, user_name, headers::text, " +
                $"(timestamp = transaction_timestamp()) from {Quote(schema)}.mt_events where stream_id = @id order by version", conn))
            {
                command.Parameters.AddWithValue("id", same);
                await using var reader = await command.ExecuteReaderAsync();
                while (await reader.ReadAsync())
                {
                    rows.Add(new
                    {
                        version = reader.GetInt64(0),
                        sequence = reader.GetInt64(1),
                        type = reader.GetString(2),
                        dotnetType = reader.IsDBNull(3) ? null : reader.GetString(3),
                        tenantId = reader.IsDBNull(4) ? null : reader.GetString(4),
                        timestamp = reader.IsDBNull(5) ? null : reader.GetString(5),
                        correlationId = reader.IsDBNull(6) ? null : reader.GetString(6),
                        causationId = reader.IsDBNull(7) ? null : reader.GetString(7),
                        userName = reader.IsDBNull(8) ? null : reader.GetString(8),
                        headers = reader.IsDBNull(9) ? null : reader.GetString(9)
                    });
                }
            }

            await using var query = store.QuerySession();
            return new
            {
                sameStreamRows = rows,
                sameStreamVersion = await Scalar($"select version from {Quote(schema)}.mt_streams where id = @id", same),
                sameStreamEvents = await Scalar($"select count(*) from {Quote(schema)}.mt_events where stream_id = @id", same),
                otherStreamVersion = await Scalar($"select version from {Quote(schema)}.mt_streams where id = @id", other),
                otherStreamEvents = await Scalar($"select count(*) from {Quote(schema)}.mt_events where stream_id = @id", other),
                documentStored = await query.LoadAsync<InteropUser>(document) != null
            };
        }

        var same = Guid.NewGuid();
        var other = Guid.NewGuid();
        var document = Guid.NewGuid();
        var adding = new AddsAtTheSave(same, other, document);
        object afterTheSave;
        object afterASecondSave;
        object secondSave;
        await using (var session = store.LightweightSession(new Marten.Services.SessionOptions { Listeners = { adding } }))
        {
            session.CorrelationId = "trace-2";
            session.LastModifiedBy = "cy";
            session.Events.StartStream(same, new TripStarted("cy", 4));
            await session.SaveChangesAsync();
            afterTheSave = await Added(same, other, document);
            try
            {
                await session.SaveChangesAsync();
                secondSave = new { ok = true };
            }
            catch (Exception e)
            {
                secondSave = new
                {
                    ok = false,
                    error = e.GetType().FullName,
                    sqlState = SqlStateOf(e),
                    message = e.Message.Length > 300 ? e.Message[..300] : e.Message
                };
            }

            afterASecondSave = await Added(same, other, document);
        }

        return new
        {
            martenVersion = MartenVersion,
            shape = o["shape"],
            schema,
            setBeforeTheAppend = await Row(before),
            setByABeforeSaveListener = await Row(listened),
            listenerCalls = listener.Calls,
            addedByABeforeSaveListener = new
            {
                afterTheSave,
                secondSave,
                afterASecondSave,
                listenerCalls = adding.Calls
            }
        };
    }

    /// <summary>
    /// On the first save only: appends an event to a stream of the save, starts another stream and stores a document.
    /// </summary>
    private sealed class AddsAtTheSave(Guid same, Guid other, Guid document): DocumentSessionListenerBase
    {
        public int Calls;

        public override Task BeforeSaveChangesAsync(IDocumentSession session, CancellationToken token)
        {
            if (Calls++ > 0) return Task.CompletedTask;
            session.Events.Append(same, new TripLeg(7));
            session.Events.StartStream(other, new TripStarted("di", 1));
            session.Store(FixtureData.User(document));
            return Task.CompletedTask;
        }
    }

    /// <summary>Sets the session's user name, a header and its causation id when the save begins.</summary>
    private sealed class MetadataAtTheSave: DocumentSessionListenerBase
    {
        public int Calls;

        public override Task BeforeSaveChangesAsync(IDocumentSession session, CancellationToken token)
        {
            Calls++;
            session.LastModifiedBy = "pat";
            session.SetHeader("region", "eu");
            session.CausationId = "span-9";
            return Task.CompletedTask;
        }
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
    /// A save whose append is followed, in the same batch, by a statement the server refuses: queued SQL that divides
    /// by zero. It needs no document type, so it runs under every shape and both stream identities. The step reports
    /// the events as the session holds them after the failure, with the sequences Marten copied onto them from the
    /// function's answer, which Npgsql handed over before the error.
    /// </summary>
    private static async Task<object> AppendThenRefusedSqlStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        var events = TripEvents(step);
        await using var session = store.LightweightSession();
        var action = keyed ? session.Events.Append(stream, events) : session.Events.Append(Guid.Parse(stream), events);
        session.QueueSqlCommand("select 1 / 0");
        try
        {
            await session.SaveChangesAsync();
        }
        catch (Exception e)
        {
            return new
            {
                op = "append-then-refused-sql",
                stream,
                ok = false,
                error = e.GetType().FullName,
                sqlState = SqlStateOf(e),
                message = e.Message.Length > 400 ? e.Message[..400] : e.Message,
                events = Stamped(action.Events)
            };
        }

        return new { op = "append-then-refused-sql", stream, ok = true, events = Stamped(action.Events) };
    }

    /// <summary>
    /// A save that starts a stream and fails behind the start (#43, for the Quick append mode, whose start writes
    /// the stream row and one insert per event and not the append function): "then": "sql" queues a statement the
    /// server refuses, and "then": "start" starts a second stream, "second", in the same session, which fails when
    /// that stream is stored. The step reports both streams' events as the session holds them after the failure.
    /// </summary>
    private static async Task<object> StartThenFailStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        var events = TripEvents(step);
        var then = step["then"]!.GetValue<string>();
        await using var session = store.LightweightSession();
        var action = keyed ? session.Events.StartStream(stream, events) : session.Events.StartStream(Guid.Parse(stream), events);
        StreamAction? second = null;
        if (then == "sql") session.QueueSqlCommand("select 1 / 0");
        else if (then == "start")
        {
            var other = step["second"]!.GetValue<string>();
            second = keyed ? session.Events.StartStream(other, new TripLeg(1)) : session.Events.StartStream(Guid.Parse(other), new TripLeg(1));
        }
        else throw new ArgumentException($"Unknown failure '{then}'");

        try
        {
            await session.SaveChangesAsync();
        }
        catch (Exception e)
        {
            return new
            {
                op = "start-then-fail",
                stream,
                ok = false,
                error = e.GetType().FullName,
                sqlState = SqlStateOf(e),
                message = e.Message.Length > 400 ? e.Message[..400] : e.Message,
                events = Stamped(action.Events),
                secondEvents = second == null ? null : Stamped(second.Events)
            };
        }

        return new { op = "start-then-fail", stream, ok = true, events = Stamped(action.Events) };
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
        object? log = step["log"]?.GetValue<bool>() == false
            ? null
            : keyed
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
                correlationId = e.CorrelationId,
                causationId = e.CausationId,
                userName = e.UserName,
                headers = e.Headers,
                data = JsonSerializer.SerializeToNode(e.Data, e.Data.GetType(), Report)
            }).ToArray(),
            log,
            snapshots
        };
    }

    /// <summary>
    /// The reads of #44, each through Marten's own call on a query session: the stream's state
    /// (<c>FetchStreamStateAsync</c>); for each of "bounds" (a "version", a "timestamp" as UTC text and a
    /// "fromVersion", each optional) the versions <c>FetchStreamAsync</c> returns within it; for each event id of
    /// "load" what <c>LoadAsync(Guid)</c> returns; and for each id of "loadLegs" what <c>LoadAsync&lt;TripLeg&gt;</c>
    /// returns, or the exception it ends with.
    /// </summary>
    private static async Task<object> ReadsStep(DocumentStore store, bool keyed, string stream, JsonNode step)
    {
        await using var session = ReadingSession(store, step);
        var state = keyed ? await session.Events.FetchStreamStateAsync(stream) : await session.Events.FetchStreamStateAsync(Guid.Parse(stream));

        var bounded = new List<object>();
        foreach (var bound in step["bounds"]?.AsArray() ?? [])
        {
            var version = bound!["version"]?.GetValue<long>() ?? 0;
            var fromVersion = bound["fromVersion"]?.GetValue<long>() ?? 0;
            var text = bound["timestamp"]?.GetValue<string>();
            DateTimeOffset? timestamp = text == null
                ? null
                : DateTimeOffset.Parse(text, System.Globalization.CultureInfo.InvariantCulture, System.Globalization.DateTimeStyles.RoundtripKind).ToUniversalTime();
            var events = keyed
                ? await session.Events.FetchStreamAsync(stream, version, timestamp, fromVersion)
                : await session.Events.FetchStreamAsync(Guid.Parse(stream), version, timestamp, fromVersion);
            bounded.Add(new { version, timestamp = text, fromVersion, versions = events.Select(e => e.Version).ToArray() });
        }

        var loaded = new List<object?>();
        foreach (var node in step["load"]?.AsArray() ?? [])
        {
            var e = await session.Events.LoadAsync(Guid.Parse(node!.GetValue<string>()));
            loaded.Add(e == null
                ? null
                : new
                {
                    id = e.Id,
                    version = e.Version,
                    sequence = e.Sequence,
                    eventTypeName = e.EventTypeName,
                    clrType = e.EventType.Name,
                    timestamp = e.Timestamp,
                    tenantId = e.TenantId,
                    streamId = e.StreamId,
                    streamKey = e.StreamKey,
                    correlationId = e.CorrelationId,
                    causationId = e.CausationId,
                    userName = e.UserName,
                    headers = e.Headers,
                    isArchived = e.IsArchived,
                    data = JsonSerializer.SerializeToNode(e.Data, e.Data.GetType(), Report)
                });
        }

        var legs = new List<object?>();
        foreach (var node in step["loadLegs"]?.AsArray() ?? [])
        {
            try
            {
                var leg = await session.Events.LoadAsync<TripLeg>(Guid.Parse(node!.GetValue<string>()));
                legs.Add(leg == null ? null : new { version = leg.Version, kilometres = leg.Data.Kilometres });
            }
            catch (Exception e)
            {
                legs.Add(new { error = e.GetType().FullName });
            }
        }

        // The same reads again in ONE batch (#44): the state through FetchStreamStatePlan, every second bound
        // through FetchStreamPlan and the others through batch.Events, the loads through batch.Events.Load.
        var batch = session.CreateBatchQuery();
        var batchedState = keyed
            ? batch.QueryByPlan(new FetchStreamStatePlan(stream))
            : batch.QueryByPlan(new FetchStreamStatePlan(Guid.Parse(stream)));
        var batchedBounds = new List<Task<IReadOnlyList<IEvent>>>();
        foreach (var bound in step["bounds"]?.AsArray() ?? [])
        {
            var version = bound!["version"]?.GetValue<long>() ?? 0;
            var fromVersion = bound["fromVersion"]?.GetValue<long>() ?? 0;
            var text = bound["timestamp"]?.GetValue<string>();
            DateTimeOffset? timestamp = text == null
                ? null
                : DateTimeOffset.Parse(text, System.Globalization.CultureInfo.InvariantCulture, System.Globalization.DateTimeStyles.RoundtripKind).ToUniversalTime();
            var byPlan = batchedBounds.Count % 2 == 1;
            batchedBounds.Add((keyed, byPlan) switch
            {
                (true, true) => batch.QueryByPlan(new FetchStreamPlan(stream, version, timestamp, fromVersion)),
                (true, false) => batch.Events.FetchStream(stream, version, timestamp, fromVersion),
                (false, true) => batch.QueryByPlan(new FetchStreamPlan(Guid.Parse(stream), version, timestamp, fromVersion)),
                (false, false) => batch.Events.FetchStream(Guid.Parse(stream), version, timestamp, fromVersion)
            });
        }

        var batchedLoads = (step["load"]?.AsArray() ?? []).Select(node => batch.Events.Load(Guid.Parse(node!.GetValue<string>()))).ToList();
        await batch.Execute();

        var batchedStateValue = await batchedState;
        var batchedVersions = new List<long[]>();
        foreach (var events in batchedBounds) batchedVersions.Add((await events).Select(e => e.Version).ToArray());
        var batchedLoaded = new List<object?>();
        foreach (var load in batchedLoads)
        {
            var e = await load;
            batchedLoaded.Add(e == null ? null : new { id = e.Id, version = e.Version, eventTypeName = e.EventTypeName, isArchived = e.IsArchived });
        }

        return new
        {
            op = "reads",
            stream,
            ok = true,
            state = StateOf(state),
            bounded,
            loaded,
            legs,
            batched = new { state = StateOf(batchedStateValue), bounded = batchedVersions, loaded = batchedLoaded }
        };
    }

    /// <summary>
    /// QueryEventsAsync(EventQuery) for each query of the step, in one query session (#44): the total, the page
    /// asked for as Marten reports it, and the page's events by id and sequence; or the exception a query fails
    /// with. The step's stream names no stream: a query is over every stream of the store.
    /// </summary>
    private static async Task<object> QueryStep(DocumentStore store, string stream, JsonNode step)
    {
        await using var session = ReadingSession(store, step);
        var reader = (IReadOnlyEventStore)session.Events;

        var answers = new List<object>();
        foreach (var node in step["queries"]!.AsArray())
        {
            var query = new EventQuery
            {
                EventTypeName = node!["eventTypeName"]?.GetValue<string>(),
                StreamId = node["streamId"]?.GetValue<string>(),
                CorrelationId = node["correlationId"]?.GetValue<string>(),
                CausationId = node["causationId"]?.GetValue<string>(),
                UserName = node["userName"]?.GetValue<string>(),
                TenantId = node["tenantId"]?.GetValue<string>(),
                TimestampFrom = Moment(node["timestampFrom"]),
                TimestampTo = Moment(node["timestampTo"]),
                SequenceFloor = node["sequenceFloor"]?.GetValue<long>(),
                SequenceCeiling = node["sequenceCeiling"]?.GetValue<long>()
            };
            if (node["eventTypeNames"] != null) query.EventTypeNames = node["eventTypeNames"]!.AsArray().Select(n => n!.GetValue<string>()).ToList();
            if (node["pageNumber"] != null) query.PageNumber = node["pageNumber"]!.GetValue<int>();
            if (node["pageSize"] != null) query.PageSize = node["pageSize"]!.GetValue<int>();

            try
            {
                var page = await reader.QueryEventsAsync(query, CancellationToken.None);
                answers.Add(new
                {
                    ok = true,
                    total = page.TotalCount,
                    pageNumber = page.PageNumber,
                    pageSize = page.PageSize,
                    ids = page.Events.Select(e => e.Id).ToArray(),
                    sequences = page.Events.Select(e => e.Sequence).ToArray(),
                    types = page.Events.Select(e => e.EventTypeName).ToArray()
                });
            }
            catch (Exception e)
            {
                answers.Add(new
                {
                    ok = false,
                    error = e.GetType().FullName,
                    sqlState = SqlStateOf(e),
                    message = e.Message.Length > 300 ? e.Message[..300] : e.Message
                });
            }
        }

        return new { op = "query", stream, ok = true, answers };

        static DateTimeOffset? Moment(JsonNode? node) => node == null
            ? null
            : DateTimeOffset.Parse(node.GetValue<string>(), System.Globalization.CultureInfo.InvariantCulture, System.Globalization.DateTimeStyles.RoundtripKind)
                .ToUniversalTime();
    }

    private static object? StateOf(StreamState? state) => state == null
        ? null
        : new
        {
            id = state.Id,
            key = state.Key,
            version = state.Version,
            aggregateType = state.AggregateType?.Name,
            lastTimestamp = state.LastTimestamp,
            created = state.Created,
            isArchived = state.IsArchived,
            compactedVersion = state.CompactedVersion
        };

    private static async Task<object> Snapshot<T>(IQuerySession session, object id) where T : class
    {
        var document = id is Guid guid ? await session.LoadAsync<T>(guid) : await session.LoadAsync<T>((string)id);
        var metadata = document == null ? null : await session.MetadataForAsync(document);
        return new { found = document != null, document, revision = metadata?.CurrentRevision };
    }
}
