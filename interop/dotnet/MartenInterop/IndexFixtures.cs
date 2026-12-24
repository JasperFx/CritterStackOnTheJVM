using System.Linq.Expressions;
using System.Text.Json;
using System.Text.Json.Serialization;
using Marten;
using Marten.Schema;
using Marten.Schema.Indexing.Unique;
using Weasel.Postgresql.Tables;

namespace MartenInterop;

// The documents of the index shapes (#42). The JVM side mirrors each as a class of the same simple name in
// IndexFixtures.kt, with the same indexes declared on its mapping, so the schema parity checks compare every index
// definition both ways: one index for each kind of member the JVM can index.

public enum InteropShade
{
    Red,
    Green,
    Blue
}

public record InteropPart(string Name, int Weight);

/// <summary>
/// A value type that is not a document's id, written as the bare number: registered with RegisterValueType, which
/// is what makes Marten read it out of the document as the number it wraps.
/// </summary>
[JsonConverter(typeof(InteropSeatConverter))]
public readonly record struct InteropSeat(int Value);

public class InteropSeatConverter : JsonConverter<InteropSeat>
{
    public override InteropSeat Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options) => new(reader.GetInt32());

    public override void Write(Utf8JsonWriter writer, InteropSeat value, JsonSerializerOptions options) => writer.WriteNumberValue(value.Value);
}

/// <summary>One member for each kind an index can be over.</summary>
public class InteropIndexed
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public string Email { get; set; } = "";
    public short Small { get; set; }
    public int Number { get; set; }
    public long Big { get; set; }
    public float Ratio { get; set; }
    public double Score { get; set; }
    public decimal Amount { get; set; }
    public bool Active { get; set; }
    public Guid OwnerId { get; set; }
    public InteropShade Shade { get; set; }
    public DateTime CreatedOn { get; set; }
    public DateTimeOffset SeenAt { get; set; }
    public DateOnly Day { get; set; }
    public TimeOnly OpensAt { get; set; }
    public List<string> Tags { get; set; } = new();
    public List<int> Ranks { get; set; } = new();
    public List<InteropPart> Parts { get; set; } = new();
    public InteropPart Main { get; set; } = new("", 0);
    public InteropSeat Seat { get; set; }
}

/// <summary>Conjoined tenancy, with indexes that are global, per tenant and on tenant_id.</summary>
public class InteropTenantIndexed
{
    public Guid Id { get; set; }
    public string Code { get; set; } = "";
    public string Serial { get; set; } = "";
    public int Number { get; set; }
}

/// <summary>Conjoined tenancy with every computed index led by tenant_id (StartIndexesByTenantId).</summary>
public class InteropTenantFirstIndexed
{
    public Guid Id { get; set; }
    public string Code { get; set; } = "";
    public string Serial { get; set; } = "";
    public int Number { get; set; }
}

/// <summary>A hierarchy with indexes on its table.</summary>
public class InteropIndexedAnimal
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public int Legs { get; set; }
}

public class InteropIndexedDog : InteropIndexedAnimal
{
    public string Breed { get; set; } = "";
}

/// <summary>Indexes declared by attributes alone.</summary>
[GinIndexed]
[IndexedLastModified]
[IndexedCreatedAt]
public class InteropAnnotatedIndexed
{
    public Guid Id { get; set; }

    [UniqueIndex] public string Number { get; set; } = "";

    [UniqueIndex(IndexName = "interop_annotated_route")]
    public string Origin { get; set; } = "";

    [UniqueIndex(IndexName = "interop_annotated_route")]
    public string Destination { get; set; } = "";
}

/// <summary>Conjoined tenancy by attribute, with the tenant id index and a unique index within a tenant.</summary>
[MultiTenanted]
[IndexedTenantId]
public class InteropAnnotatedTenantIndexed
{
    public Guid Id { get; set; }

    [UniqueIndex(TenancyScope = TenancyScope.PerTenant)]
    public string Code { get; set; } = "";
}

/// <summary>
/// A type whose primary key's default name, pkey_{table}_id, is 65 characters: Marten ends it in a hash of the
/// whole name rather than let PostgreSQL clip it at 63.
/// </summary>
public class InteropLongDocumentTypeNameForPrimaryKeyConstraint
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
}

/// <summary>The same under conjoined tenancy, where tenant_id joins the key and its name: 73 characters.</summary>
public class InteropLongDocumentTypeNameForPrimaryKeyTenanted
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
}

public static class IndexShapes
{
    /// <summary>The index shapes' documents and their indexes; `IndexFixtures.kt` declares the same on the JVM.</summary>
    public static void Configure(StoreOptions o)
    {
        o.RegisterValueType(typeof(InteropSeat));

        o.Schema.For<InteropIndexed>()
            .Index(x => x.Name)
            .Index(x => x.Email, i =>
            {
                i.Casing = ComputedIndex.Casings.Lower;
                i.IsUnique = true;
                i.Name = "interop_indexed_email_lower";
            })
            .Index(x => x.Small)
            .Index(x => x.Number, i =>
            {
                i.SortOrder = SortOrder.Desc;
                i.Predicate = "(data ->> 'Number')::integer > 10";
                i.Name = "interop_indexed_big_numbers";
            })
            .Index(x => x.Big)
            .Index(x => x.Ratio)
            .Index(x => x.Score)
            .Index(x => x.Amount)
            .Index(x => x.Active)
            .Index(x => x.OwnerId)
            .Index(x => x.Shade)
            .Index(x => x.CreatedOn)
            .Index(x => x.SeenAt)
            .Index(x => x.Day)
            .Index(x => x.OpensAt)
            .Index(x => x.Tags)
            .Index(x => x.Ranks, i => i.Method = IndexMethod.gin)
            .Index(x => x.Parts, i => i.ToGinWithJsonbPathOps())
            .Index(x => x.Main.Name)
            .Index(x => x.Main.Weight)
            .Index(x => x.Seat)
            .Index(new Expression<Func<InteropIndexed, object>>[] { x => x.OwnerId, x => x.Active })
            .Index(new Expression<Func<InteropIndexed, object>>[] { x => x.Name, x => x.Main.Name },
                i => i.Casing = ComputedIndex.Casings.Upper)
            .UniqueIndex(x => x.Name, x => x.Number)
            .UniqueIndex("interop_one_owner_day", x => x.OwnerId, x => x.Day)
            .GinIndexJsonData()
            .GinIndexJsonDataMember(x => x.Parts)
            .GinIndexJsonDataMember(x => x.Main.Name)
            .IndexLastModified()
            .IndexCreatedAt();

        o.Schema.For<InteropTenantIndexed>().MultiTenanted()
            .Index(x => x.Number)
            .Index(x => x.Code, i => i.TenancyScope = TenancyScope.PerTenant)
            .UniqueIndex(x => x.Serial)
            .UniqueIndex(UniqueIndexType.Computed, "interop_code_per_tenant", TenancyScope.PerTenant, x => x.Code)
            .IndexTenantId()
            .IndexLastModified(i => i.TenancyScope = TenancyScope.PerTenant);

        o.Schema.For<InteropTenantFirstIndexed>().MultiTenanted().StartIndexesByTenantId()
            .Index(x => x.Number)
            .Index(x => x.Code, i => i.TenancyScope = TenancyScope.PerTenant)
            .UniqueIndex(x => x.Serial)
            .UniqueIndex(UniqueIndexType.Computed, "interop_first_code_per_tenant", TenancyScope.PerTenant, x => x.Code);

        o.Schema.For<InteropIndexedAnimal>().AddSubClass<InteropIndexedDog>()
            .Index(x => x.Name)
            .UniqueIndex(x => x.Legs, x => x.Name)
            .GinIndexJsonData()
            .IndexLastModified();

        o.RegisterDocumentType<InteropAnnotatedIndexed>();
        o.RegisterDocumentType<InteropAnnotatedTenantIndexed>();
        o.RegisterDocumentType<InteropLongDocumentTypeNameForPrimaryKeyConstraint>();
        o.Schema.For<InteropLongDocumentTypeNameForPrimaryKeyTenanted>().MultiTenanted();
    }
}
