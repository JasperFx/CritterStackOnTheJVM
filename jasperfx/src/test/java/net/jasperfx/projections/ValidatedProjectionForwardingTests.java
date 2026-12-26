package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/ValidatedProjectionForwardingTests.cs (JasperFx v3.38.1): a bare projection
 * is registered through a wrapper, and the wrapper is not its inner projection's type, so the graph unwraps
 * before it asks a projection to validate itself. A validation that is skipped fails open.
 */
class ValidatedProjectionForwardingTests {
    record TestOptions(String name) {
    }

    static final class ValidatingProjection implements JasperFxProjection, ValidatedProjection<TestOptions> {
        private final List<String> messages;
        int asked;
        TestOptions seenOptions;

        ValidatingProjection(List<String> messages) {
            this.messages = messages;
        }

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }

        @Override
        public Class<TestOptions> optionsType() { return TestOptions.class; }

        @Override
        public List<String> validateConfiguration(TestOptions options) {
            asked++;
            seenOptions = options;
            return messages;
        }
    }

    @Test
    void a_wrapped_projection_is_asked_to_validate_itself() {
        var graph = new FakeGraph();
        var projection = new ValidatingProjection(List.of("nope"));

        graph.addProjection(projection, ProjectionLifecycle.INLINE);

        var ex = assertThrows(InvalidProjectionException.class, () -> graph.assertValidity(new TestOptions("store")));

        assertTrue(ex.getMessage().contains("nope"), ex.getMessage());
        assertEquals(1, projection.asked);
    }

    @Test
    void the_projection_receives_the_options_it_was_validated_against() {
        var graph = new FakeGraph();
        var projection = new ValidatingProjection(List.of());

        graph.addProjection(projection, ProjectionLifecycle.INLINE);
        graph.assertValidity(new TestOptions("the-store"));

        assertEquals("the-store", projection.seenOptions.name());
    }

    @Test
    void a_wrapped_projection_with_nothing_to_report_does_not_block_registration() {
        var graph = new FakeGraph();
        graph.addProjection(new ValidatingProjection(List.of()), ProjectionLifecycle.INLINE);

        assertDoesNotThrow(() -> graph.assertValidity(new TestOptions("store")));
    }

    @Test
    void validation_for_another_options_type_is_left_alone() {
        // a projection that validates against one store's options must not be asked by another store's graph
        var graph = new FakeGraph();
        var projection = new ValidatingProjection(List.of("nope"));

        graph.addProjection(projection, ProjectionLifecycle.INLINE);

        assertDoesNotThrow(() -> graph.assertValidity("a string, not TestOptions"));
        assertEquals(0, projection.asked);
    }

    @Test
    void a_projection_is_asked_exactly_once() {
        var graph = new FakeGraph();
        var projection = new ValidatingProjection(List.of());

        graph.addProjection(projection, ProjectionLifecycle.INLINE);
        graph.assertValidity(new TestOptions("store"));

        assertEquals(1, projection.asked);
    }
}
