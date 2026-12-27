using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using JasperFx;
using Marten;
using Marten.Linq;
using Npgsql;
using Weasel.Core;

namespace MartenInterop;

// The documents of the query DSL spike (#28). The JVM twins are in QueryFixtures.kt. The store of the `linq-calls`
// command is its own, not a shape: Casing.CamelCase, so the stored names are the JVM's default names, and one
// member renamed on both sides.

public enum InteropQueryColor { Red, Green, Blue }

public class InteropQueryDeeper
{
    public int Level { get; set; }
}

public class InteropQueryInner
{
    public int Number { get; set; }
    public string Name { get; set; } = "";
    [JsonPropertyName("zip_code")] public string Zip { get; set; } = "";
    public InteropQueryDeeper Deeper { get; set; } = new();
}

public class InteropQueryChild
{
    public int Number { get; set; }
    public string Name { get; set; } = "";
    public InteropQueryColor Color { get; set; }
    public bool Flag { get; set; }
}

public class InteropQueryTarget
{
    public Guid Id { get; set; }
    public int Number { get; set; }
    public long Long { get; set; }
    public double Ratio { get; set; }
    public decimal Amount { get; set; }
    public bool Flag { get; set; }
    public bool? NullableFlag { get; set; }
    public string Name { get; set; } = "";
    public string? Nickname { get; set; }
    [JsonPropertyName("display_name")] public string Title { get; set; } = "";
    public InteropQueryColor Color { get; set; }
    public int? NullableNumber { get; set; }
    public Guid OtherId { get; set; }
    public DateTimeOffset HappenedAt { get; set; }
    public InteropQueryInner Inner { get; set; } = new();
    public InteropQueryInner? Spare { get; set; }
    public List<InteropQueryChild> Children { get; set; } = [];
    public List<string> Tags { get; set; } = [];
    public int[] Numbers { get; set; } = [];
}

public class InteropQuerySummary
{
    public string Name { get; set; } = "";
    public int Number { get; set; }
}

public class InteropQueryLabel
{
    public string Title { get; set; } = "";
    public string Zip { get; set; } = "";
    public int Level { get; set; }
}

public class InteropQueryNullable
{
    public string? Nickname { get; set; }
    public int? NullableNumber { get; set; }
    public int Number { get; set; }
}

/// <summary>Conjoined tenancy.</summary>
public class InteropQueryTenanted
{
    public Guid Id { get; set; }
    public int Number { get; set; }
}

/// <summary>Soft-deleted.</summary>
public class InteropQueryArchived
{
    public Guid Id { get; set; }
    public int Number { get; set; }
}

/// <summary>A hierarchy.</summary>
public class InteropQueryAnimal
{
    public Guid Id { get; set; }
    public int Legs { get; set; }
}

public class InteropQueryDog: InteropQueryAnimal
{
    public string Name { get; set; } = "";
}

/// <summary>Conjoined tenancy and soft-deleted at once.</summary>
public class InteropQueryBoth
{
    public Guid Id { get; set; }
    public int Number { get; set; }
}

/// <summary>A hierarchy under conjoined tenancy and soft deletes.</summary>
public class InteropQueryShape
{
    public Guid Id { get; set; }
    public int Sides { get; set; }
}

public class InteropQueryCircle: InteropQueryShape
{
    public int Radius { get; set; }
}

public static partial class Program
{
    private static DocumentStore OpenQueryStore(Dictionary<string, string> o, bool enumsAsStrings, AutoCreate autoCreate = AutoCreate.None)
    {
        return DocumentStore.For(options =>
        {
            options.Connection(ConnectionString(o));
            options.DatabaseSchemaName = o["schema"];
            options.AutoCreateSchemaObjects = autoCreate;
            options.UseSystemTextJsonForSerialization(enumsAsStrings ? EnumStorage.AsString : EnumStorage.AsInteger, Casing.CamelCase);
            options.Schema.For<InteropQueryTarget>();
            options.Schema.For<InteropQueryTenanted>().MultiTenanted();
            options.Schema.For<InteropQueryArchived>().SoftDeleted();
            options.Schema.For<InteropQueryAnimal>().AddSubClass<InteropQueryDog>();
            options.Schema.For<InteropQueryBoth>().MultiTenanted().SoftDeleted();
            options.Schema.For<InteropQueryShape>().MultiTenanted().SoftDeleted().AddSubClass<InteropQueryCircle>();
        });
    }

    /// <summary>
    /// The queries of the spike, by name, as Marten's LINQ takes them. Each answers the command Marten builds
    /// (`ToCommand()`: its text and its parameters) and the rows it reads.
    /// </summary>
    private static readonly Dictionary<string, Func<IQuerySession, IQueryable>> LinqQueries = new()
    {
        // the three canonical queries
        ["nested-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Inner.Number > 5),
        ["any-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number > 5)),
        ["select-flat"] = s => s.Query<InteropQueryTarget>().Select(x => new InteropQuerySummary { Name = x.Name, Number = x.Number }),

        // no filter at all
        ["all"] = s => s.Query<InteropQueryTarget>(),

        // comparisons on each kind of member
        ["int-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number == 3),
        ["int-ne"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number != 3),
        ["int-ge"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number >= 3),
        ["int-lt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number < 3),
        ["int-le"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number <= 3),
        ["long-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Long > 3000000000L),
        ["double-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Ratio > 2.5),
        ["decimal-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Amount > 7.5m),
        ["string-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name == "charlie"),
        ["string-ne"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name != "charlie"),
        ["string-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name.CompareTo("charlie") > 0),
        ["bool-member"] = s => s.Query<InteropQueryTarget>().Where(x => x.Flag),
        ["bool-not"] = s => s.Query<InteropQueryTarget>().Where(x => !x.Flag),
        ["bool-eq-true"] = s => s.Query<InteropQueryTarget>().Where(x => x.Flag == true),
        ["bool-eq-false"] = s => s.Query<InteropQueryTarget>().Where(x => x.Flag == false),
        ["nullable-bool-eq-true"] = s => s.Query<InteropQueryTarget>().Where(x => x.NullableFlag == true),
        ["nullable-bool-ne-true"] = s => s.Query<InteropQueryTarget>().Where(x => x.NullableFlag != true),
        ["enum-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Color == InteropQueryColor.Green),
        ["enum-ne"] = s => s.Query<InteropQueryTarget>().Where(x => x.Color != InteropQueryColor.Green),
        ["guid-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.OtherId == new Guid("00000000-0000-0000-0000-000000000003")),
        ["id-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Id == new Guid("10000000-0000-0000-0000-000000000003")),
        ["date-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.HappenedAt > new DateTimeOffset(2026, 3, 1, 0, 0, 0, TimeSpan.Zero)),
        ["null-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.NullableNumber == null),
        ["null-ne"] = s => s.Query<InteropQueryTarget>().Where(x => x.NullableNumber != null),
        ["nullable-gt"] = s => s.Query<InteropQueryTarget>().Where(x => x.NullableNumber > 20),
        ["string-null"] = s => s.Query<InteropQueryTarget>().Where(x => x.Nickname == null),
        ["child-document-null"] = s => s.Query<InteropQueryTarget>().Where(x => x.Spare == null),
        ["child-document-not-null"] = s => s.Query<InteropQueryTarget>().Where(x => x.Spare != null),

        // naming: a renamed member, a nested member, a renamed nested member, three levels
        ["renamed-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Title == "Title 3"),
        ["nested-string-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Inner.Name == "inner 3"),
        ["nested-renamed-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Inner.Zip == "zip-3"),
        ["three-levels-ge"] = s => s.Query<InteropQueryTarget>().Where(x => x.Inner.Deeper.Level >= 6),

        // boolean logic
        ["and"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 2 && x.Name == "charlie"),
        ["or"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 6 || x.Name == "charlie"),
        ["and-or"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 2 && (x.Name == "charlie" || x.Name == "delta")),
        ["and-three"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 2 && x.Number < 7 && x.Flag),
        ["not-compare"] = s => s.Query<InteropQueryTarget>().Where(x => !(x.Number > 3)),
        ["not-and"] = s => s.Query<InteropQueryTarget>().Where(x => !(x.Number > 3 && x.Flag)),
        ["two-wheres"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 2).Where(x => x.Name == "charlie"),

        // membership
        ["is-one-of"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number.IsOneOf(1, 3, 5)),
        ["string-is-one-of"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name.IsOneOf("alpha", "charlie")),

        // strings
        ["starts-with"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name.StartsWith("ch")),
        ["ends-with"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name.EndsWith("lie")),
        ["contains"] = s => s.Query<InteropQueryTarget>().Where(x => x.Name.Contains("arl")),

        // child collections: each strategy of ChildCollectionWhereClause
        ["any-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number == 5)),
        ["any-eq-string"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Name == "child 5")),
        ["any-and-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number == 5 && c.Name == "child 5")),
        ["any-mixed-and"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number > 4 && c.Name == "child 5")),
        ["any-or-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number == 5 || c.Name == "child 2")),
        ["any-or-mixed"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number > 7 || c.Name == "child 2")),
        ["any-ge-and-lt"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number >= 5 && c.Number < 7)),
        ["any-enum-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Color == InteropQueryColor.Blue)),
        ["any-bool"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Flag)),
        ["any-ne"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any(c => c.Number != 5)),
        ["any-no-predicate"] = s => s.Query<InteropQueryTarget>().Where(x => x.Children.Any()),
        ["any-and-outer"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 2 && x.Children.Any(c => c.Number > 5)),
        ["not-any-gt"] = s => s.Query<InteropQueryTarget>().Where(x => !x.Children.Any(c => c.Number > 5)),
        ["not-any-eq"] = s => s.Query<InteropQueryTarget>().Where(x => !x.Children.Any(c => c.Number == 5)),

        // value collections
        ["tags-contains"] = s => s.Query<InteropQueryTarget>().Where(x => x.Tags.Contains("tag-3")),
        ["numbers-contains"] = s => s.Query<InteropQueryTarget>().Where(x => x.Numbers.Contains(6)),
        ["tags-any-eq"] = s => s.Query<InteropQueryTarget>().Where(x => x.Tags.Any(t => t == "tag-3")),

        // projections
        ["select-flat-where"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 3).Select(x => new InteropQuerySummary { Name = x.Name, Number = x.Number }),
        ["select-renamed-nested"] = s => s.Query<InteropQueryTarget>().Select(x => new InteropQueryLabel { Title = x.Title, Zip = x.Inner.Zip, Level = x.Inner.Deeper.Level }),
        ["select-nullable"] = s => s.Query<InteropQueryTarget>().Select(x => new InteropQueryNullable { Nickname = x.Nickname, NullableNumber = x.NullableNumber, Number = x.Number }),
        ["select-scalar-string"] = s => s.Query<InteropQueryTarget>().Select(x => x.Name),
        ["select-scalar-int"] = s => s.Query<InteropQueryTarget>().Select(x => x.Number),
        ["select-scalar-nested"] = s => s.Query<InteropQueryTarget>().Select(x => x.Inner.Number),
        ["select-anonymous"] = s => s.Query<InteropQueryTarget>().Select(x => new { x.Name, x.Number }),

        // ordering and paging
        ["order-by"] = s => s.Query<InteropQueryTarget>().OrderBy(x => x.Number),
        ["order-by-desc"] = s => s.Query<InteropQueryTarget>().OrderByDescending(x => x.Number),
        ["order-by-string"] = s => s.Query<InteropQueryTarget>().OrderBy(x => x.Name),
        ["order-by-nested-then"] = s => s.Query<InteropQueryTarget>().OrderBy(x => x.Inner.Number).ThenByDescending(x => x.Name),
        ["where-order-take-skip"] = s => s.Query<InteropQueryTarget>().Where(x => x.Number > 1).OrderBy(x => x.Number).Skip(2).Take(3),
        ["take"] = s => s.Query<InteropQueryTarget>().OrderBy(x => x.Number).Take(2),

        // the filters Marten adds: tenancy, soft deletes, a hierarchy
        ["tenanted-all"] = s => s.Query<InteropQueryTenanted>(),
        ["tenanted-where"] = s => s.Query<InteropQueryTenanted>().Where(x => x.Number > 1),
        ["tenanted-and"] = s => s.Query<InteropQueryTenanted>().Where(x => x.Number > 1 && x.Number < 3),
        ["archived-all"] = s => s.Query<InteropQueryArchived>(),
        ["archived-where"] = s => s.Query<InteropQueryArchived>().Where(x => x.Number > 1),
        ["archived-or"] = s => s.Query<InteropQueryArchived>().Where(x => x.Number > 5 || x.Number < 2),
        ["archived-and"] = s => s.Query<InteropQueryArchived>().Where(x => x.Number > 1 && x.Number < 4),
        ["animal-all"] = s => s.Query<InteropQueryAnimal>(),
        ["animal-where"] = s => s.Query<InteropQueryAnimal>().Where(x => x.Legs > 2),
        ["dog-all"] = s => s.Query<InteropQueryDog>(),
        ["dog-where"] = s => s.Query<InteropQueryDog>().Where(x => x.Name == "Rex"),
        ["dog-and"] = s => s.Query<InteropQueryDog>().Where(x => x.Name == "Rex" && x.Legs > 3),
        ["dog-or"] = s => s.Query<InteropQueryDog>().Where(x => x.Name == "Rex" || x.Legs > 3),
        ["both-all"] = s => s.Query<InteropQueryBoth>(),
        ["both-where"] = s => s.Query<InteropQueryBoth>().Where(x => x.Number > 1),
        ["both-and"] = s => s.Query<InteropQueryBoth>().Where(x => x.Number > 1 && x.Number < 4),
        ["both-or"] = s => s.Query<InteropQueryBoth>().Where(x => x.Number > 3 || x.Number < 2),
        ["shape-all"] = s => s.Query<InteropQueryShape>(),
        ["shape-where"] = s => s.Query<InteropQueryShape>().Where(x => x.Sides > 1),
        ["circle-all"] = s => s.Query<InteropQueryCircle>(),
        ["circle-where"] = s => s.Query<InteropQueryCircle>().Where(x => x.Radius > 3),
        ["circle-and"] = s => s.Query<InteropQueryCircle>().Where(x => x.Radius > 3 && x.Radius < 9),
        ["circle-or"] = s => s.Query<InteropQueryCircle>().Where(x => x.Radius > 3 || x.Sides > 5),
    };

    private static async Task<object> LinqCalls(Dictionary<string, string> o)
    {
        var request = JsonNode.Parse(await File.ReadAllTextAsync(o["in"]))!;
        var enumsAsStrings = request["enumsAsStrings"]?.GetValue<bool>() ?? false;
        if (request["seed"]?.GetValue<bool>() ?? false) await LinqSeed(o, enumsAsStrings);
        await using var store = OpenQueryStore(o, enumsAsStrings);

        var names = request["queries"]?.AsArray().Select(x => x!.GetValue<string>()).ToList() ?? LinqQueries.Keys.ToList();
        var tenant = request["tenant"]?.GetValue<string>();
        var sessionKind = request["session"]?.GetValue<string>() ?? "query";
        // "rows": "ids" answers a document as its id alone: the form of the answers kept for the tests that run without .NET
        var idsOnly = request["rows"]?.GetValue<string>() == "ids";
        var answers = new List<object>();
        foreach (var name in names)
        {
            try
            {
                // the request's tenant is for the queries over the conjoined type; every other runs in the default tenant
                var inTenant = tenant != null && LinqTenanted.Any(name.StartsWith);
                await using IQuerySession session = sessionKind switch
                {
                    "query" => inTenant ? store.QuerySession(tenant!) : store.QuerySession(),
                    "lightweight" => inTenant ? store.LightweightSession(tenant!) : store.LightweightSession(),
                    "identity" => inTenant ? store.IdentitySession(tenant!) : store.IdentitySession(),
                    var other => throw new ArgumentException($"Unknown session '{other}'")
                };
                var queryable = LinqQueries[name](session);
                answers.Add(await LinqAnswer(name, (dynamic)queryable, store.Serializer, idsOnly));
            }
            catch (Exception e)
            {
                answers.Add(new { name, error = e.GetType().FullName, message = e.Message.Length > 400 ? e.Message[..400] : e.Message, sqlState = SqlStateOf(e) });
            }
        }

        return new { martenVersion = MartenVersion, schema = o["schema"], names = LinqQueries.Keys.ToList(), answers };
    }

    /// <summary>The queries over a conjoined type, by the start of their names: QueryFixtures.inTenant on the JVM.</summary>
    private static readonly string[] LinqTenanted = ["tenanted-", "both-", "shape-", "circle-"];

    private static readonly string[] LinqNames = ["alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel"];

    /// <summary>Document <paramref name="i" /> of the eight both runtimes write: the JVM twin is QueryFixtures.target(i).</summary>
    private static InteropQueryTarget LinqTarget(int i) => new()
    {
        Id = new Guid($"10000000-0000-0000-0000-00000000000{i}"),
        Number = i,
        Long = i * 1_000_000_000L,
        Ratio = i * 1.5,
        Amount = i * 2.5m,
        Flag = i % 3 != 0,
        NullableFlag = i % 3 == 0 ? null : i % 2 == 0,
        Name = LinqNames[i - 1],
        Nickname = i % 2 == 0 ? null : "nick " + i,
        Title = "Title " + i,
        Color = (InteropQueryColor)(i % 3),
        NullableNumber = i % 3 == 0 ? null : i * 10,
        OtherId = new Guid($"00000000-0000-0000-0000-00000000000{i}"),
        HappenedAt = new DateTimeOffset(2026, i, 15, 12, 0, 0, TimeSpan.Zero),
        Inner = new InteropQueryInner { Number = i + 2, Name = "inner " + i, Zip = "zip-" + i, Deeper = new InteropQueryDeeper { Level = i * 2 } },
        Spare = i % 4 == 0 ? new InteropQueryInner { Number = i, Name = "spare " + i, Zip = "spare-" + i } : null,
        Children = Enumerable.Range(0, i % 4).Select(c => new InteropQueryChild
        {
            Number = i + c, Name = "child " + (i + c), Color = (InteropQueryColor)((i + c) % 3), Flag = (i + c) % 2 == 0
        }).ToList(),
        Tags = Enumerable.Range(0, i % 3).Select(t => "tag-" + (i + t)).ToList(),
        Numbers = [i, i * 2, 7 - i]
    };

    private static async Task LinqSeed(Dictionary<string, string> o, bool enumsAsStrings)
    {
        await using (var conn = new NpgsqlConnection(ConnectionString(o)))
        {
            await conn.OpenAsync();
            await using var drop = new NpgsqlCommand($"drop schema if exists {Quote(o["schema"])} cascade", conn);
            await drop.ExecuteNonQueryAsync();
        }

        await using var store = OpenQueryStore(o, enumsAsStrings, AutoCreate.All);
        await using (var session = store.LightweightSession())
        {
            for (var i = 1; i <= 8; i++) session.Store(LinqTarget(i));
            for (var i = 1; i <= 4; i++) session.Store(new InteropQueryArchived { Id = new Guid($"30000000-0000-0000-0000-00000000000{i}"), Number = i });
            session.Store<InteropQueryAnimal>(new InteropQueryAnimal { Id = new Guid("40000000-0000-0000-0000-000000000001"), Legs = 2 });
            session.Store<InteropQueryAnimal>(new InteropQueryAnimal { Id = new Guid("40000000-0000-0000-0000-000000000002"), Legs = 6 });
            session.Store<InteropQueryAnimal>(new InteropQueryDog { Id = new Guid("40000000-0000-0000-0000-000000000003"), Legs = 4, Name = "Rex" });
            session.Store<InteropQueryAnimal>(new InteropQueryDog { Id = new Guid("40000000-0000-0000-0000-000000000004"), Legs = 3, Name = "Tripod" });
            await session.SaveChangesAsync();
            session.Delete<InteropQueryArchived>(new Guid("30000000-0000-0000-0000-000000000003"));
            await session.SaveChangesAsync();
        }

        foreach (var tenant in new[] { "red", "blue" })
        {
            await using var session = store.LightweightSession(tenant);
            var offset = tenant == "red" ? 0 : 10;
            for (var i = 1; i <= 3; i++) session.Store(new InteropQueryTenanted { Id = new Guid($"20000000-0000-0000-0000-00000000000{i}"), Number = i + offset });
            for (var i = 1; i <= 4; i++) session.Store(new InteropQueryBoth { Id = new Guid($"50000000-0000-0000-0000-00000000000{i}"), Number = i + offset });
            session.Store<InteropQueryShape>(new InteropQueryShape { Id = new Guid("60000000-0000-0000-0000-000000000001"), Sides = 3 + offset });
            session.Store<InteropQueryShape>(new InteropQueryShape { Id = new Guid("60000000-0000-0000-0000-000000000002"), Sides = 4 + offset });
            for (var i = 3; i <= 5; i++) session.Store<InteropQueryShape>(new InteropQueryCircle { Id = new Guid($"60000000-0000-0000-0000-00000000000{i}"), Sides = offset, Radius = i + offset });
            await session.SaveChangesAsync();
            session.Delete<InteropQueryBoth>(new Guid("50000000-0000-0000-0000-000000000003"));
            session.Delete<InteropQueryShape>(new Guid("60000000-0000-0000-0000-000000000002"));
            session.Delete<InteropQueryShape>(new Guid("60000000-0000-0000-0000-000000000005"));
            await session.SaveChangesAsync();
        }
    }

    private static async Task<object> LinqAnswer<T>(string name, IQueryable<T> queryable, Marten.ISerializer serializer, bool idsOnly) where T : notnull
    {
        var command = queryable.ToCommand(FetchType.FetchMany);
        var parameters = command.Parameters.Select(p => new
        {
            dbType = p.DataTypeName ?? (p.NpgsqlValue is null ? "null" : p.NpgsqlDbType.ToString()),
            npgsqlDbType = p.NpgsqlDbType.ToString(),
            clrType = p.Value?.GetType().Name,
            value = LinqValue(p.Value)
        }).ToList();
        var rows = await queryable.ToListAsync();
        return new
        {
            name,
            sql = command.CommandText,
            parameters,
            // a row as the store's own serializer writes it: the class the row is, the store's names and enums
            rows = rows.Select(r => LinqRow(r is null ? null : JsonNode.Parse(serializer.ToJson(r)), idsOnly)).ToList()
        };
    }

    private static JsonNode? LinqRow(JsonNode? row, bool idsOnly) =>
        idsOnly && row is JsonObject document && document["id"] is { } id ? new JsonObject { ["id"] = id.DeepClone() } : row;

    private static string? LinqValue(object? value) => value switch
    {
        null or DBNull => null,
        byte[] bytes => Encoding.UTF8.GetString(bytes),
        ReadOnlyMemory<byte> memory => Encoding.UTF8.GetString(memory.Span),
        ArraySegment<byte> segment => Encoding.UTF8.GetString(segment),
        DateTimeOffset at => at.ToUniversalTime().ToString("O"),
        DateTime at => at.ToString("O"),
        Array array => "[" + string.Join(",", array.Cast<object?>().Select(LinqValue)) + "]",
        IFormattable f => f.ToString(null, System.Globalization.CultureInfo.InvariantCulture),
        _ => value.ToString()
    };
}
