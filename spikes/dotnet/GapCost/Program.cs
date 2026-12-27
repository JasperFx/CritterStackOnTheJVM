// How long released Marten's async daemon stands still behind a sequence number no row holds (#54).
//
//   dotnet run -c Release --project spikes/dotnet/GapCost -- [rounds]
//
// A failed save whose numbers nobody knows leaves exactly this: numbers drawn from mt_events_sequence and rolled back.
// Each round leaves that, then appends one event behind it, and waits until the daemon's high-water mark has reached
// the event. The scenarios:
//   no gap          the event alone
//   tombstone       a number drawn and rolled back, then filled with a row, as a tombstone fills it
//   gap             a number drawn and rolled back
//   gap, old tx     the same while an older transaction that wrote is still open; it ends after 8 seconds
//
// The database is SPIKE_DATABASE on localhost:15432 (docker compose up -d), the schema spike_gap_cost, dropped first.
using System.Diagnostics;
using JasperFx.Events.Projections;
using Marten;
using Npgsql;

var rounds = args.Length > 0 ? int.Parse(args[0]) : 5;
var database = Environment.GetEnvironmentVariable("SPIKE_DATABASE") is { Length: > 0 } named ? named : "spike";
var connectionString = $"Host=localhost;Port=15432;Database={database};Username=postgres;Password=postgres";
const string schema = "spike_gap_cost";

await using (var c = new NpgsqlConnection(connectionString))
{
    await c.OpenAsync();
    await new NpgsqlCommand("drop schema if exists spike_gap_cost cascade", c).ExecuteNonQueryAsync();
}

await using var store = DocumentStore.For(o =>
{
    o.Connection(connectionString);
    o.DatabaseSchemaName = schema;
    o.Projections.Snapshot<Tally>(SnapshotLifecycle.Async);
});
await store.Storage.ApplyAllConfiguredChangesToDatabaseAsync();
var stream = Guid.NewGuid();
await Append(stream);

using var daemon = await store.BuildProjectionDaemonAsync();
await daemon.StartAllAsync();
await Reached(await Last());

Console.WriteLine($"Marten {typeof(DocumentStore).Assembly.GetName().Version}, .NET {Environment.Version}, StaleSequenceThreshold {store.Options.Projections.StaleSequenceThreshold}, SlowPollingTime {store.Options.Projections.SlowPollingTime}, FastPollingTime {store.Options.Projections.FastPollingTime}");
Console.WriteLine();
Console.WriteLine("| Behind the last event | Rounds | Median | Fastest | Slowest |");
Console.WriteLine("|---|---|---|---|---|");
await Measure("no gap", () => Task.FromResult<Func<Task>>(() => Task.CompletedTask));
await Measure("tombstone", async () =>
{
    var number = await DrawAndRollBack();
    await using var c = new NpgsqlConnection(connectionString);
    await c.OpenAsync();
    await using var fill = new NpgsqlCommand(
        "with s as (insert into spike_gap_cost.mt_streams (id, version, tenant_id) values (@stream, 0, '*DEFAULT*') on conflict do nothing) " +
        "insert into spike_gap_cost.mt_events (seq_id, id, stream_id, version, data, type, timestamp, tenant_id, mt_dotnet_type) " +
        "values (@seq, @id, @stream, @seq, '{}', 'tombstone', '-infinity', '*DEFAULT*', 'JasperFx.Events.Tombstone, JasperFx.Events')", c);
    fill.Parameters.AddWithValue("stream", tombstones);
    fill.Parameters.AddWithValue("seq", number);
    fill.Parameters.AddWithValue("id", Guid.NewGuid());
    await fill.ExecuteNonQueryAsync();
    return () => Task.CompletedTask;
});
await Measure("gap", async () => { await DrawAndRollBack(); return () => Task.CompletedTask; });
await Measure("gap, old tx", async () =>
{
    var old = new NpgsqlConnection(connectionString);
    await old.OpenAsync();
    var tx = await old.BeginTransactionAsync();
    // a transaction id of its own: it might be the one that drew the number
    await new NpgsqlCommand("select pg_current_xact_id()", old, tx).ExecuteScalarAsync();
    await DrawAndRollBack();
    var ending = Task.Run(async () => { await Task.Delay(TimeSpan.FromSeconds(8)); await tx.RollbackAsync(); await old.DisposeAsync(); });
    return () => ending;
});
await daemon.StopAllAsync();
return;

async Task Measure(string name, Func<Task<Func<Task>>> before)
{
    var times = new List<double>();
    for (var i = 0; i < rounds; i++)
    {
        // spread the rounds over the daemon's polling interval
        await Task.Delay(1100 + i * 137 % 1000);
        var after = await before();
        var sequence = await Append(stream);
        var clock = Stopwatch.StartNew();
        await Reached(sequence);
        times.Add(clock.Elapsed.TotalMilliseconds);
        await after();
    }
    times.Sort();
    Console.WriteLine(FormattableString.Invariant($"| {name} | {rounds} | {times[rounds / 2]:F0} ms | {times[0]:F0} ms | {times[^1]:F0} ms |"));
}

async Task<long> Append(Guid id)
{
    await using var session = store.LightweightSession();
    session.Events.Append(id, new Picked("x", 1));
    await session.SaveChangesAsync();
    return await Last();
}

async Task<long> Last() => (long)(await Scalar("select max(seq_id) from spike_gap_cost.mt_events"))!;

async Task<object?> Scalar(string sql)
{
    await using var c = new NpgsqlConnection(connectionString);
    await c.OpenAsync();
    return await new NpgsqlCommand(sql, c).ExecuteScalarAsync();
}

async Task<long> DrawAndRollBack()
{
    await using var c = new NpgsqlConnection(connectionString);
    await c.OpenAsync();
    await using var tx = await c.BeginTransactionAsync();
    var number = (long)(await new NpgsqlCommand("select nextval('spike_gap_cost.mt_events_sequence')", c, tx).ExecuteScalarAsync())!;
    await tx.RollbackAsync();
    return number;
}

async Task Reached(long sequence)
{
    var clock = Stopwatch.StartNew();
    while (daemon.Tracker.HighWaterMark < sequence)
    {
        if (clock.Elapsed > TimeSpan.FromMinutes(2)) throw new TimeoutException($"the high-water mark is at {daemon.Tracker.HighWaterMark}, not at {sequence}");
        await Task.Delay(5);
    }
}

public record Picked(string Sku, int Quantity);

public class Tally
{
    public Guid Id { get; set; }
    public int Count { get; set; }
    public void Apply(Picked e) => Count++;
}

public partial class Program
{
    private static readonly Guid tombstones = Guid.NewGuid();
}
