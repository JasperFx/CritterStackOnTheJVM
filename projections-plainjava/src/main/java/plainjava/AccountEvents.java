package plainjava;

/** A sealed event hierarchy: the store learns the handled events from the class file, not from evolve's body. */
public sealed interface AccountEvents permits AccountEvents.Opened, AccountEvents.Deposited, AccountEvents.Closed {
    record Opened(String owner) implements AccountEvents {}
    record Deposited(long amount) implements AccountEvents {}
    record Closed() implements AccountEvents {}
}
