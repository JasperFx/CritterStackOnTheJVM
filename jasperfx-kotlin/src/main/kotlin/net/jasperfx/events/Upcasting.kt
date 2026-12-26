package net.jasperfx.events

import net.jasperfx.events.upcasting.UpcastTransformation
import net.jasperfx.events.upcasting.UpcastingRegistry

/**
 * Kotlin forms of the upcast registrations, which read the two event classes from the type arguments as
 * JasperFx's `Upcast<TOldEvent, TEvent>(...)` does. The forms that name the classes
 * ([UpcastingRegistry.upcast]) are the ones Java calls, and do the same.
 */

/** Upcasts the events stored under [OLD]'s conventional name to [NEW]. */
inline fun <reified OLD : Any, reified NEW : Any> UpcastingRegistry.upcast(noinline upcast: (OLD) -> NEW): UpcastingRegistry =
    upcast(OLD::class.java, NEW::class.java, upcast)

/** Upcasts the events stored under [eventTypeName] from [OLD] to [NEW]. */
inline fun <reified OLD : Any, reified NEW : Any> UpcastingRegistry.upcast(
    eventTypeName: String,
    noinline upcast: (OLD) -> NEW,
): UpcastingRegistry = upcast(eventTypeName, OLD::class.java, NEW::class.java, upcast)

/** Upcasts from the stored JSON to [NEW], for the events stored under [NEW]'s own name. */
inline fun <reified NEW : Any> UpcastingRegistry.upcastJson(noinline upcast: (String) -> NEW): UpcastingRegistry =
    upcastJson(NEW::class.java, upcast)

/** Upcasts from the stored JSON to [NEW], for the events stored under [eventTypeName]. */
inline fun <reified NEW : Any> UpcastingRegistry.upcastJson(eventTypeName: String, noinline upcast: (String) -> NEW): UpcastingRegistry =
    upcastJson(eventTypeName, NEW::class.java, upcast)

/** A transformation from [OLD] to [NEW], under [OLD]'s conventional name. */
inline fun <reified OLD : Any, reified NEW : Any> upcastTransformation(noinline upcast: (OLD) -> NEW): UpcastTransformation =
    UpcastTransformation.of(OLD::class.java, NEW::class.java, upcast)
