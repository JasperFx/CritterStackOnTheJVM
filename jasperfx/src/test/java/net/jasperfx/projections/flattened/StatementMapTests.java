package net.jasperfx.projections.flattened;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.StreamIdentity;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventSourcingTests/Projections/Flattened/StatementMapTests.cs (Marten V10.7.0), whose one fact is
 * {@code add_column_by_property}; the rest is JVM only and holds the declaration to Marten's rules in
 * {@code StatementMap.cs}, {@code MemberMap.cs} and {@code FlatTableUpsertFunction.cs}.
 */
class StatementMapTests {
    public record Address(String city, Integer floor) {
    }

    public record Shipped(UUID orderId, Address address, boolean express) {
    }

    private final FlatTableProjection projection = new FlatTableProjection("foo", SchemaNameSource.EVENT_SCHEMA);

    // Marten asserts the column's database type, "integer". Here the column carries the member's JVM type, and
    // the store names the database type for it.
    @Test
    void add_column_by_property() {
        var map = new StatementMap<>(projection, ValuesSet.class);
        map.map("a");

        var column = projection.table().columnFor("a");
        assertSame(int.class, column.valueType());
    }

    // ---- JVM only

    @Test
    void a_member_is_found_as_a_getter_a_record_component_or_a_field() {
        new StatementMap<>(projection, ValuesSet.class).map("name");
        new StatementMap<>(projection, ValuesAdded.class).map("b");
        new StatementMap<>(projection, ValuesSubtracted.class).map("c");
        new StatementMap<>(projection, Shipped.class).map("express");

        assertSame(String.class, projection.table().columnFor("name").valueType());
        assertSame(int.class, projection.table().columnFor("b").valueType());
        assertSame(int.class, projection.table().columnFor("c").valueType());
        assertSame(boolean.class, projection.table().columnFor("express").valueType());
    }

    @Test
    void a_member_the_class_does_not_have_is_refused_where_it_is_declared() {
        var map = new StatementMap<>(projection, ValuesSet.class);

        var ex = assertThrows(IllegalArgumentException.class, () -> map.map("missing"));
        assertTrue(ex.getMessage().contains("has no member 'missing'"), ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> map.map("name.missing"));
        assertThrows(IllegalArgumentException.class, () -> map.map(""));
        assertTrue(map.columnMaps().isEmpty());
        assertTrue(projection.table().columns().isEmpty());
    }

    @Test
    void a_nested_member_is_a_column_of_its_joined_names_and_a_null_on_the_way_is_a_null() {
        var map = new StatementMap<>(projection, Shipped.class, "orderId");
        map.map("address.city");
        map.map("address.floor", "storey");

        assertEquals(List.of("address_city", "storey"), map.columnMaps().stream().map(ColumnMap::columnName).toList());
        assertSame(String.class, projection.table().columnFor("address_city").valueType());
        assertSame(Integer.class, projection.table().columnFor("storey").valueType());

        var order = UUID.randomUUID();
        assertEquals(
            Arrays.asList(order, "Austin", 3),
            map.parameterValues(Event.of(new Shipped(order, new Address("Austin", 3), true)), StreamIdentity.AS_GUID));
        assertEquals(
            Arrays.asList(order, null, null),
            map.parameterValues(Event.of(new Shipped(order, null, false)), StreamIdentity.AS_GUID));
    }

    @Test
    void a_column_the_table_has_is_kept_as_it_was_declared() {
        var declared = projection.table().addColumn("a", long.class).notNull();
        var map = new StatementMap<>(projection, ValuesSet.class);

        assertSame(declared, map.map("a"));
        assertSame(declared, map.incrementBy("b", "a"));

        assertEquals(1, projection.table().columns().size());
        assertSame(long.class, declared.valueType());
        assertFalse(declared.allowsNulls());
    }

    @Test
    void a_value_can_be_read_by_a_function_with_no_reflection() {
        var map = new StatementMap<>(projection, ValuesAdded.class);

        map.map("label", String.class, ValuesAdded::name);
        map.incrementBy("total", Integer.class, e -> e.a() + e.b());
        map.decrementBy("remaining", Integer.class, ValuesAdded::c);

        assertEquals(
            List.of(ColumnMap.Kind.VALUE, ColumnMap.Kind.INCREMENT, ColumnMap.Kind.DECREMENT),
            map.columnMaps().stream().map(m -> ((ColumnMap.Member) m).kind()).toList());
        assertSame(Integer.class, projection.table().columnFor("total").valueType());

        var stream = UUID.randomUUID();
        var event = Event.of(new ValuesAdded(1, 2, 3, 4, "red")).streamId(stream);
        assertEquals(List.of(stream, "red", 3, 3), map.parameterValues(event, StreamIdentity.AS_GUID));
    }

    @Test
    void counting_by_one_and_setting_a_value_take_no_input_and_declare_their_columns() {
        var map = new StatementMap<>(projection, ValuesAdded.class);

        map.incrementBy("a");
        map.increment("revision");
        map.decrement("remaining");
        map.setValue("status", "old");
        map.setValue("rank", 7);
        map.decrementBy("d");

        assertEquals(
            List.of(true, false, false, false, false, true),
            map.columnMaps().stream().map(ColumnMap::requiresInput).toList());
        assertEquals(new ColumnMap.Increment("revision"), map.columnMaps().get(1));
        assertEquals(new ColumnMap.Decrement("remaining"), map.columnMaps().get(2));
        assertEquals(new ColumnMap.SetString("status", "old"), map.columnMaps().get(3));
        assertEquals(new ColumnMap.SetInt("rank", 7), map.columnMaps().get(4));

        assertEquals(
            List.of("a", "revision", "remaining", "status", "rank", "d"),
            projection.table().columns().stream().map(FlatTableColumn::name).toList());
        assertSame(int.class, projection.table().columnFor("revision").valueType());
        assertSame(int.class, projection.table().columnFor("remaining").valueType());
        assertSame(String.class, projection.table().columnFor("status").valueType());
        assertSame(int.class, projection.table().columnFor("rank").valueType());
    }

    // the function's parameters are the primary key and then each input, in the order of the maps: Marten's
    // FlatTableUpsertFunction.arguments and StatementMap.Compile
    @Test
    void the_parameters_are_the_primary_key_then_each_input_in_the_order_declared() {
        var map = new StatementMap<>(projection, ValuesAdded.class);
        map.incrementBy("d");
        map.setValue("status", "old");
        map.map("name");
        map.increment("revision");
        map.decrementBy("a");

        var stream = UUID.randomUUID();
        var event = Event.of(new ValuesAdded(1, 2, 3, 4, "blue")).streamId(stream).streamKey("the-key");

        assertEquals(List.of(stream, 4, "blue", 1), map.parameterValues(event, StreamIdentity.AS_GUID));
        assertEquals(List.of("the-key", 4, "blue", 1), map.parameterValues(event, StreamIdentity.AS_STRING));
        assertEquals(
            new FlatTableStatement.Upsert("mt_upsert_foo_valuesadded", List.of(stream, 4, "blue", 1)),
            map.statementFor(event, StreamIdentity.AS_GUID));
    }

    @Test
    void the_primary_key_can_be_a_member_of_the_event() {
        var byPath = new StatementMap<>(projection, ValuesSet.class, "guid");
        byPath.map("a");
        var set = new ValuesSet(5, 0, 0, 0);

        assertFalse(byPath.isStreamIdentified());
        assertTrue(new StatementMap<>(projection, ValuesSet.class).isStreamIdentified());
        assertEquals(
            List.of(set.getGuid(), 5),
            byPath.parameterValues(Event.of(set).streamId(UUID.randomUUID()), StreamIdentity.AS_GUID));
    }

    // Marten 10.7.0 fails on a key named by a nested member when the store builds the projection (measured:
    // ArgumentException from FlatTableProjection.BuildPrimaryKeySetter); the JVM follows the path
    @Test
    void the_primary_key_can_be_a_nested_member_of_the_event() {
        var map = new StatementMap<>(projection, Shipped.class, "address.floor");
        map.map("express");

        assertEquals(
            Arrays.asList(4, true),
            map.parameterValues(Event.of(new Shipped(UUID.randomUUID(), new Address("Tulsa", 4), true)), StreamIdentity.AS_GUID));
        assertEquals(
            Arrays.asList(null, false),
            map.parameterValues(Event.of(new Shipped(UUID.randomUUID(), null, false)), StreamIdentity.AS_GUID));
    }

    @Test
    void the_function_is_named_for_the_table_and_the_event_type() {
        assertEquals("mt_upsert_foo_valuesset", new StatementMap<>(projection, ValuesSet.class).functionName());
        assertEquals(
            "mt_upsert_foo_statementmaptests_shipped", new StatementMap<>(projection, Shipped.class).functionName());
    }

    // FlatTableUpsertFunction.IsPartialMapping (marten#4255): an event type that writes only some of the columns
    // only updates a row, so it cannot insert one that breaks a not-null column it does not write
    @Test
    void an_event_type_that_maps_only_some_of_the_columns_is_a_partial_mapping() {
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        var whole = new StatementMap<>(projection, ValuesSet.class);
        whole.map("a");
        whole.map("b", "Other");
        var partial = new StatementMap<>(projection, ValuesAdded.class);
        partial.incrementBy("a");
        var matchedWhateverTheCase = new StatementMap<>(projection, ValuesSubtracted.class);
        matchedWhateverTheCase.decrementBy("a", "A");
        matchedWhateverTheCase.map("b", "other");

        assertFalse(whole.isPartialMapping());
        assertTrue(partial.isPartialMapping());
        assertFalse(matchedWhateverTheCase.isPartialMapping());
        assertEquals(
            List.of("id", "a", "Other"),
            projection.table().columns().stream().map(FlatTableColumn::name).toList(),
            "a column is found whatever the case of its name, so no second one is declared");
    }
}
