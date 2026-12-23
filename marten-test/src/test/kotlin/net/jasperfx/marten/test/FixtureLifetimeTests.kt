package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.testkit.engine.EngineTestKit
import java.util.concurrent.atomic.AtomicInteger

/** A fixture is built once for a whole test run, however many classes use it, and closed when the run ends. */
class FixtureLifetimeTests {
    internal class LifetimeFixture : StoreFixture("marten_test_lifetime") {
        init { constructed.incrementAndGet() }
        override fun close() { closed.incrementAndGet(); super.close() }

        companion object {
            val constructed = AtomicInteger()
            val closed = AtomicInteger()
        }
    }

    @MartenTest(fixture = LifetimeFixture::class)
    internal class FirstCase {
        @Test fun uses_the_fixture(store: DocumentStore) { stores.add(store) }
    }

    @MartenTest(fixture = LifetimeFixture::class)
    internal class SecondCase {
        @Test fun uses_the_fixture_too(store: DocumentStore) { stores.add(store) }
        @Test fun and_again(fixture: LifetimeFixture) { stores.add(fixture.store) }
    }

    @Test
    fun one_fixture_serves_every_class_of_a_run_and_is_closed_when_the_run_ends() {
        val constructedBefore = LifetimeFixture.constructed.get()
        val closedBefore = LifetimeFixture.closed.get()
        stores.clear()

        val results = EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(FirstCase::class.java), selectClass(SecondCase::class.java))
            .execute()

        results.testEvents().assertStatistics { it.started(3).succeeded(3).failed(0) }
        assertEquals(1, LifetimeFixture.constructed.get() - constructedBefore, "built once for both classes")
        assertEquals(1, LifetimeFixture.closed.get() - closedBefore, "closed when the run ended")
        assertEquals(3, stores.size)
        assertTrue(stores.all { it === stores[0] }, "every test was handed the same store")
    }

    companion object {
        private val stores = java.util.concurrent.CopyOnWriteArrayList<DocumentStore>()
    }
}
