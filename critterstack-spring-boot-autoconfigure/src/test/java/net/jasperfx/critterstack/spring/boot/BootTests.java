package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.DocumentAlias;
import net.jasperfx.marten.test.TestDatabase;
import net.jasperfx.marten.test.TestSchemas;
import net.jasperfx.weasel.testing.Db;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.runner.AbstractApplicationContextRunner;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;

import java.util.UUID;

/** What the auto-configuration's tests share: Boot's own JDBC auto-configurations on the test run's database. */
final class BootTests {
    /** What the store's startup check asks for, on the connections of a pool. */
    static final String SESSION_TIMEOUT = "data-source-properties.options=-c idle_in_transaction_session_timeout=60s";

    private BootTests() { }

    @DocumentAlias("order")
    public static class Order {
        public UUID id = UUID.randomUUID();
        public String customer = "";

        public static Order of(String customer) {
            Order order = new Order();
            order.customer = customer;
            return order;
        }
    }

    /** An application with one {@code DataSource} and the store in {@code schema}, which is empty when the test starts. */
    static ApplicationContextRunner application(String schema) {
        return withoutActuator(schema).withConfiguration(AutoConfigurations.of(CritterStackHealthContributorAutoConfiguration.class, CritterStackEndpointAutoConfiguration.class));
    }

    /**
     * The same without the two Actuator auto-configurations. Where Actuator is not on the classpath Boot never loads
     * them (it reads their conditions from the metadata the annotation processor wrote), and a runner always would.
     */
    static ApplicationContextRunner withoutActuator(String schema) {
        return configured(new ApplicationContextRunner(), schema);
    }

    /** The same as a servlet application, without a server. */
    static WebApplicationContextRunner webApplication(String schema) { return configured(new WebApplicationContextRunner(), schema); }

    private static <R extends AbstractApplicationContextRunner<R, ?, ?>> R configured(R runner, String schema) {
        dropSchema(schema);
        return runner
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class,
                DataSourceTransactionManagerAutoConfiguration.class, TransactionAutoConfiguration.class, CritterStackAutoConfiguration.class))
            .withPropertyValues(properties(schema));
    }

    static String[] properties(String schema) {
        return new String[] { "spring.datasource.url=" + Db.INSTANCE.url(false), "spring.datasource.username=postgres", "spring.datasource.password=postgres",
            "spring.datasource.hikari.maximum-pool-size=4", "spring.datasource.hikari." + SESSION_TIMEOUT, "critterstack.database-schema-name=" + schema };
    }

    static void dropSchema(String schema) { TestSchemas.drop(TestDatabase.current().dataSource(), schema); }

    static boolean tableExists(String schema, String table) {
        return Db.INSTANCE.scalarLong("select count(*) from information_schema.tables where table_schema = ? and table_name = ?", schema, table) == 1;
    }
}
