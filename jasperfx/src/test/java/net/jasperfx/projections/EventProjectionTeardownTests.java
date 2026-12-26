package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.jasperfx.projections.EventProjectionSubjects.AppendOnlyProjection;
import net.jasperfx.projections.EventProjectionSubjects.ConventionalEventProjection;
import net.jasperfx.projections.EventProjectionSubjects.CreatesDocumentsProjection;
import net.jasperfx.projections.EventProjectionSubjects.CreatesTwoDocumentsProjection;
import net.jasperfx.projections.EventProjectionSubjects.DocOne;
import net.jasperfx.projections.EventProjectionSubjects.DocTwo;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteDocuments;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/EventProjectionTests.cs, class {@code EventProjectionTeardownTests} (JasperFx
 * v3.38.1): an event projection's published types are what a rebuild clears first.
 *
 * <p>Left out, as facts about conventional methods the JVM does not have:
 * {@code a_method_with_nothing_to_store_is_no_teardown_target_when_validation_passes},
 * {@code a_method_with_nothing_to_store_is_no_teardown_target_when_validation_fails} and
 * {@code an_async_create_registers_the_document_it_returns}. A {@code create} handler names its document class.
 */
class EventProjectionTeardownTests {
    private static List<Class<?>> cleanupTypes(ProjectionBase projection) {
        return projection.options().cleanUps().stream()
            .filter(DeleteDocuments.class::isInstance)
            .<Class<?>>map(x -> ((DeleteDocuments) x).documentType())
            .toList();
    }

    @Test
    void published_types_become_teardown_targets() {
        var projection = new CreatesDocumentsProjection();

        // nothing is registered until assembly: a subclass's constructor runs after the base one
        assertTrue(projection.options().cleanUps().isEmpty());

        projection.assembleAndAssertValidity();

        assertEquals(List.of(DocOne.class), cleanupTypes(projection));
        assertTrue(projection.options().storageTypes().contains(DocOne.class));
    }

    @Test
    void every_published_type_is_registered_not_just_the_first() {
        var projection = new CreatesTwoDocumentsProjection();
        projection.assembleAndAssertValidity();

        assertEquals(Set.of(DocOne.class, DocTwo.class), new HashSet<>(cleanupTypes(projection)));
        assertEquals(2, cleanupTypes(projection).size());
    }

    @Test
    void a_projection_that_publishes_nothing_registers_nothing() {
        var projection = new ConventionalEventProjection();
        projection.assembleAndAssertValidity();

        assertTrue(projection.options().cleanUps().isEmpty());
    }

    @Test
    void the_opt_out_wins_over_the_default() {
        // for a projection writing into storage that must not be emptied on a rebuild
        var projection = new AppendOnlyProjection();
        projection.assembleAndAssertValidity();

        assertTrue(projection.options().cleanUps().isEmpty());
        assertTrue(projection.options().storageTypes().isEmpty());
    }

    @Test
    void a_hand_registered_type_is_not_duplicated() {
        var projection = new CreatesDocumentsProjection();
        projection.options().deleteViewTypeOnTeardown(DocOne.class);

        projection.assembleAndAssertValidity();

        assertEquals(List.of(DocOne.class), cleanupTypes(projection));
    }

    @Test
    void assembling_twice_does_not_duplicate_the_registrations() {
        // a graph assembles on more than one path; a second pass must change nothing
        var projection = new CreatesDocumentsProjection();
        projection.assembleAndAssertValidity();
        projection.assembleAndAssertValidity();

        assertEquals(List.of(DocOne.class), cleanupTypes(projection));
    }

    @Test
    void an_explicitly_registered_type_survives_the_opt_out() {
        // the "some but not all" recipe: opt out, then declare what is to be cleared
        var projection = new AppendOnlyProjection();
        projection.options().deleteViewTypeOnTeardown(DocTwo.class);

        projection.assembleAndAssertValidity();

        assertEquals(List.of(DocTwo.class), cleanupTypes(projection));
    }
}
