package net.jasperfx.interop

import net.jasperfx.marten.SharedDatabaseMismatchException
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * The JVM store's shared-database startup check (#32) against schemas released .NET Marten really created: a .NET
 * store whose event settings give `mt_quick_append_events` another form than the JVM store's is refused, on apply and
 * on assert, with the .NET setting to change; nothing in the schema is touched. The JVM store here has the default
 * settings, so only the `default` shape passes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedDatabaseCheckTests {
    private val mismatched = linkedMapOf(
        InteropShapes.RICH to "Events.AppendMode = EventAppendMode.QuickWithServerTimestamps",
        InteropShapes.QUICK to "Events.AppendMode = EventAppendMode.QuickWithServerTimestamps",
        "no-bigint-events" to "Events.EnableBigIntEvents = true",
        InteropShapes.METADATA to "Events.MetadataConfig",
        InteropShapes.STRING_STREAMS to "Events.StreamIdentity = StreamIdentity.AsGuid",
    )

    private fun schemaOf(shape: String) = InteropShapes.schemaFor(shape, "_shared")

    @BeforeAll
    fun createTheDotnetSchemas() {
        DotnetHarness.assumeAvailable()
        for (shape in mismatched.keys + InteropShapes.DEFAULT) DotnetHarness.run("create-schema", shape, schemaOf(shape))
    }

    @Test
    fun a_dotnet_store_with_other_event_settings_is_refused_naming_the_setting() {
        for ((shape, setting) in mismatched) {
            val schema = schemaOf(shape)
            // the JVM store's DEFAULT settings, pointed at the schema a .NET store of another shape created
            val store = JvmStoreSchema.storeFor(InteropShapes.DEFAULT, schema)

            val onApply = assertThrows(SharedDatabaseMismatchException::class.java, { store.storage.applyAllConfiguredChangesToDatabase() }, shape)
            val onAssert = assertThrows(SharedDatabaseMismatchException::class.java, { store.storage.assertDatabaseMatchesConfiguration() }, shape)

            assertTrue(onApply.message!!.contains(setting), "'$shape' should name $setting:\n${onApply.message}")
            assertEquals(onApply.message, onAssert.message)
            // .NET Marten still finds its own schema as it left it
            assertEquals("None", DotnetHarness.run("assert-schema", shape, schema)["difference"].asString(), "the refused apply changed nothing in $schema")
            Results.line("interop-shared-database-check", "- `$shape` (Marten ${DotnetHarness.martenVersion}): refused on apply and on assert, naming `$setting`; the schema is unchanged.")
        }
    }

    @Test
    fun a_dotnet_store_with_the_same_event_settings_passes() {
        val schema = schemaOf(InteropShapes.DEFAULT)
        val store = JvmStoreSchema.storeFor(InteropShapes.DEFAULT, schema)
        store.storage.assertDatabaseMatchesConfiguration()
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("None", DotnetHarness.run("assert-schema", InteropShapes.DEFAULT, schema)["difference"].asString(), "the JVM store's apply left .NET Marten's schema as it was")
        Results.line("interop-shared-database-check", "- `default`: the JVM store asserts and applies against the .NET store's schema, and changes nothing.")
    }
}
