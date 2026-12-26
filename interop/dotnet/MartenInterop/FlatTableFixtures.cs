using JasperFx;
using JasperFx.Events;
using JasperFx.Events.Projections;
using Marten;
using Marten.Events.Projections;
using Marten.Events.Projections.Flattened;
using Weasel.Core;
using Weasel.Postgresql.Tables;

namespace MartenInterop
{
    // Inline flat table projections (#50): the events, and the tables written from them. The JVM twins are in
    // FlatTableFixtures.kt.

    public enum FlatState { Open, OnHold, Closed }

    /// <summary>A type around one value, registered with the store as Marten asks.</summary>
    public record struct FlatCode(int Value);

    public record FlatPlace(string? City, int Floor);

    public record FlatOpened(
        string Account, int Count, long Total, decimal Amount, double Ratio, bool Flag, FlatState State, FlatState? Before,
        DateTime OpenedOn, DateTimeOffset SeenAt, DateOnly Day, FlatCode Code, FlatPlace? Place, string? Note);

    public record FlatAdded(string Account, int Count, decimal Amount);

    public record FlatTaken(string Account, int Count, decimal Amount);

    public record FlatNoted(string Account, string? Note);

    public record FlatClosed(string Account);

    /// <summary>A row per stream, with a column for each kind of value.</summary>
    public class FlatLedger: FlatTableProjection
    {
        public FlatLedger(Type key, StoreOptions options): base("flat_ledger", SchemaNameSource.EventSchema)
        {
            if (key == typeof(Guid)) Table.AddColumn<Guid>("id").AsPrimaryKey();
            else Table.AddColumn<string>("id").AsPrimaryKey();

            // Weasel derives no column type for an enum and none for a wrapped value: Marten's own tests declare them
            var state = options.Advanced.DuplicatedFieldEnumStorage == EnumStorage.AsString ? "varchar" : "integer";
            Project<FlatOpened>(map =>
            {
                map.Map(x => x.Account);
                map.Map(x => x.Count);
                map.Map(x => x.Total);
                map.Map(x => x.Amount);
                map.Map(x => x.Ratio);
                map.Map(x => x.Flag);
                Table.AddColumn("state", state);
                map.Map(x => x.State);
                Table.AddColumn("before", state);
                map.Map(x => x.Before);
                map.Map(x => x.OpenedOn);
                map.Map(x => x.SeenAt);
                map.Map(x => x.Day);
                Table.AddColumn<int>("code");
                map.Map(x => x.Code);
                map.Map(x => x.Place!.City);
                map.Map(x => x.Place!.Floor, "level").NotNull().DefaultValue(0);
                map.Map(x => x.Note, "remark");
                map.SetValue("status", "opened");
                map.SetValue("revision", 1);
            });

            Project<FlatAdded>(map =>
            {
                map.Increment(x => x.Count);
                map.Increment(x => x.Amount);
                map.Increment("revision");
                map.SetValue("status", "added to");
            });

            Project<FlatTaken>(map =>
            {
                map.Decrement(x => x.Count);
                map.Decrement(x => x.Amount);
                map.Decrement("revision");
            });

            Project<FlatNoted>(map => map.Map(x => x.Note, "remark"));
            Delete<FlatClosed>();
        }
    }

    /// <summary>A row per account, whatever the stream. Every event maps every column, so each makes the row that is not there.</summary>
    public class FlatAccounts: FlatTableProjection
    {
        public FlatAccounts(): base("flat_accounts", SchemaNameSource.DocumentSchema)
        {
            Table.AddColumn<string>("account").AsPrimaryKey();
            Project<FlatOpened>(map =>
            {
                map.Map(x => x.Count);
                map.Map(x => x.Amount);
                map.SetValue("changes", 0);
                map.SetValue("last", "opened");
            }, x => x.Account);
            Project<FlatAdded>(map =>
            {
                map.Increment(x => x.Count);
                map.Increment(x => x.Amount);
                map.Increment("changes");
                map.SetValue("last", "added");
            }, x => x.Account);
            Project<FlatTaken>(map =>
            {
                map.Decrement(x => x.Count);
                map.Decrement(x => x.Amount);
                map.Decrement("changes");
                map.SetValue("last", "taken");
            }, x => x.Account);
            Delete<FlatClosed>(x => x.Account);
            Table.Indexes.Add(new IndexDefinition("ix_flat_accounts_last") { Columns = ["last"] });
        }
    }

    /// <summary>Two event types of one simple name, which Marten gives one function name.</summary>
    public class FlatSameNames: FlatTableProjection
    {
        public FlatSameNames(): base("flat_same", SchemaNameSource.DocumentSchema)
        {
            Table.AddColumn<Guid>("id").AsPrimaryKey();
            Project<First.FlatSame>(map =>
            {
                map.Map(x => x.Number);
                map.SetValue("came", "first");
            });
            Project<Second.FlatSame>(map =>
            {
                map.Map(x => x.Number);
                map.SetValue("came", "second");
            });
        }
    }

    /// <summary>A table whose name has upper-case letters: one event type maps every column, the other counts in one.</summary>
    public class FlatMixedCase: FlatTableProjection
    {
        public FlatMixedCase(): base("FlatNotes", SchemaNameSource.DocumentSchema)
        {
            Table.AddColumn<string>("account").AsPrimaryKey();
            Project<FlatNoted>(map =>
            {
                map.Map(x => x.Note);
                map.SetValue("changes", 0);
            }, x => x.Account);
            Project<FlatAdded>(map => map.Increment("changes"), x => x.Account);
        }
    }

    public static class FlatTableShapes
    {
        public static readonly Dictionary<string, Type> Events = new[]
        {
            typeof(FlatOpened), typeof(FlatAdded), typeof(FlatTaken), typeof(FlatNoted), typeof(FlatClosed)
        }.ToDictionary(x => x.Name).Concat(new Dictionary<string, Type>
        {
            ["First.FlatSame"] = typeof(First.FlatSame), ["Second.FlatSame"] = typeof(Second.FlatSame)
        }).ToDictionary(x => x.Key, x => x.Value);

        public static void Guids(StoreOptions options) => Configure(options, typeof(Guid));

        public static void Keys(StoreOptions options)
        {
            options.Events.StreamIdentity = StreamIdentity.AsString;
            Configure(options, typeof(string));
        }

        public static void EnumNames(StoreOptions options)
        {
            options.Advanced.DuplicatedFieldEnumStorage = EnumStorage.AsString;
            Configure(options, typeof(Guid));
        }

        public static void SameNames(StoreOptions options)
        {
            options.Events.MapEventType<First.FlatSame>("first_same");
            options.Events.MapEventType<Second.FlatSame>("second_same");
            options.Projections.Add(new FlatSameNames(), ProjectionLifecycle.Inline);
        }

        public static void MixedCase(StoreOptions options) =>
            options.Projections.Add(new FlatMixedCase(), ProjectionLifecycle.Inline);

        private static void Configure(StoreOptions options, Type key)
        {
            options.UseSystemTextJsonForSerialization(casing: Casing.CamelCase);
            options.RegisterValueType(typeof(FlatCode));
            options.Projections.Add(new FlatLedger(key, options), ProjectionLifecycle.Inline);
            options.Projections.Add(new FlatAccounts(), ProjectionLifecycle.Inline);
        }
    }
}

namespace MartenInterop.First
{
    public record FlatSame(int Number);
}

namespace MartenInterop.Second
{
    public record FlatSame(int Number);
}
