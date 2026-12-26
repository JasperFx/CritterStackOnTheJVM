package net.jasperfx.projections.flattened;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.projections.FakeOperations;
import net.jasperfx.projections.InvalidProjectionException;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteTableData;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionTeardownPlan;
import net.jasperfx.projections.SubscriptionType;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventSourcingTests/Projections/Flattened/FlatTableProjectionTests.cs (Marten V10.7.0), all eight
 * facts. Where a fact asks Marten for the projection's schema objects with a store's options, it tells the
 * projection the store's two schema names here ({@code configureForStore}); a store lower-cases a schema name
 * when it is set, so the names arrive as the store holds them. The rest is JVM only.
 */
class FlatTableProjectionTests {
    @Test
    void validation_fails_with_no_event_handlers() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.DOCUMENT_SCHEMA);

        var ex = assertThrows(InvalidProjectionException.class, projection::assembleAndAssertValidity);

        assertTrue(ex.getMessage().contains("Empty flat table projections"), ex.getMessage());
    }

    @Test
    void validation_fails_with_no_primary_key() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.delete(ValuesDeleted.class);

        var ex = assertThrows(InvalidProjectionException.class, projection::assembleAndAssertValidity);

        assertTrue(ex.getMessage().contains("Flat table projections require a single column primary key"), ex.getMessage());
    }

    @Test
    void validation_fails_with_multi_column_primary_key() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.table().addColumn("one", String.class).asPrimaryKey();
        projection.table().addColumn("two", String.class).asPrimaryKey();

        projection.delete(ValuesDeleted.class);

        var ex = assertThrows(InvalidProjectionException.class, projection::assembleAndAssertValidity);

        assertTrue(ex.getMessage().contains("Flat table projections require a single column primary key"), ex.getMessage());
    }

    @Test
    void happy_path_validation_with_Guid_stream_identity() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.delete(ValuesDeleted.class);

        assertDoesNotThrow(projection::assembleAndAssertValidity);
    }

    @Test
    void use_explicit_schema_name_1() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.delete(ValuesDeleted.class);

        // a store with its default options: both schemas are public
        projection.configureForStore("public", "public", StreamIdentity.AS_GUID);

        assertEquals("public", projection.table().schema());
    }

    @Test
    void use_explicit_schema_name_2() {
        var projection = new FlatTableProjection("special", "foo");
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.delete(ValuesDeleted.class);

        projection.configureForStore("public", "public", StreamIdentity.AS_GUID);

        assertEquals("special", projection.table().schema());
        assertSame(SchemaNameSource.EXPLICIT, projection.schemaNameSource());
    }

    @Test
    void use_schema_from_document_store_options() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.delete(ValuesDeleted.class);

        projection.configureForStore("fromdocstore", "fromdocstore", StreamIdentity.AS_GUID);

        assertEquals("fromdocstore", projection.table().schema());
    }

    @Test
    void use_schema_from_event_graph() {
        var projection = new FlatTableProjection("foo", SchemaNameSource.EVENT_SCHEMA);
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.delete(ValuesDeleted.class);

        projection.configureForStore("fromdocstore", "fromeventgraph", StreamIdentity.AS_GUID);

        assertEquals("fromeventgraph", projection.table().schema());
    }

    // ---- JVM only

    /** EventSourcingTests/Projections/Flattened/WriteTableWithGuidIdentifierProjection.cs. */
    static final class WriteTableWithGuidIdentifierProjection extends FlatTableProjection {
        WriteTableWithGuidIdentifierProjection() {
            super("values", SchemaNameSource.DOCUMENT_SCHEMA);
            table().addColumn("id", UUID.class).asPrimaryKey();

            project(ValuesSet.class, cmd -> {
                cmd.map("a");
                cmd.map("b");
                cmd.map("c");
                cmd.map("d");
                cmd.setValue("status", "new");
                cmd.setValue("revision", 1);
            });

            project(ValuesAdded.class, cmd -> {
                cmd.incrementBy("a");
                cmd.incrementBy("b");
                cmd.incrementBy("c");
                cmd.incrementBy("d");
                cmd.increment("revision");
                cmd.setValue("status", "old");
            });

            project(ValuesSubtracted.class, cmd -> {
                cmd.decrementBy("a");
                cmd.decrementBy("b");
                cmd.decrementBy("c");
                cmd.decrementBy("d");
                cmd.decrement("revision");
                cmd.setValue("status", "old");
            });

            delete(ValuesDeleted.class);
        }
    }

    static final class LaterValuesSet extends ValuesSet {
    }

    private static ValuesSubtracted subtracted(int a, int b, int c, int d) {
        var event = new ValuesSubtracted();
        event.a = a;
        event.b = b;
        event.c = c;
        event.d = d;
        return event;
    }

    @Test
    void the_table_has_the_columns_of_every_event_types_maps_once() {
        var projection = new WriteTableWithGuidIdentifierProjection();

        assertDoesNotThrow(projection::assembleAndAssertValidity);
        assertEquals(
            List.of("id", "a", "b", "c", "d", "status", "revision"),
            projection.table().columns().stream().map(FlatTableColumn::name).toList());
        assertEquals(List.of("id"), projection.table().primaryKeyColumns());
        assertEquals(
            List.of(ValuesSet.class, ValuesAdded.class, ValuesSubtracted.class, ValuesDeleted.class),
            projection.handlers().stream().map(FlatTableEventHandler::eventType).toList());
        assertEquals(
            List.of(ValuesSet.class, ValuesAdded.class, ValuesSubtracted.class, ValuesDeleted.class),
            projection.includedEventTypes());
    }

    @Test
    void each_event_is_a_statement_for_the_stores_session_in_order() {
        var projection = new WriteTableWithGuidIdentifierProjection();
        projection.configureForStore("orders", "events", StreamIdentity.AS_GUID);
        var session = new FlatTableSession();
        var stream = UUID.randomUUID();

        projection.apply(session, List.<EventEnvelope<?>>of(
            Event.of(new ValuesSet(1, 2, 3, 4)).streamId(stream),
            Event.of(new ValuesAdded(10, 20, 30, 40, "more")).streamId(stream),
            Event.of("not handled").streamId(stream),
            Event.of(subtracted(5, 6, 7, 8)).streamId(stream),
            Event.of(new ValuesDeleted()).streamId(stream)));

        assertEquals(
            List.of(
                new FlatTableStatement.Upsert("mt_upsert_values_valuesset", List.of(stream, 1, 2, 3, 4)),
                new FlatTableStatement.Upsert("mt_upsert_values_valuesadded", List.of(stream, 10, 20, 30, 40)),
                new FlatTableStatement.Upsert("mt_upsert_values_valuessubtracted", List.of(stream, 5, 6, 7, 8)),
                new FlatTableStatement.Delete("id", stream)),
            session.statements());
        assertEquals("orders.values", session.queued.get(0).table());
    }

    @Test
    void the_inline_form_takes_the_events_of_every_stream() {
        var projection = new WriteTableWithGuidIdentifierProjection();
        projection.configureForStore("orders", "events", StreamIdentity.AS_GUID);
        var session = new FlatTableSession();
        var one = UUID.randomUUID();
        var two = UUID.randomUUID();
        var first = StreamAction.start(one, Event.of(new ValuesSet(1, 1, 1, 1)));
        var second = StreamAction.start(two, Event.of(new ValuesDeleted()));
        first.events().forEach(e -> ((Event<?>) e).streamId(one));
        second.events().forEach(e -> ((Event<?>) e).streamId(two));

        projection.buildForInline().apply(session, List.of(first, second));

        assertEquals(
            List.of(
                new FlatTableStatement.Upsert("mt_upsert_values_valuesset", List.of(one, 1, 1, 1, 1)),
                new FlatTableStatement.Delete("id", two)),
            session.statements());
    }

    @Test
    void a_row_is_its_streams_key_in_a_store_of_string_keys() {
        var projection = new WriteTableWithGuidIdentifierProjection();
        projection.configureForStore("orders", "events", StreamIdentity.AS_STRING);

        var statement = projection.statementFor(Event.of(new ValuesDeleted()).streamKey("order-7"));

        assertEquals(new FlatTableStatement.Delete("id", "order-7"), statement);
    }

    @Test
    void a_row_can_be_named_by_a_member_of_the_event_or_by_a_function() {
        var projection = new FlatTableProjection("values", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.project(ValuesSet.class, map -> map.map("a"), "guid");
        projection.project(ValuesAdded.class, map -> map.incrementBy("a"), ValuesAdded::name);
        projection.delete(ValuesSubtracted.class, "name");
        projection.delete(ValuesDeleted.class, deleted -> "fixed");
        projection.configureForStore("public", "public", StreamIdentity.AS_GUID);
        var set = new ValuesSet(3, 0, 0, 0);
        var gone = subtracted(0, 0, 0, 0);
        gone.name = "gone";

        assertEquals(
            new FlatTableStatement.Upsert("mt_upsert_values_valuesset", List.of(set.getGuid(), 3)),
            projection.statementFor(Event.of(set)));
        assertEquals(
            new FlatTableStatement.Upsert("mt_upsert_values_valuesadded", List.of("row", 2)),
            projection.statementFor(Event.of(new ValuesAdded(2, 0, 0, 0, "row"))));
        assertEquals(new FlatTableStatement.Delete("id", "gone"), projection.statementFor(Event.of(gone)));
        assertEquals(new FlatTableStatement.Delete("id", "fixed"), projection.statementFor(Event.of(new ValuesDeleted())));
    }

    // Marten finds an event's handler by the event's exact type
    @Test
    void an_event_class_is_matched_exactly_and_the_last_declaration_for_a_class_counts() {
        var projection = new FlatTableProjection("values", SchemaNameSource.DOCUMENT_SCHEMA);
        projection.table().addColumn("id", UUID.class).asPrimaryKey();
        projection.project(ValuesSet.class, map -> map.map("a"));
        projection.delete(ValuesDeleted.class);
        projection.delete(ValuesSet.class);
        projection.configureForStore("public", "public", StreamIdentity.AS_GUID);
        var stream = UUID.randomUUID();

        assertNull(projection.statementFor(Event.of(new LaterValuesSet()).streamId(stream)));
        assertNull(projection.handlerFor(LaterValuesSet.class));
        assertEquals(
            new FlatTableStatement.Delete("id", stream), projection.statementFor(Event.of(new ValuesSet()).streamId(stream)));
        assertEquals(
            List.of(ValuesDeleted.class, ValuesSet.class),
            projection.handlers().stream().map(FlatTableEventHandler::eventType).toList());
    }

    @Test
    void an_event_envelope_or_a_type_that_is_not_concrete_is_refused_as_an_event_type() {
        var projection = new FlatTableProjection("values", SchemaNameSource.DOCUMENT_SCHEMA);

        var envelope = assertThrows(IllegalArgumentException.class, () -> projection.delete(Event.class));
        assertTrue(envelope.getMessage().contains("Please use the actual event type"), envelope.getMessage());

        var notConcrete = assertThrows(
            IllegalArgumentException.class, () -> projection.project(CharSequence.class, map -> map.setValue("status", "x")));
        assertTrue(notConcrete.getMessage().contains("must be a specific concrete event type"), notConcrete.getMessage());
        assertThrows(IllegalArgumentException.class, () -> projection.delete(Number.class, "missing"));

        assertTrue(projection.handlers().isEmpty());
    }

    @Test
    void the_table_is_emptied_by_a_rebuild_once_the_store_has_placed_it() {
        var projection = new WriteTableWithGuidIdentifierProjection();
        assertTrue(projection.options().cleanUps().isEmpty());

        projection.configureForStore("orders", "events", StreamIdentity.AS_GUID);
        projection.configureForStore("orders", "events", StreamIdentity.AS_GUID);

        assertEquals(List.of(new DeleteTableData("orders.values")), projection.options().cleanUps());
        assertEquals(List.of("orders.values"), ProjectionTeardownPlan.of(projection).tables());
    }

    @Test
    void it_cannot_apply_before_a_store_configured_it_or_to_a_session_that_takes_no_flat_table() {
        var projection = new WriteTableWithGuidIdentifierProjection();
        var events = List.<EventEnvelope<?>>of(Event.of(new ValuesDeleted()).streamId(UUID.randomUUID()));

        var unconfigured = assertThrows(IllegalStateException.class, () -> projection.apply(new FlatTableSession(), events));
        assertTrue(unconfigured.getMessage().contains("configureForStore"), unconfigured.getMessage());

        projection.configureForStore("orders", "events", StreamIdentity.AS_GUID);
        var wrongSession = assertThrows(IllegalStateException.class, () -> projection.apply(new FakeOperations(), events));
        assertTrue(wrongSession.getMessage().contains("is not a FlatTableOperations"), wrongSession.getMessage());

        // a page with nothing for this projection asks nothing of the session
        assertDoesNotThrow(() -> projection.apply(new FakeOperations(), List.<EventEnvelope<?>>of(Event.of("other"))));
    }

    @Test
    void it_is_a_projection_source_of_one_shard() {
        var projection = new WriteTableWithGuidIdentifierProjection();
        projection.lifecycle(ProjectionLifecycle.ASYNC);

        assertEquals(SubscriptionType.FLAT_TABLE_PROJECTION, projection.type());
        assertEquals("WriteTableWithGuidIdentifierProjection", projection.name());
        assertSame(WriteTableWithGuidIdentifierProjection.class, projection.implementationType());
        assertEquals("WriteTableWithGuidIdentifierProjection:All", projection.shardNames().get(0).identity());
        assertSame(projection, projection.shards().get(0).source());
        assertSame(projection.options(), projection.shards().get(0).options());
        assertTrue(projection.publishedTypes().isEmpty());
    }
}
