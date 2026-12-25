using Marten;
using Marten.Schema;
using Marten.Schema.Indexing.FullText;

namespace MartenInterop;

// The documents of the search index shapes (#42). The JVM side mirrors each as a class of the same simple name in
// SearchFixtures.kt, with the same indexes declared on its mapping in the same order, so the schema parity checks
// compare every full-text, weighted full-text and ngram index, both ways.

/// <summary>The whole document, under the default configuration.</summary>
public class InteropSearchWhole
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
}

/// <summary>The whole document under another configuration, and once more under a third with a name of its own.</summary>
public class InteropSearchConfigured
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
}

public class InteropSearchOrigin
{
    public string City { get; set; } = "";
}

/// <summary>Indexes over members: one, two with a nested one, a number, a member stored under another name; and ngram indexes.</summary>
public class InteropSearchArticle
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
    public string Body { get; set; } = "";
    public int Number { get; set; }
    public InteropSearchOrigin Origin { get; set; } = new();
}

/// <summary>Weighted indexes: the default one, one under another configuration, and one named.</summary>
public class InteropSearchWeighted
{
    public Guid Id { get; set; }
    public string? Title { get; set; }
    public string? Tagline { get; set; }
    public string? Description { get; set; }
    public InteropSearchOrigin Origin { get; set; } = new();
}

/// <summary>
/// A member duplicated before its search indexes are declared (indexed through its column) and one duplicated after
/// (indexed through the document). The weighted index is over a column declared text: over a varchar column, which
/// Name's is, Marten reads a weighted index as changed at every migration (the shape search-weighted-on-varchar-column).
/// </summary>
public class InteropSearchDuplicated
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public string Label { get; set; } = "";
    public string Title { get; set; } = "";
    public string Later { get; set; } = "";
}

/// <summary>A weighted index over a duplicated varchar column: not a parity shape's document.</summary>
public class InteropSearchVarcharWeighted
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public string Title { get; set; } = "";
}

/// <summary>Conjoined, with its indexes starting by the tenant: a search index is not one of them.</summary>
public class InteropSearchTenant
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
}

/// <summary>The attribute on the class: the whole document.</summary>
[FullTextIndex]
public class InteropSearchBook
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
}

/// <summary>
/// The attribute on members: two of the default configuration make one index, with a member that is also a
/// duplicated field; one of another configuration; one with a name.
/// </summary>
public class InteropSearchPost
{
    public Guid Id { get; set; }
    [FullTextIndex] public string EnglishText { get; set; } = "";
    [FullTextIndex] public string MoreEnglish { get; set; } = "";
    [FullTextIndex(RegConfig = "italian")] public string ItalianText { get; set; } = "";
    [FullTextIndex(IndexName = "mt_interop_search_named", RegConfig = "french")] public string FrenchText { get; set; } = "";
    [DuplicateField] [FullTextIndex] public string Subject { get; set; } = "";
}

public static class SearchShapes
{
    public static void Configure(StoreOptions o)
    {
        o.Schema.For<InteropSearchWhole>().FullTextIndex();
        o.Schema.For<InteropSearchConfigured>()
            .FullTextIndex("italian")
            .FullTextIndex(index =>
            {
                index.Name = "mt_interop_search_custom";
                index.RegConfig = "french";
            });
        o.Schema.For<InteropSearchArticle>()
            .FullTextIndex(index =>
            {
                index.Name = "mt_interop_search_body";
                index.RegConfig = "french";
            }, x => x.Body, x => x.Number)
            .FullTextIndex(x => x.Title)
            .FullTextIndex("italian", x => x.Title, x => x.Origin.City)
            .NgramIndex(x => x.Title)
            .NgramIndex(x => x.Origin.City)
            .NgramIndex(index => index.Name = "interop_search_body_ngram", x => x.Body);
        o.Schema.For<InteropSearchWeighted>()
            .WeightedFullTextIndex(w => w
                .Weighted(x => x.Title, TextSearchWeight.A)
                .Weighted(x => x.Tagline, TextSearchWeight.B)
                .Weighted(x => x.Origin.City, TextSearchWeight.C)
                .Weighted(x => x.Description))
            .WeightedFullTextIndex(w => w.Weighted(x => x.Title, TextSearchWeight.A).Weighted(x => x.Description, TextSearchWeight.C), "french")
            .WeightedFullTextIndex(w => w.Weighted(x => x.Tagline, TextSearchWeight.B).Weighted(x => x.Title), "italian", "Interop_Search_Weighted");
        o.Schema.For<InteropSearchDuplicated>()
            .Duplicate(x => x.Name)
            .Duplicate(x => x.Label, pgType: "text")
            .FullTextIndex(x => x.Name, x => x.Title)
            .NgramIndex(x => x.Name)
            .WeightedFullTextIndex(w => w.Weighted(x => x.Label, TextSearchWeight.A).Weighted(x => x.Title, TextSearchWeight.B), "french")
            .FullTextIndex("italian", x => x.Later)
            .NgramIndex(x => x.Later)
            .Duplicate(x => x.Later);
        o.Schema.For<InteropSearchTenant>().MultiTenanted().StartIndexesByTenantId().FullTextIndex(x => x.Title).NgramIndex(x => x.Title);
        o.RegisterDocumentType<InteropSearchBook>();
        o.RegisterDocumentType<InteropSearchPost>();
    }

    /// <summary>Two search indexes given one name by their callbacks: what Marten builds for them is recorded.</summary>
    public static void ConfigureTwoIndexesOfOneName(StoreOptions o)
    {
        o.Schema.For<InteropSearchVarcharWeighted>()
            .FullTextIndex(index => { index.Name = "interop_search_same"; }, x => x.Title)
            .NgramIndex(index => { index.Name = "interop_search_same"; }, x => x.Name);
    }

    /// <summary>A weighted index over a duplicated varchar column, which Marten's own check then reads as changed.</summary>
    public static void ConfigureWeightedOnVarcharColumn(StoreOptions o)
    {
        o.Schema.For<InteropSearchVarcharWeighted>()
            .Duplicate(x => x.Name)
            .WeightedFullTextIndex(w => w.Weighted(x => x.Name, TextSearchWeight.A).Weighted(x => x.Title, TextSearchWeight.B));
    }
}
