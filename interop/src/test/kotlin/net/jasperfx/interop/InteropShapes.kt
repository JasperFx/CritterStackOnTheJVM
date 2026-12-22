package net.jasperfx.interop

import net.jasperfx.weasel.schema.SchemaObject

/**
 * The named `StoreOptions` shapes of the .NET console (interop/dotnet/MartenInterop/Shapes.cs). A name is the
 * contract between the two sides: never change what one means, add a new one, there and here.
 *
 * EXTENSION POINT (issue #24): a later node adds its feature's shape to Shapes.cs and its name here, then lists it in
 * [parity] so the schema checks cover it.
 */
object InteropShapes {
    /** Marten 10's defaults, which are the JVM store's fixed settings. */
    const val DEFAULT = "default"
    const val RICH = "rich"
    const val QUICK = "quick"
    const val METADATA = "metadata"
    /** Stream ids as strings: here as the schema diff's control (it changes tables); the store's own support is a later node. */
    const val STRING_STREAMS = "string-streams"

    /** Marten 10's default-on event features, each turned off on its own: shape name to the option it turns off. */
    val defaultOnFeaturesOff: Map<String, String> = linkedMapOf(
        "no-bigint-events" to "Events.EnableBigIntEvents",
        "no-advanced-async-tracking" to "Events.EnableAdvancedAsyncTracking",
        "no-extended-progression-tracking" to "Events.EnableExtendedProgressionTracking",
        "no-event-skipping" to "Events.EnableEventSkippingInProjectionsOrSubscriptions",
        "no-inline-side-effects" to "Events.EnableSideEffectsOnInlineProjections",
    )

    /** The shapes the schema parity checks run on. */
    val parity: List<String> = listOf(DEFAULT, METADATA)

    /** The schema a shape lives in. Every harness schema starts with `interop_`, and the harness owns them all. */
    fun schemaFor(shape: String, suffix: String = ""): String = "interop_" + shape.replace('-', '_') + suffix
}

/**
 * EXTENSION POINT (issue #24), for the node `store-options-and-schema`: the JVM store's OWN schema objects for a shape,
 * addressed in [schema]. Until that node lands there are none, and the schema parity checks that need them are
 * skipped, saying so. Returning a list here turns those checks on; nothing else has to change.
 */
object JvmStoreSchema {
    const val WAITS_ON = "waits on the node store-options-and-schema: the JVM store has no schema objects of its own yet"

    fun objectsFor(shape: String, schema: String): List<SchemaObject>? = null
}
