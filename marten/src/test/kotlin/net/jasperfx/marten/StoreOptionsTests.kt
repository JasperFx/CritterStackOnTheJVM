package net.jasperfx.marten

import net.jasperfx.events.DefaultTenantUsageDisabledException
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.TenantIdStyle
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.WriteRetryRules
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * The store's settings (#32). Adapted from Marten's `CoreTests.StoreOptionsTests` where a fact has a JVM counterpart
 * (the fact's name is kept); the rest are the JVM store's own. No database: building options opens no connection.
 */
class StoreOptionsTests {
    private fun builder() = StoreOptions.builder(NoDatabase)

    // ---------------------------------------------------------------- Marten's StoreOptionsTests

    @Test
    fun DefaultAutoCreateShouldBeCreateOrUpdate() {
        assertEquals(AutoCreate.CREATE_OR_UPDATE, builder().build().autoCreate)
    }

    @Test
    fun default_enum_storage_should_be_integer() {
        assertEquals(EnumStorage.AS_INTEGER, builder().build().serialization.enumStorage)
        assertEquals(Casing.DEFAULT, builder().build().serialization.casing)
        assertEquals(emptyList<Any>(), builder().build().serialization.modules)
    }

    // Marten's `UseSystemTextJsonForSerialization(enumStorage, casing)`
    @Test
    fun the_serialization_settings_are_kept_and_survive_toBuilder() {
        val module = tools.jackson.databind.module.SimpleModule("geometry")
        val options = builder().serialization { it.enumStorage(EnumStorage.AS_STRING).casing(Casing.SNAKE_CASE).addModule(module) }.build()
        assertEquals(EnumStorage.AS_STRING, options.serialization.enumStorage)
        assertEquals(Casing.SNAKE_CASE, options.serialization.casing)
        assertEquals(listOf(module), options.serialization.modules)
        assertTrue(options.toString().contains("serialization=SerializationOptions(enumStorage=AS_STRING, casing=SNAKE_CASE, modules=[geometry])"), options.toString())

        val copy = options.toBuilder().serialization { it.casing(Casing.CAMEL_CASE) }.build()
        assertEquals(EnumStorage.AS_STRING, copy.serialization.enumStorage)
        assertEquals(Casing.CAMEL_CASE, copy.serialization.casing)
        assertEquals(listOf(module), copy.serialization.modules)
        // the first options are unchanged, and their list of modules cannot be changed
        assertEquals(Casing.SNAKE_CASE, options.serialization.casing)
        assertThrows(UnsupportedOperationException::class.java) { (options.serialization.modules as MutableList<Any>).clear() }
    }

    @Test
    fun using_auto_create_field() {
        for (mode in AutoCreate.entries) assertEquals(mode, builder().autoCreate(mode).build().autoCreate)
    }

    @Test
    fun single_tenancy_by_default() {
        assertEquals(TenancyStyle.SINGLE, builder().build().events.tenancyStyle)
    }

    @Test
    fun default_tenant_id_style_is_case_sensitive() {
        assertEquals(TenantIdStyle.CASE_SENSITIVE, builder().build().tenantIdStyle)
    }

    @Test
    fun set_the_maximum_name_length() {
        assertEquals(64, builder().build().nameDataLength)
        assertEquals(32, builder().nameDataLength(32).build().nameDataLength)
        // PostgreSQL's compiled-in NAMEDATALEN is 64; a larger value could not be a real server's
        assertThrows(IllegalArgumentException::class.java) { builder().nameDataLength(65) }
        assertThrows(IllegalArgumentException::class.java) { builder().nameDataLength(1) }
    }

    // ---------------------------------------------------------------- the JVM store's own

    @Test
    fun every_default_is_marten_10s() {
        val options = builder().build()
        assertEquals("Marten", options.storeName)
        assertEquals("public", options.databaseSchemaName)
        assertEquals(Duration.ofSeconds(5), options.commandTimeout)
        assertEquals(4004, options.applyChangesLockId, "Marten's ApplyChangesLockId")
        assertEquals(Duration.ofSeconds(10), options.applyChangesLockTimeout, "Marten's ApplyChangesLockTimeout")
        assertTrue(options.defaultTenantUsageEnabled)
        assertTrue(options.extendedSchemaObjects.isEmpty())

        val events = options.events
        assertEquals("public", events.databaseSchemaName, "the events schema is the store's unless it is set")
        assertEquals(StreamIdentity.AS_GUID, events.streamIdentity)
        assertEquals(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, events.appendMode, "quick append only, with application timestamps")
        assertFalse(events.metadata.correlationIdEnabled, "the optional event metadata is opt-in in Marten 10")
        assertFalse(events.metadata.causationIdEnabled)
        assertFalse(events.metadata.headersEnabled)
        assertFalse(events.metadata.userNameEnabled)
        assertFalse(events.enableUniqueIndexOnEventId)
        assertFalse(events.enableEventTypeIndex)
    }

    @Test
    fun the_resilience_defaults_are_three_retries_fifty_milliseconds_apart_and_conflict_reruns() {
        val resilience = builder().build().resilience
        assertEquals(4, resilience.readMaxAttempts, "one attempt and three retries, as Marten's default pipeline")
        assertEquals(Duration.ofMillis(50), resilience.readRetryBaseDelay)
        assertEquals(4, resilience.writeMaxAttempts)
        assertEquals(Duration.ofMillis(50), resilience.writeRetryBaseDelay)
        assertEquals(WriteRetryRuleSet.BEYOND_MARTEN, resilience.writeRetryRules)
        assertTrue(resilience.conflictRerunEnabled)

        val read = resilience.readRetryPolicy()
        assertEquals(4, read.maxAttempts)
        assertEquals(50, read.baseDelayMs)
        val write = resilience.writeRetryPolicy()
        assertSame(WriteRetryRules.BeyondMarten, write.rules)

        val pipeline = resilience.pipelineOptions()
        assertTrue(pipeline.rerunOnConflict)
        assertEquals(resilience.conflictRerunMaxAttempts, pipeline.maxAttempts)
        assertEquals(resilience.conflictRerunBaseDelay.toMillis(), pipeline.conflictBaseDelayMs)
    }

    @Test
    fun the_resilience_settings_reach_the_retry_policies_and_the_pipeline() {
        val resilience = builder().resilience { r ->
            r.readMaxAttempts(2).readRetryBaseDelay(Duration.ofMillis(10))
                .writeMaxAttempts(6).writeRetryBaseDelay(Duration.ofMillis(20)).writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY)
                .conflictRerunEnabled(false)
        }.build().resilience

        assertEquals(2, resilience.readRetryPolicy().maxAttempts)
        assertEquals(10, resilience.readRetryPolicy().baseDelayMs)
        assertEquals(6, resilience.writeRetryPolicy().maxAttempts)
        assertEquals(20, resilience.writeRetryPolicy().baseDelayMs)
        assertSame(WriteRetryRules.MartenParity, resilience.writeRetryPolicy().rules)
        assertFalse(resilience.pipelineOptions().rerunOnConflict)
        assertEquals(6, resilience.pipelineOptions().maxAttempts, "without conflict re-runs the pipeline keeps the write attempts")
    }

    @Test
    fun a_setting_out_of_range_is_refused_when_it_is_set() {
        assertThrows(IllegalArgumentException::class.java) { builder().storeName(" ") }
        assertThrows(IllegalArgumentException::class.java) { builder().commandTimeout(Duration.ZERO) }
        assertThrows(IllegalArgumentException::class.java) { builder().applyChangesLockTimeout(Duration.ofSeconds(-1)) }
        assertThrows(IllegalArgumentException::class.java) { builder().resilience { it.readMaxAttempts(0) } }
        assertThrows(IllegalArgumentException::class.java) { builder().resilience { it.writeRetryBaseDelay(Duration.ofMillis(-1)) } }
    }

    @Test
    fun a_schema_name_is_lower_cased_and_must_be_an_identifier() {
        assertEquals("sales", builder().databaseSchemaName("Sales").build().databaseSchemaName)
        assertEquals("sales_events", builder().events { it.databaseSchemaName("Sales_Events") }.build().events.databaseSchemaName)
        // A name is never spliced into SQL as it came: one that is not an identifier is refused here (issue #1)
        assertThrows(IllegalArgumentException::class.java) { builder().databaseSchemaName("") }
        assertThrows(IllegalArgumentException::class.java) { builder().databaseSchemaName("a".repeat(64)) }
    }

    @Test
    fun the_events_schema_follows_the_stores_unless_it_is_set() {
        assertEquals("sales", builder().databaseSchemaName("sales").build().events.databaseSchemaName)
        // in either order
        assertEquals("sales", builder().events { it.enableAllMetadata() }.databaseSchemaName("sales").build().events.databaseSchemaName)
        val separate = builder().databaseSchemaName("sales").events { it.databaseSchemaName("sales_events") }.build()
        assertEquals("sales", separate.databaseSchemaName)
        assertEquals("sales_events", separate.events.databaseSchemaName)
    }

    @Test
    fun every_event_setting_has_a_builder_member() {
        val events = builder().events { e ->
            e.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED)
                .correlationIdEnabled(true).causationIdEnabled(true).headersEnabled(true).userNameEnabled(true)
                .enableUniqueIndexOnEventId(true).enableEventTypeIndex(true)
        }.build().events
        assertEquals(StreamIdentity.AS_STRING, events.streamIdentity)
        assertEquals(TenancyStyle.CONJOINED, events.tenancyStyle)
        assertTrue(events.metadata.correlationIdEnabled && events.metadata.causationIdEnabled && events.metadata.headersEnabled && events.metadata.userNameEnabled)
        assertTrue(events.enableUniqueIndexOnEventId)
        assertTrue(events.enableEventTypeIndex)
    }

    @Test
    fun a_copy_keeps_every_setting_and_changes_only_what_is_set() {
        val original = builder().storeName("orders").databaseSchemaName("orders").autoCreate(AutoCreate.CREATE_ONLY)
            .commandTimeout(Duration.ofSeconds(9)).nameDataLength(40).applyChangesLockTimeout(Duration.ofSeconds(3))
            .tenantIdStyle(TenantIdStyle.FORCE_LOWER_CASE).defaultTenantUsageEnabled(false)
            .events { it.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED).enableAllMetadata().databaseSchemaName("orders_events") }
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY).conflictRerunMaxAttempts(5) }
            .build()

        val copy = original.toBuilder().build()
        assertEquals("orders", copy.storeName)
        assertEquals("orders", copy.databaseSchemaName)
        assertEquals(AutoCreate.CREATE_ONLY, copy.autoCreate)
        assertEquals(Duration.ofSeconds(9), copy.commandTimeout)
        assertEquals(40, copy.nameDataLength)
        assertEquals(Duration.ofSeconds(3), copy.applyChangesLockTimeout)
        assertEquals(TenantIdStyle.FORCE_LOWER_CASE, copy.tenantIdStyle)
        assertFalse(copy.defaultTenantUsageEnabled)
        assertEquals(StreamIdentity.AS_STRING, copy.events.streamIdentity)
        assertEquals(TenancyStyle.CONJOINED, copy.events.tenancyStyle)
        assertTrue(copy.events.metadata.headersEnabled)
        assertEquals("orders_events", copy.events.databaseSchemaName)
        assertEquals(WriteRetryRuleSet.MARTEN_PARITY, copy.resilience.writeRetryRules)
        assertEquals(5, copy.resilience.conflictRerunMaxAttempts)
        assertEquals(original.applyChangesLockId, copy.applyChangesLockId)

        val renamed = original.toBuilder().storeName("billing").build()
        assertNotEquals(original.applyChangesLockId, renamed.applyChangesLockId, "a copy under another name derives its own lock id")
        val moved = original.toBuilder().databaseSchemaName("billing").build()
        assertEquals("orders_events", moved.events.databaseSchemaName, "an events schema that was set stays where it was set")
    }

    // ---------------------------------------------------------------- several stores: the name, the lock id, the observer

    @Test
    fun the_default_store_takes_martens_lock_id_and_a_named_store_derives_its_own() {
        assertEquals(AdvisoryLockIds.MARTEN_APPLY_CHANGES, builder().build().applyChangesLockId)

        val orders = builder().storeName("orders").build().applyChangesLockId
        val billing = builder().storeName("billing").build().applyChangesLockId
        assertNotEquals(orders, billing, "two stores sharing a database do not wait on each other's migration")
        assertNotEquals(AdvisoryLockIds.MARTEN_APPLY_CHANGES, orders)
        assertEquals(orders, builder().storeName("orders").build().applyChangesLockId, "the id is the same in every process and every run")
        assertEquals(orders, AdvisoryLockIds.forStoreName("orders"))
        assertTrue(orders >= 0x40000000, "derived ids stay clear of the small ids Marten and Wolverine use")

        assertEquals(77, builder().storeName("orders").applyChangesLockId(77).build().applyChangesLockId, "an explicit id wins")
    }

    @Test
    fun derived_lock_ids_do_not_collide_across_a_thousand_store_names() {
        val ids = (1..1000).map { AdvisoryLockIds.forStoreName("store-$it") }.toSet()
        assertEquals(1000, ids.size)
    }

    @Test
    fun the_store_name_is_bound_to_the_observer_once_when_the_options_are_built() {
        class Named(val name: String?) : StoreObserver {
            override fun forStore(storeName: String): StoreObserver = Named(storeName)
        }
        val given = Named(null)
        val orders = builder().storeName("orders").observer(given).build()
        assertEquals("orders", (orders.observer as Named).name, "every callback of this observer belongs to the store 'orders'")
        // the same observer given to a second store is bound again, to that store
        assertEquals("billing", (orders.toBuilder().storeName("billing").build().observer as Named).name)
        // an observer that does not care about the name is used as it is: nothing is wrapped, nothing allocated per callback
        assertSame(StoreObserver.NONE, builder().build().observer)
    }

    // ---------------------------------------------------------------- tenant ids

    @Test
    fun the_tenant_id_style_is_applied_to_a_supplied_tenant_id() {
        assertEquals("Tenant-A", builder().build().maybeCorrectTenantId("Tenant-A"))
        assertEquals("tenant-a", builder().tenantIdStyle(TenantIdStyle.FORCE_LOWER_CASE).build().maybeCorrectTenantId("Tenant-A"))
        assertEquals("TENANT-A", builder().tenantIdStyle(TenantIdStyle.FORCE_UPPER_CASE).build().maybeCorrectTenantId("Tenant-A"))
    }

    @Test
    fun the_default_tenant_is_never_recased() {
        for (style in TenantIdStyle.entries) {
            val options = builder().tenantIdStyle(style).build()
            assertEquals("*DEFAULT*", options.maybeCorrectTenantId(null), "$style")
            assertEquals("*DEFAULT*", options.maybeCorrectTenantId(""), "$style")
            assertEquals("*DEFAULT*", options.maybeCorrectTenantId("*DEFAULT*"), "$style")
        }
    }

    @Test
    fun the_default_tenant_is_refused_when_its_use_is_turned_off() {
        val options = builder().defaultTenantUsageEnabled(false).tenantIdStyle(TenantIdStyle.FORCE_UPPER_CASE).build()
        assertEquals("ACME", options.resolveTenantId("acme"))
        val refused = assertThrows(DefaultTenantUsageDisabledException::class.java) { options.resolveTenantId(null) }
        assertTrue(refused.message!!.contains("defaultTenantUsageEnabled"), refused.message)
        assertThrows(DefaultTenantUsageDisabledException::class.java) { options.resolveTenantId("*DEFAULT*") }
        // on by default
        assertEquals("*DEFAULT*", builder().build().resolveTenantId(null))
    }

    // ---------------------------------------------------------------- the store

    @Test
    fun building_a_store_opens_no_connection_and_closing_it_leaves_the_data_source_alone() {
        val store = builder().storeName("orders").buildStore()
        assertEquals("orders", store.storeName)
        assertEquals("orders", store.options.storeName)
        store.close() // NoDatabase would have thrown on any connection
    }
}
