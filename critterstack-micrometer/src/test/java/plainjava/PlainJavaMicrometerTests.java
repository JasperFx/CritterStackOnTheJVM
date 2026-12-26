package plainjava;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import net.jasperfx.critterstack.micrometer.EventAppendMetrics;
import net.jasperfx.critterstack.micrometer.MicrometerStoreObserver;
import net.jasperfx.critterstack.micrometer.TraceContextCorrelationSource;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.test.TestDatabase;
import net.jasperfx.marten.test.TestSchemas;
import net.jasperfx.weasel.schema.AutoCreate;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The Java path (#15): the three types are set on a store's builder from plain Java, as docs/micrometer/README.md shows. */
class PlainJavaMicrometerTests {
    private static final String SCHEMA = "plain_java_micrometer";

    public record ParcelSent(String carrier) { }

    @Test
    void a_store_is_observed_counted_and_correlated() {
        MeterRegistry meters = new SimpleMeterRegistry();
        ObservationRegistry observations = ObservationRegistry.create();
        observations.observationConfig().observationHandler(DefaultMeterObservationHandler.builder(meters).build());

        var dataSource = TestDatabase.current().dataSource();
        TestSchemas.drop(dataSource, SCHEMA);
        try (DocumentStore store = StoreOptions.builder(dataSource)
                .databaseSchemaName(SCHEMA)
                .autoCreate(AutoCreate.ALL)
                .observer(new MicrometerStoreObserver(observations, meters))
                .listener(new EventAppendMetrics(meters))
                .correlationSource(new TraceContextCorrelationSource(Tracer.NOOP))
                .buildStore();
             DocumentSession session = store.lightweightSession()) {
            assertNull(session.getCorrelationId());
            session.getEvents().startStream(UUID.randomUUID(), new ParcelSent("post"), new ParcelSent("bike"));
            session.saveChanges();
        }

        assertEquals(2.0, meters.get(EventAppendMetrics.EVENT_APPEND).tags("event.type", "parcel_sent", "tenant.id", "*DEFAULT*").counter().count());
        assertEquals(1, meters.get(MicrometerStoreObserver.COMMAND).tag("command.outcome", "committed").timer().count());
    }
}
