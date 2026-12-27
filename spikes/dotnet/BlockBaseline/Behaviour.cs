using System.Collections;
using System.Diagnostics;
using System.Reflection;
using JasperFx.Blocks;
using Microsoft.Extensions.Logging.Abstractions;

/// <summary>What JasperFx's blocks do at a stop, a drain and a failure. Each line is a fact FINDINGS.md quotes.</summary>
internal static class Behaviour
{
    private static readonly TimeSpan[] ShortPause = [TimeSpan.FromMilliseconds(20)];

    public static async Task Run()
    {
        await ParallelDrain(Block<int>.DefaultBoundedCapacity);
        await ParallelDrain(Block<int>.Unbounded);
        await CompleteAlone();
        await TwoWaiters();
        await RetriesDuringADrain();
        await DisposeWithAnItemRunning();
        await Observables();
    }

    private static async Task ParallelDrain(int capacity)
    {
        foreach (var waitForCount in new[] { false, true })
        {
            var block = new Block<int>(10, capacity, async (_, _) => await Task.Delay(20));
            var clock = Stopwatch.StartNew();
            for (var i = 0; i < 100; i++) await block.PostAsync(i);
            if (waitForCount) while (block.Count > 0) await Task.Delay(1);
            await block.WaitForCompletionAsync();
            Console.WriteLine($"10 workers, capacity {capacity}, 100 items of 20 ms{(waitForCount ? ", Count == 0 awaited first" : "")}: drained in {clock.ElapsedMilliseconds} ms");
        }
    }

    private static async Task CompleteAlone()
    {
        var processed = 0;
        var block = new Block<int>(async (_, _) => { await Task.Delay(5); Interlocked.Increment(ref processed); });
        for (var i = 0; i < 20; i++) block.Post(i);
        block.Complete();
        await Task.Delay(1000);
        Console.WriteLine($"Complete() alone, 20 items queued, one second later: processed {processed}, Count {block.Count}");
        await block.WaitForCompletionAsync();
        Console.WriteLine($"  then WaitForCompletionAsync: processed {processed}, Count {block.Count}");
    }

    private static async Task TwoWaiters()
    {
        int running = 0, most = 0;
        var order = new List<int>();
        var block = new Block<int>(async (i, _) =>
        {
            var now = Interlocked.Increment(ref running);
            lock (order) most = Math.Max(most, now);
            await Task.Delay(Random.Shared.Next(1, 10));
            lock (order) order.Add(i);
            Interlocked.Decrement(ref running);
        });
        for (var i = 0; i < 50; i++) block.Post(i);
        await Task.WhenAll(block.WaitForCompletionAsync(), block.WaitForCompletionAsync());
        Console.WriteLine($"one worker, two callers of WaitForCompletionAsync: {most} item(s) at once, in order {order.SequenceEqual(order.Order())}");
    }

    private static async Task RetriesDuringADrain()
    {
        foreach (var failures in new[] { 0, 1 })
        {
            var attempts = 0;
            var delivered = false;
            var block = new RetryBlock<string>((_, _) =>
            {
                if (Interlocked.Increment(ref attempts) <= failures) throw new InvalidOperationException("transient");
                delivered = true;
                return Task.CompletedTask;
            }, NullLogger.Instance, CancellationToken.None) { MaximumAttempts = 3, Pauses = ShortPause };
            block.Post("a dead letter");
            await block.DrainAsync();
            await Task.Delay(300);
            Console.WriteLine($"RetryBlock, 3 attempts allowed, {failures} failure(s), Post then DrainAsync: attempts {attempts}, delivered {delivered}");
        }
    }

    private static async Task DisposeWithAnItemRunning()
    {
        var gate = new TaskCompletionSource();
        CancellationToken seen = default;
        var block = new Block<int>(async (_, token) => { seen = token; await gate.Task; });
        block.Post(1);
        await Task.Delay(50);
        await block.DisposeAsync();
        await Task.Delay(50);
        Console.WriteLine($"DisposeAsync with an item running: the action's token is cancelled: {seen.IsCancellationRequested}");
        gate.SetResult();
    }

    private static async Task Observables()
    {
        int Listeners(WatchedObservable<object> parent) => ((ICollection)typeof(WatchedObservable<object>)
            .GetField("_listeners", BindingFlags.NonPublic | BindingFlags.Instance)!.GetValue(parent)!).Count;

        var observable = new WatchedObservable<object>(NullLogger.Instance);
        var waiter = new ConditionalWaiter<object, string>(_ => false, observable, TimeSpan.FromMilliseconds(50));
        try { await waiter.Completion; } catch (TimeoutException) { }
        Console.WriteLine($"ConditionalWaiter after its timeout: {Listeners(observable)} listener(s) left on the observable");

        var lost = Enumerable.Range(0, 5).Select(_ =>
        {
            var parent = new WatchedObservable<object>(NullLogger.Instance);
            Parallel.For(0, 2000, _ => parent.Subscribe(new Silent()));
            return Listeners(parent);
        });
        Console.WriteLine($"2,000 parallel Subscribe calls, five times: {string.Join(", ", lost)} listeners kept");
    }

    private sealed class Silent : IObserver<object>
    {
        public void OnCompleted() { }
        public void OnError(Exception error) { }
        public void OnNext(object value) { }
    }
}
