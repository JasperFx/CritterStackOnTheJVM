package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.events.StreamIdentity;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.test.WireCounter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/** #12: the health contributor and the read-only endpoint. */
class ActuatorTests {
    @Test
    void the_health_contributor_is_up_while_the_database_answers() {
        BootTests.application("boot_health").run(context -> {
            Health health = context.getBean("critterstackHealthIndicator", HealthIndicator.class).health();
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("storeName", "Marten").containsEntry("databaseSchemaName", "boot_health");
            // one round trip; the check above has just used the pool's connection, so the pool does not test it again
            try (WireCounter wire = WireCounter.forThisThread()) {
                context.getBean("critterstackHealthIndicator", HealthIndicator.class).health();
                assertThat(wire.messages()).singleElement().asString().contains("SimpleQuery(query=\"\")"); // one message with no Sync, which roundTrips() counts
            }
        });
        BootTests.application("boot_health").withPropertyValues("management.health.critterstack.enabled=false")
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean("critterstackHealthIndicator"));
    }

    @Test
    void it_is_down_when_the_database_cannot_be_reached() throws Exception {
        try (var unreachable = net.jasperfx.weasel.testing.Db.INSTANCE.dataSource(false, 1, java.util.Map.of(), 2_000)) {
            DocumentStore store = StoreOptions.builder(unreachable).databaseSchemaName("boot_health_down").buildStore();
            unreachable.close();
            Health health = new DocumentStoreHealthIndicator(store).health();
            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsKeys("storeName", "error");
        }
    }

    @Test
    void the_endpoint_describes_the_store_once_it_is_exposed() {
        BootTests.application("boot_endpoint").run(context -> assertThat(context).doesNotHaveBean(CritterStackEndpoint.class));
        BootTests.application("boot_endpoint").withUserConfiguration(Settings.class)
            .withPropertyValues("management.endpoints.web.exposure.include=critterstack", "critterstack.transactions.mode=joined")
            .run(context -> {
                CritterStackEndpoint.StoreDescriptor store = context.getBean(CritterStackEndpoint.class).store();
                assertThat(store.storeName()).isEqualTo("Marten");
                assertThat(store.databaseSchemaName()).isEqualTo("boot_endpoint");
                assertThat(store.transactionMode()).isEqualTo("JOINED");
                assertThat(store.events().streamIdentity()).isEqualTo("AS_STRING");
                assertThat(store.documents()).singleElement().satisfies(document -> {
                    assertThat(document.type()).isEqualTo(BootTests.Order.class.getName());
                    assertThat(document.alias()).isEqualTo("order");
                    assertThat(document.table()).isEqualTo("boot_endpoint.mt_doc_order");
                });
            });
    }

    @Test
    void the_endpoint_is_read_only() {
        for (Method method : CritterStackEndpoint.class.getMethods()) {
            assertThat(method.isAnnotationPresent(WriteOperation.class) || method.isAnnotationPresent(DeleteOperation.class)).as(method.getName()).isFalse();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Settings {
        @Bean StoreOptionsCustomizer settings() {
            return options -> options.registerDocumentType(BootTests.Order.class).events(e -> e.streamIdentity(StreamIdentity.AS_STRING));
        }
    }
}
