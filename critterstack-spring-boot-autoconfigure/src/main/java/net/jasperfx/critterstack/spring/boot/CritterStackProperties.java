package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.WriteRetryRuleSet;
import net.jasperfx.weasel.schema.AutoCreate;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * The {@code critterstack.*} properties: what may differ between two deployments of one application. What decides how
 * its code reads the data (stream identity, tenancy, JSON names, mappings, projections) is set in code, in a
 * {@link StoreOptionsCustomizer}.
 */
@ConfigurationProperties("critterstack")
public class CritterStackProperties {
    /** Name of the store, in log messages, in metrics and for the advisory lock its migrations take. */
    private String storeName = StoreOptions.DEFAULT_STORE_NAME;

    /** Database schema of the store's tables and functions. */
    private String databaseSchemaName = StoreOptions.DEFAULT_SCHEMA;

    /** How long a command of the store may run. */
    private Duration commandTimeout = Duration.ofSeconds(5);

    /** Which failed writes the store retries. The default needs a session timeout on the database. */
    private WriteRetryRuleSet writeRetryRules = WriteRetryRuleSet.BEYOND_MARTEN;

    private final Schema schema = new Schema();

    private final Transactions transactions = new Transactions();

    private final Datasource datasource = new Datasource();

    private final Modulith modulith = new Modulith();

    public String getStoreName() { return storeName; }

    public void setStoreName(String storeName) { this.storeName = storeName; }

    public String getDatabaseSchemaName() { return databaseSchemaName; }

    public void setDatabaseSchemaName(String databaseSchemaName) { this.databaseSchemaName = databaseSchemaName; }

    public Duration getCommandTimeout() { return commandTimeout; }

    public void setCommandTimeout(Duration commandTimeout) { this.commandTimeout = commandTimeout; }

    public WriteRetryRuleSet getWriteRetryRules() { return writeRetryRules; }

    public void setWriteRetryRules(WriteRetryRuleSet writeRetryRules) { this.writeRetryRules = writeRetryRules; }

    public Schema getSchema() { return schema; }

    public Transactions getTransactions() { return transactions; }

    public Datasource getDatasource() { return datasource; }

    public Modulith getModulith() { return modulith; }

    /** The store's schema objects. */
    public static class Schema {
        /** What the store may do to its schema objects when it first uses them. */
        private AutoCreate autoCreate = AutoCreate.CREATE_OR_UPDATE;

        /** What to do with the store's schema at startup. "apply" unless auto-create is "none", and "none" then. */
        private SchemaAction onStartup;

        public AutoCreate getAutoCreate() { return autoCreate; }

        public void setAutoCreate(AutoCreate autoCreate) { this.autoCreate = autoCreate; }

        public SchemaAction getOnStartup() { return onStartup; }

        public void setOnStartup(SchemaAction onStartup) { this.onStartup = onStartup; }

        /** {@link #getOnStartup()}, or what it is when it was not set. */
        SchemaAction startupAction() {
            if (onStartup != null) return onStartup;
            return autoCreate == AutoCreate.NONE ? SchemaAction.NONE : SchemaAction.APPLY;
        }
    }

    /** Who owns the transactions. */
    public static class Transactions {
        /** Who owns the transaction of a command. */
        private TransactionMode mode = TransactionMode.OWNED;

        /** Bean name of the transaction manager of the store's DataSource, for the modes "spring-started" and "joined". Required when there are several. */
        private String transactionManager;

        public TransactionMode getMode() { return mode; }

        public void setMode(TransactionMode mode) { this.mode = mode; }

        public String getTransactionManager() { return transactionManager; }

        public void setTransactionManager(String transactionManager) { this.transactionManager = transactionManager; }
    }

    /** A connection pool of the store's own, beside the application's {@code DataSource}. */
    public static class Datasource {
        /** JDBC URL of a connection pool of the store's own. When it is not set, the store uses the application's DataSource. With it, the transaction mode has to be "owned". */
        private String url;

        /** User name of the store's own connection pool. */
        private String username;

        /** Password of the store's own connection pool. */
        private String password;

        public String getUrl() { return url; }

        public void setUrl(String url) { this.url = url; }

        public String getUsername() { return username; }

        public void setUsername(String username) { this.username = username; }

        public String getPassword() { return password; }

        public void setPassword(String password) { this.password = password; }
    }

    /** Spring Modulith, where critterstack-spring-modulith is on the classpath. */
    public static class Modulith {
        /** Whether the store writes the publications of Modulith's JDBC registry in its own round trip. When it is off, Modulith writes them, one round trip for each. */
        private boolean foldIn = true;

        public boolean isFoldIn() { return foldIn; }

        public void setFoldIn(boolean foldIn) { this.foldIn = foldIn; }
    }
}
