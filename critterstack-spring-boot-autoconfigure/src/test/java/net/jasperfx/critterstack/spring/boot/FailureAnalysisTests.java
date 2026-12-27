package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentSession;
import net.jasperfx.weasel.testing.Db;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #12: what a real application prints when it cannot start, through Boot's own failure analyzers. */
@ExtendWith(OutputCaptureExtension.class)
class FailureAnalysisTests {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = { FlywayAutoConfiguration.class, HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class,
        CritterStackModulithAutoConfiguration.class }) // its sink is refused in the mode owned: critterstack-spring-boot-starter-modulith has its tests
    static class Application { }

    @Component
    static class NeedsASession {
        NeedsASession(DocumentSession session) { }
    }

    private static void start(Class<?>[] sources, String... properties) {
        assertThatThrownBy(() -> new SpringApplicationBuilder(sources).web(WebApplicationType.NONE).properties(properties).run().close()).isNotNull();
    }

    private static String[] with(String schema, String... more) {
        BootTests.dropSchema(schema);
        String[] base = BootTests.properties(schema);
        String[] all = java.util.Arrays.copyOf(base, base.length + more.length);
        System.arraycopy(more, 0, all, base.length, more.length);
        return all;
    }

    @Test
    void a_missing_session_names_the_alternatives(CapturedOutput output) {
        start(new Class<?>[] { Application.class, NeedsASession.class }, with("boot_no_session"));
        assertThat(output).contains("APPLICATION FAILED TO START")
            .contains("Parameter 0 of constructor in " + NeedsASession.class.getName() + " required a DocumentSession, and there is none to inject while critterstack.transactions.mode is 'owned'")
            .contains("store.lightweightSession()").contains("inject the CommandPipeline").contains("critterstack.transactions.mode=joined");
    }

    @Test
    void a_refused_configuration_says_what_to_change(CapturedOutput output) {
        start(new Class<?>[] { Application.class }, with("boot_refused", "critterstack.transactions.mode=joined", "critterstack.transactions.transaction-manager=nobody"));
        assertThat(output).contains("APPLICATION FAILED TO START").contains("critterstack.transactions.transaction-manager is 'nobody'").contains("Use one of: transactionManager.");
    }

    @Test
    void a_database_without_a_session_timeout_is_explained_in_boots_terms(CapturedOutput output) {
        BootTests.dropSchema("boot_no_timeout");
        String[] plain = { "spring.datasource.url=" + Db.INSTANCE.url(false), "spring.datasource.username=postgres", "spring.datasource.password=postgres", "critterstack.database-schema-name=boot_no_timeout" };
        start(new Class<?>[] { Application.class }, plain);
        assertThat(output).contains("APPLICATION FAILED TO START").contains("spring.datasource.hikari.data-source-properties.options").contains("critterstack.write-retry-rules=marten-parity");
        assertThat(output).doesNotContain("password=postgres");
    }
}
