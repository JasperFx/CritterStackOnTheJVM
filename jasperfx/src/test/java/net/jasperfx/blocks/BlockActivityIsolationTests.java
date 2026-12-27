package net.jasperfx.blocks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CoreTests/Blocks/BlockActivityIsolationTests.cs (JasperFx v3.38.1; jasperfx#900), by name: an item's work is not part of
 * a trace that happened to be current elsewhere. The JVM has no ambient activity of its own; tracers keep theirs in a
 * thread-local, some in an inheritable one, which is what stands for it here.
 *
 * <p>{@code an_undisposed_activity_from_one_item_does_not_parent_the_next} has no JVM form: the items one worker runs back
 * to back share its thread, and the JDK has no way to clear the thread-locals of a thread. An action closes the scope it
 * opens.
 */
class BlockActivityIsolationTests {
    private static final InheritableThreadLocal<String> ACTIVITY = new InheritableThreadLocal<>();

    @Test
    void work_posted_later_does_not_get_parented_under_the_construction_time_activity() throws Exception {
        var seen = new AtomicReference<>("nothing ran");
        ACTIVITY.set("request");
        try {
            var block = new Block<Integer>(item -> seen.set(ACTIVITY.get()));
            // The worker is started by the post, so the publisher's activity is the one at stake here
            block.post(1);
            block.waitForCompletion();
        } finally {
            ACTIVITY.remove();
        }
        assertNull(seen.get());
    }

    @Test
    void an_activity_started_inside_the_action_still_parents_its_own_children() throws Exception {
        var seen = new AtomicReference<String>();
        var block = new Block<Integer>(item -> {
            ACTIVITY.set("outer");
            seen.set(ACTIVITY.get());
            ACTIVITY.remove();
        });
        block.post(1);
        block.waitForCompletion();
        assertEquals("outer", seen.get());
    }

    @Test
    void the_callers_own_activity_survives() throws Exception {
        ACTIVITY.set("request");
        try {
            var block = new Block<Integer>(item -> ACTIVITY.set("work"));
            block.post(1);
            block.waitForCompletion();
            assertEquals("request", ACTIVITY.get());
        } finally {
            ACTIVITY.remove();
        }
    }

    /**
     * The JVM's own. A thread that inherits no thread-locals gets the system class loader, which in a Spring Boot jar does
     * not see the application, so a block hands its workers the one it was built under.
     */
    @Test
    void the_workers_have_the_context_class_loader_the_block_was_built_under() throws Exception {
        var seen = new AtomicReference<ClassLoader>();
        var before = Thread.currentThread().getContextClassLoader();
        try (var application = new URLClassLoader(new URL[0], before)) {
            Thread.currentThread().setContextClassLoader(application);
            var block = new Block<Integer>(item -> seen.set(Thread.currentThread().getContextClassLoader()));
            Thread.currentThread().setContextClassLoader(before);
            block.post(1);
            block.waitForCompletion();
            assertSame(application, seen.get());
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }
}
