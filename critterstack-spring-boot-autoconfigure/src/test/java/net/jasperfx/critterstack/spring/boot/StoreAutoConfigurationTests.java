package net.jasperfx.critterstack.spring.boot;

import com.zaxxer.hikari.HikariDataSource;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.CorrelationSource;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.WriteRetryRuleSet;
import net.jasperfx.weasel.OwnedTransactions;
import net.jasperfx.weasel.StoreObserver;
import net.jasperfx.weasel.schema.AutoCreate;
import net.jasperfx.weasel.testing.Db;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** #12: the one store the starter configures, where it comes from and when it steps aside. */
class StoreAutoConfigurationTests {
    @Test
    void one_store_on_the_applications_data_source_with_its_schema_applied() {
        BootTests.application("boot_defaults").withUserConfiguration(RegistersOrders.class).run(context -> {
            DocumentStore store = context.getBean(DocumentStore.class);
            assertThat(store.getOptions().getDataSource()).isSameAs(context.getBean(DataSource.class));
            assertThat(store.getOptions().getStoreName()).isEqualTo(StoreOptions.DEFAULT_STORE_NAME);
            assertThat(BootTests.tableExists("boot_defaults", "mt_events")).isTrue();
            assertThat(BootTests.tableExists("boot_defaults", "mt_doc_order")).isTrue();

            assertThat(context.getBean(CommandPipeline.class).transactions).isInstanceOf(OwnedTransactions.class);
            assertThat(context).doesNotHaveBean(QuerySession.class); // a session belongs to whoever opens it

            BootTests.Order order = BootTests.Order.of("starter");
            try (DocumentSession session = store.lightweightSession()) { session.store(order); session.saveChanges(); }
            try (QuerySession session = store.querySession()) { assertThat(session.load(BootTests.Order.class, order.id).customer).isEqualTo("starter"); }
        });
    }

    @Test
    void the_properties_reach_the_store_and_a_customizer_wins_over_them() {
        BootTests.application("boot_properties").withUserConfiguration(TwoCustomizers.class)
            .withPropertyValues("critterstack.store-name=orders", "critterstack.command-timeout=7s", "critterstack.write-retry-rules=marten-parity",
                "critterstack.schema.auto-create=create-only")
            .run(context -> {
                StoreOptions options = context.getBean(DocumentStore.class).getOptions();
                assertThat(options.getStoreName()).isEqualTo("orders");
                assertThat(options.getDatabaseSchemaName()).isEqualTo("boot_properties");
                assertThat(options.getResilience().getWriteRetryRules()).isEqualTo(WriteRetryRuleSet.MARTEN_PARITY);
                assertThat(options.getAutoCreate()).isEqualTo(AutoCreate.CREATE_ONLY);
                assertThat(options.getCommandTimeout()).isEqualTo(Duration.ofSeconds(9)); // the later customizer's
                assertThat(options.getEvents().getStreamIdentity()).isEqualTo(StreamIdentity.AS_STRING);
            });
    }

    @Test
    void the_observer_and_the_correlation_source_are_the_applications_beans() {
        BootTests.application("boot_observer").withUserConfiguration(Observed.class).run(context -> {
            StoreOptions options = context.getBean(DocumentStore.class).getOptions();
            assertThat(options.getObserver()).isSameAs(context.getBean(StoreObserver.class));
            assertThat(options.getCorrelationSource()).isSameAs(context.getBean(CorrelationSource.class));
        });
    }

    @Test
    void a_store_of_the_applications_own_replaces_the_starters() {
        BootTests.dropSchema("boot_own_store");
        BootTests.application("boot_unused").withUserConfiguration(OwnStore.class).run(context -> {
            assertThat(context).hasSingleBean(DocumentStore.class);
            assertThat(context.getBean(DocumentStore.class).getStoreName()).isEqualTo("own");
            assertThat(context.getBean(CommandPipeline.class).store).isSameAs(context.getBean(DocumentStore.class));
            assertThat(BootTests.tableExists("boot_own_store", "mt_events")).isTrue(); // applied at startup like the starter's
            assertThat(BootTests.tableExists("boot_unused", "mt_events")).isFalse();
        });
    }

    @Test
    void a_second_store_lives_beside_the_starters() {
        BootTests.dropSchema("boot_second_store");
        BootTests.application("boot_first_store").withUserConfiguration(SecondStore.class).run(context -> {
            assertThat(context.getBeansOfType(DocumentStore.class)).containsOnlyKeys("documentStore", "reporting");
            DocumentStore first = context.getBean(DocumentStore.class);
            assertThat(first.getStoreName()).isEqualTo("Marten");
            assertThat(context.getBean(CommandPipeline.class).store).isSameAs(first);
            assertThat(context.getBean(UsesTheSecondStore.class).store.getStoreName()).isEqualTo("reporting");
            assertThat(BootTests.tableExists("boot_first_store", "mt_events")).isTrue();
            assertThat(BootTests.tableExists("boot_second_store", "mt_events")).isFalse(); // nothing of the starter's touches it
        });
    }

    @Test
    void a_pool_of_the_stores_own_is_invisible_to_the_rest_of_the_application() {
        BootTests.application("boot_own_pool")
            .withPropertyValues("critterstack.datasource.url=" + Db.INSTANCE.url(false), "critterstack.datasource.username=postgres", "critterstack.datasource.password=postgres",
                "critterstack.datasource.hikari.maximum-pool-size=3", "critterstack.datasource.hikari." + BootTests.SESSION_TIMEOUT)
            .run(context -> {
                DataSource applications = context.getBean(DataSource.class); // still the only candidate
                HikariDataSource own = context.getBean("critterStackDataSource", HikariDataSource.class);
                assertThat(own).isNotSameAs(applications);
                assertThat(own.getMaximumPoolSize()).isEqualTo(3);
                assertThat(context.getBean(DocumentStore.class).getOptions().getDataSource()).isSameAs(own);
                assertThat(BootTests.tableExists("boot_own_pool", "mt_events")).isTrue();
            });
    }

    @Test
    void a_pool_of_the_stores_own_without_hikari_is_refused_and_not_replaced_by_the_applications() {
        BootTests.application("boot_no_hikari").withUserConfiguration(AnotherPool.class).withClassLoader(new FilteredClassLoader("com.zaxxer.hikari"))
            .withPropertyValues("critterstack.datasource.url=" + Db.INSTANCE.url(false))
            .run(context -> assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(CritterStackConfigurationException.class)
                .rootCause().hasMessageContaining("HikariCP is not on the classpath"));
    }

    @Test
    void the_store_is_closed_before_its_pool() {
        AtomicReference<DocumentStore> store = new AtomicReference<>();
        AtomicReference<HikariDataSource> pool = new AtomicReference<>();
        BootTests.application("boot_close").withUserConfiguration(RegistersOrders.class).run(context -> {
            store.set(context.getBean(DocumentStore.class));
            pool.set((HikariDataSource) context.getBean(DataSource.class));
            assertThat(context.getBeanFactory().getDependentBeans("dataSource")).contains("documentStore");
            assertThat(context.getBeanFactory().getBeanDefinition("documentStore").getDestroyMethodName()).isIn(null, "(inferred)");
        });
        assertThat(pool.get().isClosed()).isTrue();
    }

    @Test
    void without_a_data_source_there_is_no_store() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(CritterStackAutoConfiguration.class))
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(DocumentStore.class).doesNotHaveBean(CommandPipeline.class));
    }

    @Test
    void the_optional_libraries_are_optional() {
        BootTests.withoutActuator("boot_optional")
            .withClassLoader(new FilteredClassLoader("org.springframework.orm", "org.springframework.boot.health", "org.springframework.boot.actuate",
                "net.jasperfx.critterstack.spring.modulith", "org.flywaydb"))
            .run(context -> assertThat(context).hasNotFailed().hasSingleBean(DocumentStore.class).hasSingleBean(CommandPipeline.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class RegistersOrders {
        @Bean StoreOptionsCustomizer orders() { return options -> options.registerDocumentType(BootTests.Order.class); }
    }

    @Configuration(proxyBeanMethods = false)
    static class AnotherPool {
        @Bean DataSource applications() { return new org.postgresql.ds.PGSimpleDataSource(); }
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoCustomizers {
        @Bean @Order(2) StoreOptionsCustomizer second() { return options -> options.commandTimeout(Duration.ofSeconds(9)); }
        @Bean @Order(1) StoreOptionsCustomizer first() {
            return options -> options.commandTimeout(Duration.ofSeconds(8)).events(e -> e.streamIdentity(StreamIdentity.AS_STRING));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Observed {
        @Bean StoreObserver observer() { return new StoreObserver() { }; }
        @Bean CorrelationSource correlation() { return CorrelationSource.NONE; }
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnStore {
        @Bean DocumentStore own(DataSource dataSource) { return StoreOptions.builder(dataSource).storeName("own").databaseSchemaName("boot_own_store").buildStore(); }
    }

    record UsesTheSecondStore(DocumentStore store) { }

    @Configuration(proxyBeanMethods = false)
    static class SecondStore {
        @Bean(defaultCandidate = false)
        @Qualifier("reporting")
        DocumentStore reporting(DataSource dataSource) { return StoreOptions.builder(dataSource).storeName("reporting").databaseSchemaName("boot_second_store").buildStore(); }

        @Bean UsesTheSecondStore usesIt(@Qualifier("reporting") DocumentStore store) { return new UsesTheSecondStore(store); }
    }
}
