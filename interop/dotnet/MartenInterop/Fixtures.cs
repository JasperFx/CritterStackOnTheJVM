using JasperFx;
using JasperFx.Metadata;
using Marten.Schema;
// #37: the marker interfaces and the member attributes of the metadata documents
namespace MartenInterop;

// The fixture events and documents. The JVM side mirrors each event as a class of the same simple name
// (interop/src/test/kotlin/.../Fixtures.kt), so the alias it computes can be compared with the one Marten stored.
// Every member type here is one whose JSON shape or column form the JVM has to match: Guid, enum, DateTimeOffset,
// DateOnly, TimeSpan, decimal, double, long, nullable, array, dictionary, nested record.

public enum TaskPriority
{
    Low,
    Normal,
    High
}

public record TaskDetails(string Notes, Dictionary<string, int> Counts);

public record TaskStarted(
    Guid TaskId,
    string Title,
    TaskPriority Priority,
    TaskPriority? Escalation,
    DateTimeOffset StartedAt,
    decimal Estimate,
    double Weight,
    long Budget,
    int? AssigneeNumber,
    string[] Labels,
    TaskDetails Details);

public record TaskNoted(string Note, int Number);

public record TaskCompleted(Guid TaskId, DateOnly CompletedOn, TimeSpan Elapsed, bool OnTime);

/// <summary>A run of capitals in the name: the alias rule has to agree on where the underscores go.</summary>
public record HTTPRequestLogged(string Path, int Status);

/// <summary>A nested event type: Marten's alias for it is not just the snake-cased simple name.</summary>
public static class Shipment
{
    public record Dispatched(string Carrier);
}

/// <summary>The aggregate .NET builds live from a stream, whoever wrote the events.</summary>
public class TaskSummary
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
    public TaskPriority Priority { get; set; }
    public int Notes { get; set; }
    public int LastNoteNumber { get; set; }
    public bool Completed { get; set; }

    public void Apply(TaskStarted e)
    {
        Title = e.Title;
        Priority = e.Priority;
    }

    public void Apply(TaskNoted e)
    {
        Notes++;
        LastNoteNumber = e.Number;
    }

    public void Apply(TaskCompleted e) => Completed = true;
}

public record Address(string Street, string City);

public class InteropUser
{
    public Guid Id { get; set; }
    public string UserName { get; set; } = "";
    public int Age { get; set; }
    public TaskPriority Priority { get; set; }
    public DateTimeOffset Joined { get; set; }
    public List<string> Tags { get; set; } = [];
    public Address? Address { get; set; }
}

// The document shapes of the JVM store's first step of document storage (#34), beside InteropUser's default mapping.
// Registered in Shapes.Baseline with the settings named here, so every shape's schema holds their tables.

/// <summary>Numeric revisions (UseNumericRevisions), a Guid id.</summary>
public class InteropLedger
{
    public Guid Id { get; set; }
    public string Owner { get; set; } = "";
    public int Balance { get; set; }
}

/// <summary>Conjoined tenancy (MultiTenanted), a string id, the default Guid version.</summary>
public class InteropNote
{
    public string Id { get; set; } = "";
    public string Text { get; set; } = "";
}

/// <summary>Conjoined tenancy and numeric revisions, a Guid id.</summary>
public class InteropTenantLedger
{
    public Guid Id { get; set; }
    public string Owner { get; set; } = "";
    public int Balance { get; set; }
}

// The id kinds of the public session calls (#36), registered in Shapes.Baseline like the four above.

/// <summary>A strong-typed id around a Guid: a record struct with one positional Value, the shape Marten detects.</summary>
public readonly record struct InteropCouponCode(Guid Value);

/// <summary>A document keyed by a strong-typed id. Its column is the wrapped Guid's.</summary>
public class InteropCoupon
{
    public InteropCouponCode Id { get; set; }
    public string Description { get; set; } = "";
    public int PercentOff { get; set; }
}

/// <summary>A document keyed by a day (Marten's DateOnly id, marten#6341): a date column.</summary>
public class InteropDailyTotal
{
    public DateOnly Id { get; set; }
    public int Orders { get; set; }
}

// The documents of #37, registered in Shapes.Baseline like the six above: a Guid version, a numeric revision in a
// member, soft delete, the tracking metadata and the timestamps, a hierarchy, and soft delete under conjoined tenancy.

/// <summary>Optimistic concurrency on a Guid version held in a member (IVersioned).</summary>
public class InteropContract : IVersioned
{
    public Guid Id { get; set; }
    public string Terms { get; set; } = "";
    public Guid Version { get; set; }
}

/// <summary>Numeric revisions held in an int member (IRevisioned): an integer mt_version column.</summary>
public class InteropMeter : IRevisioned
{
    public Guid Id { get; set; }
    public int Reading { get; set; }
    public int Version { get; set; }
}

/// <summary>Soft-deleted, carrying its deletion (ISoftDeleted), with the index on mt_deleted_at.</summary>
public class InteropArchive : ISoftDeleted
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
    public bool Deleted { get; set; }
    public DateTimeOffset? DeletedAt { get; set; }
}

/// <summary>The session's tracking metadata (ITracked) and both timestamps in members; the headers in their column only.</summary>
public class InteropAudit : ITracked
{
    public Guid Id { get; set; }
    public string Text { get; set; } = "";
    public string CorrelationId { get; set; } = "";
    public string CausationId { get; set; } = "";
    public string LastModifiedBy { get; set; } = "";
    [LastModifiedMetadata] public DateTimeOffset LastModified { get; set; }
    [CreatedAtMetadata] public DateTimeOffset CreatedAt { get; set; }
}

/// <summary>The root of a hierarchy: three sub-classes share its table, one of them nested.</summary>
public class InteropVehicle
{
    public Guid Id { get; set; }
    public string Make { get; set; } = "";
}

public class InteropTruck : InteropVehicle
{
    public int Axles { get; set; }
}

public class InteropBus : InteropVehicle
{
    public int Seats { get; set; }
}

/// <summary>Holds a nested sub-class, whose default alias Marten derives from both names.</summary>
public class InteropDepot
{
    public class Trailer : InteropVehicle
    {
        public int Length { get; set; }
    }
}

/// <summary>Soft-deleted under conjoined tenancy, with the tenant id and the deletion in members.</summary>
public class InteropTenantArchive
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
    [TenantIdMetadata] public string? TenantId { get; set; }
    [SoftDeletedMetadata] public bool Deleted { get; set; }
}

/// <summary>No informational column: the table is the id and the data.</summary>
public class InteropBare
{
    public Guid Id { get; set; }
    public string Text { get; set; } = "";
}

/// <summary>Every document feature that adds a column, on one table: for the schema parity checks.</summary>
public class InteropEverything
{
    public Guid Id { get; set; }
    public string Text { get; set; } = "";
}

public class InteropEverythingChild : InteropEverything
{
    public int Number { get; set; }
}

public static class FixtureData
{
    public static readonly Guid TaskId = Guid.Parse("0b1c2d3e-4f50-4617-8293-a4b5c6d7e8f9");

    public static TaskStarted Started() => new(
        TaskId,
        "Port the event store",
        TaskPriority.High,
        null,
        new DateTimeOffset(2026, 3, 4, 5, 6, 7, 123, TimeSpan.FromHours(2)),
        12.50m,
        0.75,
        9_007_199_254_740_993L, // 2^53 + 1: a long a double cannot hold
        null,
        ["jvm", "interop"],
        new TaskDetails("first \"quoted\" note", new Dictionary<string, int> { ["open"] = 3, ["closed"] = 1 }));

    public static TaskNoted Noted(int number) => new($"note {number}", number);

    public static TaskCompleted Completed() =>
        new(TaskId, new DateOnly(2026, 3, 9), new TimeSpan(1, 2, 3, 4, 5), true);

    public static InteropUser User(Guid id) => new()
    {
        Id = id,
        UserName = "ada",
        Age = 36,
        Priority = TaskPriority.Normal,
        Joined = new DateTimeOffset(2025, 12, 31, 23, 59, 58, TimeSpan.Zero),
        Tags = ["admin", "ops"],
        Address = new Address("1 Main St", "Austin")
    };
}

// The numeric ids of #38. They are NOT in Shapes.Baseline: the shape "numeric-ids" registers the first three, so that
// every other shape stays a store with no numeric id, which has no mt_hilo, and the shape
// "numeric-ids-outside-the-schema" registers the last two.

/// <summary>An int id on Marten's default HiLo settings: the sequence is stored under the type's name.</summary>
public class InteropCounter
{
    public int Id { get; set; }
    public string Name { get; set; } = "";
}

/// <summary>A long id in blocks of five, stored under a name of its own.</summary>
[HiloSequence(MaxLo = 5, SequenceName = "interop_tallies")]
public class InteropTally
{
    public long Id { get; set; }
    public string Name { get; set; } = "";
}

/// <summary>A strong-typed id around an int.</summary>
public readonly record struct InteropBillNumber(int Value);

/// <summary>
/// A document keyed by a strong-typed int. Marten gives it the store's HiLo settings: a type's own are refused for
/// an id strategy that is not HiloIdGeneration.
/// </summary>
public class InteropBill
{
    public InteropBillNumber Id { get; set; }
    public string Customer { get; set; } = "";
}

/// <summary>A numeric id Marten cannot write (no setter): its id strategy is NoOpIdGeneration, which is not numeric.</summary>
public class InteropStub
{
    public InteropStub(int id, string text)
    {
        Id = id;
        Text = text;
    }

    public int Id { get; }
    public string Text { get; }
}

/// <summary>A strong-typed id around a long.</summary>
public readonly record struct InteropParcelNumber(long Value);

/// <summary>A document keyed by a strong-typed long, registered with no plain numeric id beside it.</summary>
public class InteropParcel
{
    public InteropParcelNumber Id { get; set; }
    public string Destination { get; set; } = "";
}

// The document of #39, registered in Shapes.Baseline: every kind of member a patch reaches.

public class InteropPatchedPart
{
    public string Code { get; set; } = "";
    public int Size { get; set; }
    public string? Note { get; set; }
}

/// <summary>A document for the patch operations: numbers of each kind, a nested object, an array, lists and dictionaries.</summary>
public class InteropPatched
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public string? Alias { get; set; }
    public int Count { get; set; }
    public long Total { get; set; }
    public double Ratio { get; set; }
    public float Factor { get; set; }
    public decimal Price { get; set; }
    public InteropPatchedPart? Part { get; set; }
    public int[] Numbers { get; set; } = [];
    public List<string> Tags { get; set; } = [];
    public List<InteropPatchedPart> Parts { get; set; } = [];
    public Dictionary<string, int> Scores { get; set; } = new();
    public Dictionary<string, InteropPatchedPart> PartsByKey { get; set; } = new();

    /// <summary>The document every patch starts from. The JVM harness stores the same content (PatchingInteropTests.seed).</summary>
    public static InteropPatched Seed(Guid id, bool dottedKey = false) => new()
    {
        Id = id,
        Name = "widget",
        Alias = null,
        Count = 6,
        Total = 13,
        Ratio = 11.2,
        Factor = 11.2f,
        Price = 11.2m,
        Part = new InteropPatchedPart { Code = "P-1", Size = 5 },
        Numbers = [1, 2, 3, 2],
        Tags = ["a", "b"],
        Parts = [new InteropPatchedPart { Code = "A-1", Size = 1 }, new InteropPatchedPart { Code = "A-2", Size = 2 }],
        Scores = dottedKey ? new Dictionary<string, int> { ["north.east"] = 1 } : new Dictionary<string, int> { ["north"] = 6 },
        PartsByKey = new Dictionary<string, InteropPatchedPart> { ["first"] = new() { Code = "K-1", Size = 1 } }
    };
}
