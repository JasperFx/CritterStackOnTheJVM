package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.weasel.testing.Db;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #12: the store's schema when the application starts, and its place among Boot's database initializers. */
class SchemaAtStartupTests {
    private static final String ON_STARTUP = "critterstack.schema.on-startup=";
    private static final String AUTO_CREATE = "critterstack.schema.auto-create=";

    @Test
    void none_leaves_the_schema_to_the_first_use() {
        BootTests.application("boot_schema_none").withPropertyValues(ON_STARTUP + "none").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(BootTests.tableExists("boot_schema_none", "mt_events")).isFalse();
            context.getBean(DocumentStore.class).getStorage().ensureEventStorageExists();
            assertThat(BootTests.tableExists("boot_schema_none", "mt_events")).isTrue();
        });
    }

    @Test
    void auto_create_none_changes_nothing_unless_the_startup_is_told_to() {
        BootTests.application("boot_schema_manual").withPropertyValues(AUTO_CREATE + "none").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(BootTests.tableExists("boot_schema_manual", "mt_events")).isFalse();
        });
        BootTests.application("boot_schema_manual").withPropertyValues(AUTO_CREATE + "none", ON_STARTUP + "apply")
            .run(context -> assertThat(BootTests.tableExists("boot_schema_manual", "mt_events")).isTrue());
    }

    @Test
    void assert_fails_the_startup_until_the_schema_is_there() {
        ApplicationContextRunner application = BootTests.application("boot_schema_assert");
        application.withPropertyValues(ON_STARTUP + "assert").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(net.jasperfx.weasel.migrations.DatabaseValidationException.class);
            assertThat(BootTests.tableExists("boot_schema_assert", "mt_events")).isFalse();
        });
        application.run(context -> assertThat(context).hasNotFailed());
        application.withPropertyValues(ON_STARTUP + "assert").run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void it_runs_after_flyway_and_before_whatever_needs_the_database() {
        BootTests.dropSchema("boot_flyway_history");
        BootTests.application("boot_after_flyway").withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class)).withUserConfiguration(UsesTheStoreWhileStarting.class)
            .withPropertyValues("spring.flyway.default-schema=boot_flyway_history", "spring.flyway.locations=classpath:boot-migrations")
            .run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBeanNamesForType(FlywayMigrationInitializer.class)).containsExactly("flywayInitializer");
                assertThat(dependencies(context.getBeanFactory().getBeanDefinition("critterStackSchemaInitializer").getDependsOn())).contains("flywayInitializer");
                for (String dependent : List.of("commandPipeline", "jdbcTemplate", "usesTheStore")) {
                    assertThat(dependencies(context.getBeanFactory().getBeanDefinition(dependent).getDependsOn())).as(dependent).contains("critterStackSchemaInitializer");
                }
                assertThat(context.getBean(UsesTheStoreWhileStarting.Used.class).eventTablesWereThere()).isTrue();
                // the migration found no store's table yet, and the store has its own now
                assertThat(Db.INSTANCE.scalarLong("select tables_found from boot_flyway_history.what_flyway_saw")).isZero();
                assertThat(BootTests.tableExists("boot_after_flyway", "mt_events")).isTrue();
            });
    }

    private static List<String> dependencies(String[] names) { return names == null ? List.of() : List.of(names); }

    @Configuration(proxyBeanMethods = false)
    static class UsesTheStoreWhileStarting {
        record Used(boolean eventTablesWereThere) { }

        @Bean
        @DependsOnDatabaseInitialization
        Used usesTheStore(DocumentStore store) { return new Used(BootTests.tableExists(store.getOptions().getDatabaseSchemaName(), "mt_events")); }
    }
}
