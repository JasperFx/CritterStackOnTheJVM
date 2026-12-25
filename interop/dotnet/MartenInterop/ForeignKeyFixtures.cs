using Marten;
using Marten.Schema;
using Weasel.Postgresql.Tables;
using CascadeAction = Weasel.Postgresql.CascadeAction;

// A reference is a nullable member on purpose (no reference is a null), and Marten's ForeignKey takes an
// Expression<Func<T, object>>: the conversion is what the compiler warns about, on every key below.
#pragma warning disable CS8603

namespace MartenInterop;

// The documents of the foreign key shape (#42). The JVM side mirrors each as a class of the same simple name in
// ForeignKeyFixtures.kt, with the same keys declared on its mapping, so the schema parity checks compare every
// constraint, every column a key adds and every index on one, both ways.

/// <summary>The referenced document of most keys.</summary>
public class InteropFkAuthor
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
}

/// <summary>Referenced by its string id: the referencing column is a varchar.</summary>
public class InteropFkSeries
{
    public string Id { get; set; } = "";
}

public class InteropFkPublisher
{
    public Guid Id { get; set; }
}

public class InteropFkOrigin
{
    public Guid? PublisherId { get; set; }
}

/// <summary>
/// One key of each kind a single-tenanted type can have: plain, with cascade actions, a name of its own and a hash
/// index, on a nested member, to a string id, and to a table the store does not own.
/// </summary>
public class InteropFkBook
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
    public Guid? AuthorId { get; set; }
    public Guid? EditorId { get; set; }
    public string? SeriesId { get; set; }
    public int? CustomerCode { get; set; }
    public InteropFkOrigin Origin { get; set; } = new();
}

/// <summary>Keyed by the id of the author it belongs to: the id is the key, and it cascades.</summary>
public class InteropFkProfile
{
    public Guid Id { get; set; }
    public string Bio { get; set; } = "";
}

/// <summary>A key to its own table.</summary>
public class InteropFkCategory
{
    public Guid Id { get; set; }
    public Guid? ParentId { get; set; }
}

/// <summary>A key by attribute alone.</summary>
public class InteropFkAnnotated
{
    public Guid Id { get; set; }

    [ForeignKey(typeof(InteropFkAuthor))]
    public Guid? AuthorId { get; set; }
}

public class InteropFkTenantParent
{
    public Guid Id { get; set; }
}

/// <summary>Conjoined, referencing a conjoined type: the tenant is in the key. The second key has a name of its own.</summary>
public class InteropFkTenantChild
{
    public Guid Id { get; set; }
    public Guid? ParentId { get; set; }
    public Guid? OtherParentId { get; set; }
}

/// <summary>Conjoined, referencing a type that is not: the key is the column alone.</summary>
public class InteropFkTenantNote
{
    public Guid Id { get; set; }
    public Guid? AuthorId { get; set; }
}

/// <summary>Conjoined, with its key to a conjoined type declared BEFORE MultiTenanted().</summary>
public class InteropFkLateTenantChild
{
    public Guid Id { get; set; }
    public Guid? ParentId { get; set; }
}

/// <summary>Two conjoined types whose key's generated name is over 63 characters, and ends in a hash.</summary>
public class InteropFkLongTenantChildDocument
{
    public Guid Id { get; set; }
    public Guid? LongParentId { get; set; }
}

/// <summary>A hierarchy that is referenced by its root, and whose root holds a key of its own.</summary>
public class InteropFkAnimal
{
    public Guid Id { get; set; }
    public Guid? OwnerId { get; set; }
}

public class InteropFkDog : InteropFkAnimal
{
    public string Name { get; set; } = "";
}

public class InteropFkLeash
{
    public Guid Id { get; set; }
    public Guid? AnimalId { get; set; }
}

/// <summary>The sub-class shape's document: a key to a SUB-CLASS, which the JVM refuses (not a parity shape).</summary>
public class InteropFkTag
{
    public Guid Id { get; set; }
    public Guid? DogId { get; set; }
}

/// <summary>The probe shapes' documents: declarations the JVM refuses, measured here (not parity shapes).</summary>
public class InteropFkProbeTwice
{
    public Guid Id { get; set; }
    public Guid? AuthorId { get; set; }
}

public class InteropFkProbeOutside
{
    public Guid Id { get; set; }
}

public class InteropFkProbeLone
{
    public Guid Id { get; set; }
    public Guid? ParentId { get; set; }
}

public static class ForeignKeyShapes
{
    /// <summary>The schema and the table of the key to a table no store owns. The JVM tests create it.</summary>
    public const string ExternalSchema = "interop_external";
    public const string ExternalTable = "customers";

    public static void Configure(StoreOptions o)
    {
        o.RegisterDocumentType<InteropFkAuthor>();
        o.Schema.For<InteropFkBook>()
            .ForeignKey<InteropFkAuthor>(x => x.AuthorId)
            .ForeignKey<InteropFkAuthor>(x => x.EditorId, fk =>
            {
                fk.OnDelete = CascadeAction.Cascade;
                fk.OnUpdate = CascadeAction.SetNull;
                fk.Name = "interop_book_editor";
            }, index => index.Method = IndexMethod.hash)
            .ForeignKey<InteropFkSeries>(x => x.SeriesId)
            .ForeignKey<InteropFkPublisher>(x => x.Origin.PublisherId)
            .ForeignKey(x => x.CustomerCode, ExternalSchema, ExternalTable, "code", fk => fk.OnDelete = CascadeAction.SetNull);
        o.Schema.For<InteropFkProfile>().ForeignKey<InteropFkAuthor>(x => x.Id, fk => fk.OnDelete = CascadeAction.Cascade);
        o.Schema.For<InteropFkCategory>().ForeignKey<InteropFkCategory>(x => x.ParentId);
        o.RegisterDocumentType<InteropFkAnnotated>();

        o.Schema.For<InteropFkTenantParent>().MultiTenanted();
        o.Schema.For<InteropFkTenantChild>().MultiTenanted()
            .ForeignKey<InteropFkTenantParent>(x => x.ParentId)
            .ForeignKey<InteropFkTenantParent>(x => x.OtherParentId, fk => fk.Name = "interop_tenant_child_other");
        o.Schema.For<InteropFkTenantNote>().MultiTenanted().ForeignKey<InteropFkAuthor>(x => x.AuthorId);
        o.Schema.For<InteropFkLateTenantChild>().ForeignKey<InteropFkTenantParent>(x => x.ParentId).MultiTenanted();
        o.Schema.For<InteropFkLongTenantChildDocument>().MultiTenanted().ForeignKey<InteropFkTenantParent>(x => x.LongParentId);

        o.Schema.For<InteropFkAnimal>().AddSubClass<InteropFkDog>().ForeignKey<InteropFkAuthor>(x => x.OwnerId);
        o.Schema.For<InteropFkLeash>().ForeignKey<InteropFkAnimal>(x => x.AnimalId);
    }

    /// <summary>One member made a key twice through the registry: two keys of one name?</summary>
    public static void ConfigureKeyDeclaredTwice(StoreOptions o)
    {
        o.RegisterDocumentType<InteropFkAuthor>();
        o.Schema.For<InteropFkProbeTwice>().ForeignKey<InteropFkAuthor>(x => x.AuthorId).ForeignKey<InteropFkAuthor>(x => x.AuthorId);
    }

    /// <summary>One member made a key twice, with other settings the second time.</summary>
    public static void ConfigureKeyDeclaredTwiceDifferently(StoreOptions o)
    {
        o.RegisterDocumentType<InteropFkAuthor>();
        o.Schema.For<InteropFkProbeTwice>()
            .ForeignKey<InteropFkAuthor>(x => x.AuthorId)
            .ForeignKey<InteropFkAuthor>(x => x.AuthorId, fk => fk.OnDelete = CascadeAction.Cascade);
    }

    /// <summary>The same two documents with no key: the tables a later version adds the key to.</summary>
    public static void ConfigureKeyNotYetDeclared(StoreOptions o)
    {
        o.RegisterDocumentType<InteropFkAuthor>();
        o.RegisterDocumentType<InteropFkProbeTwice>();
    }

    /// <summary>One member made a key by the attribute and again through the registry.</summary>
    public static void ConfigureKeyByAttributeAndRegistry(StoreOptions o)
    {
        o.RegisterDocumentType<InteropFkAuthor>();
        o.Schema.For<InteropFkAnnotated>().ForeignKey<InteropFkAuthor>(x => x.AuthorId);
    }

    /// <summary>A key to a table no store owns, on the id member (interop_external.accounts, which the JVM tests create).</summary>
    public static void ConfigureOutsideKeyOnTheId(StoreOptions o)
    {
        o.Schema.For<InteropFkProbeOutside>().ForeignKey(x => x.Id, ExternalSchema, "accounts", "id");
    }

    /// <summary>A single-tenanted type with a key to a conjoined one.</summary>
    public static void ConfigureSingleTenantedToConjoined(StoreOptions o)
    {
        o.Schema.For<InteropFkTenantParent>().MultiTenanted();
        o.Schema.For<InteropFkProbeLone>().ForeignKey<InteropFkTenantParent>(x => x.ParentId);
    }

    /// <summary>A key to a sub-class of a hierarchy: what Marten builds for it, and what a write then does.</summary>
    public static void ConfigureKeyToSubClass(StoreOptions o)
    {
        o.Schema.For<InteropFkAnimal>().AddSubClass<InteropFkDog>();
        o.Schema.For<InteropFkTag>().ForeignKey<InteropFkDog>(x => x.DogId);
    }
}
