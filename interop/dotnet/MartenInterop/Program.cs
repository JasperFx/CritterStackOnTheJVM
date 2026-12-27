using System.Diagnostics;
using System.Reflection;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using JasperFx;
using JasperFx.Events;
using Marten;
using Marten.Patching;
using Npgsql;

namespace MartenInterop;

/// <summary>
/// The .NET side of the interop harness (issue #24). One command per run, driven by the JVM tests:
///
///   dotnet MartenInterop.dll &lt;command&gt; --host H --port P --database D [--shape S] [--schema N] [--in file] --out file
///
/// The answer is one JSON document written to --out. The exit code is 0 unless the command itself could not run;
/// a schema difference or a failed append is DATA in the answer, for the JVM test to assert on.
/// </summary>
public static partial class Program
{
    // The console's own report format, deliberately not Marten's serializer: enums by name, so a report shows that
    // .NET decoded a stored integer into the member it stands for.
    private static readonly JsonSerializerOptions Report = new()
    {
        WriteIndented = true,
        Converters = { new JsonStringEnumConverter() }
    };

    public static async Task<int> Main(string[] args)
    {
        if (args.Length == 0)
        {
            Console.Error.WriteLine("usage: MartenInterop <command> [--host --port --database --shape --schema --in --out]");
            return 2;
        }

        var command = args[0];
        var options = new Dictionary<string, string>();
        for (var i = 1; i + 1 < args.Length; i += 2) options[args[i].TrimStart('-')] = args[i + 1];

        try
        {
            var result = command == "batch" ? await Batch(options) : await Run(command, options);

            var json = JsonSerializer.Serialize(result, Report);
            if (options.TryGetValue("out", out var file)) await File.WriteAllTextAsync(file, json);
            else Console.WriteLine(json);
            return 0;
        }
        catch (Exception e)
        {
            Console.Error.WriteLine(e);
            return 1;
        }
    }

    /// <summary>
    /// Several commands in one process, in order: --in is { "calls": [ { "command", "shape"?, "schema"?, "input"? } ] }
    /// and the answer { "answers": [ each command's answer ] }. For checks that would otherwise start the runtime
    /// once per store configuration. A call that cannot run fails the batch.
    /// </summary>
    private static async Task<object> Batch(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var answers = new List<object>();
        var n = 0;
        foreach (var call in request["calls"]!.AsArray())
        {
            var options = new Dictionary<string, string>(o);
            options.Remove("in");
            options.Remove("out");
            if (call!["shape"] != null) options["shape"] = call["shape"]!.GetValue<string>();
            if (call["schema"] != null) options["schema"] = call["schema"]!.GetValue<string>();
            if (call["input"] != null)
            {
                var input = o["in"] + "." + n + ".json";
                await File.WriteAllTextAsync(input, call["input"]!.ToJsonString());
                options["in"] = input;
            }

            n++;
            answers.Add(await Run(call["command"]!.GetValue<string>(), options));
        }

        return new { martenVersion = MartenVersion, answers };
    }

    private static async Task<object> Run(string command, Dictionary<string, string> options) =>
        command switch
            {
                "shapes" => ListShapes(),
                "create-schema" => await CreateSchema(options),
                "apply-schema" => await ApplySchema(options),
                "assert-schema" => await AssertSchema(options),
                "two-store-apply" => await TwoStoreApply(options),
                "probe-schema" => await ProbeSchema(options),
                "write-fixtures" => await WriteFixtures(options),
                "read" => await Read(options),
                "append" => await Append(options),
                "write-documents" => await WriteDocuments(options),
                "read-documents" => await ReadDocuments(options),
                "document-calls" => await DocumentCalls(options),
                "read-calls" => await ReadCalls(options),
                "feature-calls" => await FeatureCalls(options),
                "numeric-ids" => await NumericIds(options),
                "patch-calls" => await PatchCalls(options),
                "bulk-calls" => await BulkCalls(options),
                "sql-calls" => await SqlCalls(options),
                "index-calls" => await IndexCalls(options),
                "duplicated-calls" => await DuplicatedCalls(options),
                "foreign-key-calls" => await ForeignKeyCalls(options),
                "search-calls" => await SearchCalls(options),
                "event-calls" => await EventCalls(options),
                "aggregation-calls" => await AggregationCalls(options),
                "projection-calls" => await ProjectionCalls(options),
                "flat-table-calls" => await FlatTableCalls(options),
                "tag-calls" => await TagCalls(options),
                "refused-saves" => await RefusedSaves(options),
                "snapshot-before-events" => await SnapshotBeforeEvents(options),
                "listener-metadata" => await ListenerMetadata(options),
                "serialize-matrix" => SerializeMatrix(options),
                "naming" => await Naming(options),
                "deserialize-matrix" => await DeserializeMatrix(options),
                "write-matrix" => await WriteMatrix(options),
                "read-matrix" => await ReadMatrix(options),
                "linq-calls" => await LinqCalls(options),
                _ => throw new ArgumentException($"Unknown command '{command}'")
            };

    private static string MartenVersion =>
        typeof(DocumentStore).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion
        ?? typeof(DocumentStore).Assembly.GetName().Version?.ToString() ?? "unknown";

    private static string ConnectionString(Dictionary<string, string> o) =>
        new NpgsqlConnectionStringBuilder
        {
            Host = o.GetValueOrDefault("host", "localhost"),
            Port = int.Parse(o.GetValueOrDefault("port", "15432")),
            Database = o.GetValueOrDefault("database", "spike"),
            // The Compose databases' test login (docker-compose.yml), overridable for another database.
            Username = Environment.GetEnvironmentVariable("INTEROP_PG_USER") ?? "postgres",
            Password = Environment.GetEnvironmentVariable("INTEROP_PG_PASSWORD") ?? "postgres",
            // One short-lived process per command: no pool to keep warm, and nothing left open for the next drop.
            Pooling = false
        }.ConnectionString;

    private static DocumentStore OpenStore(Dictionary<string, string> o, AutoCreate autoCreate = AutoCreate.None)
    {
        var shape = Shapes.Find(o["shape"]);
        var schema = o["schema"];
        return DocumentStore.For(options =>
        {
            options.Connection(ConnectionString(o));
            options.DatabaseSchemaName = schema;
            // Nothing changes the schema behind the harness's back: only create-schema and apply-schema migrate.
            options.AutoCreateSchemaObjects = autoCreate;
            Shapes.Baseline(options);
            shape.Configure(options);
            if (o.GetValueOrDefault("cache") == "true") CacheScriptAggregates(options);
        });
    }

    private static object ListShapes() => new
    {
        martenVersion = MartenVersion,
        shapes = Shapes.All.Select(s => new { name = s.Name, description = s.Description })
    };

    /// <summary>Drop the schema, then create it from the shape: the schema .NET Marten makes on an empty database.</summary>
    private static async Task<object> CreateSchema(Dictionary<string, string> o)
    {
        var schema = o["schema"];
        await using (var conn = new NpgsqlConnection(ConnectionString(o)))
        {
            await conn.OpenAsync();
            // The schema name is the harness's own (interop_*), quoted as an identifier.
            await using var drop = new NpgsqlCommand($"drop schema if exists {Quote(schema)} cascade", conn);
            await drop.ExecuteNonQueryAsync();
        }

        await using var store = OpenStore(o, AutoCreate.All);
        await store.Storage.ApplyAllConfiguredChangesToDatabaseAsync();
        return new { martenVersion = MartenVersion, shape = o["shape"], schema };
    }

    /// <summary>
    /// Migrate an EXISTING schema to the shape, as a store with AutoCreate.CreateOrUpdate would: what a second store
    /// with other settings does to a schema it shares.
    /// </summary>
    private static async Task<object> ApplySchema(Dictionary<string, string> o)
    {
        await using var store = OpenStore(o, AutoCreate.CreateOrUpdate);
        var before = await store.Storage.CreateMigrationAsync();
        var planned = Describe(before);
        await store.Storage.ApplyAllConfiguredChangesToDatabaseAsync(AutoCreate.CreateOrUpdate);
        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], applied = planned };
    }

    /// <summary>
    /// Two stores with different event settings on one schema, in one process, in the order of Marten's own test
    /// always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created (#43): the
    /// first store ensures its event storage and applies, the second ensures, applies and asserts, and then the
    /// first asserts again. Each step answers with what it threw, as data, and with the parameter lists of
    /// mt_quick_append_events as the catalog holds them after it.
    /// --in: { "second": shape } builds both stores from shapes (the first is --shape), with AutoCreate.All.
    /// --in: { "as": "marten-test", ... } builds them as that test does, with no shape: the first as the test
    /// harness's StoreOptions(...) (AutoCreate.All, NameDataLength 100, both Enable flags on, the metadata settings
    /// of "firstMetadata", by default all four), the second as SeparateStore(...) (a plain StoreOptions with the
    /// schema name, DisableNpgsqlLogging, both Enable flags off, AutoCreate left at Marten's default, the metadata
    /// settings of "secondMetadata", by default none set). "secondAutoCreate": "All" and "eventTypes": true are
    /// there to tell which difference from the test changes the answer. The metadata bits are 1 correlation,
    /// 2 causation, 4 headers, 8 user name; -1 leaves Marten's defaults untouched.
    /// </summary>
    private static async Task<object> TwoStoreApply(Dictionary<string, string> o)
    {
        var schema = o["schema"];
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using (var conn = new NpgsqlConnection(ConnectionString(o)))
        {
            await conn.OpenAsync();
            // The schema name is the harness's own (interop_*), quoted as an identifier.
            await using var drop = new NpgsqlCommand($"drop schema if exists {Quote(schema)} cascade", conn);
            await drop.ExecuteNonQueryAsync();
        }

        async Task<List<string>> FunctionForms()
        {
            var forms = new List<string>();
            await using var conn = new NpgsqlConnection(ConnectionString(o));
            await conn.OpenAsync();
            await using var command = new NpgsqlCommand(
                "select pg_get_function_identity_arguments(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace " +
                "where n.nspname = $1 and p.proname = 'mt_quick_append_events' order by 1", conn);
            command.Parameters.AddWithValue(schema);
            await using var reader = await command.ExecuteReaderAsync();
            while (await reader.ReadAsync()) forms.Add(reader.GetString(0));
            return forms;
        }

        var steps = new List<object>();
        async Task Attempt(string step, Func<Task> action)
        {
            try
            {
                await action();
                steps.Add(new { step, ok = true, function = await FunctionForms() });
            }
            catch (Exception e)
            {
                var message = e.Message.Length > 400 ? e.Message[..400] : e.Message;
                steps.Add(new { step, ok = false, error = e.GetType().FullName, message, function = await FunctionForms() });
            }
        }

        static void Metadata(StoreOptions options, int bits)
        {
            if (bits < 0) return;
            options.Events.MetadataConfig.CorrelationIdEnabled = (bits & 1) != 0;
            options.Events.MetadataConfig.CausationIdEnabled = (bits & 2) != 0;
            options.Events.MetadataConfig.HeadersEnabled = (bits & 4) != 0;
            options.Events.MetadataConfig.UserNameEnabled = (bits & 8) != 0;
        }

        DocumentStore first;
        DocumentStore second;
        object configuration;
        if (request["as"]?.GetValue<string>() == "marten-test")
        {
            var firstMetadata = request["firstMetadata"]?.GetValue<int>() ?? 15;
            var secondMetadata = request["secondMetadata"]?.GetValue<int>() ?? -1;
            var secondAutoCreate = request["secondAutoCreate"]?.GetValue<string>() ?? "default";
            var eventTypes = request["eventTypes"]?.GetValue<bool>() ?? false;

            // Marten.Testing's OneOffConfigurationsContext.StoreOptions(...)
            var firstOptions = new StoreOptions();
            firstOptions.Connection(ConnectionString(o));
            firstOptions.AutoCreateSchemaObjects = AutoCreate.All;
            firstOptions.NameDataLength = 100;
            firstOptions.DatabaseSchemaName = schema;
            firstOptions.Events.EnableAdvancedAsyncTracking = true;
            firstOptions.Events.EnableEventSkippingInProjectionsOrSubscriptions = true;
            Metadata(firstOptions, firstMetadata);
            if (eventTypes) firstOptions.Events.AddEventType<TaskStarted>();
            first = new DocumentStore(firstOptions);

            // Marten.Testing's OneOffConfigurationsContext.SeparateStore(...)
            var secondOptions = new StoreOptions { DatabaseSchemaName = schema };
            secondOptions.Connection(ConnectionString(o));
            secondOptions.DisableNpgsqlLogging = true;
            secondOptions.Events.EnableAdvancedAsyncTracking = false;
            secondOptions.Events.EnableEventSkippingInProjectionsOrSubscriptions = false;
            Metadata(secondOptions, secondMetadata);
            if (secondAutoCreate == "All") secondOptions.AutoCreateSchemaObjects = AutoCreate.All;
            if (eventTypes) secondOptions.Events.AddEventType<TaskStarted>();
            second = new DocumentStore(secondOptions);
            configuration = new
            {
                @as = "marten-test", firstMetadata, secondMetadata, secondAutoCreate = secondOptions.AutoCreateSchemaObjects.ToString(), eventTypes,
                firstAppendMode = firstOptions.Events.AppendMode.ToString(), secondAppendMode = secondOptions.Events.AppendMode.ToString(),
                secondCorrelationIdEnabled = secondOptions.Events.MetadataConfig.CorrelationIdEnabled,
                secondHeadersEnabled = secondOptions.Events.MetadataConfig.HeadersEnabled
            };
        }
        else
        {
            var other = new Dictionary<string, string>(o) { ["shape"] = request["second"]!.GetValue<string>() };
            first = OpenStore(o, AutoCreate.All);
            second = OpenStore(other, AutoCreate.All);
            configuration = new { first = o["shape"], second = other["shape"], autoCreate = "All" };
        }

        await using var disposeFirst = first;
        await using var disposeSecond = second;
        await Attempt("first ensures the event storage", async () => await first.Storage.Database.EnsureStorageExistsAsync(typeof(JasperFx.Events.IEvent)));
        await Attempt("first applies", () => first.Storage.ApplyAllConfiguredChangesToDatabaseAsync());
        await Attempt("second ensures the event storage", async () => await second.Storage.Database.EnsureStorageExistsAsync(typeof(JasperFx.Events.IEvent)));
        await Attempt("second applies", () => second.Storage.ApplyAllConfiguredChangesToDatabaseAsync());
        await Attempt("second asserts", () => second.Storage.Database.AssertDatabaseMatchesConfigurationAsync());
        await Attempt("first asserts", () => first.Storage.Database.AssertDatabaseMatchesConfigurationAsync());
        return new { martenVersion = MartenVersion, configuration, schema, steps };
    }

    /// <summary>
    /// Marten's own verdict on a schema it did not necessarily create: the deltas between the shape's configuration
    /// and the database. Empty means .NET Marten would run on it without changing anything.
    /// </summary>
    private static async Task<object> AssertSchema(Dictionary<string, string> o)
    {
        await using var store = OpenStore(o);
        var migration = await store.Storage.CreateMigrationAsync();
        return Describe(migration);
    }

    /// <summary>
    /// What Marten does with a shape that may not be buildable (#42): drop the schema (unless --in says keep), then
    /// build the store, write its script and apply it, and answer with how far that got and the exception that stopped
    /// it, as data. The script's statements that name the tables asked for (--in: { tables: [...], keep: bool }) are
    /// in the answer, and so is Marten's own check of the schema once it is applied.
    /// </summary>
    private static async Task<object> ProbeSchema(Dictionary<string, string> o)
    {
        var schema = o["schema"];
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var tables = request["tables"]!.AsArray().Select(x => x!.GetValue<string>()).ToArray();
        if (request["keep"]?.GetValue<bool>() != true)
        {
            await using var conn = new NpgsqlConnection(ConnectionString(o));
            await conn.OpenAsync();
            await using var drop = new NpgsqlCommand($"drop schema if exists {Quote(schema)} cascade", conn);
            await drop.ExecuteNonQueryAsync();
        }

        var stage = "configure";
        string[] statements = [];
        try
        {
            await using var store = OpenStore(o, AutoCreate.All);
            stage = "script";
            var script = store.Storage.ToDatabaseScript();
            statements = script.Split(';')
                .Select(x => string.Join(" ", x.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries)))
                .Where(x => tables.Any(t => x.Contains(t, StringComparison.OrdinalIgnoreCase)))
                .Where(x => x.Contains("CREATE TABLE", StringComparison.OrdinalIgnoreCase) || x.Contains("ADD CONSTRAINT", StringComparison.OrdinalIgnoreCase))
                .ToArray();
            stage = "apply";
            await store.Storage.ApplyAllConfiguredChangesToDatabaseAsync();
            // Marten's own check of the schema it has just applied: a failure here is reported as the stage "check"
            stage = "check";
            var after = await store.Storage.CreateMigrationAsync();
            stage = "applied";
            return new { martenVersion = MartenVersion, shape = o["shape"], schema, stage, statements, afterApply = Describe(after) };
        }
        catch (Exception e)
        {
            Exception? at = e;
            PostgresException? postgres = null;
            while (at != null && postgres == null) { postgres = at as PostgresException; at = at.InnerException; }
            return new
            {
                martenVersion = MartenVersion, shape = o["shape"], schema, stage, statements,
                error = e.GetType().FullName, message = e.Message, sqlState = postgres?.SqlState, postgresMessage = postgres?.MessageText
            };
        }
    }

    private static object Describe(Weasel.Core.SchemaMigration migration) => new
    {
        martenVersion = MartenVersion,
        difference = migration.Difference.ToString(),
        deltas = migration.Deltas
            .Where(d => d.Difference != Weasel.Core.SchemaPatchDifference.None)
            .Select(d => new { name = d.SchemaObject.Identifier.QualifiedName, difference = d.Difference.ToString() })
            .ToArray(),
        updateSql = UpdateSql(migration)
    };

    private static string UpdateSql(Weasel.Core.SchemaMigration migration)
    {
        if (migration.Difference == Weasel.Core.SchemaPatchDifference.None) return "";
        var writer = new StringWriter();
        migration.WriteAllUpdates(writer, new Weasel.Postgresql.PostgresqlMigrator(), AutoCreate.All);
        return writer.ToString();
    }

    /// <summary>
    /// Write the fixture streams and documents through Marten's own session, and answer with their ids. The values
    /// are <see cref="FixtureData"/>'s; the JVM test holds the expected stored form.
    /// </summary>
    private static async Task<object> WriteFixtures(Dictionary<string, string> o)
    {
        await using var store = OpenStore(o);
        var metadata = store.Options.Events.MetadataConfig;

        var task = Guid.NewGuid();
        var odd = Guid.NewGuid();
        var user = Guid.NewGuid();

        await using (var session = store.LightweightSession())
        {
            if (metadata.CorrelationIdEnabled) session.CorrelationId = "corr-7";
            if (metadata.CausationIdEnabled) session.CausationId = "cause-3";
            if (metadata.UserNameEnabled) session.LastModifiedBy = "interop-user";
            if (metadata.HeadersEnabled)
            {
                session.SetHeader("region", "eu-west");
                session.SetHeader("attempt", 2);
            }

            // A typed stream: mt_streams.type carries the aggregate's alias.
            session.Events.StartStream<TaskSummary>(task, FixtureData.Started(), FixtureData.Noted(1), FixtureData.Noted(2));
            // An untyped stream, with the event names that test the alias rules.
            session.Events.StartStream(odd, new HTTPRequestLogged("/health", 200), new Shipment.Dispatched("DHL"));
            session.Store(FixtureData.User(user));
            await session.SaveChangesAsync();
        }

        // A second commit on the first stream, so its version moves past the first append.
        await using (var session = store.LightweightSession())
        {
            session.Events.Append(task, FixtureData.Completed());
            await session.SaveChangesAsync();
        }

        return new
        {
            martenVersion = MartenVersion,
            shape = o["shape"],
            schema = o["schema"],
            taskStream = task,
            oddNamesStream = odd,
            user
        };
    }

    /// <summary>
    /// Read streams and documents back through Marten, whoever wrote them. --in: { "streams": [guid], "users": [guid] }.
    /// A stream Marten cannot read is reported with the exception, not thrown.
    /// </summary>
    private static async Task<object> Read(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        await using var session = store.QuerySession();

        var streams = new List<object>();
        foreach (var node in request["streams"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<Guid>();
            try
            {
                var state = await session.Events.FetchStreamStateAsync(id);
                var events = await session.Events.FetchStreamAsync(id);
                var summary = await session.Events.AggregateStreamAsync<TaskSummary>(id);
                streams.Add(new
                {
                    id,
                    version = state?.Version,
                    aggregateType = state?.AggregateType?.Name,
                    isArchived = state?.IsArchived,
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
                        // The event as .NET holds it after deserializing, written by the report's serializer.
                        data = JsonSerializer.SerializeToNode(e.Data, e.Data.GetType(), Report)
                    }).ToArray(),
                    summary
                });
            }
            catch (Exception e)
            {
                streams.Add(new { id, error = e.GetType().FullName, message = e.Message });
            }
        }

        var users = new List<object?>();
        foreach (var node in request["users"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<Guid>();
            try
            {
                var user = await session.LoadAsync<InteropUser>(id);
                var metadata = user == null ? null : await session.MetadataForAsync(user);
                users.Add(new
                {
                    id,
                    found = user != null,
                    document = user,
                    version = metadata?.CurrentVersion,
                    dotNetType = metadata?.DotNetType
                });
            }
            catch (Exception e)
            {
                users.Add(new { id, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], streams, users };
    }

    /// <summary>
    /// Store the #34 documents through Marten, one commit per entry, and report the revision or version Marten then
    /// reads. --in: { "ledgers": [{ "id", "owner", "balance" }], "notes": [{ "tenant", "id", "text" }],
    /// "tenantLedgers": [{ "tenant", "id", "owner", "balance" }] }. An entry Marten cannot store is reported, not thrown.
    /// </summary>
    private static async Task<object> WriteDocuments(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var ledgers = new List<object>();
        foreach (var node in request["ledgers"]?.AsArray() ?? [])
        {
            var id = node!["id"]!.GetValue<Guid>();
            try
            {
                await using var session = store.LightweightSession();
                var ledger = new InteropLedger { Id = id, Owner = node["owner"]!.GetValue<string>(), Balance = node["balance"]!.GetValue<int>() };
                session.Store(ledger);
                await session.SaveChangesAsync();
                ledgers.Add(new { id, revision = (await session.MetadataForAsync(ledger))?.CurrentRevision });
            }
            catch (Exception e)
            {
                ledgers.Add(new { id, error = e.GetType().FullName, message = e.Message });
            }
        }

        var notes = new List<object>();
        foreach (var node in request["notes"]?.AsArray() ?? [])
        {
            var tenant = node!["tenant"]!.GetValue<string>();
            var id = node["id"]!.GetValue<string>();
            try
            {
                await using var session = store.LightweightSession(tenant);
                var note = new InteropNote { Id = id, Text = node["text"]!.GetValue<string>() };
                session.Store(note);
                await session.SaveChangesAsync();
                notes.Add(new { tenant, id, version = (await session.MetadataForAsync(note))?.CurrentVersion });
            }
            catch (Exception e)
            {
                notes.Add(new { tenant, id, error = e.GetType().FullName, message = e.Message });
            }
        }

        var tenantLedgers = new List<object>();
        foreach (var node in request["tenantLedgers"]?.AsArray() ?? [])
        {
            var tenant = node!["tenant"]!.GetValue<string>();
            var id = node["id"]!.GetValue<Guid>();
            try
            {
                await using var session = store.LightweightSession(tenant);
                var ledger = new InteropTenantLedger { Id = id, Owner = node["owner"]!.GetValue<string>(), Balance = node["balance"]!.GetValue<int>() };
                session.Store(ledger);
                await session.SaveChangesAsync();
                tenantLedgers.Add(new { tenant, id, revision = (await session.MetadataForAsync(ledger))?.CurrentRevision });
            }
            catch (Exception e)
            {
                tenantLedgers.Add(new { tenant, id, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], ledgers, notes, tenantLedgers };
    }

    /// <summary>
    /// Load the #34 documents through Marten, whoever wrote them, with Marten's metadata for each.
    /// --in: { "ledgers": [guid], "notes": [{ "tenant", "id" }], "tenantLedgers": [{ "tenant", "id" }] }.
    /// </summary>
    private static async Task<object> ReadDocuments(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var ledgers = new List<object>();
        foreach (var node in request["ledgers"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<Guid>();
            try
            {
                await using var session = store.QuerySession();
                var ledger = await session.LoadAsync<InteropLedger>(id);
                var metadata = ledger == null ? null : await session.MetadataForAsync(ledger);
                ledgers.Add(new { id, found = ledger != null, document = ledger, revision = metadata?.CurrentRevision, dotNetType = metadata?.DotNetType });
            }
            catch (Exception e)
            {
                ledgers.Add(new { id, error = e.GetType().FullName, message = e.Message });
            }
        }

        var notes = new List<object>();
        foreach (var node in request["notes"]?.AsArray() ?? [])
        {
            var tenant = node!["tenant"]!.GetValue<string>();
            var id = node["id"]!.GetValue<string>();
            try
            {
                await using var session = store.QuerySession(tenant);
                var note = await session.LoadAsync<InteropNote>(id);
                var metadata = note == null ? null : await session.MetadataForAsync(note);
                notes.Add(new { tenant, id, found = note != null, document = note, version = metadata?.CurrentVersion, tenantId = metadata?.TenantId });
            }
            catch (Exception e)
            {
                notes.Add(new { tenant, id, error = e.GetType().FullName, message = e.Message });
            }
        }

        var tenantLedgers = new List<object>();
        foreach (var node in request["tenantLedgers"]?.AsArray() ?? [])
        {
            var tenant = node!["tenant"]!.GetValue<string>();
            var id = node["id"]!.GetValue<Guid>();
            try
            {
                await using var session = store.QuerySession(tenant);
                var ledger = await session.LoadAsync<InteropTenantLedger>(id);
                var metadata = ledger == null ? null : await session.MetadataForAsync(ledger);
                tenantLedgers.Add(new { tenant, id, found = ledger != null, document = ledger, revision = metadata?.CurrentRevision, tenantId = metadata?.TenantId });
            }
            catch (Exception e)
            {
                tenantLedgers.Add(new { tenant, id, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], ledgers, notes, tenantLedgers };
    }

    /// <summary>
    /// Numeric ids through HiLo (#38), in ONE store for the whole run, so that the store keeps the block it holds
    /// from one step to the next; another run is another store, which reserves a block of its own.
    /// --in: { "steps": [{ "op": "store" | "load" | "reset-floor", "kind": "counter" | "tally" | "bill" | "parcel",
    /// "names": [...], "ids": [...], "floor": n }] }. "store" stores one new document per name in one session, each
    /// with its id left at its default, and reports the ids Marten assigned; "load" reports the name stored under
    /// each id, or null; "reset-floor" is Advanced.ResetHiloSequenceFloor.
    /// </summary>
    private static async Task<object> NumericIds(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var steps = new List<object>();
        foreach (var node in request["steps"]?.AsArray() ?? [])
        {
            var op = node!["op"]!.GetValue<string>();
            var kind = node["kind"]!.GetValue<string>();
            switch (op)
            {
                case "store":
                {
                    var names = node["names"]!.AsArray().Select(n => n!.GetValue<string>()).ToArray();
                    await using var session = store.LightweightSession();
                    long[] ids;
                    switch (kind)
                    {
                        case "counter":
                        {
                            var documents = names.Select(n => new InteropCounter { Name = n }).ToArray();
                            session.Store(documents);
                            await session.SaveChangesAsync();
                            ids = documents.Select(d => (long)d.Id).ToArray();
                            break;
                        }
                        case "tally":
                        {
                            var documents = names.Select(n => new InteropTally { Name = n }).ToArray();
                            session.Store(documents);
                            await session.SaveChangesAsync();
                            ids = documents.Select(d => d.Id).ToArray();
                            break;
                        }
                        case "bill":
                        {
                            var documents = names.Select(n => new InteropBill { Customer = n }).ToArray();
                            session.Store(documents);
                            await session.SaveChangesAsync();
                            ids = documents.Select(d => (long)d.Id.Value).ToArray();
                            break;
                        }
                        case "parcel":
                        {
                            var documents = names.Select(n => new InteropParcel { Destination = n }).ToArray();
                            session.Store(documents);
                            await session.SaveChangesAsync();
                            ids = documents.Select(d => d.Id.Value).ToArray();
                            break;
                        }
                        default: throw new ArgumentException($"Unknown kind '{kind}'");
                    }

                    steps.Add(new { op, kind, ids });
                    break;
                }
                case "load":
                {
                    var ids = node["ids"]!.AsArray().Select(n => n!.GetValue<long>()).ToArray();
                    await using var session = store.QuerySession();
                    var names = new List<string?>();
                    foreach (var id in ids)
                    {
                        names.Add(kind switch
                        {
                            "counter" => (await session.LoadAsync<InteropCounter>((int)id))?.Name,
                            "tally" => (await session.LoadAsync<InteropTally>(id))?.Name,
                            "bill" => (await session.LoadAsync<InteropBill>((object)new InteropBillNumber((int)id)))?.Customer,
                            "parcel" => (await session.LoadAsync<InteropParcel>((object)new InteropParcelNumber(id)))?.Destination,
                            _ => throw new ArgumentException($"Unknown kind '{kind}'")
                        });
                    }

                    steps.Add(new { op, kind, ids, names });
                    break;
                }
                case "reset-floor":
                {
                    var floor = node["floor"]!.GetValue<long>();
                    switch (kind)
                    {
                        case "counter": await store.Advanced.ResetHiloSequenceFloor<InteropCounter>(floor); break;
                        case "tally": await store.Advanced.ResetHiloSequenceFloor<InteropTally>(floor); break;
                        case "bill": await store.Advanced.ResetHiloSequenceFloor<InteropBill>(floor); break;
                        default: throw new ArgumentException($"Unknown kind '{kind}'");
                    }

                    steps.Add(new { op, kind, floor });
                    break;
                }
                default: throw new ArgumentException($"Unknown op '{op}'");
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], steps };
    }

    /// <summary>
    /// The public session calls of #36 through Marten, each in a session and a commit of its own, in the order given.
    /// --in: { "calls": [{ "kind": "coupon" | "day", "op": "store" | "insert" | "update" | "delete" | "delete-by-id",
    /// "id", "description", "percentOff", "orders" }] }: a coupon's id is a Guid, a day's is yyyy-MM-dd. A call Marten
    /// refuses is reported with the exception's type, not thrown.
    /// </summary>
    private static async Task<object> DocumentCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var kind = node!["kind"]!.GetValue<string>();
            var op = node["op"]!.GetValue<string>();
            var id = node["id"]!.GetValue<string>();
            try
            {
                await using var session = store.LightweightSession();
                if (kind == "coupon")
                {
                    var coupon = new InteropCoupon
                    {
                        Id = new InteropCouponCode(Guid.Parse(id)),
                        Description = node["description"]?.GetValue<string>() ?? "",
                        PercentOff = node["percentOff"]?.GetValue<int>() ?? 0
                    };
                    switch (op)
                    {
                        case "store": session.Store(coupon); break;
                        case "insert": session.Insert(coupon); break;
                        case "update": session.Update(coupon); break;
                        case "delete": session.Delete(coupon); break;
                        case "delete-by-id": session.Delete<InteropCoupon>((object)coupon.Id); break;
                        default: throw new ArgumentException($"Unknown op '{op}'");
                    }
                }
                else if (kind == "day")
                {
                    var total = new InteropDailyTotal
                    {
                        Id = DateOnly.ParseExact(id, "yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture),
                        Orders = node["orders"]?.GetValue<int>() ?? 0
                    };
                    switch (op)
                    {
                        case "store": session.Store(total); break;
                        case "insert": session.Insert(total); break;
                        case "update": session.Update(total); break;
                        case "delete": session.Delete(total); break;
                        case "delete-by-id": session.Delete<InteropDailyTotal>((object)total.Id); break;
                        default: throw new ArgumentException($"Unknown op '{op}'");
                    }
                }
                else throw new ArgumentException($"Unknown kind '{kind}'");

                await session.SaveChangesAsync();
                calls.Add(new { kind, op, id });
            }
            catch (Exception e)
            {
                calls.Add(new { kind, op, id, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls };
    }

    // #42: writes against the duplicated-field shapes' documents, each call one session and one commit (or one bulk
    // insert). --in: { "calls": [{ "op", "kind", "tenant", "mode", "id", "patch", "documents": ["<the document's JSON>"] }] }.
    // "op" is store, insert, update, bulk (with "mode", a Weasel.Core.BulkInsertMode by name) or patch (with "id" and
    // "patch", a named patch). A document is the JSON a store keeps for it, read with the store's own serializer.
    // The answer names the exception a call raises, with PostgreSQL's SQLSTATE and message under it.
    private static async Task<object> DuplicatedCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var op = node!["op"]!.GetValue<string>();
            var kind = node["kind"]!.GetValue<string>();
            try
            {
                switch (kind)
                {
                    case "duplicated": await DuplicatedCall<InteropDuplicated>(store, op, node); break;
                    case "list": await DuplicatedCall<InteropDuplicatedList>(store, op, node); break;
                    case "letter": await DuplicatedCall<InteropDuplicatedLetter>(store, op, node); break;
                    case "tenant": await DuplicatedCall<InteropDuplicatedTenant>(store, op, node); break;
                    case "animal": await DuplicatedCall<InteropDuplicatedAnimal>(store, op, node); break;
                    case "dog": await DuplicatedCall<InteropDuplicatedDog>(store, op, node); break;
                    case "annotated": await DuplicatedCall<InteropDuplicatedAnnotated>(store, op, node); break;
                    default: throw new ArgumentException($"Unknown kind '{kind}'");
                }

                calls.Add(new { op, kind });
            }
            catch (Exception e)
            {
                var postgres = e as PostgresException ?? e.InnerException as PostgresException;
                calls.Add(new
                {
                    op, kind, error = e.GetType().FullName, message = e.Message, inner = e.InnerException?.GetType().FullName,
                    innerMessage = e.InnerException?.Message, sqlState = postgres?.SqlState, constraint = postgres?.ConstraintName
                });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls };
    }

    private static async Task DuplicatedCall<T>(DocumentStore store, string op, JsonNode node) where T : notnull
    {
        var tenant = node["tenant"]?.GetValue<string>();
        var documents = (node["documents"]?.AsArray() ?? [])
            .Select(d => store.Serializer.FromJson<T>(new MemoryStream(System.Text.Encoding.UTF8.GetBytes(d!.GetValue<string>()))))
            .ToList();

        if (op == "bulk")
        {
            await Bulk(store, tenant, documents, Enum.Parse<Weasel.Core.BulkInsertMode>(node["mode"]!.GetValue<string>()), 1000);
            return;
        }

        await using var session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
        switch (op)
        {
            case "store": foreach (var d in documents) session.Store(d); break;
            case "insert": foreach (var d in documents) session.Insert(d); break;
            case "update": foreach (var d in documents) session.Update(d); break;
            case "patch": DuplicatedPatch(session, Guid.Parse(node["id"]!.GetValue<string>()), node["patch"]!.GetValue<string>()); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }

        await session.SaveChangesAsync();
    }

    // The named patches of #42, each on InteropDuplicated; DuplicatedFieldInteropTests applies the same ones on the JVM.
    private static void DuplicatedPatch(IDocumentSession session, Guid id, string patch)
    {
        var p = session.Patch<InteropDuplicated>(id);
        switch (patch)
        {
            // members of several kinds at once: a string, a number, a nested object, an array and a nullable number
            case "several":
                p.Set(x => x.Name, "patched").Increment(x => x.Number, 5).Set(x => x.Main, new InteropPart("swapped", 9))
                    .Append(x => x.Tags!, "more").Delete(x => x.MaybeNumber);
                break;
            case "shade": p.Set(x => x.Shade, InteropShade.Blue); break;
            case "happened-at": p.Set(x => x.HappenedAt, new DateTime(2027, 1, 2, 3, 4, 5, DateTimeKind.Utc)); break;
            // a member that is not duplicated: no column moves
            default: throw new ArgumentException($"Unknown patch '{patch}'");
        }
    }

    /// <summary>
    /// Load the #36 documents through Marten, whoever wrote them, with CheckExistsAsync for each.
    /// --in: { "coupons": [guid], "days": ["yyyy-MM-dd"] }.
    /// </summary>
    // #42: writes against the index shapes' documents. Each call is one session and one commit, of one document or
    // of several, in a tenant or in the default one; the answer names the exception a unique index raises.
    private static async Task<object> IndexCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var op = node!["op"]!.GetValue<string>();
            var tenant = node["tenant"]?.GetValue<string>();
            try
            {
                await using var session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                foreach (var d in node["documents"]!.AsArray())
                {
                    var kind = d!["kind"]!.GetValue<string>();
                    var id = Guid.Parse(d["id"]!.GetValue<string>());
                    string Text(string name) => d[name]?.GetValue<string>() ?? "";
                    int Number(string name) => d[name]?.GetValue<int>() ?? 0;
                    switch (kind)
                    {
                        case "indexed":
                            IndexWrite(session, op, new InteropIndexed
                            {
                                Id = id, Name = Text("name"), Email = Text("email"), Number = Number("number"),
                                OwnerId = d["ownerId"] == null ? Guid.Empty : Guid.Parse(Text("ownerId")),
                                Day = d["day"] == null ? default : DateOnly.ParseExact(Text("day"), "yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture)
                            });
                            break;
                        case "tenant-indexed":
                            IndexWrite(session, op, new InteropTenantIndexed { Id = id, Code = Text("code"), Serial = Text("serial"), Number = Number("number") });
                            break;
                        case "annotated":
                            IndexWrite(session, op, new InteropAnnotatedIndexed { Id = id, Number = Text("number"), Origin = Text("origin"), Destination = Text("destination") });
                            break;
                        default: throw new ArgumentException($"Unknown kind '{kind}'");
                    }
                }

                await session.SaveChangesAsync();
                calls.Add(new { op });
            }
            catch (Exception e)
            {
                var postgres = e as PostgresException ?? e.InnerException as PostgresException;
                calls.Add(new { op, error = e.GetType().FullName, message = e.Message, sqlState = postgres?.SqlState, constraint = postgres?.ConstraintName });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls };
    }

    private static void IndexWrite<T>(IDocumentSession session, string op, T document) where T : notnull
    {
        switch (op)
        {
            case "store": session.Store(document); break;
            case "insert": session.Insert(document); break;
            case "update": session.Update(document); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
    }

    // #42: writes against the foreign key shape's documents. Each call is one session and one commit of its steps, in
    // the order given: a step stores, inserts, updates or deletes one document. A call answers with the exception a
    // key raised, its SQLSTATE and the constraint PostgreSQL names.
    private static async Task<object> ForeignKeyCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var tenant = node!["tenant"]?.GetValue<string>();
            try
            {
                await using var session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                foreach (var d in node["steps"]!.AsArray())
                {
                    var op = d!["op"]!.GetValue<string>();
                    var kind = d["kind"]!.GetValue<string>();
                    var id = Guid.Parse(d["id"]!.GetValue<string>());
                    Guid? Reference(string name) => d[name] == null ? null : Guid.Parse(d[name]!.GetValue<string>());
                    switch (kind)
                    {
                        case "author":
                            ForeignKeyStep(session, op, id, new InteropFkAuthor { Id = id, Name = d["name"]?.GetValue<string>() ?? "" });
                            break;
                        case "book":
                            ForeignKeyStep(session, op, id, new InteropFkBook
                            {
                                Id = id, AuthorId = Reference("authorId"), EditorId = Reference("editorId"), SeriesId = d["seriesId"]?.GetValue<string>(),
                                CustomerCode = d["customerCode"]?.GetValue<int>(), Origin = new InteropFkOrigin { PublisherId = Reference("publisherId") }
                            });
                            break;
                        case "profile": ForeignKeyStep(session, op, id, new InteropFkProfile { Id = id }); break;
                        case "category": ForeignKeyStep(session, op, id, new InteropFkCategory { Id = id, ParentId = Reference("parentId") }); break;
                        case "annotated": ForeignKeyStep(session, op, id, new InteropFkAnnotated { Id = id, AuthorId = Reference("authorId") }); break;
                        case "tenant-parent": ForeignKeyStep(session, op, id, new InteropFkTenantParent { Id = id }); break;
                        case "tenant-child":
                            ForeignKeyStep(session, op, id, new InteropFkTenantChild { Id = id, ParentId = Reference("parentId"), OtherParentId = Reference("otherParentId") });
                            break;
                        case "tenant-note": ForeignKeyStep(session, op, id, new InteropFkTenantNote { Id = id, AuthorId = Reference("authorId") }); break;
                        case "late-tenant-child": ForeignKeyStep(session, op, id, new InteropFkLateTenantChild { Id = id, ParentId = Reference("parentId") }); break;
                        case "long-tenant-child":
                            ForeignKeyStep(session, op, id, new InteropFkLongTenantChildDocument { Id = id, LongParentId = Reference("longParentId") });
                            break;
                        // a sub-class, stored as the hierarchy's root type, as an application does
                        case "dog": ForeignKeyStep<InteropFkAnimal>(session, op, id, new InteropFkDog { Id = id, OwnerId = Reference("ownerId"), Name = "Rex" }); break;
                        case "leash": ForeignKeyStep(session, op, id, new InteropFkLeash { Id = id, AnimalId = Reference("animalId") }); break;
                        case "tag": ForeignKeyStep(session, op, id, new InteropFkTag { Id = id, DogId = Reference("dogId") }); break;
                        case "probe-twice": ForeignKeyStep(session, op, id, new InteropFkProbeTwice { Id = id, AuthorId = Reference("authorId") }); break;
                        case "probe-outside": ForeignKeyStep(session, op, id, new InteropFkProbeOutside { Id = id }); break;
                        case "probe-lone": ForeignKeyStep(session, op, id, new InteropFkProbeLone { Id = id, ParentId = Reference("parentId") }); break;
                        default: throw new ArgumentException($"Unknown kind '{kind}'");
                    }
                }

                await session.SaveChangesAsync();
                calls.Add(new { });
            }
            catch (Exception e)
            {
                var postgres = e as PostgresException ?? e.InnerException as PostgresException;
                calls.Add(new { error = e.GetType().FullName, message = e.Message, sqlState = postgres?.SqlState, constraint = postgres?.ConstraintName });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls };
    }

    // #42: Marten's own search operators against the search index shapes. The documents given are stored first, in one
    // session for each tenant, and then each search answers with the ids it found, in order: the full-text operators
    // read the index Marten resolves for the type, and NgramSearch the ngram index of the member.
    private static async Task<object> SearchCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        foreach (var group in (request["documents"]?.AsArray() ?? []).GroupBy(d => d!["tenant"]?.GetValue<string>()))
        {
            await using var session = group.Key == null ? store.LightweightSession() : store.LightweightSession(group.Key);
            foreach (var d in group)
            {
                var id = Guid.Parse(d!["id"]!.GetValue<string>());
                string Text(string name) => d[name]?.GetValue<string>() ?? "";
                switch (d["kind"]!.GetValue<string>())
                {
                    case "whole": session.Store(new InteropSearchWhole { Id = id, Title = Text("title") }); break;
                    case "article":
                        session.Store(new InteropSearchArticle
                        {
                            Id = id, Title = Text("title"), Body = Text("body"), Number = d["number"]?.GetValue<int>() ?? 0,
                            Origin = new InteropSearchOrigin { City = Text("city") }
                        });
                        break;
                    case "weighted":
                        session.Store(new InteropSearchWeighted
                        {
                            Id = id, Title = d["title"]?.GetValue<string>(), Tagline = d["tagline"]?.GetValue<string>(),
                            Description = d["description"]?.GetValue<string>(), Origin = new InteropSearchOrigin { City = Text("city") }
                        });
                        break;
                    case "duplicated": session.Store(new InteropSearchDuplicated { Id = id, Name = Text("name"), Label = Text("label"), Title = Text("title"), Later = Text("later") }); break;
                    case "tenant": session.Store(new InteropSearchTenant { Id = id, Title = Text("title") }); break;
                    case "post":
                        session.Store(new InteropSearchPost
                        {
                            Id = id, EnglishText = Text("englishText"), MoreEnglish = Text("moreEnglish"), ItalianText = Text("italianText"),
                            FrenchText = Text("frenchText"), Subject = Text("subject")
                        });
                        break;
                    default: throw new ArgumentException($"Unknown kind '{d["kind"]}'");
                }
            }

            await session.SaveChangesAsync();
        }

        var searches = new List<object>();
        foreach (var node in request["searches"]?.AsArray() ?? [])
        {
            var name = node!["name"]!.GetValue<string>();
            var term = node["term"]!.GetValue<string>();
            var tenant = node["tenant"]?.GetValue<string>();
            try
            {
                await using var session = tenant == null ? store.QuerySession() : store.QuerySession(tenant);
                IReadOnlyList<Guid> ids = name switch
                {
                    "whole-search" => await session.Query<InteropSearchWhole>().Where(x => x.Search(term)).Select(x => x.Id).ToListAsync(),
                    "article-search" => await session.Query<InteropSearchArticle>().Where(x => x.Search(term)).Select(x => x.Id).ToListAsync(),
                    "article-plain-italian" => await session.Query<InteropSearchArticle>().Where(x => x.PlainTextSearch(term, "italian")).Select(x => x.Id).ToListAsync(),
                    "article-ngram-title" => await session.Query<InteropSearchArticle>().Where(x => x.Title.NgramSearch(term)).Select(x => x.Id).ToListAsync(),
                    "article-ngram-city" => await session.Query<InteropSearchArticle>().Where(x => x.Origin.City.NgramSearch(term)).Select(x => x.Id).ToListAsync(),
                    "weighted-plain" => await session.Query<InteropSearchWeighted>().Where(x => x.PlainTextSearch(term)).Select(x => x.Id).ToListAsync(),
                    "duplicated-ngram-name" => await session.Query<InteropSearchDuplicated>().Where(x => x.Name.NgramSearch(term)).Select(x => x.Id).ToListAsync(),
                    "duplicated-search" => await session.Query<InteropSearchDuplicated>().Where(x => x.Search(term)).Select(x => x.Id).ToListAsync(),
                    "tenant-search" => await session.Query<InteropSearchTenant>().Where(x => x.Search(term)).Select(x => x.Id).ToListAsync(),
                    "post-search" => await session.Query<InteropSearchPost>().Where(x => x.Search(term)).Select(x => x.Id).ToListAsync(),
                    _ => throw new ArgumentException($"Unknown search '{name}'")
                };
                searches.Add(new { name, term, ids = ids.Select(x => x.ToString()).OrderBy(x => x).ToArray() });
            }
            catch (Exception e)
            {
                searches.Add(new { name, term, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], searches };
    }

    private static void ForeignKeyStep<T>(IDocumentSession session, string op, Guid id, T document) where T : notnull
    {
        switch (op)
        {
            case "store": session.Store(document); break;
            case "insert": session.Insert(document); break;
            case "update": session.Update(document); break;
            case "delete": session.Delete<T>(id); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
    }

    private static async Task<object> ReadCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        await using var session = store.QuerySession();

        var coupons = new List<object>();
        foreach (var node in request["coupons"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<Guid>();
            try
            {
                var code = new InteropCouponCode(id);
                var coupon = await session.LoadAsync<InteropCoupon>((object)code);
                var exists = await session.CheckExistsAsync<InteropCoupon>((object)code);
                coupons.Add(new { id, found = coupon != null, exists, description = coupon?.Description, percentOff = coupon?.PercentOff, wrappedId = coupon?.Id.Value });
            }
            catch (Exception e)
            {
                coupons.Add(new { id, error = e.GetType().FullName, message = e.Message });
            }
        }

        var days = new List<object>();
        foreach (var node in request["days"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<string>();
            try
            {
                var day = DateOnly.ParseExact(id, "yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
                var total = await session.LoadAsync<InteropDailyTotal>((object)day);
                var exists = await session.CheckExistsAsync<InteropDailyTotal>((object)day);
                days.Add(new { id, found = total != null, exists, orders = total?.Orders, day = total?.Id.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture) });
            }
            catch (Exception e)
            {
                days.Add(new { id, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], coupons, days };
    }

    /// <summary>
    /// The calls of #37 through Marten, each in a session and a commit of its own, in the order given: versions and
    /// revisions, soft delete, metadata, a hierarchy, and soft delete per tenant.
    /// --in: { "calls": [{ "kind", "op", "id", and what the kind takes }] }. "tenant" opens the session for a tenant;
    /// "correlationId", "causationId", "user", "headerKey" and "headerValue" are set on the session first. Every call
    /// answers with the document as Marten then has it; a call Marten refuses is reported with the exception's type.
    /// </summary>
    private static async Task<object> FeatureCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var kind = node!["kind"]!.GetValue<string>();
            var op = node["op"]!.GetValue<string>();
            var id = node["id"]!.GetValue<Guid>();
            var tenant = node["tenant"]?.GetValue<string>();
            try
            {
                await using var session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                if (node["correlationId"] != null) session.CorrelationId = node["correlationId"]!.GetValue<string>();
                if (node["causationId"] != null) session.CausationId = node["causationId"]!.GetValue<string>();
                if (node["user"] != null) session.LastModifiedBy = node["user"]!.GetValue<string>();
                if (node["headerKey"] != null) session.SetHeader(node["headerKey"]!.GetValue<string>(), node["headerValue"]!.GetValue<string>());

                var result = kind switch
                {
                    "contract" => await ContractCall(session, op, id, node),
                    "meter" => await MeterCall(session, op, id, node),
                    "ledger" => await LedgerCall(session, op, id, node),
                    "archive" => await ArchiveCall(session, op, id, node),
                    "tenant-archive" => await TenantArchiveCall(session, op, id, node),
                    "audit" => await AuditCall(session, op, id, node),
                    "vehicle" => await VehicleCall(session, op, id, node),
                    _ => throw new ArgumentException($"Unknown kind '{kind}'")
                };
                calls.Add(new { kind, op, id, tenant, result });
            }
            catch (Exception e)
            {
                calls.Add(new { kind, op, id, tenant, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls };
    }

    /// <summary>
    /// Marten's patching (#39), each call in a session and a commit of its own, in the order given.
    /// --in: { "calls": [{ "kind", "op", "id" }], "read": [ids of InteropPatched documents] }. "tenant" opens the
    /// session for a tenant; "correlationId", "causationId", "user", "headerKey" and "headerValue" are set on the
    /// session first. Kind "patched" stores the seed document ("seed", "seed-dotted") or applies one named patch to an
    /// InteropPatched (PatchOf); each other kind applies one fixed patch to a document of its type. A call Marten
    /// refuses is reported with the exception's type. "documents" answers each id of "read" with the document as
    /// Marten loads it and its serializer writes it again, or null.
    /// </summary>
    private static async Task<object> PatchCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var kind = node!["kind"]!.GetValue<string>();
            var op = node["op"]!.GetValue<string>();
            var id = node["id"]!.GetValue<string>();
            var tenant = node["tenant"]?.GetValue<string>();
            try
            {
                await using var session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                if (node["correlationId"] != null) session.CorrelationId = node["correlationId"]!.GetValue<string>();
                if (node["causationId"] != null) session.CausationId = node["causationId"]!.GetValue<string>();
                if (node["user"] != null) session.LastModifiedBy = node["user"]!.GetValue<string>();
                if (node["headerKey"] != null) session.SetHeader(node["headerKey"]!.GetValue<string>(), node["headerValue"]!.GetValue<string>());

                switch (kind)
                {
                    case "patched":
                        if (op == "seed") session.Store(InteropPatched.Seed(Guid.Parse(id)));
                        else if (op == "seed-dotted") session.Store(InteropPatched.Seed(Guid.Parse(id), dottedKey: true));
                        else PatchOf(session.Patch<InteropPatched>(Guid.Parse(id)), op);
                        break;
                    case "audit": session.Patch<InteropAudit>(Guid.Parse(id)).Set(x => x.Text, op); break;
                    case "meter": session.Patch<InteropMeter>(Guid.Parse(id)).Increment(x => x.Reading, 5); break;
                    case "ledger": session.Patch<InteropLedger>(Guid.Parse(id)).Increment(x => x.Balance, 5); break;
                    case "contract": session.Patch<InteropContract>(Guid.Parse(id)).Set(x => x.Terms, op); break;
                    case "archive": session.Patch<InteropArchive>(Guid.Parse(id)).Set(x => x.Title, op); break;
                    case "note": session.Patch<InteropNote>(id).Set(x => x.Text, op); break;
                    case "truck": session.Patch<InteropTruck>(Guid.Parse(id)).Increment(x => x.Axles); break;
                    case "vehicle": session.Patch<InteropVehicle>(Guid.Parse(id)).Set(x => x.Make, op); break;
                    default: throw new ArgumentException($"Unknown kind '{kind}'");
                }

                await session.SaveChangesAsync();
                calls.Add(new { kind, op, id, tenant });
            }
            catch (Exception e)
            {
                calls.Add(new { kind, op, id, tenant, error = e.GetType().FullName, message = e.Message });
            }
        }

        var documents = new Dictionary<string, string?>();
        await using (var query = store.QuerySession())
        {
            foreach (var node in request["read"]?.AsArray() ?? [])
            {
                var id = node!.GetValue<Guid>();
                var document = await query.LoadAsync<InteropPatched>(id);
                documents[id.ToString()] = document == null ? null : store.Serializer.ToJson(document);
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls, documents };
    }

    private static InteropPatchedPart NewPart() => new() { Code = "N-1", Size = 9, Note = "new" };

    /// <summary>
    /// One named patch of an InteropPatched. The JVM harness applies the same patch under the same name with a path
    /// where this has a member expression (PatchingInteropTests.patchOf): never change what a name means, add a name.
    /// </summary>
    private static void PatchOf(IPatchExpression<InteropPatched> patch, string op)
    {
        switch (op)
        {
            case "set": patch.Set(x => x.Name, "renamed"); break;
            case "set-deep": patch.Set(x => x.Part!.Size, 10); break;
            case "set-object": patch.Set(x => x.Part, NewPart()); break;
            case "set-null": patch.Set<InteropPatchedPart?>(x => x.Part, null); break;
            case "set-list": patch.Set(x => x.Tags, new List<string> { "x", "y" }); break;
            case "set-by-name": patch.Set("Legacy", 7); break;
            case "set-by-name-and-parent": patch.Set("Legacy", x => x.Part, "under the part"); break;
            case "duplicate": patch.Duplicate(x => x.Name, x => x.Alias!); break;
            case "duplicate-to-many": patch.Duplicate(x => x.Name, x => x.Alias!, x => x.Part!.Note!); break;
            case "increment-int": patch.Increment(x => x.Count); break;
            case "increment-int-by": patch.Increment(x => x.Count, 3); break;
            case "increment-long": patch.Increment(x => x.Total, 5L); break;
            case "increment-double": patch.Increment(x => x.Ratio, 2.4); break;
            case "increment-float": patch.Increment(x => x.Factor, 2.4f); break;
            case "increment-decimal": patch.Increment(x => x.Price, 2.4m); break;
            case "increment-dictionary": patch.Increment(x => x.Scores["north"], 2); break;
            case "increment-absent-key": patch.Increment(x => x.Scores["south"]); break;
            case "append": patch.Append(x => x.Numbers, 4); break;
            case "append-object": patch.Append(x => x.Parts, NewPart()); break;
            case "append-if-not-exists-present": patch.AppendIfNotExists(x => x.Numbers, 3); break;
            case "append-if-not-exists-absent": patch.AppendIfNotExists(x => x.Numbers, 4); break;
            case "append-key-value": patch.Append(x => x.PartsByKey, "second", NewPart()); break;
            case "append-key-value-over-a-key": patch.Append(x => x.PartsByKey, "first", NewPart()); break;
            case "append-key-value-if-not-exists-present": patch.AppendIfNotExists(x => x.PartsByKey, "first", NewPart()); break;
            case "append-key-value-if-not-exists-absent": patch.AppendIfNotExists(x => x.PartsByKey, "second", NewPart()); break;
            case "insert": patch.Insert(x => x.Tags, "c"); break;
            case "insert-at": patch.Insert(x => x.Tags, "c", 1); break;
            case "insert-past-the-end": patch.Insert(x => x.Tags, "c", 99); break;
            case "insert-object": patch.Insert(x => x.Parts, NewPart(), 0); break;
            case "insert-if-not-exists-present": patch.InsertIfNotExists(x => x.Tags, "a", 1); break;
            case "insert-if-not-exists-absent": patch.InsertIfNotExists(x => x.Tags, "c", 1); break;
            case "remove": patch.Remove(x => x.Numbers, 2); break;
            case "remove-all": patch.Remove(x => x.Numbers, 2, RemoveAction.RemoveAll); break;
            case "remove-object": patch.Remove(x => x.Parts, new InteropPatchedPart { Code = "A-1", Size = 1 }); break;
            case "remove-key": patch.Remove(x => x.PartsByKey, "first"); break;
            case "rename": patch.Rename("Name", x => x.Alias!); break;
            case "rename-deep": patch.Rename("Code", x => x.Part!.Note!); break;
            case "delete": patch.Delete(x => x.Alias); break;
            case "delete-deep": patch.Delete(x => x.Part!.Note); break;
            case "delete-by-name": patch.Delete("Name"); break;
            case "delete-by-name-and-parent": patch.Delete("Code", x => x.Part); break;
            case "chain": patch.Set(x => x.Count, 10).Increment(x => x.Count, 10).Append(x => x.Tags, "z").Delete(x => x.Alias); break;
            case "empty": break;
            // measured, not compared: what Marten does with each
            case "rename-absent": patch.Rename("NeverStored", x => x.Alias!); break;
            case "duplicate-absent": patch.Delete(x => x.Alias).Duplicate(x => x.Alias!, x => x.Name); break;
            case "increment-dotted-key": patch.Increment(x => x.Scores["north.east"]); break;
            case "set-below-null": patch.Set<InteropPatchedPart?>(x => x.Part, null).Set(x => x.Part!.Size, 3); break;
            default: throw new ArgumentException($"Unknown patch '{op}'");
        }
    }

    /// <summary>Marten's metadata of a stored document, or null: what MetadataForAsync answers.</summary>
    private static async Task<object?> Metadata<T>(IDocumentSession session, T? document) where T : class
    {
        if (document == null) return null;
        var m = await session.MetadataForAsync(document);
        if (m == null) return null;
        return new
        {
            version = m.CurrentVersion, revision = m.CurrentRevision, lastModified = m.LastModified, createdAt = m.CreatedAt,
            dotNetType = m.DotNetType, documentType = m.DocumentType, deleted = m.Deleted, deletedAt = m.DeletedAt, tenantId = m.TenantId,
            correlationId = m.CorrelationId, causationId = m.CausationId, lastModifiedBy = m.LastModifiedBy, headers = m.Headers
        };
    }

    private static async Task<object> ContractCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        if (op == "load")
        {
            var loaded = await session.LoadAsync<InteropContract>(id);
            return new { found = loaded != null, terms = loaded?.Terms, version = loaded?.Version, metadata = await Metadata(session, loaded) };
        }

        var contract = new InteropContract { Id = id, Terms = node["terms"]?.GetValue<string>() ?? "", Version = node["version"]?.GetValue<Guid>() ?? Guid.Empty };
        switch (op)
        {
            case "store": session.Store(contract); break;
            case "update-expected-version": session.UpdateExpectedVersion(contract, node["expected"]!.GetValue<Guid>()); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { version = contract.Version };
    }

    private static async Task<object> MeterCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        if (op == "load")
        {
            var loaded = await session.LoadAsync<InteropMeter>(id);
            return new { found = loaded != null, reading = loaded?.Reading, version = loaded?.Version, metadata = await Metadata(session, loaded) };
        }

        var meter = new InteropMeter { Id = id, Reading = node["reading"]?.GetValue<int>() ?? 0, Version = node["version"]?.GetValue<int>() ?? 0 };
        switch (op)
        {
            case "store": session.Store(meter); break;
            case "update-revision": session.UpdateRevision(meter, node["revision"]!.GetValue<int>()); break;
            case "try-update-revision": session.TryUpdateRevision(meter, node["revision"]!.GetValue<int>()); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { version = meter.Version };
    }

    /// <summary>The #34 ledger, whose bigint revision has no member: a write at the revision the caller names.</summary>
    private static async Task<object> LedgerCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        if (op == "load")
        {
            var loaded = await session.LoadAsync<InteropLedger>(id);
            return new { found = loaded != null, owner = loaded?.Owner, balance = loaded?.Balance, metadata = await Metadata(session, loaded) };
        }

        var ledger = new InteropLedger { Id = id, Owner = node["owner"]?.GetValue<string>() ?? "", Balance = node["balance"]?.GetValue<int>() ?? 0 };
        switch (op)
        {
            case "store": session.Store(ledger); break;
            case "update-revision": session.UpdateRevision(ledger, node["revision"]!.GetValue<int>()); break;
            case "try-update-revision": session.TryUpdateRevision(ledger, node["revision"]!.GetValue<int>()); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { };
    }

    private static async Task<object> ArchiveCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        if (op == "load")
        {
            var loaded = await session.LoadAsync<InteropArchive>(id);
            return new
            {
                found = loaded != null, exists = await session.CheckExistsAsync<InteropArchive>(id), title = loaded?.Title, deleted = loaded?.Deleted,
                deletedAt = loaded?.DeletedAt, metadata = await Metadata(session, loaded)
            };
        }

        var archive = new InteropArchive { Id = id, Title = node["title"]?.GetValue<string>() ?? "" };
        switch (op)
        {
            case "store": session.Store(archive); break;
            case "delete": session.Delete(archive); break;
            case "delete-by-id": session.Delete<InteropArchive>(id); break;
            case "hard-delete": session.HardDelete(archive); break;
            case "hard-delete-by-id": session.HardDelete<InteropArchive>(id); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { deleted = archive.Deleted, deletedAt = archive.DeletedAt };
    }

    private static async Task<object> TenantArchiveCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        if (op == "load")
        {
            var loaded = await session.LoadAsync<InteropTenantArchive>(id);
            return new { found = loaded != null, title = loaded?.Title, tenantId = loaded?.TenantId, deleted = loaded?.Deleted, metadata = await Metadata(session, loaded) };
        }

        var archive = new InteropTenantArchive { Id = id, Title = node["title"]?.GetValue<string>() ?? "" };
        switch (op)
        {
            case "store": session.Store(archive); break;
            case "delete": session.Delete(archive); break;
            case "hard-delete-by-id": session.HardDelete<InteropTenantArchive>(id); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { };
    }

    private static async Task<object> AuditCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        if (op == "load")
        {
            var loaded = await session.LoadAsync<InteropAudit>(id);
            return new
            {
                found = loaded != null, text = loaded?.Text, correlationId = loaded?.CorrelationId, causationId = loaded?.CausationId,
                lastModifiedBy = loaded?.LastModifiedBy, lastModified = loaded?.LastModified, createdAt = loaded?.CreatedAt,
                metadata = await Metadata(session, loaded)
            };
        }

        var audit = new InteropAudit { Id = id, Text = node["text"]?.GetValue<string>() ?? "", CorrelationId = "on the document", LastModifiedBy = "on the document" };
        switch (op)
        {
            case "store": session.Store(audit); break;
            case "insert": session.Insert(audit); break;
            case "update": session.Update(audit); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { correlationId = audit.CorrelationId, causationId = audit.CausationId, lastModifiedBy = audit.LastModifiedBy };
    }

    private static async Task<object> VehicleCall(IDocumentSession session, string op, Guid id, JsonNode node)
    {
        var type = node["type"]?.GetValue<string>() ?? "vehicle";
        if (op == "load")
        {
            InteropVehicle? loaded = type switch
            {
                "vehicle" => await session.LoadAsync<InteropVehicle>(id),
                "truck" => await session.LoadAsync<InteropTruck>(id),
                "bus" => await session.LoadAsync<InteropBus>(id),
                "trailer" => await session.LoadAsync<InteropDepot.Trailer>(id),
                _ => throw new ArgumentException($"Unknown type '{type}'")
            };
            var number = loaded switch
            {
                InteropTruck truck => truck.Axles, InteropBus bus => bus.Seats, InteropDepot.Trailer trailer => trailer.Length, _ => (int?)null
            };
            return new { found = loaded != null, loadedAs = loaded?.GetType().Name, make = loaded?.Make, number, metadata = await Metadata(session, loaded) };
        }

        var make = node["make"]?.GetValue<string>() ?? "";
        var value = node["number"]?.GetValue<int>() ?? 0;
        InteropVehicle vehicle = type switch
        {
            "vehicle" => new InteropVehicle { Id = id, Make = make },
            "truck" => new InteropTruck { Id = id, Make = make, Axles = value },
            "bus" => new InteropBus { Id = id, Make = make, Seats = value },
            "trailer" => new InteropDepot.Trailer { Id = id, Make = make, Length = value },
            _ => throw new ArgumentException($"Unknown type '{type}'")
        };
        switch (op)
        {
            case "store": session.Store(vehicle); break;
            case "delete": session.Delete(vehicle); break;
            default: throw new ArgumentException($"Unknown op '{op}'");
        }
        await session.SaveChangesAsync();
        return new { };
    }

    /// <summary>
    /// Marten's bulk insert (#40), each call a bulk insert of its own, in the order given, on one store.
    /// --in: { "calls": [{ "kind", "mode", "tenant", "batchSize", "documents": [{ "id", "text", "number", "version", "kind", "correlationId" }] }],
    ///         "read": [{ "kind", "id", "tenant" }] }.
    /// "kind" names the document type the call is made for (BulkInsertAsync&lt;T&gt;); a document may name a kind of
    /// its own, a sub-class of the call's. Kind "mixed" goes through BulkInsertDocumentsAsync, every document naming
    /// its kind. "mode" is a Weasel.Core.BulkInsertMode by name. A document with no "id" keeps the type's empty id, so
    /// the answer shows what Marten assigned. Every call answers with its documents as they are after it (id and
    /// version member); a call Marten refuses adds the exception's type and the SQLSTATE under it. "documents" answers
    /// each entry of "read" with the document as Marten loads it and its metadata, or found = false.
    /// </summary>
    private static async Task<object> BulkCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var calls = new List<object>();
        foreach (var node in request["calls"]?.AsArray() ?? [])
        {
            var kind = node!["kind"]!.GetValue<string>();
            var mode = Enum.Parse<Weasel.Core.BulkInsertMode>(node["mode"]!.GetValue<string>());
            var tenant = node["tenant"]?.GetValue<string>();
            var batchSize = node["batchSize"]?.GetValue<int>() ?? 1000;
            var documents = node["documents"]!.AsArray().Select(d => BulkDocument(d!["kind"]?.GetValue<string>() ?? kind, d)).ToList();
            try
            {
                switch (kind)
                {
                    case "patched": await Bulk(store, tenant, documents.Cast<InteropPatched>().ToList(), mode, batchSize); break;
                    case "bare": await Bulk(store, tenant, documents.Cast<InteropBare>().ToList(), mode, batchSize); break;
                    case "note": await Bulk(store, tenant, documents.Cast<InteropNote>().ToList(), mode, batchSize); break;
                    case "ledger": await Bulk(store, tenant, documents.Cast<InteropLedger>().ToList(), mode, batchSize); break;
                    case "contract": await Bulk(store, tenant, documents.Cast<InteropContract>().ToList(), mode, batchSize); break;
                    case "meter": await Bulk(store, tenant, documents.Cast<InteropMeter>().ToList(), mode, batchSize); break;
                    case "archive": await Bulk(store, tenant, documents.Cast<InteropArchive>().ToList(), mode, batchSize); break;
                    case "tenant-archive": await Bulk(store, tenant, documents.Cast<InteropTenantArchive>().ToList(), mode, batchSize); break;
                    case "audit": await Bulk(store, tenant, documents.Cast<InteropAudit>().ToList(), mode, batchSize); break;
                    case "vehicle": await Bulk(store, tenant, documents.Cast<InteropVehicle>().ToList(), mode, batchSize); break;
                    case "truck": await Bulk(store, tenant, documents.Cast<InteropTruck>().ToList(), mode, batchSize); break;
                    case "counter": await Bulk(store, tenant, documents.Cast<InteropCounter>().ToList(), mode, batchSize); break;
                    case "mixed":
                        if (tenant == null) await store.BulkInsertDocumentsAsync(documents, mode, batchSize);
                        else await store.BulkInsertDocumentsAsync(tenant, documents, mode, batchSize);
                        break;
                    default: throw new ArgumentException($"Unknown kind '{kind}'");
                }

                calls.Add(new { kind, mode = mode.ToString(), tenant, documents = documents.Select(BulkAfter).ToList() });
            }
            catch (Exception e)
            {
                calls.Add(new
                {
                    kind, mode = mode.ToString(), tenant, error = e.GetType().FullName, message = e.Message, sqlState = SqlStateOf(e),
                    documents = documents.Select(BulkAfter).ToList()
                });
            }
        }

        var read = new List<object>();
        foreach (var node in request["read"]?.AsArray() ?? [])
        {
            var kind = node!["kind"]!.GetValue<string>();
            var id = node["id"]!.GetValue<string>();
            var tenant = node["tenant"]?.GetValue<string>();
            try
            {
                await using var session = tenant == null ? store.LightweightSession() : store.LightweightSession(tenant);
                read.Add(kind switch
                {
                    "patched" => await BulkRead<InteropPatched>(session, kind, id, Guid.Parse(id), x => x.Name, x => x.Count),
                    "bare" => await BulkRead<InteropBare>(session, kind, id, Guid.Parse(id), x => x.Text, _ => 0),
                    "note" => await BulkRead<InteropNote>(session, kind, id, id, x => x.Text, _ => 0),
                    "ledger" => await BulkRead<InteropLedger>(session, kind, id, Guid.Parse(id), x => x.Owner, x => x.Balance),
                    "contract" => await BulkRead<InteropContract>(session, kind, id, Guid.Parse(id), x => x.Terms, _ => 0),
                    "meter" => await BulkRead<InteropMeter>(session, kind, id, Guid.Parse(id), _ => "", x => x.Reading),
                    "archive" => await BulkRead<InteropArchive>(session, kind, id, Guid.Parse(id), x => x.Title, _ => 0),
                    "tenant-archive" => await BulkRead<InteropTenantArchive>(session, kind, id, Guid.Parse(id), x => x.Title, _ => 0),
                    "audit" => await BulkRead<InteropAudit>(session, kind, id, Guid.Parse(id), x => x.Text, _ => 0),
                    "vehicle" => await BulkRead<InteropVehicle>(session, kind, id, Guid.Parse(id), x => x.Make,
                        x => x is InteropTruck truck ? truck.Axles : x is InteropBus bus ? bus.Seats : 0),
                    "counter" => await BulkRead<InteropCounter>(session, kind, id, int.Parse(id), x => x.Name, _ => 0),
                    _ => throw new ArgumentException($"Unknown kind '{kind}'")
                });
            }
            catch (Exception e)
            {
                read.Add(new { kind, id, tenant, error = e.GetType().FullName, message = e.Message });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], calls, documents = read };
    }

    private static Task Bulk<T>(IDocumentStore store, string? tenant, IReadOnlyCollection<T> documents, Weasel.Core.BulkInsertMode mode, int batchSize)
        where T : notnull =>
        tenant == null ? store.BulkInsertAsync(documents, mode, batchSize) : store.BulkInsertAsync(tenant, documents, mode, batchSize);

    /// <summary>A document of <paramref name="kind"/> from its description: no "id" leaves the type's empty id.</summary>
    private static object BulkDocument(string kind, JsonNode d)
    {
        var id = d["id"]?.GetValue<string>();
        var guid = id == null ? Guid.Empty : Guid.TryParse(id, out var parsed) ? parsed : Guid.Empty;
        var text = d["text"]?.GetValue<string>() ?? "";
        var number = d["number"]?.GetValue<int>() ?? 0;
        var version = d["version"]?.GetValue<string>();
        return kind switch
        {
            "patched" => new InteropPatched { Id = guid, Name = text, Count = number },
            "bare" => new InteropBare { Id = guid, Text = text },
            "note" => new InteropNote { Id = id ?? "", Text = text },
            "ledger" => new InteropLedger { Id = guid, Owner = text, Balance = number },
            "contract" => new InteropContract { Id = guid, Terms = text, Version = version == null ? Guid.Empty : Guid.Parse(version) },
            "meter" => new InteropMeter { Id = guid, Reading = number, Version = version == null ? 0 : int.Parse(version) },
            "archive" => new InteropArchive { Id = guid, Title = text },
            "tenant-archive" => new InteropTenantArchive { Id = guid, Title = text },
            "audit" => new InteropAudit { Id = guid, Text = text, CorrelationId = d["correlationId"]?.GetValue<string>() ?? "" },
            "vehicle" => new InteropVehicle { Id = guid, Make = text },
            "truck" => new InteropTruck { Id = guid, Make = text, Axles = number },
            "bus" => new InteropBus { Id = guid, Make = text, Seats = number },
            "counter" => new InteropCounter { Id = id == null ? 0 : int.Parse(id), Name = text },
            _ => throw new ArgumentException($"Unknown kind '{kind}'")
        };
    }

    /// <summary>A document after a bulk insert: the id and the version member it then holds.</summary>
    private static object BulkAfter(object document) => new
    {
        type = document.GetType().Name,
        id = document switch
        {
            InteropPatched x => x.Id.ToString(),
            InteropBare x => x.Id.ToString(),
            InteropNote x => x.Id,
            InteropLedger x => x.Id.ToString(),
            InteropContract x => x.Id.ToString(),
            InteropMeter x => x.Id.ToString(),
            InteropArchive x => x.Id.ToString(),
            InteropTenantArchive x => x.Id.ToString(),
            InteropAudit x => x.Id.ToString(),
            InteropVehicle x => x.Id.ToString(),
            InteropCounter x => x.Id.ToString(System.Globalization.CultureInfo.InvariantCulture),
            _ => null
        },
        version = BulkVersionOf(document)
    };

    private static string? BulkVersionOf(object document) => document switch
    {
        InteropContract x => x.Version.ToString(),
        InteropMeter x => x.Version.ToString(System.Globalization.CultureInfo.InvariantCulture),
        _ => null
    };

    private static async Task<object> BulkRead<T>(IDocumentSession session, string kind, string id, object key, Func<T, string?> text, Func<T, int> number)
        where T : class
    {
        var loaded = await session.LoadAsync<T>(key);
        return new
        {
            kind, id, found = loaded != null, type = loaded?.GetType().Name, text = loaded == null ? null : text(loaded),
            number = loaded == null ? 0 : number(loaded), version = loaded == null ? null : BulkVersionOf(loaded),
            metadata = await Metadata(session, loaded)
        };
    }

    /// <summary>
    /// Append to streams in the shape's append mode, one commit per iteration, and report every outcome.
    /// --in: { "streams": [guid], "iterations": n, "eventsPerAppend": m, "numberFrom": k }.
    /// Each iteration appends to every stream in its own session; a failure is recorded and the loop goes on.
    /// </summary>
    private static async Task<object> Append(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var streams = request["streams"]!.AsArray().Select(n => n!.GetValue<Guid>()).ToArray();
        var iterations = request["iterations"]?.GetValue<int>() ?? 1;
        var eventsPerAppend = request["eventsPerAppend"]?.GetValue<int>() ?? 1;
        var number = request["numberFrom"]?.GetValue<int>() ?? 1;

        await using var store = OpenStore(o);
        var succeeded = 0;
        var failures = new List<object>();
        var clock = Stopwatch.StartNew();

        for (var i = 0; i < iterations; i++)
        {
            foreach (var stream in streams)
            {
                var events = Enumerable.Range(0, eventsPerAppend).Select(_ => (object)FixtureData.Noted(number++)).ToArray();
                try
                {
                    await using var session = store.LightweightSession();
                    session.Events.Append(stream, events);
                    await session.SaveChangesAsync();
                    succeeded++;
                }
                catch (Exception e)
                {
                    failures.Add(new
                    {
                        stream,
                        iteration = i,
                        exception = e.GetType().FullName,
                        sqlState = SqlStateOf(e),
                        message = e.Message.Length > 300 ? e.Message[..300] : e.Message
                    });
                }
            }
        }

        return new
        {
            martenVersion = MartenVersion,
            shape = o["shape"],
            appendMode = store.Options.Events.AppendMode.ToString(),
            succeeded,
            failed = failures.Count,
            failures,
            elapsedMs = clock.ElapsedMilliseconds
        };
    }

    /// <summary>
    /// The member-type matrix (#31) as Marten's own serializer writes it in the shape, BEFORE PostgreSQL stores it:
    /// the raw text, so number forms (1E+15, 12.50) can be compared, which jsonb would normalize. No database is used.
    /// </summary>
    private static object SerializeMatrix(Dictionary<string, string> o)
    {
        using var store = OpenStore(o);
        var serializer = store.Serializer;
        return new
        {
            martenVersion = MartenVersion,
            shape = o["shape"],
            enumStorage = serializer.EnumStorage.ToString(),
            casing = serializer.Casing.ToString(),
            @event = serializer.ToJson(MemberTypeData.Matrix()),
            document = serializer.ToJson(MemberTypeData.Document(MemberTypeData.Identifier))
        };
    }

    /// <summary>
    /// Read one member-type matrix event from JSON text with Marten's serializer and write it again: what Marten makes
    /// of a text the JVM wrote, with no database between them. --in: { "event": "json text" }.
    /// </summary>
    private static async Task<object> DeserializeMatrix(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var text = request["event"]!.GetValue<string>();
        using var store = OpenStore(o);
        var serializer = store.Serializer;
        try
        {
            using var stream = new MemoryStream(System.Text.Encoding.UTF8.GetBytes(text));
            var value = serializer.FromJson<MemberTypesRecorded>(stream);
            return new { ok = true, written = serializer.ToJson(value) };
        }
        catch (Exception e)
        {
            return new { ok = false, error = e.GetType().FullName, message = e.Message };
        }
    }

    /// <summary>
    /// What System.Text.Json's two naming policies, the ones Marten's Casing.CamelCase and Casing.SnakeCase use, make
    /// of each name. --in: { "names": [ ... ] }. No database.
    /// </summary>
    private static async Task<object> Naming(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        return new
        {
            names = request["names"]!.AsArray().Select(x => x!.GetValue<string>()).Select(name => new
            {
                name,
                camelCase = System.Text.Json.JsonNamingPolicy.CamelCase.ConvertName(name),
                snakeCase = System.Text.Json.JsonNamingPolicy.SnakeCaseLower.ConvertName(name)
            }).ToArray()
        };
    }

    /// <summary>
    /// Write the member-type matrix through Marten's session: one event on a new stream and one document.
    /// --in: { "stream": guid, "document": guid }.
    /// </summary>
    private static async Task<object> WriteMatrix(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var stream = request["stream"]!.GetValue<Guid>();
        var document = request["document"]!.GetValue<Guid>();

        await using var store = OpenStore(o);
        await using var session = store.LightweightSession();
        session.Events.StartStream(stream, MemberTypeData.Matrix());
        session.Store(MemberTypeData.Document(document));
        await session.SaveChangesAsync();

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], stream, document };
    }

    /// <summary>
    /// Read member-type matrix events and documents through Marten, whoever wrote them, and say whether each one is
    /// the value <see cref="MemberTypeData"/> holds. --in: { "streams": [guid], "documents": [guid] }.
    /// "equal" compares what Marten deserialized, serialized again by Marten's serializer, with the expected value
    /// serialized the same way, as JSON trees (a dictionary read back from jsonb has its keys in jsonb's order).
    /// </summary>
    private static async Task<object> ReadMatrix(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);
        await using var session = store.QuerySession();
        var serializer = store.Serializer;

        object Compare(object? actual, object expected)
        {
            var actualJson = serializer.ToJson(actual);
            var expectedJson = serializer.ToJson(expected);
            return new
            {
                equal = JsonNode.DeepEquals(JsonNode.Parse(actualJson), JsonNode.Parse(expectedJson)),
                actual = actualJson,
                expected = expectedJson
            };
        }

        var streams = new List<object>();
        foreach (var node in request["streams"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<Guid>();
            try
            {
                var events = await session.Events.FetchStreamAsync(id);
                var matrix = events.Select(e => e.Data).OfType<MemberTypesRecorded>().FirstOrDefault();
                streams.Add(new
                {
                    id,
                    count = events.Count,
                    eventTypeName = events.FirstOrDefault()?.EventTypeName,
                    clrType = events.FirstOrDefault()?.EventType.FullName,
                    comparison = Compare(matrix, MemberTypeData.Matrix()),
                    // A few members as .NET holds them, in the report's own format (enums by name)
                    status = matrix?.Status,
                    maybeStatus = matrix?.MaybeStatus,
                    priority = matrix?.Priority,
                    offsetMomentOffsetMinutes = matrix?.OffsetMoment.Offset.TotalMinutes,
                    utcMomentKind = matrix?.UtcMoment.Kind.ToString(),
                    localMomentKind = matrix?.LocalMoment.Kind.ToString(),
                    elapsedTicks = matrix?.Elapsed.Ticks,
                    outline = matrix?.Outline.GetType().Name,
                    renamed = matrix?.Renamed
                });
            }
            catch (Exception e)
            {
                streams.Add(new { id, error = e.GetType().FullName, message = e.ToString() });
            }
        }

        var documents = new List<object>();
        foreach (var node in request["documents"]?.AsArray() ?? [])
        {
            var id = node!.GetValue<Guid>();
            try
            {
                var document = await session.LoadAsync<MemberTypesDocument>(id);
                documents.Add(new
                {
                    id,
                    found = document != null,
                    comparison = Compare(document, MemberTypeData.Document(id)),
                    name = document?.Name,
                    revision = document?.Revision
                });
            }
            catch (Exception e)
            {
                documents.Add(new { id, error = e.GetType().FullName, message = e.ToString() });
            }
        }

        return new { martenVersion = MartenVersion, shape = o["shape"], schema = o["schema"], streams, documents };
    }

    /** The SQLSTATE of the PostgreSQL error at the bottom of an exception, however deep Marten wrapped it. */
    /// <summary>
    /// Raw SQL that reads (#41). The request (--in) holds "queries": each with a "name", a "kind" (a document type:
    /// patched, note, vehicle, truck, bus, archive, contract; or a scalar: string, int, long, guid), the "session"
    /// (lightweight, the default; identity; query), an optional "tenant", the "sql", its "parameters" (a string, a
    /// number, null, or {"guid": …}) and the "api": "query" (session.QueryAsync, the default; with "placeholder" its
    /// form with another character, with "named" {"text": …} an anonymous object with one member, text), "advanced"
    /// (AdvancedSql.QueryAsync of one type), "advanced-with-count" (a document and a long, each a row value) or
    /// "stream" (AdvancedSql.StreamAsync). Every query answers with its rows in the order Marten returned them, or
    /// with the exception's type, message and SQLSTATE. "sequences" then draws the next value of each, in order: by
    /// "name" as text, or with a "schema" through an object name; "long" picks NextSequenceValueAsLong.
    /// </summary>
    private static async Task<object> SqlCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        await using var store = OpenStore(o);

        var answers = new List<object>();
        foreach (var node in request["queries"]?.AsArray() ?? [])
        {
            var name = node!["name"]!.GetValue<string>();
            var kind = node["kind"]!.GetValue<string>();
            var tenant = node["tenant"]?.GetValue<string>();
            try
            {
                await using var session = (node["session"]?.GetValue<string>() ?? "lightweight") switch
                {
                    "lightweight" => tenant == null ? store.LightweightSession() : store.LightweightSession(tenant),
                    "identity" => tenant == null ? store.IdentitySession() : store.IdentitySession(tenant),
                    "query" => tenant == null ? store.QuerySession() : store.QuerySession(tenant),
                    var other => throw new ArgumentException($"Unknown session '{other}'")
                };
                var rows = kind switch
                {
                    "patched" => await SqlRows<InteropPatched>(session, node),
                    "note" => await SqlRows<InteropNote>(session, node),
                    "vehicle" => await SqlRows<InteropVehicle>(session, node),
                    "truck" => await SqlRows<InteropTruck>(session, node),
                    "bus" => await SqlRows<InteropBus>(session, node),
                    "archive" => await SqlRows<InteropArchive>(session, node),
                    "contract" => await SqlRows<InteropContract>(session, node),
                    "string" => await SqlRows<string>(session, node),
                    "int" => await SqlRows<int>(session, node),
                    "long" => await SqlRows<long>(session, node),
                    "guid" => await SqlRows<Guid>(session, node),
                    _ => throw new ArgumentException($"Unknown kind '{kind}'")
                };
                answers.Add(new { name, rows });
            }
            catch (Exception e)
            {
                answers.Add(new { name, error = e.GetType().FullName, message = e.Message, sqlState = SqlStateOf(e) });
            }
        }

        var sequences = new List<object>();
        foreach (var node in request["sequences"]?.AsArray() ?? [])
        {
            var name = node!["name"]!.GetValue<string>();
            var schemaName = node["schema"]?.GetValue<string>();
            var asLong = node["long"]?.GetValue<bool>() ?? false;
            try
            {
                await using var session = store.QuerySession();
                long value;
                if (schemaName == null) value = asLong ? await session.NextSequenceValueAsLong(name) : await session.NextSequenceValue(name);
                else
                {
                    var objectName = new Weasel.Postgresql.PostgresqlObjectName(schemaName, name);
                    value = asLong ? await session.NextSequenceValueAsLong(objectName) : await session.NextSequenceValue(objectName);
                }

                sequences.Add(new { name, schema = schemaName, value });
            }
            catch (Exception e)
            {
                sequences.Add(new { name, schema = schemaName, error = e.GetType().FullName, message = e.Message, sqlState = SqlStateOf(e) });
            }
        }

        return new { martenVersion = MartenVersion, queries = answers, sequences };
    }

    private static async Task<List<object>> SqlRows<T>(IQuerySession session, JsonNode node) where T : notnull
    {
        var sql = node["sql"]!.GetValue<string>();
        var parameters = (node["parameters"]?.AsArray() ?? []).Select(SqlParameter).ToArray();
        var rows = new List<object>();
        switch (node["api"]?.GetValue<string>() ?? "query")
        {
            case "query":
                IReadOnlyList<T> found;
                if (node["named"] is { } named) found = await session.QueryAsync<T>(sql, new { text = named["text"]?.GetValue<string>() });
                else if (node["placeholder"] is { } placeholder) found = await session.QueryAsync<T>(placeholder.GetValue<string>()[0], sql, parameters!);
                else found = await session.QueryAsync<T>(sql, parameters!);
                rows.AddRange(found.Select(x => SqlRow(x, null)));
                break;
            case "advanced":
                rows.AddRange((await session.AdvancedSql.QueryAsync<T>(sql, CancellationToken.None, parameters!)).Select(x => SqlRow(x, null)));
                break;
            case "advanced-with-count":
                rows.AddRange((await session.AdvancedSql.QueryAsync<T, long>(sql, CancellationToken.None, parameters!)).Select(x => SqlRow(x.Item1, x.Item2)));
                break;
            case "stream":
                await foreach (var x in session.AdvancedSql.StreamAsync<T>(sql, CancellationToken.None, parameters!)) rows.Add(SqlRow(x, null));
                break;
            default: throw new ArgumentException($"Unknown api '{node["api"]}'");
        }

        return rows;
    }

    private static object? SqlParameter(JsonNode? node) => node switch
    {
        null => null,
        JsonObject guid => Guid.Parse(guid["guid"]!.GetValue<string>()),
        JsonValue value when value.TryGetValue<string>(out var text) => text,
        JsonValue value when value.TryGetValue<int>(out var number) => number,
        JsonValue value => value.GetValue<long>(),
        _ => throw new ArgumentException($"A parameter is a string, a number, null or a guid object: {node}")
    };

    /// <summary>A row as the JVM test compares it: the class Marten built, the id, one text member and the members Marten fills.</summary>
    private static object SqlRow(object? row, long? count) => row switch
    {
        null => new { type = "null", count },
        InteropPatched x => new { type = x.GetType().Name, id = x.Id.ToString(), text = x.Name, count },
        InteropNote x => new { type = x.GetType().Name, id = x.Id, text = x.Text, count },
        InteropVehicle x => new { type = x.GetType().Name, id = x.Id.ToString(), text = x.Make, count },
        InteropArchive x => new { type = x.GetType().Name, id = x.Id.ToString(), text = x.Title, deleted = x.Deleted, count },
        InteropContract x => new { type = x.GetType().Name, id = x.Id.ToString(), text = x.Terms, version = x.Version.ToString(), count },
        _ => new { type = row.GetType().Name, value = Convert.ToString(row, System.Globalization.CultureInfo.InvariantCulture), count }
    };

    private static string? SqlStateOf(Exception? e)
    {
        for (; e != null; e = e.InnerException)
            if (e is PostgresException pg) return pg.SqlState;
        return null;
    }

    private static string Quote(string identifier) => "\"" + identifier.Replace("\"", "\"\"") + "\"";
}
