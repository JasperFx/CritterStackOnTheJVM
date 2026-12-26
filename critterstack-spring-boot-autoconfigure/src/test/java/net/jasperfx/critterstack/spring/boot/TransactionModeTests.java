package net.jasperfx.critterstack.spring.boot;

import com.zaxxer.hikari.HikariDataSource;
import net.jasperfx.critterstack.spring.JoinedTransactions;
import net.jasperfx.critterstack.spring.SpringStartedTransactions;
import net.jasperfx.critterstack.spring.TransactionBoundSession;
import net.jasperfx.critterstack.spring.boot.BootTests.Order;
import net.jasperfx.critterstack.spring.modulith.PublishIncomingEventsBeforeCommit;
import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.weasel.AmbientTransactionException;
import net.jasperfx.weasel.testing.Db;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewFilter;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #12: {@code critterstack.transactions.mode}, and what the startup refuses. */
class TransactionModeTests {
    private static final String MODE = "critterstack.transactions.mode=";

    private static long stored(String schema, UUID id) {
        return switch (schema) {
            case "boot_mode_b" -> Db.INSTANCE.scalarLong("select count(*) from boot_mode_b.mt_doc_order where id = ?", id);
            case "boot_mode_c" -> Db.INSTANCE.scalarLong("select count(*) from boot_mode_c.mt_doc_order where id = ?", id);
            case "boot_jpa" -> Db.INSTANCE.scalarLong("select count(*) from boot_jpa.mt_doc_order where id = ?", id);
            default -> throw new IllegalArgumentException(schema);
        };
    }

    /** One command that stores an order, and whether a Spring transaction was active while it ran. */
    private static boolean storeThrough(CommandPipeline pipeline, Order order) {
        return pipeline.execute(order, (o, session) -> {
            session.store(o);
            return TransactionSynchronizationManager.isActualTransactionActive();
        });
    }

    @Test
    void mode_a_refuses_a_command_inside_a_spring_transaction_and_names_the_property() {
        BootTests.application("boot_mode_a").run(context -> {
            CommandPipeline pipeline = context.getBean(CommandPipeline.class);
            assertThat(storeThrough(pipeline, Order.of("a"))).isFalse();
            assertThatThrownBy(() -> context.getBean(TransactionTemplate.class).executeWithoutResult(status -> storeThrough(pipeline, Order.of("a"))))
                .isInstanceOf(AmbientTransactionException.class)
                .hasMessageContaining("critterstack.transactions.mode").hasMessageContaining("joined").hasMessageContaining("spring-started");
        });
    }

    @Test
    void mode_b_starts_a_spring_transaction_for_each_command() {
        BootTests.application("boot_mode_b").withPropertyValues(MODE + "spring-started").run(context -> {
            CommandPipeline pipeline = context.getBean(CommandPipeline.class);
            assertThat(pipeline.transactions).isInstanceOf(SpringStartedTransactions.class);
            assertThat(context).doesNotHaveBean(DocumentSession.class);
            Order order = Order.of("b");
            assertThat(storeThrough(pipeline, order)).isTrue();
            assertThat(stored("boot_mode_b", order.id)).isEqualTo(1);
        });
    }

    @Test
    void mode_c_joins_the_callers_transaction_and_has_a_session_to_inject() {
        BootTests.application("boot_mode_c").withPropertyValues(MODE + "joined").run(context -> joinsTheCallersTransaction(context, "boot_mode_c"));
    }

    private static void joinsTheCallersTransaction(AssertableApplicationContext context, String schema) {
        CommandPipeline pipeline = context.getBean(CommandPipeline.class);
        assertThat(pipeline.transactions).isInstanceOf(JoinedTransactions.class);
        DocumentSession session = context.getBean(DocumentSession.class);
        assertThat(session).isInstanceOf(TransactionBoundSession.class);
        TransactionTemplate transactions = context.getBean(TransactionTemplate.class);

        Order throughSession = Order.of("session"); Order throughPipeline = Order.of("pipeline");
        transactions.executeWithoutResult(status -> { session.store(throughSession); storeThrough(pipeline, throughPipeline); });
        assertThat(stored(schema, throughSession.id)).isEqualTo(1);
        assertThat(stored(schema, throughPipeline.id)).isEqualTo(1);

        Order undone = Order.of("undone"); Order undoneToo = Order.of("undone");
        transactions.executeWithoutResult(status -> { session.store(undone); storeThrough(pipeline, undoneToo); status.setRollbackOnly(); });
        assertThat(stored(schema, undone.id) + stored(schema, undoneToo.id)).isZero();
    }

    @Test
    void both_opt_in_modes_work_with_the_transaction_manager_of_a_jpa_application() {
        ApplicationContextRunner jpa = BootTests.application("boot_jpa").withConfiguration(AutoConfigurations.of(HibernateJpaAutoConfiguration.class));
        jpa.withPropertyValues(MODE + "joined").run(context -> {
            assertThat(context.getBean(PlatformTransactionManager.class)).isInstanceOf(JpaTransactionManager.class);
            joinsTheCallersTransaction(context, "boot_jpa");
        });
        jpa.withPropertyValues(MODE + "spring-started").run(context -> {
            Order order = Order.of("jpa");
            assertThat(storeThrough(context.getBean(CommandPipeline.class), order)).isTrue();
            assertThat(stored("boot_jpa", order.id)).isEqualTo(1);
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void mode_b_warns_of_open_in_view_in_a_jpa_application(CapturedOutput output) {
        String warning = "Set spring.jpa.open-in-view=false.";
        WebApplicationContextRunner web = BootTests.webApplication("boot_open_in_view").withConfiguration(AutoConfigurations.of(HibernateJpaAutoConfiguration.class));

        // nothing to warn of: open-in-view off, a mode that runs nothing again, and no web layer
        web.withPropertyValues(MODE + "spring-started", "spring.jpa.open-in-view=false").run(context -> assertThat(context).hasNotFailed());
        web.withPropertyValues(MODE + "joined").run(context -> assertThat(context).hasNotFailed().hasSingleBean(OpenEntityManagerInViewInterceptor.class));
        web.run(context -> assertThat(context).hasNotFailed().hasSingleBean(OpenEntityManagerInViewInterceptor.class));
        BootTests.application("boot_open_in_view").withConfiguration(AutoConfigurations.of(HibernateJpaAutoConfiguration.class))
            .withPropertyValues(MODE + "spring-started").run(context -> assertThat(context).hasNotFailed());
        assertThat(output).doesNotContain(warning);

        // Boot's default, and the command runs all the same
        web.withPropertyValues(MODE + "spring-started").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(storeThrough(context.getBean(CommandPipeline.class), Order.of("web"))).isTrue();
        });
        assertThat(output.toString().split(Pattern.quote(warning), -1)).as("one warning").hasSize(2);
        assertThat(output).contains("WARN").contains("critterstack.transactions.mode is 'spring-started'");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void mode_b_warns_of_an_open_in_view_filter_of_the_applications_own(CapturedOutput output) {
        BootTests.webApplication("boot_open_in_view").withConfiguration(AutoConfigurations.of(HibernateJpaAutoConfiguration.class))
            .withBean(OpenEntityManagerInViewFilter.class).withPropertyValues(MODE + "spring-started").run(context -> {
                assertThat(context).hasNotFailed().doesNotHaveBean(OpenEntityManagerInViewInterceptor.class);
                assertThat(output).contains("Set spring.jpa.open-in-view=false.");
            });
    }

    @Test
    void a_transaction_manager_of_another_data_source_is_refused() {
        for (String mode : new String[] { "spring-started", "joined" }) {
            BootTests.application("boot_other_manager").withUserConfiguration(ManagerOfAnotherDataSource.class).withPropertyValues(MODE + mode)
                .run(context -> refused(context, "The transaction manager 'other' manages another DataSource than the store's", "critterstack.transactions.mode=owned"));
        }
        // mode A does not ask
        BootTests.application("boot_other_manager").withUserConfiguration(ManagerOfAnotherDataSource.class).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void one_of_several_transaction_managers_has_to_be_named() {
        ApplicationContextRunner two = BootTests.application("boot_two_managers").withUserConfiguration(ManagerOfAnotherDataSource.class, ManagerOfTheStores.class)
            .withPropertyValues(MODE + "spring-started");
        two.run(context -> refused(context, "2 transaction managers: other, stores", "critterstack.transactions.transaction-manager"));
        two.withPropertyValues("critterstack.transactions.transaction-manager=nobody").run(context -> refused(context, "no transaction manager has that name", "Use one of: other, stores"));
        two.withPropertyValues("critterstack.transactions.transaction-manager=other").run(context -> refused(context, "manages another DataSource", "critterstack.transactions.transaction-manager"));
        two.withPropertyValues("critterstack.transactions.transaction-manager=stores")
            .run(context -> assertThat(storeThrough(context.getBean(CommandPipeline.class), Order.of("named"))).isTrue());
    }

    @Test
    void the_opt_in_modes_need_a_transaction_manager_and_the_applications_data_source() {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class, CritterStackAutoConfiguration.class))
            .withPropertyValues(BootTests.properties("boot_no_manager")).withPropertyValues(MODE + "joined")
            .run(context -> refused(context, "the application has no transaction manager", "critterstack.transactions.mode=owned"));

        BootTests.application("boot_pool_and_mode").withPropertyValues(MODE + "joined", "critterstack.datasource.url=" + Db.INSTANCE.url(false),
                "critterstack.datasource.username=postgres", "critterstack.datasource.password=postgres", "critterstack.datasource.hikari." + BootTests.SESSION_TIMEOUT)
            .run(context -> refused(context, "connection pool of its own", "critterstack.datasource.url"));
    }

    @Test
    void publishing_to_modulith_is_refused_in_mode_a_only() {
        ApplicationContextRunner publishing = BootTests.application("boot_publishing").withUserConfiguration(ModulithListener.class);
        publishing.run(context -> refused(context, "publishes the store's events to Spring Modulith", "critterstack.transactions.mode=spring-started"));
        for (String mode : new String[] { "spring-started", "joined" }) {
            publishing.withPropertyValues(MODE + mode).run(context -> assertThat(context.getBean(CommandPipeline.class).sessionOptions.getListeners())
                .containsExactly(context.getBean(PublishIncomingEventsBeforeCommit.class)));
        }
    }

    private static void refused(AssertableApplicationContext context, String description, String action) {
        assertThat(context).hasFailed();
        Throwable failure = context.getStartupFailure();
        while (failure != null && !(failure instanceof CritterStackConfigurationException)) failure = failure.getCause();
        assertThat(failure).as("the startup failure").isNotNull();
        assertThat(((CritterStackConfigurationException) failure).getDescription()).contains(description);
        assertThat(((CritterStackConfigurationException) failure).getAction()).contains(action);
    }

    @Configuration(proxyBeanMethods = false)
    static class ManagerOfAnotherDataSource {
        @Bean(defaultCandidate = false)
        HikariDataSource otherDataSource() { return Db.INSTANCE.dataSource(false, 2, java.util.Map.of(), 2_000); }

        @Bean PlatformTransactionManager other(@org.springframework.beans.factory.annotation.Qualifier("otherDataSource") DataSource dataSource) { return new JdbcTransactionManager(dataSource); }
    }

    @Configuration(proxyBeanMethods = false)
    static class ManagerOfTheStores {
        @Bean PlatformTransactionManager stores(DataSource dataSource) { return new JdbcTransactionManager(dataSource); }
    }

    @Configuration(proxyBeanMethods = false)
    static class ModulithListener {
        @Bean PublishIncomingEventsBeforeCommit events(ApplicationEventPublisher publisher) { return new PublishIncomingEventsBeforeCommit(publisher); }
    }
}
