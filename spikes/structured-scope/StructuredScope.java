import java.util.concurrent.CompletableFuture;
import java.util.concurrent.StructuredTaskScope;

/**
 * Issue #52: could a block be built on JDK 25's structured concurrency? A preview API, so it is a file of its own and
 * part of no build:
 *
 *   java --enable-preview spikes/structured-scope/StructuredScope.java
 *
 * Without --enable-preview it does not compile.
 */
public class StructuredScope {
    public static void main(String[] args) throws Exception {
        var started = System.nanoTime();
        try (var scope = StructuredTaskScope.open()) {
            scope.fork(() -> {
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    System.out.println("a task whose sibling failed: interrupted");
                    throw e;
                }
                return null;
            });
            scope.fork(() -> {
                Thread.sleep(50);
                throw new IllegalStateException("the sibling's failure");
            });
            scope.join();
        } catch (StructuredTaskScope.FailedException e) {
            System.out.printf("join() after one of two tasks failed: %s after %d ms%n", e, (System.nanoTime() - started) / 1_000_000);
        }

        try (var scope = StructuredTaskScope.open()) {
            var other = new CompletableFuture<String>();
            Thread.ofVirtual().start(() -> {
                try {
                    scope.fork(() -> null);
                    other.complete("allowed");
                } catch (Throwable e) {
                    other.complete(e.toString());
                }
            });
            System.out.println("fork() from a thread that did not open the scope: " + other.get());
            scope.join();
        }
    }
}
