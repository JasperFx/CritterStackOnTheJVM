package net.jasperfx.projections;

import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.EventEnvelope;

/**
 * The projections of EventTests/Projections/EventProjectionTests.cs (JasperFx v3.38.1). Where the C# projection
 * has a conventional {@code Project} or {@code Create} method, the JVM one registers the handler in its
 * constructor.
 */
final class EventProjectionSubjects {
    private EventProjectionSubjects() {
    }

    /** The C# file's {@code EventProjection}: the base for the fake store's session. */
    static class EventProjection extends EventProjectionBase<FakeOperations> {
        EventProjection() {
            super(FakeOperations.class);
        }

        @Override
        protected void storeEntity(FakeOperations operations, Object entity) {
            throw new UnsupportedOperationException();
        }
    }

    static class ErrorCausingProjection extends EventProjection {
        ErrorCausingProjection() {
            project(AEvent.class, (e, operations) -> {
                throw new SpecialEventException("bang.");
            });
            project(BEvent.class, (e, operations) -> {
                throw new IllegalStateException("no good");
            });
        }
    }

    static class SpecialEventException extends RuntimeException {
        SpecialEventException(String message) {
            super(message);
        }
    }

    static class EmptyEventProjection extends EventProjection {
    }

    static class ConventionalEventProjection extends EventProjection {
        ConventionalEventProjection() {
            project(AEvent.class, (e, operations) -> { });
        }
    }

    static class OverridesApplyAsyncEventProjection extends EventProjection {
        @Override
        public void apply(FakeOperations operations, EventEnvelope<?> event) {
            super.apply(operations, event);
        }
    }

    static class OverridesAndUsesConventions extends EventProjection {
        OverridesAndUsesConventions() {
            project(AEvent.class, (e, operations) -> { });
        }

        @Override
        public void apply(FakeOperations operations, EventEnvelope<?> event) {
            super.apply(operations, event);
        }
    }

    static class DocOne {
    }

    static class DocTwo {
    }

    static class CreatesDocumentsProjection extends EventProjection {
        CreatesDocumentsProjection() {
            create(AEvent.class, DocOne.class, e -> new DocOne());
        }
    }

    static class CreatesTwoDocumentsProjection extends EventProjection {
        CreatesTwoDocumentsProjection() {
            create(AEvent.class, DocOne.class, e -> new DocOne());
            create(BEvent.class, DocTwo.class, e -> new DocTwo());
        }
    }

    static class AppendOnlyProjection extends EventProjection {
        AppendOnlyProjection() {
            deletePublishedTypesOnTeardown(false);
            create(AEvent.class, DocOne.class, e -> new DocOne());
        }
    }
}
