// Issue #52: JasperFx's own Block<T>, released, in the shapes the JVM candidates are measured in (spikes/src/jmh,
// BlockBenchmark.kt and BlockLatency.kt). No database.
//
//   dotnet run -c Release -- throughput [iterations]   ns and bytes per item, one line per iteration's mean and spread
//   dotnet run -c Release -- latency [samples]         an item posted every millisecond to idle workers
//   dotnet run -c Release -- pages [iterations]        a block of ten workers built, given 100 slices and drained
//   dotnet run -c Release -- batching [iterations]     items through BatchingChannel in batches of 100
//   dotnet run -c Release -- behaviour                 what a stop, a drain and a failure leave behind
using System.Diagnostics;
using JasperFx.Blocks;
using Microsoft.Extensions.Logging.Abstractions;

Console.WriteLine($".NET {Environment.Version}, JasperFx {typeof(Block<int>).Assembly.GetName().Version}, {Environment.ProcessorCount} cores");
var mode = args.Length > 0 ? args[0] : "behaviour";
var size = args.Length > 1 ? int.Parse(args[1]) : 0;

switch (mode)
{
    case "throughput": await Throughput(size == 0 ? 5 : size); break;
    case "latency": await Latency(size == 0 ? 3000 : size); break;
    case "pages": await Pages(size == 0 ? 5 : size); break;
    case "batching": await Batching(size == 0 ? 5 : size); break;
    case "behaviour": await Behaviour.Run(); break;
    default: throw new ArgumentException($"no mode {mode}");
}

const int Items = 10_000;

static async Task Throughput(int iterations)
{
    foreach (var workers in new[] { 1, 10 })
    foreach (var capacity in new[] { Block<Work>.DefaultBoundedCapacity, Block<Work>.Unbounded })
    foreach (var publishers in new[] { 1, 4 })
    {
        await using var block = new Block<Work>(workers, capacity, (work, _) => { work.Done(); return Task.CompletedTask; });
        var works = Enumerable.Range(0, publishers).Select(_ => new Work()).ToArray();
        await Measure($"Block, {workers} worker(s), {(capacity == Block<Work>.Unbounded ? "unbounded" : "10,000")}, {publishers} publisher(s)",
            iterations, Items * publishers, () => Task.WhenAll(works.Select(work => Task.Run(async () =>
            {
                var done = work.Start(Items);
                for (var i = 0; i < Items; i++) await block.PostAsync(work);
                await done;
            }))), publishers);
    }
}

// The shape of AggregationRunner: a block of ten workers for one page, posted its slices, then completed. It waits for
// Count to reach zero first in the second row, because WaitForCompletionAsync stops the workers and runs what is
// queued by itself.
static async Task Pages(int iterations)
{
    foreach (var wait in new[] { false, true })
    foreach (var spin in new[] { 0, 2000 })
    {
        await Measure($"page of 100 slices, {spin} tokens of CPU each{(wait ? ", waiting for Count first" : "")}", iterations, 1, async () =>
        {
            var block = new Block<int>(10, (_, _) => { Cpu.Burn(spin); return Task.CompletedTask; });
            for (var i = 0; i < 100; i++) await block.PostAsync(i);
            if (wait) while (block.Count > 0) await Task.Yield();
            await block.WaitForCompletionAsync();
        }, 1);
    }
}

static async Task Batching(int iterations)
{
    var done = new Work();
    await using var downstream = new Block<int[]>((batch, _) => { done.Done(); return Task.CompletedTask; });
    await using var channel = new BatchingChannel<int>(TimeSpan.FromMilliseconds(250), downstream, 100);
    await Measure("BatchingChannel, batches of 100, 1 publisher", iterations, Items, () => Task.Run(async () =>
    {
        var all = done.Start(Items / 100);
        for (var i = 0; i < Items; i++) await channel.PostAsync(i);
        await all;
    }), 1);

    var arrived = System.Threading.Channels.Channel.CreateUnbounded<long>();
    await using var single = new Block<int[]>((_, _) => arrived.Writer.WriteAsync(Stopwatch.GetTimestamp()).AsTask());
    await using var slow = new BatchingChannel<int>(TimeSpan.FromMilliseconds(50), single, 100);
    var waits = new List<double>();
    for (var i = 0; i < 60; i++)
    {
        var posted = Stopwatch.GetTimestamp();
        await slow.PostAsync(i);
        waits.Add((await arrived.Reader.ReadAsync() - posted) * 1000.0 / Stopwatch.Frequency);
    }
    var sorted = waits.Skip(10).Order().ToArray();
    Console.WriteLine($"A batch of one item with a timeout of 50 ms arrives after: p50 {sorted[sorted.Length / 2]:N2} ms, longest {sorted[^1]:N2} ms");
}

// Three warm-up and `iterations` measured seconds, as the JMH runs; the error is the spread of the iterations' means
static async Task Measure(string name, int iterations, int perOperation, Func<Task> operation, int divideBy)
{
    var means = new List<double>();
    var bytes = 0.0;
    for (var i = -3; i < iterations; i++)
    {
        var before = GC.GetTotalAllocatedBytes(true);
        var clock = Stopwatch.StartNew();
        long operations = 0;
        while (clock.ElapsedMilliseconds < 1000) { await operation(); operations++; }
        clock.Stop();
        // Per item as one publisher sees it, which is what JMH's average time reports for several threads
        if (i < 0) continue;
        means.Add(clock.Elapsed.TotalNanoseconds / operations / perOperation * divideBy);
        bytes = (GC.GetTotalAllocatedBytes(true) - before) / (double)(operations * perOperation);
    }
    Console.WriteLine($"| {name} | {means.Average():N1} | {means.Min():N1} to {means.Max():N1} | {bytes:N1} B |");
}

static async Task Latency(int samples)
{
    Console.WriteLine("| Block | Workers | post p50 | post p99 | start p50 | start p99 |");
    foreach (var workers in new[] { 1, 10 })
    foreach (var capacity in new[] { Block<Sample>.DefaultBoundedCapacity, Block<Sample>.Unbounded })
    {
        var done = 0;
        var taken = Enumerable.Range(0, samples * 2).Select(_ => new Sample()).ToArray();
        await using var block = new Block<Sample>(workers, capacity, (sample, _) =>
        {
            sample.Started = Stopwatch.GetTimestamp();
            Interlocked.Increment(ref done);
            return Task.CompletedTask;
        });
        await Task.Run(async () =>
        {
            for (var i = 0; i < taken.Length; i++)
            {
                do await Task.Delay(1); while (Volatile.Read(ref done) < i);
                taken[i].Posted = Stopwatch.GetTimestamp();
                block.Post(taken[i]);
                taken[i].Held = Stopwatch.GetTimestamp() - taken[i].Posted;
            }
            while (Volatile.Read(ref done) < taken.Length) await Task.Delay(1);
        });

        var measured = taken.Skip(samples).ToArray();
        var post = measured.Select(x => x.Held).Order().ToArray();
        var start = measured.Select(x => x.Started - x.Posted).Order().ToArray();
        string Micros(long[] sorted, double p) => $"{sorted[(int)((sorted.Length - 1) * p)] * 1_000_000.0 / Stopwatch.Frequency:N1} us";
        Console.WriteLine($"| {(capacity == Block<Sample>.Unbounded ? "unbounded" : "10,000")} | {workers} | {Micros(post, .5)} | {Micros(post, .99)} | {Micros(start, .5)} | {Micros(start, .99)} |");
    }
}

internal sealed class Sample { public long Posted, Started, Held; }

internal static class Cpu
{
    private static long _sink;
    // JMH's Blackhole.consumeCPU, so that a slice costs the same work on both runtimes
    public static void Burn(long tokens)
    {
        var t = _sink;
        for (var i = tokens; i > 0; i--) t += (t * 0x5DEECE66DL + 0xBL + i) & 0xFFFFFFFFFFFFL;
        if (t == 42) _sink += t;
    }
}

internal sealed class Work
{
    private int _remaining;
    private TaskCompletionSource _done = new();

    public Task Start(int items)
    {
        _done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        Volatile.Write(ref _remaining, items);
        return _done.Task;
    }

    public void Done()
    {
        if (Interlocked.Decrement(ref _remaining) == 0) _done.SetResult();
    }
}
