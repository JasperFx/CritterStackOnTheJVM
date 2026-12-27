package net.jasperfx.critterstack.spring.boot.modulith;

import net.jasperfx.critterstack.spring.boot.CritterStackAutoConfiguration;
import net.jasperfx.critterstack.spring.boot.CritterStackConfigurationException;
import net.jasperfx.critterstack.spring.boot.CritterStackEventSerializerAutoConfiguration;
import net.jasperfx.critterstack.spring.boot.CritterStackModulithAutoConfiguration;
import net.jasperfx.critterstack.spring.boot.StoreOptionsCustomizer;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.Decider;
import net.jasperfx.marten.NewEvent;
import net.jasperfx.marten.test.TestDatabase;
import net.jasperfx.marten.test.TestSchemas;
import net.jasperfx.weasel.testing.Db;
import net.jasperfx.weasel.testing.WireCounter;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.modulith.events.config.EventPublicationAutoConfiguration;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ClassUtils;

import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** What the tests of the Modulith auto-configuration share. */
public final class ModulithTests {
    static final String MODE = "critterstack.transactions.mode=";
    static final String FOLD_IN = "critterstack.modulith.fold-in=";

    static final Class<?> JACKSON = modulith("jackson.JacksonEventSerializationConfiguration");
    static final Class<?> JDBC = modulith("jdbc.JdbcEventPublicationAutoConfiguration");

    private ModulithTests() { }

    /** Modulith's auto-configurations are package-private; Boot finds them by name. */
    static Class<?> modulith(String name) { return ClassUtils.resolveClassName("org.springframework.modulith.events." + name, ModulithTests.class.getClassLoader()); }

    /** An application in the mode joined, with the store in {@code schema}, and Modulith's events with no registry yet. */
    static ApplicationContextRunner withoutRegistry(String schema) {
        return withoutModulithsEvents(schema).withConfiguration(AutoConfigurations.of(EventPublicationAutoConfiguration.class));
    }

    /** The same without Modulith's auto-configuration of events: Spring tells the listeners, and nobody keeps anything. */
    static ApplicationContextRunner withoutModulithsEvents(String schema) {
        TestSchemas.drop(TestDatabase.current().dataSource(), schema);
        return new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class, DataSourceTransactionManagerAutoConfiguration.class,
                TransactionAutoConfiguration.class, CritterStackAutoConfiguration.class, CritterStackEventSerializerAutoConfiguration.class, CritterStackModulithAutoConfiguration.class,
                JACKSON))
            .withBean(Listeners.class)
            .withBean(StoreOptionsCustomizer.class, () -> options -> options.events(events -> events.addEventType(BurstCounted.class)))
            .withPropertyValues(properties(schema));
    }

    static String[] properties(String schema) {
        return new String[] { "spring.datasource.url=" + Db.INSTANCE.url(false), "spring.datasource.username=postgres", "spring.datasource.password=postgres",
            "spring.datasource.hikari.maximum-pool-size=4", "spring.datasource.hikari.data-source-properties.options=-c idle_in_transaction_session_timeout=60s",
            "critterstack.database-schema-name=" + schema, MODE + "joined" };
    }

    /** The same with Modulith's JDBC registry, as the starter has it, its table in {@code <schema>_publications}. */
    static ApplicationContextRunner application(String schema) {
        String publications = schema + "_publications";
        TestSchemas.drop(TestDatabase.current().dataSource(), publications);
        return withoutRegistry(schema).withConfiguration(AutoConfigurations.of(JDBC)).withPropertyValues("spring.modulith.events.jdbc.schema=" + publications);
    }

    /** The event {@link Bursts} appends as JSON. */
    public record BurstCounted(UUID stream) { }

    /** Two module listeners: one of the event with its metadata, and one of the event alone. Public, and read through methods, because Spring proxies the class for {@code @Async}. */
    public static class Listeners {
        private final Queue<EventEnvelope<BurstCounted>> first = new ConcurrentLinkedQueue<>();
        private final Queue<BurstCounted> second = new ConcurrentLinkedQueue<>();

        @ApplicationModuleListener
        public void first(EventEnvelope<BurstCounted> event) { first.add(event); }

        @ApplicationModuleListener
        public void second(BurstCounted event) { second.add(event); }

        public Queue<EventEnvelope<BurstCounted>> first() { return first; }

        public Queue<BurstCounted> second() { return second; }
    }

    record Burst(UUID stream, int count) { }

    /** Appends {@code count} events, and keeps no snapshot. */
    static final class Bursts implements Decider<Burst, Integer> {
        @Override public UUID streamId(Burst command) { return command.stream; }

        @Override public Integer initial() { return 0; }

        @Override public Integer evolve(Integer state, String type, String json) { return state + 1; }

        @Override public List<NewEvent> decide(Burst command, Integer state) {
            return IntStream.range(0, command.count).mapToObj(i -> new NewEvent("burst_counted", "{\"stream\":\"" + command.stream + "\"}")).toList();
        }
    }

    /** One command in the mode joined, in a transaction of the caller's. */
    static UUID append(ApplicationContext context, int events) {
        UUID stream = UUID.randomUUID();
        CommandPipeline pipeline = context.getBean(CommandPipeline.class);
        context.getBean(TransactionTemplate.class).executeWithoutResult(status -> pipeline.handle(new Bursts(), new Burst(stream, events)));
        return stream;
    }

    /** The round trips of the command on this thread, the second time it runs. */
    static int roundTrips(ApplicationContext context, int events) {
        append(context, events);
        try (WireCounter wire = new WireCounter(Thread.currentThread(), null)) {
            append(context, events);
            return wire.getSyncs().get();
        }
    }

    static void eventually(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("within 10 seconds").isLessThan(deadline);
            try { Thread.sleep(20); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }
    }

    static void refused(AssertableApplicationContext context, String description, String... action) {
        assertThat(context).hasFailed();
        Throwable failure = context.getStartupFailure();
        while (failure != null && !(failure instanceof CritterStackConfigurationException)) failure = failure.getCause();
        assertThat(failure).as("the startup failure").isNotNull();
        assertThat(((CritterStackConfigurationException) failure).getDescription()).contains(description);
        assertThat(((CritterStackConfigurationException) failure).getAction()).contains(action);
    }
}
