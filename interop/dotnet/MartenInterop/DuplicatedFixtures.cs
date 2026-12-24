using System.Text;
using System.Text.Json.Serialization;
using Marten;
using Marten.Schema;
using Marten.Schema.Indexing.Unique;
using Weasel.Postgresql.Tables;

namespace MartenInterop;

// The documents of the duplicated-field shapes (#42). The JVM side mirrors each as a class of the same simple name in
// DuplicatedFixtures.kt, with the same duplicated fields declared on its mapping, so the schema parity checks compare
// every column and index both ways, and DuplicatedFieldInteropTests compares what each runtime's writes leave in the
// columns.

/// <summary>One duplicated field for each kind of member a column can hold.</summary>
public class InteropDuplicated
{
    public Guid Id { get; set; }
    public string? Name { get; set; }
    public bool Active { get; set; }
    public short Small { get; set; }
    public int Number { get; set; }
    public long Big { get; set; }
    public float Ratio { get; set; }
    public double Score { get; set; }
    public decimal Amount { get; set; }
    public Guid OwnerId { get; set; }
    public InteropShade Shade { get; set; }
    public InteropShade? MaybeShade { get; set; }
    // A DateTime with no offset (Kind = Unspecified): the JVM's LocalDateTime
    public DateTime? CreatedOn { get; set; }
    // A DateTime in UTC (Kind = Utc): the JVM's Instant
    public DateTime? HappenedAt { get; set; }
    public DateTimeOffset? SeenAt { get; set; }
    public DateOnly Day { get; set; }
    public TimeOnly OpensAt { get; set; }
    public TimeSpan Elapsed { get; set; }
    public string[]? Tags { get; set; }
    public int[]? Ranks { get; set; }
    public Guid[]? Owners { get; set; }
    public List<string>? Labels { get; set; }
    public InteropPart? Main { get; set; }
    public InteropSeat Seat { get; set; }
    public int? MaybeNumber { get; set; }
    // not duplicated: the second member of a computed index whose first member is
    public string? Note { get; set; }
}

/// <summary>A list duplicated with the column type Marten picks for it, jsonb: on its own, so what Marten does with it is measured apart.</summary>
public class InteropDuplicatedList
{
    public Guid Id { get; set; }
    public List<int>? Numbers { get; set; }
}

/// <summary>A char, which Marten gives a text column: on its own for the same reason.</summary>
public class InteropDuplicatedLetter
{
    public Guid Id { get; set; }
    public char Letter { get; set; }
}

/// <summary>Conjoined tenancy, with a duplicated field and a unique index over one within a tenant.</summary>
public class InteropDuplicatedTenant
{
    public Guid Id { get; set; }
    public string Code { get; set; } = "";
    public int Number { get; set; }
}

/// <summary>A hierarchy: two duplicated members of the root and two of a sub-class, one of them nested.</summary>
public class InteropDuplicatedAnimal
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public InteropShade Coat { get; set; }
}

public class InteropDuplicatedDog : InteropDuplicatedAnimal
{
    public string? Breed { get; set; }
    public InteropPart? Collar { get; set; }
}

/// <summary>Duplicated fields declared by attributes alone.</summary>
public class InteropDuplicatedAnnotated
{
    public Guid Id { get; set; }

    [DuplicateField] public string? Name { get; set; }

    [DuplicateField(PgType = "text", NotNull = true, IndexMethod = IndexMethod.hash, IndexName = "interop_duplicated_annotated_code")]
    public string Code { get; set; } = "";

    [DuplicateField(IndexSortOrder = SortOrder.Desc)] public int Rank { get; set; }

    [UniqueIndex(IndexType = UniqueIndexType.DuplicatedField)] public string? Serial { get; set; }

    [UniqueIndex(IndexType = UniqueIndexType.DuplicatedField, IndexName = "interop_duplicated_annotated_route")]
    public string? Origin { get; set; }

    [UniqueIndex(IndexType = UniqueIndexType.DuplicatedField, IndexName = "interop_duplicated_annotated_route")]
    public string? Destination { get; set; }
}

public static class DuplicatedShapes
{
    /// <summary>The duplicated-field shapes' documents and their fields; `DuplicatedFixtures.kt` declares the same on the JVM.</summary>
    public static void Configure(StoreOptions o) => Configure(o, localTimes: true);

    /// <summary>
    /// <paramref name="localTimes"/> false leaves out the field on CreatedOn, a DateTime the JVM holds as a
    /// LocalDateTime: the shape whose DateTime columns are `timestamp with time zone` has none, because the JVM
    /// refuses a time with no zone in such a column when the store is built, and Marten refuses the write.
    /// </summary>
    public static void Configure(StoreOptions o, bool localTimes)
    {
        o.RegisterValueType(typeof(InteropSeat));

        o.Schema.For<InteropDuplicated>()
            .Duplicate(x => x.Name)
            .Duplicate(x => x.Active)
            .Duplicate(x => x.Small)
            .Duplicate(x => x.Number, configure: i =>
            {
                i.SortOrder = SortOrder.Desc;
                i.Name = "interop_duplicated_numbers";
            })
            .Duplicate(x => x.Big)
            .Duplicate(x => x.Ratio)
            .Duplicate(x => x.Score)
            .Duplicate(x => x.Amount)
            .Duplicate(x => x.OwnerId, notNull: true)
            .Duplicate(x => x.Shade)
            .Duplicate(x => x.MaybeShade);

        if (localTimes) o.Schema.For<InteropDuplicated>().Duplicate(x => x.CreatedOn);

        o.Schema.For<InteropDuplicated>()
            .Duplicate(x => x.HappenedAt)
            .Duplicate(x => x.SeenAt)
            .Duplicate(x => x.Day)
            .Duplicate(x => x.OpensAt)
            .Duplicate(x => x.Elapsed)
            .Duplicate(x => x.Tags)
            .Duplicate(x => x.Ranks, configure: i => i.Method = IndexMethod.gin)
            .Duplicate(x => x.Owners)
            .Duplicate(x => x.Labels, pgType: "text[]")
            .Duplicate(x => x.Main!.Name)
            .Duplicate(x => x.Main!.Weight)
            .Duplicate(x => x.Seat)
            .Duplicate(x => x.MaybeNumber)
            // a computed index over a duplicated member and one that is not
            .Index(new System.Linq.Expressions.Expression<Func<InteropDuplicated, object>>[] { x => x.Name!, x => x.Note! });

        o.Schema.For<InteropDuplicatedList>().Duplicate(x => x.Numbers);
        o.Schema.For<InteropDuplicatedLetter>().Duplicate(x => x.Letter);

        o.Schema.For<InteropDuplicatedTenant>().MultiTenanted()
            .Duplicate(x => x.Code)
            .UniqueIndex(UniqueIndexType.DuplicatedField, "interop_duplicated_number_per_tenant", TenancyScope.PerTenant, x => x.Number);

        o.Schema.For<InteropDuplicatedAnimal>().AddSubClass<InteropDuplicatedDog>()
            .Duplicate(x => x.Name)
            .Duplicate(x => x.Coat)
            .Duplicate<InteropDuplicatedDog>(x => x.Breed)
            .Duplicate<InteropDuplicatedDog>(x => x.Collar!.Name);

        o.RegisterDocumentType<InteropDuplicatedAnnotated>();
    }
}
