package plainjava;

import net.jasperfx.marten.test.TestDatabase;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;

/**
 * What an application gives the test-support module (#35): its test database, named in
 * `META-INF/services/net.jasperfx.marten.test.TestDatabase`. Here it is the repository's Compose database: latest on
 * 15432, 15 on 15433 with -Dspike.pg=15, the name from SPIKE_DATABASE. An application would return its own pool or
 * `TestDatabase.of(container.getJdbcUrl(), container.getUsername(), container.getPassword())`.
 */
public final class PlainJavaTestDatabase implements TestDatabase {
    @Override
    public DataSource dataSource() {
        boolean pg15 = "15".equals(System.getProperty("spike.pg"));
        String named = System.getenv("SPIKE_DATABASE");
        String database = named == null || named.isBlank() ? "spike" : named;
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://localhost:" + (pg15 ? 15433 : 15432) + "/" + database);
        ds.setUser("postgres");
        ds.setPassword("postgres");
        ds.setOptions("-c idle_in_transaction_session_timeout=60000");
        return ds;
    }
}
