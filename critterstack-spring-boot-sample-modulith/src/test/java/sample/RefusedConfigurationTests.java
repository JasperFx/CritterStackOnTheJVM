package sample;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the application prints when its configuration cannot work with Modulith, through Boot's failure analyzers. */
@ExtendWith(OutputCaptureExtension.class)
class RefusedConfigurationTests {
    private static void start(String property) {
        assertThatThrownBy(() -> new SpringApplicationBuilder(ShopApplication.class, PostgresContainer.class).run("--" + property).close()).isNotNull();
    }

    @Test
    void the_default_mode(CapturedOutput output) {
        start("critterstack.transactions.mode=owned");
        assertThat(output).contains("APPLICATION FAILED TO START").contains("Set critterstack.transactions.mode=spring-started, or critterstack.transactions.mode=joined");
    }

    @Test
    void modulith_s_legacy_table(CapturedOutput output) {
        start("spring.modulith.events.jdbc.use-legacy-structure=true");
        assertThat(output).contains("APPLICATION FAILED TO START").contains("spring.modulith.events.jdbc.use-legacy-structure is true").contains("Set critterstack.modulith.fold-in=false to keep the legacy table");
    }
}
