using System.Diagnostics;
using System.Text.Json;
using JasperFx;
using JasperFx.Events;
using JasperFx.Events.Daemon;
using JasperFx.Events.Projections;
using Marten;
using Marten.Events.Aggregation;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Npgsql;
using Weasel.Core;

// One daemon process, told what to do a line at a time on stdin; each line is answered with one line of JSON.
//
//   dotnet DaemonBaseline.dll --port P --schema S [--host H] [--database D] [--batch N] [--hopper N] [--pool N]
//       [--timing test] [--leadership ms]
//
//   start solo|hotcold    status    append <streams> <legs>    catchup    stop    quit
//
// Its warnings and errors go to stderr.

var options = new Dictionary<string, string>();
for (var i = 0; i + 1 < args.Length; i += 2) options[args[i].TrimStart('-')] = args[i + 1];

// stdout is for the answers alone: Marten itself writes a warning there
var answers = Console.Out;
Console.SetOut(Console.Error);

IHost? host = null;
DocumentStore? writer = null;

string? line;
while ((line = Console.ReadLine()) != null)
{
    var words = line.Split(' ', StringSplitOptions.RemoveEmptyEntries);
    if (words.Length == 0) continue;
    object answer;
    try
    {
        switch (words[0])
        {
            case "start":
                answer = await Start(words[1] == "hotcold" ? DaemonMode.HotCold : DaemonMode.Solo);
                break;
            case "status":
                answer = Status();
                break;
            case "append":
                answer = await Append(int.Parse(words[1]), int.Parse(words[2]));
                break;
            case "catchup":
                answer = await CatchUp();
                break;
            case "stop":
                var clock = Stopwatch.StartNew();
                if (host != null) await host.StopAsync();
                host?.Dispose();
                host = null;
                answer = new { stopped = true, milliseconds = clock.ElapsedMilliseconds };
                break;
            case "quit":
                return 0;
            default:
                throw new ArgumentException("Unknown command " + words[0]);
        }
    }
    catch (Exception e)
    {
        answer = new { error = e.GetType().FullName, message = e.Message };
    }

    answers.WriteLine(JsonSerializer.Serialize(answer));
    answers.Flush();
}

return 0;

string ConnectionString() => new NpgsqlConnectionStringBuilder
{
    Host = options.GetValueOrDefault("host", "localhost"),
    Port = int.Parse(options["port"]),
    Database = options.GetValueOrDefault("database", "spike"),
    // the Compose databases' test login (docker-compose.yml)
    Username = "postgres",
    Password = "postgres",
    MaxPoolSize = int.Parse(options.GetValueOrDefault("pool", "8"))
}.ConnectionString;

void Configure(StoreOptions opts)
{
    opts.Connection(ConnectionString());
    opts.DatabaseSchemaName = options["schema"];
    opts.UseSystemTextJsonForSerialization(EnumStorage.AsInteger, Casing.CamelCase);
    opts.DisableNpgsqlLogging = true;
    opts.Events.AddEventType<TripNoted>();
    opts.Projections.Add(new TripProjection(), ProjectionLifecycle.Async, asyncConfiguration: settings =>
    {
        if (options.TryGetValue("batch", out var batch)) settings.BatchSize = int.Parse(batch);
        if (options.TryGetValue("hopper", out var hopper)) settings.MaximumHopperSize = int.Parse(hopper);
    });

    if (options.GetValueOrDefault("timing") == "test")
    {
        // the pauses of the JVM's tests (Trips.settings)
        opts.Projections.FastPollingTime = TimeSpan.FromMilliseconds(20);
        opts.Projections.SlowPollingTime = TimeSpan.FromMilliseconds(50);
        opts.Projections.StaleSequenceThreshold = TimeSpan.FromMilliseconds(500);
        opts.Projections.AgentPauseTime = TimeSpan.FromMilliseconds(100);
        opts.Projections.LeadershipPollingTime = 100;
        opts.Projections.HealthCheckPollingTime = TimeSpan.FromMilliseconds(100);
    }

    if (options.TryGetValue("leadership", out var leadership)) opts.Projections.LeadershipPollingTime = int.Parse(leadership);
}

async Task<object> Start(DaemonMode mode)
{
    var builder = Host.CreateApplicationBuilder();
    builder.Logging.ClearProviders();
    builder.Logging.AddConsole(o => o.LogToStandardErrorThreshold = LogLevel.Trace);
    builder.Logging.SetMinimumLevel(LogLevel.Warning);
    builder.Services.AddMarten((StoreOptions opts) => Configure(opts)).AddAsyncDaemon(mode);
    host = builder.Build();
    await host.StartAsync();
    return Status();
}

object Status()
{
    if (host == null) return new { running = false };
    var daemon = host.Services.GetRequiredService<IProjectionCoordinator>().DaemonForMainDatabase();
    var agent = daemon.CurrentAgents().FirstOrDefault(x => x.Name.Identity == "Trip:All");
    return new
    {
        running = daemon.IsRunning,
        highWater = daemon.Tracker.HighWaterMark,
        agent = agent?.Status.ToString(),
        position = agent?.Position ?? 0,
        lockId = JasperFxLockId()
    };
}

int JasperFxLockId()
{
    var store = (DocumentStore)host!.Services.GetRequiredService<IDocumentStore>();
    return ProjectionLockIds.Compute(options["schema"], ShardName.Compose("Trip"), store.Options.Projections.DaemonLockId);
}

// Trips.append, event for event
async Task<object> Append(int streams, int legs)
{
    writer ??= DocumentStore.For(Configure);
    for (var start = 0; start < streams; start += 10)
    {
        await using var session = writer.LightweightSession();
        for (var n = start; n < Math.Min(streams, start + 10); n++)
        {
            var events = new List<object> { new TripStarted(n) };
            for (var leg = 1; leg <= legs; leg++) events.Add(new TripTraveled(1.5 * leg));
            if (n % 5 == 0) events.Add(new TripNoted("note " + n));
            if (n % 7 == 6) events.Add(new TripEnded(n + 1));
            if (n % 11 == 10) events.Add(new TripAborted("weather"));
            session.Events.StartStream(Guid.NewGuid(), events);
        }

        await session.SaveChangesAsync();
    }

    return new { streams };
}

// A solo daemon from its start until the row is at the last event, and nothing else in the measurement
async Task<object> CatchUp()
{
    await using var connection = new NpgsqlConnection(ConnectionString());
    await connection.OpenAsync();
    var builder = new NpgsqlCommandBuilder();
    var schema = builder.QuoteIdentifier(options["schema"]);
    await using var last = new NpgsqlCommand($"select coalesce(max(seq_id), 0) from {schema}.mt_events", connection);
    var end = (long)(await last.ExecuteScalarAsync())!;
    await using var row = new NpgsqlCommand(
        $"select coalesce((select last_seq_id from {schema}.mt_event_progression where name = 'Trip:All'), 0)", connection);

    var allocated = GC.GetTotalAllocatedBytes();
    var cpu = Process.GetCurrentProcess().TotalProcessorTime;
    var clock = Stopwatch.StartNew();
    await Start(DaemonMode.Solo);
    while ((long)(await row.ExecuteScalarAsync())! < end) await Task.Delay(5);
    return new
    {
        events = end,
        milliseconds = clock.Elapsed.TotalMilliseconds,
        cpuMilliseconds = (Process.GetCurrentProcess().TotalProcessorTime - cpu).TotalMilliseconds,
        allocatedBytes = GC.GetTotalAllocatedBytes() - allocated
    };
}

public record TripStarted(int Day);
public record TripTraveled(double Distance);
public record TripEnded(int Day);
public record TripAborted(string Reason);
public record TripNoted(string Text);

public class Trip
{
    public Guid Id { get; set; }
    public int StartedOn { get; set; }
    public int EndedOn { get; set; }
    public double Traveled { get; set; }
    public int Legs { get; set; }
    public bool Active { get; set; }
}

public class TripProjection : SingleStreamProjection<Trip, Guid>
{
    public TripProjection()
    {
        Name = "Trip";
        IncludeType<TripStarted>();
        IncludeType<TripTraveled>();
        IncludeType<TripEnded>();
        IncludeType<TripAborted>();
    }

    public override Trip? Evolve(Trip? snapshot, Guid id, IEvent e)
    {
        snapshot ??= new Trip();
        switch (e.Data)
        {
            case TripStarted started:
                snapshot.Active = true;
                snapshot.StartedOn = started.Day;
                break;
            case TripTraveled traveled:
                snapshot.Traveled += traveled.Distance;
                snapshot.Legs++;
                break;
            case TripEnded ended:
                snapshot.Active = false;
                snapshot.EndedOn = ended.Day;
                break;
            case TripAborted:
                return null;
        }

        return snapshot;
    }
}
