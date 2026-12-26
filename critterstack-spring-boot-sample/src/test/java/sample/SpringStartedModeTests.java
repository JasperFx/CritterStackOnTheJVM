package sample;

import org.springframework.test.context.TestPropertySource;

/** Mode B. */
@TestPropertySource(properties = "critterstack.transactions.mode=spring-started")
class SpringStartedModeTests extends ModeTests {
    @Override
    boolean springKnowsTheTransaction() { return true; }
}
