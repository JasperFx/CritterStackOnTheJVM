using System.Numerics;
using System.Text.Json.Serialization;

namespace MartenInterop;

// The member-type matrix (issue #31): one event and one document that carry a member of every type the JVM store's
// JSON configuration supports, with values chosen for the forms that differ between System.Text.Json and Jackson
// (whole doubles, exponents, decimal scale, a zero offset, fractions of a second, TimeSpan, enum names of several
// words, dictionary keys that are not strings, a polymorphic member, an explicitly named member).
//
// The JVM mirrors are interop/src/test/kotlin/.../MemberTypes.kt (a Kotlin data class) and
// interop/src/test/java/.../records/MemberTypesRecorded.java (a Java record). A member added here is added there.

/// <summary>Member names of more than one word: stored by name they are "InProgress" and "OnHold".</summary>
public enum OrderStatus
{
    New,
    InProgress,
    OnHold
}

public record Money(decimal Amount, string Currency);

public record LineItem(string Sku, int Quantity, Money Price, OrderStatus Status);

[JsonPolymorphic(TypeDiscriminatorPropertyName = "$type")]
[JsonDerivedType(typeof(Circle), "circle")]
[JsonDerivedType(typeof(Rectangle), "rectangle")]
public abstract record Figure;

public record Circle(double Radius) : Figure;

public record Rectangle(double Width, double Height) : Figure;

public class MemberTypesRecorded
{
    // text
    public string Text { get; init; } = "";
    public char Letter { get; init; }
    public string Unicode { get; init; } = "";
    public string? NoText { get; init; }
    [JsonPropertyName("explicit_name")] public string Renamed { get; init; } = "";

    // booleans and integers
    public bool Flag { get; init; }
    public bool Off { get; init; }
    public bool IsActive { get; init; }
    public byte TinyNumber { get; init; }
    public sbyte SignedTiny { get; init; }
    public short SmallNumber { get; init; }
    public int Number { get; init; }
    public long BigNumber { get; init; }
    public long LowestNumber { get; init; }
    public ulong Unsigned { get; init; }
    public BigInteger Huge { get; init; }
    public int? NoNumber { get; init; }
    public int? MaybeNumber { get; init; }

    // floating point and decimals
    public float Ratio { get; init; }
    public double Measure { get; init; }
    public double WholeMeasure { get; init; }
    public decimal Price { get; init; }
    public float[] Floats { get; init; } = [];
    public double[] Doubles { get; init; } = [];
    public decimal[] Decimals { get; init; } = [];

    // identity
    public Guid Identifier { get; init; }
    public Guid EmptyIdentifier { get; init; }
    public Guid? NoIdentifier { get; init; }

    // enums
    public TaskPriority Priority { get; init; }
    public OrderStatus Status { get; init; }
    public TaskPriority? NoPriority { get; init; }
    public OrderStatus? MaybeStatus { get; init; }
    public OrderStatus[] Statuses { get; init; } = [];

    // dates, times, offsets and durations
    public DateTimeOffset OffsetMoment { get; init; }
    public DateTimeOffset UtcOffsetMoment { get; init; }
    public DateTimeOffset NegativeOffsetMoment { get; init; }
    public DateTimeOffset? NoMoment { get; init; }
    public DateTime UtcMoment { get; init; }
    public DateTime WholeUtcMoment { get; init; }
    public DateTime LocalMoment { get; init; }
    public DateOnly Day { get; init; }
    public TimeOnly TimeOfDay { get; init; }
    public TimeOnly WholeTimeOfDay { get; init; }
    public TimeSpan Elapsed { get; init; }
    public TimeSpan ShortElapsed { get; init; }
    public TimeSpan NegativeElapsed { get; init; }

    // bytes and a URI
    public byte[] Payload { get; init; } = [];
    public byte[] EmptyPayload { get; init; } = [];
    public Uri Link { get; init; } = new("about:blank");

    // collections
    public string[] Labels { get; init; } = [];
    public List<int> Numbers { get; init; } = [];
    public IReadOnlyList<LineItem> Items { get; init; } = [];
    public HashSet<string> Tags { get; init; } = [];
    public int[][] Grid { get; init; } = [];
    public List<string> Empty { get; init; } = [];
    public List<string>? NoList { get; init; }
    public List<int?> Sparse { get; init; } = [];

    // dictionaries
    public Dictionary<string, int> Counts { get; init; } = new();
    public Dictionary<string, Money> Prices { get; init; } = new();
    public Dictionary<Guid, string> ById { get; init; } = new();
    public Dictionary<TaskPriority, int> ByPriority { get; init; } = new();
    public Dictionary<int, string> ByNumber { get; init; } = new();
    public Dictionary<string, object?> Extra { get; init; } = new();

    // nested and polymorphic
    public Money Total { get; init; } = new(0, "");
    public Money? NoMoney { get; init; }
    public Figure Outline { get; init; } = new Circle(0);
    public List<Figure> Figures { get; init; } = [];
}

public class MemberTypesDocument
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public int Revision { get; set; }
    public MemberTypesRecorded Members { get; set; } = new();
}

public static class MemberTypeData
{
    public static readonly Guid Identifier = Guid.Parse("7f0a3b52-9c1d-4e6f-8a2b-0c4d5e6f7a8b");

    public static MemberTypesRecorded Matrix() => new()
    {
        Text = "plain text",
        Letter = 'x',
        Unicode = "Zażółć \"gęślą\" \\ jaźń / 日本語 🎉 <tag> & 'q' \t tab \n line",
        NoText = null,
        Renamed = "renamed",

        Flag = true,
        Off = false,
        IsActive = true,
        TinyNumber = 200,
        SignedTiny = -7,
        SmallNumber = -12345,
        Number = int.MaxValue,
        BigNumber = 9_007_199_254_740_993L,
        LowestNumber = long.MinValue,
        Unsigned = ulong.MaxValue,
        Huge = BigInteger.Parse("123456789012345678901234567890"),
        NoNumber = null,
        MaybeNumber = 42,

        Ratio = 0.1f,
        Measure = 0.75,
        WholeMeasure = 3.0,
        Price = 12.50m,
        Floats =
        [
            0f, 1f, 0.1f, 2.5f, 9999999f, 1e7f, 16777216f, 123456789f, 1e8f, 1e9f, 1e10f, 0.001f, 0.0001f, 1e-5f,
            float.MaxValue, float.Epsilon, -3.5f
        ],
        Doubles =
        [
            0d, -0d, 1d, 3.0, 0.1, 1.0 / 3.0, 0.001, 0.00015, 0.0001, 0.00001, 0.000015, 1.5e-7, 1e14, 1e15, 1e16, 1e17,
            123456789012345678d, 123456789012345680000d, 1e21, 1e22, 1e23, double.MaxValue, double.Epsilon, -2.5
        ],
        Decimals = [12.50m, 100m, 0.000m, decimal.MaxValue, 0.0000000000000000000000000001m, -1.5m],

        Identifier = Identifier,
        EmptyIdentifier = Guid.Empty,
        NoIdentifier = null,

        Priority = TaskPriority.High,
        Status = OrderStatus.InProgress,
        NoPriority = null,
        MaybeStatus = OrderStatus.OnHold,
        Statuses = [OrderStatus.New, OrderStatus.InProgress],

        OffsetMoment = new DateTimeOffset(2026, 3, 4, 5, 6, 7, 123, TimeSpan.FromHours(2)),
        UtcOffsetMoment = new DateTimeOffset(2025, 12, 31, 23, 59, 58, TimeSpan.Zero).AddTicks(1_234_567),
        NegativeOffsetMoment = new DateTimeOffset(2026, 7, 1, 0, 0, 0, new TimeSpan(-5, -30, 0)),
        NoMoment = null,
        UtcMoment = new DateTime(2026, 3, 4, 5, 6, 7, 120, DateTimeKind.Utc),
        WholeUtcMoment = new DateTime(2026, 1, 1, 0, 0, 0, DateTimeKind.Utc),
        LocalMoment = new DateTime(2026, 3, 4, 5, 6, 0, DateTimeKind.Unspecified),
        Day = new DateOnly(2026, 3, 9),
        TimeOfDay = new TimeOnly(13, 14, 15, 16),
        WholeTimeOfDay = new TimeOnly(8, 30, 0),
        Elapsed = new TimeSpan(1, 2, 3, 4, 5),
        ShortElapsed = TimeSpan.FromSeconds(30),
        NegativeElapsed = -new TimeSpan(1, 0, 0, 0, 1),

        Payload = [0, 1, 2, 253, 254, 255],
        EmptyPayload = [],
        Link = new Uri("https://example.com/orders/42?expand=lines#top"),

        Labels = ["jvm", "interop"],
        Numbers = [3, 1, 2],
        Items =
        [
            new LineItem("SKU-1", 2, new Money(9.99m, "EUR"), OrderStatus.New),
            new LineItem("SKU-2", 1, new Money(100m, "USD"), OrderStatus.OnHold)
        ],
        Tags = ["a", "b"],
        Grid = [[1, 2], [3]],
        Empty = [],
        NoList = null,
        Sparse = [1, null, 3],

        Counts = new Dictionary<string, int> { ["open"] = 3, ["closed"] = 1 },
        Prices = new Dictionary<string, Money> { ["list"] = new(20.00m, "EUR"), ["sale"] = new(15.5m, "EUR") },
        ById = new Dictionary<Guid, string> { [Identifier] = "matrix" },
        ByPriority = new Dictionary<TaskPriority, int> { [TaskPriority.High] = 1, [TaskPriority.Low] = 2 },
        ByNumber = new Dictionary<int, string> { [7] = "seven", [-1] = "minus one" },
        Extra = new Dictionary<string, object?>
        {
            ["s"] = "text",
            ["n"] = 2,
            ["big"] = 9_007_199_254_740_993L,
            ["d"] = 1.5,
            ["b"] = true,
            ["nil"] = null,
            ["list"] = new object[] { 1, "two" },
            ["nested"] = new Dictionary<string, object?> { ["k"] = "v" }
        },

        Total = new Money(112.49m, "EUR"),
        NoMoney = null,
        Outline = new Circle(1.5),
        Figures = [new Rectangle(2, 3.5), new Circle(1)]
    };

    public static MemberTypesDocument Document(Guid id) => new()
    {
        Id = id,
        Name = "member types",
        Revision = 3,
        Members = Matrix()
    };
}
