using JasperFx.Events;
using JasperFx.Events.Aggregation;
using JasperFx.MultiTenancy;
using Marten;
using Marten.Events;
using Weasel.Core;

namespace MartenInterop;

// Tagged events, their boundaries and their tag tables (#51): one tag type for each value a tag table can hold, events
// that are tagged by hand, by their members and by a rule, and one boundary aggregate. The JVM's twins are in
// TagFixtures.kt.

public readonly record struct TagStudent(Guid Value);
public record TagCourse(string Value);
public readonly record struct TagTerm(int Value);
public readonly record struct TagLedger(long Value);
public readonly record struct TagRoom(short Value);
public readonly record struct TagDay(DateOnly Value);

public record SeatTaken(string Who);
public record SeatDropped(string Who);

/// <summary>Tagged by its own members.</summary>
public record SeatMoved(string Who, [property: DcbTag] TagStudent Student, [property: DcbTag] TagCourse Course);

/// <summary>Tagged by the shape's rule, with the course it names.</summary>
public record SeatNoted(string Who, string CourseCode);

/// <summary>Two events whose members' tag types only the shape tags-discovered finds.</summary>
public record SeatPriced([property: DcbTag] TagTerm Term, [property: DcbTag] TagLedger Ledger);
public record SeatAired([property: DcbTag] TagRoom Room, [property: DcbTag] TagDay Day);

/// <summary>What a boundary decides on.</summary>
[BoundaryAggregate]
public class SeatRoster
{
    public int Taken { get; set; }
    public int Dropped { get; set; }
    public int Moved { get; set; }

    public void Apply(SeatTaken _) => Taken++;
    public void Apply(SeatDropped _) => Dropped++;
    public void Apply(SeatMoved _) => Moved++;
}

public static class TagShapes
{
    public static void Configure(StoreOptions options, Type? identity = null)
    {
        options.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
        options.Events.AddEventType<SeatTaken>();
        options.Events.AddEventType<SeatDropped>();
        options.Events.AddEventType<SeatMoved>();
        options.Events.AddEventType<SeatNoted>();
        var student = options.Events.RegisterTagType<TagStudent>("student");
        if (identity == typeof(TagStudent)) student.AsStreamIdentity();
        var course = options.Events.RegisterTagType<TagCourse>("course");
        if (identity == typeof(TagCourse)) course.AsStreamIdentity();
        options.Events.RegisterTagType<TagTerm>("term");
        options.Events.RegisterTagType<TagLedger>("ledger");
        options.Events.RegisterTagType<TagRoom>("room");
        options.Events.RegisterTagType<TagDay>("day");
        options.Events.TagWith<SeatNoted, TagCourse>(e => new TagCourse(e.CourseCode));
    }

    private static Shape Of(string name, string description, Action<StoreOptions> more) =>
        new(name, description, o => { Configure(o); more(o); });

    public static IEnumerable<Shape> All()
    {
        const string what = "The tagged events of TagFixtures.cs";
        yield return Of("tags", $"{what}, for Guid streams.", _ => { });
        yield return Of("tags-quick", $"{what}, with Events.AppendMode = Quick.", o => o.Events.AppendMode = EventAppendMode.Quick);
        yield return Of("tags-string", $"{what}, for string-keyed streams.", o => o.Events.StreamIdentity = StreamIdentity.AsString);
        yield return Of("tags-string-quick", $"{what}, for string-keyed streams with Events.AppendMode = Quick.", o =>
        {
            o.Events.StreamIdentity = StreamIdentity.AsString;
            o.Events.AppendMode = EventAppendMode.Quick;
        });
        yield return Of("tags-conjoined", $"{what}, under conjoined tenancy.", o => o.Events.TenancyStyle = TenancyStyle.Conjoined);
        yield return Of("tags-conjoined-string-quick", $"{what}, under conjoined tenancy, for string-keyed streams with Events.AppendMode = Quick.", o =>
        {
            o.Events.TenancyStyle = TenancyStyle.Conjoined;
            o.Events.StreamIdentity = StreamIdentity.AsString;
            o.Events.AppendMode = EventAppendMode.Quick;
        });
        yield return Of("tags-by-value", $"{what}, with DcbConflictScope.TagValue.", o => o.Events.DcbConflictScope = DcbConflictScope.TagValue);
        yield return Of("tags-recording-types", $"{what}, with DcbConflictScope.TagValueRecordingEventTypes.",
            o => o.Events.DcbConflictScope = DcbConflictScope.TagValueRecordingEventTypes);

        yield return new("tags-streams", $"{what}, with the student as the stream's identity.", o => Configure(o, typeof(TagStudent)));
        yield return new("tags-streams-string-quick", $"{what}, with the course as the stream's identity, for string-keyed streams with Events.AppendMode = Quick.", o =>
        {
            Configure(o, typeof(TagCourse));
            o.Events.StreamIdentity = StreamIdentity.AsString;
            o.Events.AppendMode = EventAppendMode.Quick;
        });

        // Shapes the harness records what Marten does with
        yield return new("tags-mixed-case", "One tag type with upper-case letters in its table suffix.", o =>
        {
            o.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
            o.Events.AddEventType<SeatTaken>();
            o.Events.RegisterTagType<TagCourse>("Course");
        });
        yield return new("tags-discovered", "The tag types Marten finds on the members of three events, none of them registered.", o =>
        {
            o.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
            o.Events.AddEventType<SeatMoved>();
            o.Events.AddEventType<SeatPriced>();
            o.Events.AddEventType<SeatAired>();
        });
    }
}
