package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.Locale;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.EventEnvelope;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/CultureInvariantNamesTests.cs (JasperFx v3.38.1): projection names are
 * identifiers, so looking one up may not depend on the default locale. In Turkish an upper-case I lower-cases
 * to the dotless ı.
 *
 * <p>Left out: {@code meter_names_do_not_depend_on_the_current_culture}; the metrics are a later node's.
 */
class CultureInvariantNamesTests {
    static class Invoice {
        public UUID id;
    }

    static class InvoiceProjection extends MultiStreamProjection<Invoice, UUID> {
        InvoiceProjection() {
            name("Invoices");
            identity(AEvent.class, e -> UUID.randomUUID());
        }

        @Override
        public Invoice evolve(Invoice snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot;
        }
    }

    private static void inTurkish(Runnable action) {
        var original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            action.run();
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void find_a_projection_by_name_in_any_case_in_any_culture() {
        var graph = new FakeGraph();
        var projection = new InvoiceProjection();
        graph.addAfterTheStoreWasBuilt(projection);

        inTurkish(() -> {
            assertSame(projection, graph.tryFindProjection("invoices"));
            assertSame(projection, graph.tryFindProjection("INVOICES"));
        });
    }
}
