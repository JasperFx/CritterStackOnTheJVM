package net.jasperfx.critterstack.spring.boot.modulith;

import com.zaxxer.hikari.HikariDataSource;
import net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.Listeners;
import net.jasperfx.critterstack.spring.modulith.PublicationFoldIn;
import net.jasperfx.critterstack.spring.modulith.PublishIncomingEventsBeforeCommit;
import net.jasperfx.critterstack.spring.modulith.StoreEventSerializer;
import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentSessionListener;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.weasel.testing.Db;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.modulith.events.core.EventPublicationRepository;
import org.springframework.modulith.events.core.EventSerializer;
import org.springframework.modulith.events.jdbc.JdbcRepositorySettings;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.module.SimpleModule;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.FOLD_IN;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.MODE;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.append;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.application;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.eventually;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.modulith;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.refused;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.roundTrips;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.withoutModulithsEvents;
import static net.jasperfx.critterstack.spring.boot.modulith.ModulithTests.withoutRegistry;
import static org.assertj.core.api.Assertions.assertThat;

/** #13: the beans for Spring Modulith, when each steps aside, and what the startup refuses. */
class ModulithAutoConfigurationTests {
    private static final String LEGACY = "spring.modulith.events.jdbc.use-legacy-structure=true";

    // --- the beans ---

    @Test
    void the_listener_the_serializer_and_the_fold_in_with_modulith_s_jdbc_registry() {
        application("modulith_defaults").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(CommandPipeline.class).sessionOptions.getListeners()).containsExactly(context.getBean(PublishIncomingEventsBeforeCommit.class));
            // one of each: Modulith's own serializer steps aside, and its repository is wrapped where it is
            assertThat(context).getBean(EventSerializer.class).isInstanceOf(StoreEventSerializer.class);
            assertThat(context).getBeanNames(EventPublicationRepository.class).containsExactly("jdbcEventPublicationRepository");
            assertThat(context.getBean(EventPublicationRepository.class)).hasToString("PublicationFoldIn(" + unwrapped(context.getBean(EventPublicationRepository.class)) + ")");

            assertThat(roundTrips(context, 1)).isEqualTo(3);
            assertThat(roundTrips(context, 4)).isEqualTo(3);
            UUID stream = append(context, 2);
            Listeners listeners = context.getBean(Listeners.class);
            eventually(() -> listeners.first().stream().filter(e -> e.streamId().equals(stream)).count() == 2 && listeners.second().stream().filter(e -> e.stream().equals(stream)).count() == 2);
            eventually(() -> Db.INSTANCE.scalarLong("select count(*) from modulith_defaults_publications.event_publication where status <> 'COMPLETED'") == 0);
        });
    }

    private static String unwrapped(EventPublicationRepository repository) {
        String text = repository.toString();
        return text.substring("PublicationFoldIn(".length(), text.length() - 1);
    }

    @Test
    void a_property_turns_the_fold_in_off() {
        application("modulith_no_fold").withPropertyValues(FOLD_IN + "false").run(context -> {
            assertThat(context).doesNotHaveBean(PublicationFoldIn.class).hasSingleBean(PublishIncomingEventsBeforeCommit.class);
            assertThat(roundTrips(context, 4)).isEqualTo(3 + 2 * 4); // Modulith's insert for each event and listener
            assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_no_fold_publications.event_publication")).isEqualTo(16);
        });
    }

    @Test
    void both_step_aside_for_the_applications_own() {
        application("modulith_own").withUserConfiguration(OwnBeans.class).run(context -> {
            assertThat(context).hasSingleBean(PublishIncomingEventsBeforeCommit.class).doesNotHaveBean(StoreEventSerializer.class);
            assertThat(roundTrips(context, 1)).isEqualTo(3 + 2); // the application's listener knows no fold-in
        });
    }

    @Test
    void every_session_listener_of_the_context_is_on_the_starters_sessions_in_order() {
        application("modulith_outboxes").withUserConfiguration(TwoOutboxes.class).run(context -> {
            TwoOutboxes.Outbox first = context.getBean("first", TwoOutboxes.Outbox.class);
            TwoOutboxes.Outbox second = context.getBean("second", TwoOutboxes.Outbox.class);
            assertThat(context.getBean(CommandPipeline.class).sessionOptions.getListeners())
                .containsExactly(first, second, context.getBean(PublishIncomingEventsBeforeCommit.class));

            UUID stream = append(context, 2);
            assertThat(first.told).containsExactly(stream + " 2");
            assertThat(second.told).isEqualTo(first.told);

            // the injected session has the same ones, and a session opened from the store has none
            DocumentSession session = context.getBean(DocumentSession.class);
            context.getBean(TransactionTemplate.class).executeWithoutResult(status -> session.getEvents().append(stream, new ModulithTests.BurstCounted(stream)));
            assertThat(first.told).containsExactly(stream + " 2", stream + " 1");
            assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_outboxes_publications.event_publication")).isEqualTo(6);
            try (DocumentSession own = context.getBean(DocumentStore.class).lightweightSession()) {
                own.getEvents().append(stream, new ModulithTests.BurstCounted(stream));
                own.saveChanges();
            }
            assertThat(first.told).hasSize(2);
            assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_outboxes_publications.event_publication")).isEqualTo(6);
        });
    }

    @Test
    void the_fold_in_writes_with_the_applications_serializer() {
        application("modulith_own_serializer").withBean("ownSerializer", EventSerializer.class, UpperCase::new).run(context -> {
            append(context, 1);
            assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_own_serializer_publications.event_publication where serialized_event like 'EVENT{BURST_COUNTED%' or serialized_event like 'BURSTCOUNTED[%'")).isEqualTo(2);
        });
    }

    @Test
    void the_jackson_modules_of_the_context_are_for_the_publications_only() {
        application("modulith_modules").withUserConfiguration(MoneyModule.class).run(context -> {
            assertThat(context.getBean(EventSerializer.class).serialize(new Paid(new Money(1250)))).isEqualTo("{\"amount\":\"1250 cents\"}");
            assertThat(context.getBean(DocumentStore.class).getSerializer().toJson(new Paid(new Money(1250)))).isNotEqualTo("{\"amount\":\"1250 cents\"}");
        });
    }

    @Test
    void without_the_modules_classes_nothing_is_configured() {
        application("modulith_absent").withClassLoader(new FilteredClassLoader(PublishIncomingEventsBeforeCommit.class, StoreEventSerializer.class)).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(CommandPipeline.class).sessionOptions.getListeners()).isEmpty();
            assertThat(context.getBean(EventSerializer.class).getClass().getName()).startsWith("org.springframework.modulith.events.jackson.");
        });
    }

    // --- the modes ---

    @Test
    void the_mode_owned_is_refused_whatever_the_registry() {
        application("modulith_owned").withPropertyValues(MODE + "owned").run(context -> refused(context, "critterstack.transactions.mode is 'owned'", "spring-started", "joined"));
        withoutRegistry("modulith_owned").withPropertyValues(MODE + "owned").run(context -> refused(context, "critterstack.transactions.mode is 'owned'", "spring-started", "joined"));
    }

    @Test
    void the_mode_spring_started_folds_in_too() {
        application("modulith_started").withPropertyValues(MODE + "spring-started").run(context -> {
            CommandPipeline pipeline = context.getBean(CommandPipeline.class);
            UUID stream = UUID.randomUUID();
            pipeline.handle(new ModulithTests.Bursts(), new ModulithTests.Burst(stream, 1));
            try (var wire = new net.jasperfx.weasel.testing.WireCounter(Thread.currentThread(), null)) {
                pipeline.handle(new ModulithTests.Bursts(), new ModulithTests.Burst(stream, 4));
                assertThat(wire.getSyncs().get()).isEqualTo(3);
            }
            Listeners listeners = context.getBean(Listeners.class);
            eventually(() -> listeners.first().size() == 5 && listeners.second().size() == 5);
        });
    }

    // --- Modulith's settings ---

    @Test
    void the_legacy_table_structure_is_refused_while_the_fold_in_is_on() {
        application("modulith_legacy").withPropertyValues(LEGACY)
            .run(context -> refused(context, "spring.modulith.events.jdbc.use-legacy-structure is true", "critterstack.modulith.fold-in=false"));
        application("modulith_legacy").withPropertyValues(LEGACY, FOLD_IN + "false").run(context -> {
            append(context, 1);
            assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_legacy_publications.event_publication")).isEqualTo(2);
            assertThat(Db.INSTANCE.scalarLong("select count(*) from information_schema.columns where table_schema = 'modulith_legacy_publications' and column_name = 'status'")).isZero();
        });
    }

    @Test
    void a_schema_that_is_no_name_is_refused_and_a_quoted_one_is_followed() {
        application("modulith_name").withPropertyValues("spring.modulith.events.jdbc.schema=spring.publications", "spring.modulith.events.jdbc.schema-initialization.enabled=false")
            .run(context -> refused(context, "spring.modulith.events.jdbc.schema is 'spring.publications'", "critterstack.modulith.fold-in=false"));

        Db.INSTANCE.exec("drop schema if exists \"Modulith Publications\" cascade");
        application("modulith_name").withPropertyValues("spring.modulith.events.jdbc.schema=\"Modulith Publications\"").run(context -> {
            assertThat(roundTrips(context, 1)).isEqualTo(3);
            assertThat(Db.INSTANCE.scalarLong("select count(*) from \"Modulith Publications\".event_publication")).isEqualTo(4);
        });
        Db.INSTANCE.exec("drop schema if exists \"Modulith Publications\" cascade");
    }

    // --- the registry ---

    @Test
    void with_no_registry_modulith_itself_does_not_start() {
        // Modulith 2.2's StalenessMonitorConfiguration asks for a registry unconditionally: nothing of the store's
        withoutRegistry("modulith_none").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasMessageContaining("StalenessMonitorConfiguration").hasMessageContaining("EventPublicationRegistry");
        });
    }

    @Test
    void without_modulith_s_events_the_listeners_are_told_and_nothing_is_stored() {
        withoutModulithsEvents("modulith_none").run(context -> {
            assertThat(context).hasSingleBean(PublishIncomingEventsBeforeCommit.class).doesNotHaveBean(EventPublicationRepository.class).doesNotHaveBean(PublicationFoldIn.class);
            append(context, 4);
            assertThat(context.getBean(Listeners.class).first()).hasSize(4);
        });
    }

    @Test
    void the_jdbc_registry_s_classes_are_optional() {
        withoutModulithsEvents("modulith_no_jdbc").withClassLoader(new FilteredClassLoader(JdbcRepositorySettings.class))
            .run(context -> assertThat(context).hasNotFailed().hasSingleBean(PublishIncomingEventsBeforeCommit.class).doesNotHaveBean(PublicationFoldIn.class));
    }

    @Test
    void the_jpa_registry_writes_its_own_rows_in_the_stores_transaction() {
        Db.INSTANCE.exec("drop schema if exists modulith_jpa_publications cascade");
        Db.INSTANCE.exec("create schema modulith_jpa_publications");
        withoutRegistry("modulith_jpa")
            .withConfiguration(AutoConfigurations.of(HibernateJpaAutoConfiguration.class, modulith("jpa.JpaEventPublicationAutoConfiguration")))
            .withPropertyValues("spring.jpa.hibernate.ddl-auto=update", "spring.jpa.properties.hibernate.default_schema=modulith_jpa_publications")
            .run(context -> {
                assertThat(context).hasSingleBean(PublishIncomingEventsBeforeCommit.class).doesNotHaveBean(PublicationFoldIn.class);
                // Hibernate makes the column a varchar(255), too short for most events with their metadata
                Db.INSTANCE.exec("alter table modulith_jpa_publications.event_publication alter column serialized_event type text");
                append(context, 2);
                assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_jpa_publications.event_publication")).isEqualTo(4);
                context.getBean(TransactionTemplate.class).executeWithoutResult(status -> {
                    context.getBean(CommandPipeline.class).handle(new ModulithTests.Bursts(), new ModulithTests.Burst(UUID.randomUUID(), 2));
                    status.setRollbackOnly();
                });
                assertThat(Db.INSTANCE.scalarLong("select count(*) from modulith_jpa_publications.event_publication")).isEqualTo(4);
            });
    }

    @Test
    void a_registry_in_another_database_is_refused() {
        withoutRegistry("modulith_mongodb")
            .withConfiguration(AutoConfigurations.of(org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration.class,
                org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration.class, modulith("mongodb.MongoDbEventPublicationAutoConfiguration")))
            .run(context -> refused(context, "the one for MongoDB", "spring-modulith-events-jdbc", "@Bean PublishIncomingEventsBeforeCommit"));
        withoutRegistry("modulith_neo4j")
            .withConfiguration(AutoConfigurations.of(org.springframework.boot.neo4j.autoconfigure.Neo4jAutoConfiguration.class,
                org.springframework.boot.data.neo4j.autoconfigure.DataNeo4jAutoConfiguration.class, modulith("neo4j.Neo4jEventPublicationAutoConfiguration")))
            .withPropertyValues("spring.neo4j.uri=bolt://localhost:1", "critterstack.transactions.transaction-manager=transactionManager")
            .run(context -> refused(context, "the one for Neo4j", "spring-modulith-events-jdbc", "@Bean PublishIncomingEventsBeforeCommit"));
    }

    @Test
    void a_jdbc_registry_on_another_data_source_is_refused() {
        application("modulith_elsewhere").withUserConfiguration(PublicationsElsewhere.class).withPropertyValues("critterstack.transactions.transaction-manager=stores")
            .run(context -> refused(context, "another DataSource than the store's", "the store's DataSource"));
    }

    // --- the startup ---

    @Test
    void the_publication_table_is_modulith_s_and_every_schema_is_there_before_the_pipeline() {
        Db.INSTANCE.exec("drop schema if exists modulith_order_history cascade");
        application("modulith_order").withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class))
            .withPropertyValues("spring.flyway.default-schema=modulith_order_history", "spring.flyway.locations=classpath:modulith-migrations")
            .run(context -> {
                assertThat(context).hasNotFailed();
                // Flyway's migration, then Modulith's table, then the store's schema, then what needs them
                assertThat(dependencies(context, "databaseSchemaInitializer")).contains("flywayInitializer");
                assertThat(dependencies(context, "critterStackSchemaInitializer")).contains("databaseSchemaInitializer");
                assertThat(dependencies(context, "commandPipeline")).contains("critterStackSchemaInitializer");
                assertThat(Db.INSTANCE.scalarLong("select tables_found from modulith_order_history.what_flyway_saw")).isZero();
                // the store does not know the table: its migration has nothing to say about it
                assertThat(context.getBean(DocumentStore.class).getStorage().toDatabaseScript()).doesNotContain("event_publication");
                context.getBean(DocumentStore.class).getStorage().assertDatabaseMatchesConfiguration();
                assertThat(roundTrips(context, 1)).isEqualTo(3);
            });
    }

    private static List<String> dependencies(org.springframework.boot.test.context.assertj.AssertableApplicationContext context, String bean) {
        String[] names = context.getBeanFactory().getBeanDefinition(bean).getDependsOn();
        return names == null ? List.of() : List.of(names);
    }

    // --- what the application has ---

    record Money(long cents) { }

    record Paid(Money amount) { }

    @Configuration(proxyBeanMethods = false)
    static class MoneyModule {
        @Bean
        JacksonModule money() {
            return new SimpleModule("money").addSerializer(Money.class, new tools.jackson.databind.ser.std.StdSerializer<>(Money.class) {
                @Override
                public void serialize(Money value, tools.jackson.core.JsonGenerator generator, tools.jackson.databind.SerializationContext context) { generator.writeString(value.cents() + " cents"); }
            });
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnBeans {
        @Bean PublishIncomingEventsBeforeCommit own(ApplicationEventPublisher publisher) { return new PublishIncomingEventsBeforeCommit(publisher); }

        @Bean EventSerializer ownSerializer() { return new UpperCase(); }
    }

    /** Two outboxes that have nothing to do with Modulith. */
    @Configuration(proxyBeanMethods = false)
    static class TwoOutboxes {
        static class Outbox implements DocumentSessionListener {
            final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

            @Override public void beforeSaveChanges(DocumentSession session) {
                var events = session.getPendingChanges().events();
                told.add(events.getFirst().streamId() + " " + events.size());
            }
        }

        @Bean @Order(2) Outbox second() { return new Outbox(); }

        @Bean @Order(1) Outbox first() { return new Outbox(); }
    }

    /** Writes something nobody else would, and reads nothing. */
    static class UpperCase implements EventSerializer {
        @Override public Object serialize(Object event) { return event.toString().toUpperCase(java.util.Locale.ROOT); }

        @Override public <T> T deserialize(Object serialized, Class<T> type) { throw new UnsupportedOperationException(); }
    }

    /** The store's DataSource is the primary one, and the application's one JdbcTemplate is on another. */
    @Configuration(proxyBeanMethods = false)
    static class PublicationsElsewhere {
        @Bean @Primary HikariDataSource storesDataSource() { return Db.INSTANCE.dataSource(false, 2, java.util.Map.of("options", "-c idle_in_transaction_session_timeout=60s"), 2_000); }

        @Bean HikariDataSource otherDataSource() { return Db.INSTANCE.dataSource(false, 2, java.util.Map.of(), 2_000); }

        @Bean PlatformTransactionManager stores(DataSource dataSource) { return new JdbcTransactionManager(dataSource); }

        @Bean JdbcTemplate jdbcTemplate(@org.springframework.beans.factory.annotation.Qualifier("otherDataSource") DataSource other) { return new JdbcTemplate(other); }
    }
}
