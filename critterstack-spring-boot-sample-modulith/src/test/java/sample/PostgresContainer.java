package sample;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The database of a test: started by Testcontainers, and Boot takes the connection from it. */
@TestConfiguration(proxyBeanMethods = false)
class PostgresContainer {
    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        String version = "15".equals(System.getProperty("spike.pg")) ? "15" : "latest";
        // the timeout the store's default retry rules need; on a server of one's own it is set for the role
        return new PostgreSQLContainer("postgres:" + version).withCommand("postgres", "-c", "fsync=off", "-c", "idle_in_transaction_session_timeout=60s");
    }
}
