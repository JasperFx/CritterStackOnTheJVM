package sample;

/** Mode A, the default. */
class OwnedModeTests extends ModeTests {
    @Override
    boolean springKnowsTheTransaction() { return false; }
}
