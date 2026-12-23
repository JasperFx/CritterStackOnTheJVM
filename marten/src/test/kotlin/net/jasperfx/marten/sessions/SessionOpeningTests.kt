package net.jasperfx.marten.sessions

import net.jasperfx.events.DefaultTenantUsageDisabledException
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.TenantIdStyle
import net.jasperfx.marten.ConcurrencyChecks
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.NoDatabase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Opening sessions (#33): the ten methods on the store, what each form gives, and that opening one costs no
 * connection. Marten's `SessionOptionsTests` and `document_session_factory` cases, for the forms the JVM has. No test
 * here reaches the database: the store is over [NoDatabase], which fails on the first connection.
 */
class SessionOpeningTests {
    private val store = StoreOptions.builder(NoDatabase).buildStore()

    private fun tracking(session: QuerySession) = (session as SessionImpl).core.tracking

    @Test
    fun the_default_session_is_lightweight_for_the_default_tenant_at_read_committed() {
        store.lightweightSession().use { session ->
            assertEquals(DocumentTracking.NONE, tracking(session))
            assertEquals(StorageConstants.DEFAULT_TENANT_ID, session.tenantId)
            assertEquals(ConcurrencyChecks.ENABLED, session.concurrencyChecks)
            assertEquals(0, session.requestCount)
            assertSame(store, session.store)
            assertSame(store.serializer, session.serializer)
            assertTrue((session as SessionImpl).core.lifetime is AutoClosingLifetime)
        }
        assertEquals(DocumentTracking.NONE, SessionOptions.DEFAULTS.tracking)
        assertEquals(IsolationLevel.READ_COMMITTED, SessionOptions.DEFAULTS.isolationLevel)
        assertNull(SessionOptions.DEFAULTS.timeout)
    }

    @Test
    fun each_kind_of_session_opens_with_no_argument_a_tenant_or_options() {
        val options = SessionOptions.builder().tenantId("acme").tracking(DocumentTracking.IDENTITY_ONLY).build()

        store.lightweightSession().use { assertEquals(DocumentTracking.NONE, tracking(it)) }
        store.lightweightSession("acme").use { assertEquals("acme", it.tenantId); assertEquals(DocumentTracking.NONE, tracking(it)) }
        // Marten's LightweightSession(options) replaces the options' tracking
        store.lightweightSession(options).use { assertEquals("acme", it.tenantId); assertEquals(DocumentTracking.NONE, tracking(it)) }

        store.identitySession().use { assertEquals(DocumentTracking.IDENTITY_ONLY, tracking(it)) }
        store.identitySession("acme").use { assertEquals("acme", it.tenantId); assertEquals(DocumentTracking.IDENTITY_ONLY, tracking(it)) }
        store.identitySession(SessionOptions.forTenant("acme")).use { assertEquals("acme", it.tenantId); assertEquals(DocumentTracking.IDENTITY_ONLY, tracking(it)) }

        store.querySession().use { assertEquals(StorageConstants.DEFAULT_TENANT_ID, it.tenantId) }
        store.querySession("acme").use { assertEquals("acme", it.tenantId) }
        store.querySession(options).use { assertEquals("acme", it.tenantId); assertEquals(DocumentTracking.NONE, tracking(it)) }

        // openSession is the one form that takes the tracking from the options
        store.openSession(options).use { assertEquals(DocumentTracking.IDENTITY_ONLY, tracking(it)) }
        store.openSession(SessionOptions.DEFAULTS).use { assertEquals(DocumentTracking.NONE, tracking(it)) }
    }

    @Test
    fun isolation_is_an_option_and_decides_what_the_session_holds() {
        store.lightweightSession(SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).build()).use {
            assertTrue((it as SessionImpl).core.lifetime is HeldTransactionLifetime)
        }
        store.querySession(SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).build()).use {
            assertTrue((it as SessionImpl).core.lifetime is HeldTransactionLifetime)
        }
    }

    @Test
    fun opening_and_closing_a_session_opens_no_connection() {
        // NoDatabase throws on the first connection, so reaching the end is the assertion
        store.lightweightSession().close()
        store.identitySession().close()
        store.querySession().close()
        store.lightweightSession(SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).build()).close()
    }

    @Test
    fun a_query_session_cannot_write() {
        store.querySession().use { session ->
            val writable = session as DocumentSession
            assertThrows(IllegalStateException::class.java) { writable.queueSqlCommand("select 1") }
            assertThrows(IllegalStateException::class.java) { writable.saveChanges() }
            assertThrows(IllegalStateException::class.java) { session.forTenant("other").queueSqlCommand("select 1") }
        }
    }

    @Test
    fun a_closed_session_refuses_work_and_closing_twice_is_harmless() {
        val session = store.lightweightSession()
        session.queueSqlCommand("select 1")
        session.close()
        session.close()
        assertThrows(IllegalStateException::class.java) { session.queueSqlCommand("select 1") }
        assertThrows(IllegalStateException::class.java) { session.saveChanges() }
        assertThrows(IllegalStateException::class.java) { session.createBatchQuery() }
        assertThrows(IllegalStateException::class.java) { session.forTenant("other") }
        assertFalse(session.pendingChanges.hasOutstandingWork(), "closing discards what was never saved")
    }

    @Test
    fun the_tenant_id_follows_the_stores_style_and_its_default_tenant_rule() {
        val upper = StoreOptions.builder(NoDatabase).tenantIdStyle(TenantIdStyle.FORCE_UPPER_CASE).buildStore()
        upper.lightweightSession("acme").use { assertEquals("ACME", it.tenantId) }
        upper.lightweightSession("acme").use { assertEquals("OTHER", it.forTenant("other").tenantId) }

        val strict = StoreOptions.builder(NoDatabase).defaultTenantUsageEnabled(false).buildStore()
        assertThrows(DefaultTenantUsageDisabledException::class.java) { strict.lightweightSession() }
        assertThrows(DefaultTenantUsageDisabledException::class.java) { strict.querySession() }
        strict.lightweightSession("acme").use { session ->
            assertThrows(DefaultTenantUsageDisabledException::class.java) { session.forTenant(StorageConstants.DEFAULT_TENANT_ID) }
        }
        // Marten's AllowAnyTenant
        strict.lightweightSession(SessionOptions.builder().allowAnyTenant(true).build()).use {
            assertEquals(StorageConstants.DEFAULT_TENANT_ID, it.tenantId)
        }
    }

    @Test
    fun session_options_are_immutable_and_refuse_a_negative_timeout() {
        assertThrows(IllegalArgumentException::class.java) { SessionOptions.builder().timeout(Duration.ofSeconds(-1)) }
        val options = SessionOptions.builder().timeout(Duration.ofMillis(250)).tenantId("acme").concurrencyChecks(ConcurrencyChecks.DISABLED).build()
        val copy = options.toBuilder().tenantId("other").build()
        assertEquals("acme", options.tenantId)
        assertEquals("other", copy.tenantId)
        assertEquals(Duration.ofMillis(250), copy.timeout)
        assertEquals(ConcurrencyChecks.DISABLED, copy.concurrencyChecks)
        store.lightweightSession(options).use { assertEquals(ConcurrencyChecks.DISABLED, it.concurrencyChecks) }
    }

    @Test
    fun the_metadata_a_session_carries_feeds_its_events() {
        val withMetadata = StoreOptions.builder(NoDatabase).events { it.enableAllMetadata() }.buildStore()
        withMetadata.lightweightSession("acme").use { session ->
            session.correlationId = "corr-1"
            session.causationId = "cause-1"
            session.lastModifiedBy = "pat"
            session.setHeader("region", "eu")
            assertEquals("eu", session.getHeader("region"))
            assertEquals(mapOf("region" to "eu"), session.headers)
            val context = (session as SessionImpl).metadataContext
            assertEquals("acme", context.tenantId())
            assertEquals("corr-1", context.correlationId())
            assertEquals("cause-1", context.causationId())
            assertEquals("pat", context.currentUserName())
            assertEquals("eu", context.headers()!!["region"])
            assertTrue(context.correlationIdEnabled() && context.causationIdEnabled() && context.headersEnabled() && context.userNameEnabled())
        }
        store.lightweightSession().use { session ->
            val context = (session as SessionImpl).metadataContext
            assertFalse(context.correlationIdEnabled() || context.causationIdEnabled() || context.headersEnabled() || context.userNameEnabled())
            assertNull(session.getHeader("region"))
            assertTrue(session.headers.isEmpty())
        }
    }
}
