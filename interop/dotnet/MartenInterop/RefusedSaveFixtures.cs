using JasperFx.Events;
using Marten;

namespace MartenInterop;

// Saves the server refuses in a statement behind their append (#54): the tagged events of TagFixtures.cs, and two
// document types with a unique index and a foreign key to refuse one. The JVM's twins are in RefusedSaveFixtures.kt.

public class RefusedOwner
{
    public Guid Id { get; set; }
}

public class RefusedNote
{
    public Guid Id { get; set; }
    public string Title { get; set; } = "";
    public Guid? OwnerId { get; set; }
}

public static class RefusedSaveShapes
{
    private static void Configure(StoreOptions options)
    {
        TagShapes.Configure(options);
        options.Schema.For<RefusedOwner>();
        options.Schema.For<RefusedNote>().UniqueIndex(x => x.Title).ForeignKey<RefusedOwner>(x => x.OwnerId!);
    }

    public static IEnumerable<Shape> All()
    {
        const string what = "The tagged events of TagFixtures.cs and the documents of RefusedSaveFixtures.cs";
        yield return new("refused-saves", $"{what}, for Guid streams.", Configure);
        yield return new("refused-saves-string-quick", $"{what}, for string-keyed streams with Events.AppendMode = Quick.", o =>
        {
            Configure(o);
            o.Events.StreamIdentity = StreamIdentity.AsString;
            o.Events.AppendMode = EventAppendMode.Quick;
        });
    }
}
